// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import cats.effect.{IO, Resource}
import scala.concurrent.duration.*
import cats.syntax.all.*
import io.circe.parser.parse
import xyz.kd5ujc.scarab.ledger.ConfigProblem
import xyz.kd5ujc.scarab.consensus.FollowerEvent
import xyz.kd5ujc.scarab.ledger.PeerError
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.node.forge.{ForgeEvent, ForgeTrace}

/** The settings the flags give, and what the router lets through to which sink. */
class LogRouterSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  import LogSamples.{block, tip}

  private def settings(flags: (String, String)*): LogSettings =
    val many = flags.groupMap(_._1)(_._2).view.mapValues(_.toList).toMap
    LogSettings.parse(many.view.mapValues(_.last).toMap, many).fold(e => fail(e.message), identity)

  private def refused(flags: (String, String)*): ConfigProblem =
    val many = flags.groupMap(_._1)(_._2).view.mapValues(_.toList).toMap
    LogSettings
      .parse(many.view.mapValues(_.last).toMap, many)
      .fold(_.problem, s => fail(s"accepted: $s"))

  /** The Genesis traces the reference's mainnet configuration does not let through. */
  private val referenceQuiet = List(
    EventKind.TraceGDDEvent,
    EventKind.BecomingObjector,
    EventKind.BlockedOnJump,
    EventKind.InitializedAsDynamo,
    EventKind.NoLongerDynamo,
    EventKind.NoLongerObjector,
    EventKind.SentJumpInstruction,
    EventKind.RotatedDynamo,
    EventKind.ChainSelStarvationEvent
  )

  /** The process's resources and a block's way through the node, for a run under measurement. */
  private val measured = List(
    EventKind.ResourceStats,
    EventKind.AddedToCurrentChain,
    EventKind.SwitchedToAFork,
    EventKind.AppliedBlockTotals,
    EventKind.DownloadedHeader,
    EventKind.SendFetchRequest,
    EventKind.CompletedBlockFetch,
    EventKind.ServerHeaderUpdate,
    EventKind.SendBlock,
    EventKind.AddedTx,
    EventKind.RejectedTx,
    EventKind.RemoveTxs,
    EventKind.TxSubmissionCollected,
    EventKind.TxSubmissionProcessed,
    EventKind.TookSnapshot,
    EventKind.LedgerMetrics,
    EventKind.MuxCountersRemote,
    EventKind.MuxCountersLocal
  )

  test(
    "the lines of a run under measurement are written only where a --log-severity asks for them"
  ) {
    val quiet = settings()
    val asked =
      settings(
        "log-severity" -> "file:Chain=Info",
        "log-severity" -> "file:Node=Info",
        "log-severity" -> "file:Mempool=Debug",
        "log-severity" -> "file:Storage=Info",
        "log-severity" -> "file:Net=Info"
      )
    measured.foreach { kind =>
      List(Sink.Stdout, Sink.File).foreach(sink =>
        assert(!quiet.threshold(sink, kind).admits(kind.severity), kind)
      )
      assert(asked.threshold(Sink.File, kind).admits(kind.severity), kind)
      assert(!asked.threshold(Sink.Stdout, kind).admits(kind.severity), kind)
    }
  }

  test(
    "no flag: every line of the node, and the libraries' and forging loop's from Info, as JSON"
  ) {
    val s = settings()
    assertEquals(s.sinks, List(Sink.Stdout -> Format.Json))
    val (fromInfo, own) =
      EventKind.values.toList
        .filterNot(referenceQuiet.contains)
        .filterNot(measured.contains)
        .partition(k => k.area == Area.Library || k.area == Area.Forge)
    assert(fromInfo.contains(EventKind.Slf4j) && fromInfo.contains(EventKind.LedgerView))
    List(Sink.Stdout, Sink.File).foreach { sink =>
      assertEquals(own.map(s.threshold(sink, _)).distinct, List(Threshold.AtLeast(Severity.Debug)))
      assertEquals(
        fromInfo.map(s.threshold(sink, _)).distinct,
        List(Threshold.AtLeast(Severity.Info))
      )
    }
    assertEquals(
      settings("log-severity" -> "Forge=Debug").threshold(Sink.Stdout, EventKind.LedgerView),
      Threshold.AtLeast(Severity.Debug)
    )
    assertEquals(
      EventKind.values.toList.map(s.threshold(Sink.Stderr, _)).distinct,
      List(Threshold.AtLeast(Severity.Warning))
    )
    assertEquals(EventKind.values.toList.flatMap(s.sampling(Sink.Stdout, _)), Nil)
  }

  test(
    "no flag: the Genesis traces are written as the reference's mainnet configuration writes them"
  ) {
    val s = settings()
    List(Sink.Stdout, Sink.File).foreach { sink =>
      // root `Notice`, `ChainDB` `Info`: each of these is below what its namespace lets through
      referenceQuiet.foreach { kind =>
        assertEquals(s.threshold(sink, kind), Threshold.AtLeast(Severity.Notice), kind)
        assert(!s.threshold(sink, kind).admits(kind.severity), kind)
      }
      // `BlockFetch.Decision` `Info` lets `PeerStarvedUs` (Info) through
      assert(s.threshold(sink, EventKind.PeerStarvedUs).admits(EventKind.PeerStarvedUs.severity))
    }
  }

  test("a namespace that covers a Genesis trace turns it on, as the reference's TraceOptions do") {
    List("*=Debug", "Chain=Debug", "Chain.TraceGDDEvent=Debug").foreach { flag =>
      val s = settings("log-severity" -> flag)
      assert(s.threshold(Sink.Stdout, EventKind.TraceGDDEvent).admits(Severity.Debug), flag)
    }
    val file = settings("log-severity" -> "file:Storage.ChainSelStarvationEvent=Debug")
    assert(file.threshold(Sink.File, EventKind.ChainSelStarvationEvent).admits(Severity.Debug))
    assertEquals(
      file.threshold(Sink.Stdout, EventKind.ChainSelStarvationEvent),
      Threshold.AtLeast(Severity.Notice)
    )
  }

  test("any namespace that covers the libraries' lines replaces their Info default") {
    val debug = Threshold.AtLeast(Severity.Debug)
    List("*=Debug", "Library=Debug", "Library.Slf4j=Debug").foreach { flag =>
      val s = settings("log-severity" -> flag)
      Sink.values.foreach(sink => assertEquals(s.threshold(sink, EventKind.Slf4j), debug, flag))
    }
    val one = settings("log-severity" -> "stdout:Library=Debug")
    assertEquals(one.threshold(Sink.Stdout, EventKind.Slf4j), debug)
    assertEquals(one.threshold(Sink.File, EventKind.Slf4j), Threshold.AtLeast(Severity.Info))
    assertEquals(one.threshold(Sink.Stderr, EventKind.Slf4j), Threshold.AtLeast(Severity.Warning))
    val node = settings("log-severity" -> "Chain=Info")
    assertEquals(node.threshold(Sink.Stdout, EventKind.Slf4j), Threshold.AtLeast(Severity.Info))
  }

  test("the most specific namespace that sets a threshold or a sampling wins") {
    val s = settings(
      "log-stderr" -> "human",
      "log-severity" -> "Chain=Warning",
      "log-severity" -> "stdout:Chain.Extended=Info",
      "log-severity" -> "stderr:*=Error",
      "log-every" -> "stdout:Chain.Extended=1000"
    )
    assertEquals(s.threshold(Sink.Stdout, EventKind.Extended), Threshold.AtLeast(Severity.Info))
    assertEquals(s.threshold(Sink.Stdout, EventKind.Epoch), Threshold.AtLeast(Severity.Warning))
    assertEquals(s.threshold(Sink.Stdout, EventKind.Started), Threshold.AtLeast(Severity.Debug))
    // the area beats the root on stderr too
    assertEquals(s.threshold(Sink.Stderr, EventKind.Epoch), Threshold.AtLeast(Severity.Warning))
    assertEquals(s.threshold(Sink.Stderr, EventKind.Started), Threshold.AtLeast(Severity.Error))
    assertEquals(
      s.sampling(Sink.Stdout, EventKind.Extended),
      Some(Scope.Of(EventKind.Extended) -> 1000L)
    )
    assertEquals(s.sampling(Sink.Stderr, EventKind.Extended), None)
  }

  test("a namespace, a sink, a severity or a size that does not exist is refused") {
    assertEquals(
      refused("log-severity" -> "Chain.Extnded=Info"),
      ConfigProblem.LogNamespace("Chain.Extnded")
    )
    assertEquals(refused("log-severity" -> "disk:Chain=Info"), ConfigProblem.LogSink("disk"))
    assertEquals(
      refused("log-severity" -> "Chain=Loud"),
      ConfigProblem.FlagValue("log-severity", "Loud")
    )
    assertEquals(refused("log-every" -> "Chain=0"), ConfigProblem.FlagValue("log-every", "0"))
    assertEquals(
      refused("log-file-keep" -> "3"),
      ConfigProblem.FlagDependency(
        Set("log-file-format", "log-file-size", "log-file-keep"),
        "log-file"
      )
    )
    assertEquals(
      refused("log-file" -> "x", "log-file-size" -> "12"),
      ConfigProblem.FlagValue("log-file-size", "12")
    )
    assertEquals(refused("log-stdout" -> "xml"), ConfigProblem.FlagValue("log-stdout", "xml"))
  }

  test("sizes in bytes, K, M and G") {
    assertEquals(LogSettings.bytes("2048"), Some(2048L))
    assertEquals(LogSettings.bytes("64K"), Some(65536L))
    assertEquals(LogSettings.bytes("10M"), Some(10485760L))
    assertEquals(LogSettings.bytes("1G"), Some(1073741824L))
    assertEquals(LogSettings.bytes("1T"), None)
  }

  private def tempDir: IO[Path] = IO.blocking(Files.createTempDirectory("scarab-log"))
  private def lines(p: Path): List[String] =
    if Files.exists(p) then Files.readAllLines(p, UTF_8).asScala.toList else Nil
  private def events(p: Path): List[String] =
    lines(p).flatMap(l => parse(l).toOption.flatMap(_.hcursor.get[String]("event").toOption))

  private def extended(n: Int) =
    FollowerEvent.Extended(block.copy(slot = n), BigInt(0), Some(tip), Era.Conway)

  test("a sampled namespace keeps the first line of every N, the others all of theirs") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings(
        "log-stdout" -> "off",
        "log-file" -> file.toString,
        "log-every" -> "file:Chain.Extended=3"
      )
      LogRouter
        .resource[IO](s)
        .use { log =>
          given Log[IO] = log
          val follower = Log.follower[IO](None)
          (0 until 10).toList.traverse_(n => follower.emit(extended(n))) *>
            follower.emit(FollowerEvent.Reconnecting(PeerError.NoIntersection, 1))
        }
        .map { _ =>
          val slots = lines(file).flatMap(l =>
            parse(l).toOption.flatMap(_.hcursor.downField("block").get[Int]("slot").toOption)
          )
          assertEquals(slots, List(0, 3, 6, 9))
          assertEquals(events(file).last, "reconnecting")
        }
    }
  }

  test("a threshold drops the lines below it and Silence drops all of them") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings(
        "log-stdout" -> "off",
        "log-file" -> file.toString,
        "log-severity" -> "Chain=Warning",
        "log-severity" -> "Node=Silence"
      )
      LogRouter
        .resource[IO](s)
        .use { log =>
          given Log[IO] = log
          Log.follower[IO](None).emit(extended(1)) *>
            Log.follower[IO](None).emit(FollowerEvent.Reconnecting(PeerError.NoIntersection, 1)) *>
            log.emit[NodeEvent](NodeEvent.Listening("x")) *>
            log.emit[NodeEvent](NodeEvent.SlowFetch(1))
        }
        .map(_ => assertEquals(events(file), List("reconnecting")))
    }
  }

  test("the file turns over at its size and keeps the newest files") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings(
        "log-stdout" -> "off",
        "log-file" -> file.toString,
        "log-file-size" -> "1K",
        "log-file-keep" -> "2"
      )
      LogRouter
        .resource[IO](s)
        .use { log =>
          given Log[IO] = log
          (0 until 100).toList.traverse_(n => Log.follower[IO](None).emit(extended(n)))
        }
        .map { _ =>
          val files = List(file, dir.resolve("node.jsonl.1"), dir.resolve("node.jsonl.2"))
          files.foreach(f => assert(Files.size(f) <= 1024, s"$f: ${Files.size(f)} bytes"))
          assert(!Files.exists(dir.resolve("node.jsonl.3")))
          val slots = files.reverse
            .flatMap(lines)
            .flatMap(l =>
              parse(l).toOption.flatMap(_.hcursor.downField("block").get[Int]("slot").toOption)
            )
          // the newest lines, in order, with none missing
          assertEquals(slots, (100 - slots.size until 100).toList)
        }
    }
  }

  test("a restart appends to the file") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings("log-stdout" -> "off", "log-file" -> file.toString)
      val once = LogRouter.resource[IO](s).use { log =>
        log.emit[NodeEvent](NodeEvent.Listening("x"))
      }
      (once *> once).map(_ => assertEquals(events(file), List("listening", "listening")))
    }
  }

  test(
    "a file in the reference's format names the reference's namespace, the host and the thread"
  ) {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.json")
      val s = settings(
        "log-stdout" -> "off",
        "log-file" -> file.toString,
        "log-file-format" -> "cardano"
      )
      LogRouter
        .resource[IO](s)
        .use { log =>
          given Log[IO] = log
          val forge = Log.forge(
            new xyz.kd5ujc.scarab.node.forge.ForgeEvents[IO]:
              def emit(event: ForgeEvent) = IO.unit
          )
          forge.emit(ForgeEvent.Loop(ForgeTrace.NodeNotLeader(8))) *>
            log.emit[NodeEvent](NodeEvent.Listening("x"))
        }
        .map { _ =>
          val read = lines(file).flatMap(l => parse(l).toOption.map(_.hcursor))
          assertEquals(
            read.map(_.get[String]("ns").toOption),
            List(Some("Forge.Loop.NodeNotLeader"), Some("Scarab.Node.Listening"))
          )
          assertEquals(
            read.headOption.flatMap(_.downField("data").get[String]("kind").toOption),
            Some("TraceNodeNotLeader")
          )
          assert(read.forall(_.get[String]("thread").exists(_.toLongOption.isDefined)))
          read.map(_.get[String]("host").toOption)
        }
        .flatMap(hosts =>
          HostName.lookup[IO].map(h => assertEquals(hosts, List.fill(2)(Some(h.show))))
        )
    }
  }

  test("a line of the reference's format names the thread that emitted it") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.json")
      val s =
        settings("log-stdout" -> "off", "log-file" -> file.toString, "log-file-format" -> "cardano")
      val emitter = Resource.make(IO(java.util.concurrent.Executors.newSingleThreadExecutor()))(e =>
        IO(e.shutdown())
      )
      emitter.use { pool =>
        val ec = scala.concurrent.ExecutionContext.fromExecutor(pool)
        for
          emitted <- LogRouter.resource[IO](s).use { log =>
            (IO(Thread.currentThread.threadId) <* log.emit[NodeEvent](NodeEvent.Listening("x")))
              .evalOn(ec)
          }
          written = lines(file).flatMap(l =>
            parse(l).toOption.flatMap(_.hcursor.get[String]("thread").toOption)
          )
        yield assertEquals(written, List(emitted.toString))
      }
    }
  }

  test("the host is looked up only when a sink writes the reference's format") {
    val looked = HostName.Named("looked-up")
    for
      calls <- IO.ref(0)
      lookup = calls.update(_ + 1).as(looked)
      json <- LogRouter.hostFor(settings("log-stdout" -> "json", "log-stderr" -> "human"), lookup)
      none <- calls.get
      cardano <- LogRouter.hostFor(settings("log-stderr" -> "cardano"), lookup)
      once <- calls.get
    yield
      assertEquals((json, none), (HostName.Unknown, 0))
      assertEquals((cardano, once), (looked, 1))
  }

  test(
    "the host is trace-dispatcher's: the variable's value, else the machine's name to its first dot"
  ) {
    assertEquals(HostName.of(None, Some("pool-1.example.com")), HostName.Named("pool-1"))
    assertEquals(HostName.of(Some("node-1.lab"), Some("pool-1")), HostName.Named("node-1.lab"))
    assertEquals(HostName.of(None, None), HostName.Unknown)
    assertEquals(HostName.Unknown.show, "unknown")
  }

  test("a forge line held until its slot's outcome is final is written with the time it was made") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings("log-stdout" -> "off", "log-file" -> file.toString)
      val made = java.time.Instant.parse("2026-10-16T11:59:59.950Z")
      LogRouter
        .resource[IO](s)
        .use { log =>
          given Log[IO] = log
          val forge = Log.forge(
            new xyz.kd5ujc.scarab.node.forge.ForgeEvents[IO]:
              def emit(event: ForgeEvent) = IO.unit
          )
          forge.emitAt(made, ForgeEvent.Loop(ForgeTrace.NodeIsLeader(7))) *>
            forge.emit(ForgeEvent.Loop(ForgeTrace.NodeNotLeader(8)))
        }
        .map { _ =>
          val at = lines(file)
            .flatMap(l => parse(l).toOption.flatMap(_.hcursor.get[String]("at").toOption))
          assertEquals(at.size, 2)
          // the held line keeps its own time; the other has the time it was emitted
          assertEquals(at.head, made.toString)
          assertNotEquals(at(1), made.toString)
        }
    }
  }

  test("the human format: time, namespace, severity, event and fields") {
    val line = summon[Traced[NodeEvent]].line(
      NodeEvent.Inbound(
        "10.0.0.1:3001",
        xyz.kd5ujc.scarab.node.InboundEvent
          .Refused(xyz.kd5ujc.scarab.network.ConnectionError.InboundLimit("10.0.0.1:3001", 64))
      )
    )
    assertEquals(
      Render.human(line, java.time.Instant.parse("2026-10-16T12:00:00Z")),
      "[2026-10-16T12:00:00Z][Net.Inbound](Warning) inbound remote=10.0.0.1:3001 state=refused reason=refused inbound connection from 10.0.0.1:3001: 64 connections accepted already"
    )
  }

  test("the human format quotes a field name with a space, as blockFromFuture's `current slot`") {
    val line = summon[Traced[ForgeEvent]].line(
      ForgeEvent.Loop(ForgeTrace.BlockFromFuture(BigInt(4204), BigInt(4206)))
    )
    assertEquals(
      Render.human(line, java.time.Instant.parse("2026-10-16T12:00:00Z")),
      "[2026-10-16T12:00:00Z][Forge.BlockFromFuture](Error) blockFromFuture \"current slot\"=4204 tip=4206"
    )
  }

  test("SLF4J finds the node's backend, and a library's line goes to the sinks as Library.Slf4j") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings("log-stdout" -> "off", "log-file" -> file.toString)
      LogRouter
        .resource[IO](s)
        .use { _ =>
          IO.blocking {
            val logger = org.slf4j.LoggerFactory.getLogger("org.http4s.test")
            logger.debug("not kept")
            logger.warn("hello {}", "world")
            logger.isDebugEnabled
          }
        }
        .map { debugEnabled =>
          assert(org.slf4j.LoggerFactory.getLogger("any").isInstanceOf[LibraryLogger])
          assert(!debugEnabled, "a library's Debug is off by default")
          val kept = lines(file).flatMap(parse(_).toOption).map(_.hcursor)
          assertEquals(kept.flatMap(_.get[String]("message").toOption), List("hello world"))
          assertEquals(kept.flatMap(_.get[String]("level").toOption), List("Warning"))
          assertEquals(kept.flatMap(_.get[String]("logger").toOption), List("org.http4s.test"))
        }
    }
  }

  test("a namespace set to Debug keeps a library's Debug lines") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val s = settings(
        "log-stdout" -> "off",
        "log-file" -> file.toString,
        "log-severity" -> "Library.Slf4j=Debug"
      )
      LogRouter
        .resource[IO](s)
        .use(_ => IO.blocking(org.slf4j.LoggerFactory.getLogger("org.xbill.DNS").debug("kept")))
        .map { _ =>
          val kept = lines(file).flatMap(parse(_).toOption).map(_.hcursor)
          assertEquals(kept.flatMap(_.get[String]("message").toOption), List("kept"))
          assertEquals(kept.flatMap(_.get[String]("level").toOption), List("Debug"))
        }
    }
  }

  test("the runtime's starvation warning goes to the sinks as Node.CpuStarvation") {
    tempDir.flatMap { dir =>
      val file = dir.resolve("node.jsonl")
      val event = NodeEvent.CpuStarvation(250.millis, 0.1, 1.second)
      LogRouter
        .resource[IO](settings("log-stdout" -> "off", "log-file" -> file.toString))
        .use(_ => LibraryLogs.report[IO](event, Severity.Warning, "not text"))
        .map { _ =>
          val kept = lines(file).flatMap(parse(_).toOption).map(_.hcursor)
          assertEquals(kept.flatMap(_.get[String]("event").toOption), List("cpuStarvation"))
          assertEquals(kept.flatMap(_.get[Long]("clockDriftMs").toOption), List(250L))
        }
    }
  }

  test("unrouted LibraryLogs.logged escapes control, format and separator characters on stderr") {
    val buf = scala.collection.mutable.ListBuffer.empty[String]
    val write: String => Unit = buf += _
    val tag = String(Character.toChars(0xe0001))
    LibraryLogs.logged(NodeEvent.Library("org.http4s.test", Severity.Info, "dropped", None), write)
    LibraryLogs.logged(
      NodeEvent.Library("org.http4s.test", Severity.Warning, "plain warning é", None),
      write
    )
    LibraryLogs.logged(
      NodeEvent.Library(
        "org.http4s.test",
        Severity.Warning,
        s"a\nb\u001b[2J\u202ec\u2066d\u2028e\u2029f$tag",
        None
      ),
      write
    )
    LibraryLogs.logged(
      NodeEvent.Library("bad\u202elogger", Severity.Error, null, None),
      write
    )
    assertEquals(
      buf.toList,
      List(
        "[org.http4s.test](Warning) plain warning é",
        """[org.http4s.test](Warning) "a\nb\ESC[2J\8238c\8294d\8232e\8233f\917505"""",
        """["bad\8238logger"](Error) null"""
      )
    )
  }

  test("unrouted LibraryLogs.reported escapes control, format and separator characters on stderr") {
    val event = NodeEvent.CpuStarvation(250.millis, 0.1, 1.second)
    val tag = String(Character.toChars(0xe0001))
    for
      written <- IO.ref(Vector.empty[String])
      capture = (line: String) => written.update(_ :+ line)
      _ <- LibraryLogs.reported[IO](event, Severity.Warning, "plain text", capture)
      _ <- LibraryLogs.reported[IO](
        event,
        Severity.Warning,
        s"drift\u202e\u2066\u2028\u2029$tag",
        capture
      )
      _ <- LibraryLogs.reported[IO](event, Severity.Warning, null, capture)
      out <- written.get
    yield assertEquals(
      out,
      Vector(
        "plain text",
        """"drift\8238\8294\8232\8233\917505"""",
        "null"
      )
    )
  }
