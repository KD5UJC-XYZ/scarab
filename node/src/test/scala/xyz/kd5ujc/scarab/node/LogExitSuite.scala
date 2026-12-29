// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.io.{BufferedReader, ByteArrayOutputStream, InputStreamReader, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.CountDownLatch
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import cats.effect.{IO, Resource}
import cats.syntax.all.*
import cats.effect.std.Queue
import xyz.kd5ujc.scarab.node.log.{LibraryLogs, NodeEvent, Severity, StandardStream}
import xyz.kd5ujc.scarab.storage.StorageTestKit

/** A run whose stdout is a pipe nobody reads still ends, with its exit code (ADR 0028, amendment of
  * 2026-12-16): the stdout sink's write blocks for good, its writer is left on a daemon thread at
  * the deadline, and what it left unwritten is said on stderr. A real process is the only way to
  * see a process end, so each case runs one, under [[filled]], and measures from its trigger: the
  * exit comes within the drain's deadline, the summary's bound, the release of the sinks' reports
  * and a margin, and the summary names stdout's write in flight.
  *
  * A stall exit and a fatal error are ended by [[LogExitProbe]], through the node's own log, fatal
  * path and exit codes: the node cannot be made to stall or fault on demand here. The probe's first
  * line is larger than its stdout pipe holds: once the line's first bytes are read, and are that
  * line's, the write is under way and cannot finish, since nothing more is read, so it is blocked
  * before the trigger. The node itself ends with 0 (`--seconds`): once its first byte is read, its
  * pipe is filled, and the end is timed from its `started` line, or from the signal that ends it.
  *
  * This suite runs in a JVM of its own (`build.sbt`), whose class path is the tests', which the
  * children run with.
  */
class LogExitSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  override def munitIOTimeout: Duration = 3.minutes

  /** The deadline, the summary's bound, the reports' release, and a margin for the JVM's exit. */
  private val Bound = 5.seconds + 1.second + 1.second + 8.seconds

  /** What [[filled]] says on stderr once the pipe is full. */
  private val Full = "pipe full"

  /** A line that says [[Full]]: one write, so whole, but maybe inside a line of the child's that
    * came in more than one write.
    */
  private def full(line: String): Boolean = line.endsWith(Full)

  /** What [[filled]] does to the child's streams, each a pipe it does not read but as said here:
    * its stdout, filled once its first byte comes through; its stdout, a pipe of one page of which
    * only [[Listening]] is read, never filled; its stderr, filled before it starts; the last two at
    * once, as when what reads both hangs; or its stdout, a pipe whose reading end is closed.
    */
  private enum Filled(val name: String):
    case Stdout extends Filled("stdout")
    case Held extends Filled("held")
    case Stderr extends Filled("stderr")
    case Both extends Filled("both")
    case Closed extends Filled("closed")

    /** stdout as [[Stdout]] and stderr as [[Stderr]]: for the node, whose first line is its own.
      * The wrapper's stderr is then the child's descriptor [[Aside]], where a log file can be read.
      */
    case Every extends Filled("every")

    /** Whether the child's stderr is the stream left to read. */
    def stderrRead: Boolean = this != Stderr

  /** The descriptor of a [[Filled.Every]] child that is read. */
  private val Aside = 9

  /** How the probe's first line starts: what is read of a [[Filled.Held]] pipe, so that nothing
    * else on the probe's stdout is taken for that line.
    */
  private val Listening = """{"event":"listening","""

  /** Python that runs its arguments with a pipe as each stream its first argument names, keeps its
    * reading end open and never reads it but as said here, and exits as the command did. stdout is
    * filled until it takes no more once the first byte comes through it, then [[Full]] is said on
    * stderr; held, stdout holds one page, the least a pipe holds, and [[Full]] is said once its
    * first bytes are read and are [[Listening]]; stderr is filled before the command starts;
    * closed, stdout has no reader, and nothing is said. A pipe is filled through an end of its own
    * (`/proc/self/fd`), which is made non-blocking: the child's end stays blocking. While it waits
    * for stdout's first bytes, the child's is the only writing end, so a child that ends without
    * writing ends the wait, and the wrapper exits as it did, with nothing said.
    */
  private val filled =
    s"""|import fcntl, os, subprocess, sys
        |mode, wanted = sys.argv[1], b'$Listening'
        |def fill(r):
        |    f = os.open(f"/proc/self/fd/{r}", os.O_WRONLY | os.O_NONBLOCK)
        |    for size in (65536, 4096, 1):
        |        try:
        |            while True:
        |                os.write(f, b"x" * size)
        |        except BlockingIOError:
        |            pass
        |    os.close(f)
        |def say():
        |    sys.stderr.write("$Full\\n")
        |    sys.stderr.flush()
        |streams = {}
        |if mode in ("${Filled.Stderr.name}", "${Filled.Both.name}", "${Filled.Every.name}"):
        |    e, streams["stderr"] = os.pipe()
        |    fill(e)
        |if mode != "${Filled.Stderr.name}":
        |    r, streams["stdout"] = os.pipe()
        |held = mode in ("${Filled.Held.name}", "${Filled.Both.name}")
        |if held:
        |    page = os.sysconf("SC_PAGE_SIZE")
        |    holds = fcntl.fcntl(streams["stdout"], fcntl.F_SETPIPE_SZ, page)
        |    if holds + len(wanted) >= ${LogExitProbe.First}:
        |        sys.exit(f"the pipe holds {holds} bytes, the probe's first line or more")
        |if mode == "${Filled.Closed.name}":
        |    os.close(r)
        |aside = [os.dup2(2, $Aside)] if mode == "${Filled.Every.name}" else []
        |child = subprocess.Popen(sys.argv[2:], pass_fds=aside, **streams)
        |for w in streams.values():
        |    os.close(w)
        |if held:
        |    read = b""
        |    while len(read) < len(wanted) and (more := os.read(r, len(wanted) - len(read))):
        |        read += more
        |    if read == wanted:
        |        say()
        |    elif read:
        |        child.kill()
        |        sys.exit(f"stdout starts with {read}, not {wanted}")
        |elif mode in ("${Filled.Stdout.name}", "${Filled.Every.name}") and os.read(r, 1):
        |    fill(r)
        |    say()
        |code = child.wait()
        |sys.exit(code if code >= 0 else 128 - code)
        |""".stripMargin

  /** A process of `command` whose JVM, if it is one, takes no options from this one's environment:
    * the launcher says on stderr that it did, which would stand among the lines a test reads, or
    * block in a pipe that is full before `main` runs.
    */
  private def prepared(command: List[String]): ProcessBuilder =
    val builder = new ProcessBuilder(command.asJava)
    List("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS")
      .foreach(builder.environment.remove)
    builder

  /** A JVM on the test class path running `main` with `args`. */
  private def jvm(main: String, args: List[String]): List[String] =
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString
    List(java, "-XX:+UnlockDiagnosticVMOptions", "-XX:-ReduceAllocationMerges") ++
      List("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow") ++
      List("-cp", System.getProperty("java.class.path"), main) ++ args

  /** A child that ended before it said every line a test waited for: its exit code, and the lines
    * it said.
    */
  private final case class Ended(code: Int, said: List[String])
      extends Exception(
        s"the child ended first, with exit code $code, having said: ${said.mkString("\n")}"
      )

  /** A child run under [[filled]], and the lines of its stream that is not filled (none at its
    * end).
    */
  private final case class Child(process: Process, lines: Queue[IO, Option[String]]):
    /** The lines until every one of `wanted` has accepted one: when each was read, and the lines. A
      * child that ends first fails it, with [[Ended]].
      */
    def until(wanted: List[String => Boolean]): IO[(List[FiniteDuration], List[String])] =
      def go(
          seen: Map[Int, FiniteDuration],
          said: List[String]
      ): IO[(List[FiniteDuration], List[String])] =
        if seen.size == wanted.size then IO.pure((wanted.indices.toList.map(seen), said.reverse))
        else
          lines.take.flatMap {
            case Some(line) =>
              IO.monotonic.flatMap(now =>
                go(
                  seen ++ wanted.zipWithIndex.collect {
                    case (found, i) if !seen.contains(i) && found(line) => i -> now
                  },
                  line :: said
                )
              )
            case None => exited.flatMap(code => IO.raiseError(Ended(code, said.reverse)))
          }
      go(Map.empty, Nil)

    /** The rest of the lines, to their end. */
    def rest: IO[List[String]] =
      lines.take.flatMap {
        case Some(line) => rest.map(line :: _)
        case None       => IO.pure(Nil)
      }

    def trigger: IO[Unit] = IO.blocking {
      process.getOutputStream.write('\n')
      process.getOutputStream.flush()
    }

    /** SIGTERM to the command that runs under the wrapper, as `docker stop` sends it. */
    def terminate: IO[Unit] = IO.blocking {
      process.children().forEach(child => { child.destroy(); () })
    }

    def exited: IO[Int] = IO.fromCompletableFuture(IO(process.onExit)).map(_.exitValue)

  /** `command` started under [[filled]] with its `stream` filled; at the end it is killed if it
    * still runs, and the reader of its other stream, which then reaches the end, joined.
    */
  private def child(stream: Filled, command: List[String]): Resource[IO, Child] =
    Resource
      .make(
        for
          process <- IO.blocking {
            val wrapper = prepared("python3" :: "-c" :: filled :: stream.name :: command)
            if stream.stderrRead then
              wrapper.redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            else wrapper.redirectError(ProcessBuilder.Redirect.DISCARD).start()
          }
          lines <- Queue.unbounded[IO, Option[String]]
          other = if stream.stderrRead then process.getErrorStream else process.getInputStream
          reader <- IO
            .blocking(new BufferedReader(new InputStreamReader(other, UTF_8)))
            .flatMap(in =>
              IO.blocking(Option(in.readLine()))
                .flatMap(line => lines.offer(line).as(line))
                .iterateWhile(_.isDefined)
            )
            .void
            .start
        yield (process, lines, reader)
      )((process, _, reader) =>
        // the JVM under the wrapper first: killing the wrapper alone would leave it, and its
        // stderr, open, and the reader with them
        IO.blocking {
          process.descendants().forEach(child => { child.destroyForcibly(); () })
          process.destroyForcibly().waitFor()
        } *> reader.joinWithNever
      )
      .map((process, lines, _) => Child(process, lines))

  test(
    "the harness: a child that ends before its stdout's first byte ends the wait, with its exit code and what it said"
  ) {
    List(Filled.Held, Filled.Stdout).traverse { stream =>
      child(stream, List("sh", "-c", "echo said before it ended >&2; exit 3"))
        .use(_.until(List(full)).attempt)
        .map(ended => assertEquals(ended, Left(Ended(3, List("said before it ended"))), stream))
    }
  }

  /** The exit code of a probe asked for large lines by `args`, run by the command `under` if there
    * is one, and the lines of its stdout, with its stderr in the same pipe if they are `merged`.
    * The reader is a fiber of its own, and the probe is killed before the reader is joined, so that
    * a probe that does not end ends with the test.
    */
  private def large(
      args: List[String],
      merged: Boolean,
      under: List[String] = Nil
  ): IO[(Int, List[String])] =
    Resource
      .make(
        for
          process <- IO.blocking {
            val probe =
              prepared(under ++ jvm("xyz.kd5ujc.scarab.node.LogExitProbe", args))
            if merged then probe.redirectErrorStream(true).start()
            else probe.redirectError(ProcessBuilder.Redirect.DISCARD).start()
          }
          reader <- IO
            .blocking(
              new BufferedReader(new InputStreamReader(process.getInputStream, UTF_8))
                .lines()
                .iterator()
                .asScala
                .toList
            )
            .start
        yield (process, reader)
      )((process, reader) =>
        IO.blocking {
          process.descendants().forEach(child => { child.destroyForcibly(); () })
          process.destroyForcibly().waitFor()
        } *> reader.join.void
      )
      .use((process, reader) =>
        (IO.fromCompletableFuture(IO(process.onExit)).map(_.exitValue), reader.joinWithNever).tupled
      )

  /** What wrote a line of the probe's asked for large ones: a sink, by its format, or a failed
    * start.
    */
  private enum Writer:
    case Stdout, Stderr, File, Start

  private val human = """\[[^\]]+\]\[[^\]]+\]\(\w+\) listening address=(\w+)""".r

  /** Who wrote `line`, and its letter, if it is whole. */
  private def record(line: String): Option[(Writer, Char)] =
    val json = io.circe.parser.parse(line).toOption.map(_.hcursor)
    val found = json.flatMap(_.get[String]("address").toOption.map(Writer.Stdout -> _)) <+>
      json.flatMap(_.downField("data").get[String]("address").toOption.map(Writer.Stderr -> _)) <+>
      human.findPrefixMatchOf(line).filter(_.end == line.length).map(Writer.File -> _.group(1)) <+>
      Option.when(line.startsWith("scarab: "))(Writer.Start -> line.drop("scarab: ".length))
    found.collect {
      case (writer, text) if text.length == LogExitProbe.Large && text.distinct.length == 1 =>
        writer -> text.head
    }

  /** `lines` are the large lines of each of `sinks`, whole and in order, and the failed start's
    * `started`, and nothing else.
    */
  private def whole(lines: List[String], sinks: Set[Writer], started: Int): Unit =
    val records = lines.map(line => record(line).toRight((line.length, line.take(80))))
    assertEquals(records.collect { case Left(broken) => broken }, Nil, "broken lines")
    val starts = List.fill(started)(LogExitProbe.Started)
    assertEquals(
      records.collect { case Right(found) => found }.groupMap(_._1)(_._2),
      sinks.map(_ -> LogExitProbe.Letters).toMap ++
        Option.when(started > 0)(Writer.Start -> starts)
    )

  test(
    "with stdout and stderr one pipe, as `2>&1` makes them, lines larger than a pipe writes whole come out whole: the two writers take turns, and a failed start's line with them"
  ) {
    large(List("large"), merged = true).map { (code, lines) =>
      assertEquals(code, 0)
      whole(lines, Set(Writer.Stdout, Writer.Stderr), LogExitProbe.Starts)
    }
  }

  private def names(dir: Path): IO[List[String]] =
    IO.blocking(Option(dir.toFile.list).toList.flatMap(_.toList).sorted)

  test(
    "a log file that leads to stdout, or stderr, takes turns with that stream, and its path is never replaced"
  ) {
    StorageTestKit.tempDir.use { dir =>
      val (out, err) = ((dir / "out").toNioPath, (dir / "err").toNioPath)
      for
        _ <- IO.blocking {
          Files.createSymbolicLink(out, Path.of("/dev/stdout"))
          Files.createSymbolicLink(err, Path.of("/dev/stderr"))
        }
        stdout <- large(List("large", out.toString), merged = false)
        stderr <- large(List("large", err.toString), merged = true)
        links <- IO.blocking(List(out, err).map(Files.isSymbolicLink(_)))
        there <- names(dir.toNioPath)
      yield
        assertEquals((stdout._1, stderr._1), (0, 0))
        whole(stdout._2, Set(Writer.Stdout, Writer.File), 0)
        whole(stderr._2, Set(Writer.Stdout, Writer.Stderr, Writer.File), LogExitProbe.Starts)
        assertEquals((links, there), (List(true, true), List("err", "out")))
    }
  }

  test(
    "a log file that `>>` appends stdout to and `2>` opened too has every line, and is not moved"
  ) {
    StorageTestKit.tempDir.use { dir =>
      val log = (dir / "log").toNioPath
      val redirected =
        List("sh", "-c", """log=$1; shift; exec "$@" >>"$log" 2>"$log"""", "sh", log.toString)
      for
        ended <- large(List("quiet", log.toString), merged = false, under = redirected)
        lines <- IO.blocking(Files.readAllLines(log, UTF_8).asScala.toList)
        there <- names(dir.toNioPath)
      yield
        assertEquals(ended, (0, Nil))
        whole(lines, Set(Writer.Stdout, Writer.File), 0)
        assertEquals(there, List("log"))
    }
  }

  test(
    "a program that replaces System.err gets what is said there with no log open, also while a write to stderr is blocked"
  ) {
    val taken = new ByteArrayOutputStream
    val (entered, gate) = (new CountDownLatch(1), new CountDownLatch(1))
    val blocked = IO.blocking(StandardStream.Err.turn { entered.countDown(); gate.await() })
    val replaced = Resource.make(IO {
      val before = System.err
      System.setErr(new PrintStream(taken, true, UTF_8))
      before
    })(before => IO(System.setErr(before)))
    // the first two are waited for only for a bound, so that they are missing, not stuck, if they
    // take stderr's turn
    val said = LibraryLogs.report[IO](
      NodeEvent.Library("the.runtime", Severity.Warning, "its warning", None),
      Severity.Warning,
      "the runtime's warning"
    ) *> Main.failedStart("a failed start") *> IO(taken.toString(UTF_8)) <* IO(gate.countDown()) <*
      IO.blocking(org.slf4j.LoggerFactory.getLogger("a.library").warn("a warning"))
    blocked.background
      .surround(
        (IO.blocking(entered.await()) *> replaced.surround(said)).guarantee(IO(gate.countDown()))
      )
      .map { before =>
        assertEquals(
          before.linesIterator.toList,
          List("the runtime's warning", "scarab: a failed start")
        )
        assertEquals(
          taken.toString(UTF_8).linesIterator.toList.lastOption,
          Some("[a.library](Warning) a warning")
        )
      }
  }

  private def event(name: String)(line: String): Boolean =
    line.startsWith(s"""{"event":"$name",""")

  /** The child's exit code, how long after its trigger it came, and its stderr's lines: the trigger
    * is the time `start` gives, from when each of `wanted` was read on stderr, read before
    * `trigger` runs.
    */
  private def run(
      command: List[String],
      wanted: List[String => Boolean],
      trigger: Child => IO[Unit],
      start: List[FiniteDuration] => IO[FiniteDuration],
      stream: Filled = Filled.Stdout
  ): IO[(Int, FiniteDuration, List[String])] =
    child(stream, command).use { c =>
      for
        (read, before) <- c.until(wanted)
        from <- start(read)
        _ <- trigger(c)
        code <- c.exited
        took <- IO.monotonic.map(_ - from)
        rest <- c.rest
      yield (code, took, before ++ rest)
    }

  /** A probe's end: once its first line's first bytes are read on stdout, or, where that is closed,
    * its first line on stderr, a line on its stdin, timed from just before it is sent.
    */
  private def probe(
      end: String,
      stream: Filled = Filled.Held
  ): IO[(Int, FiniteDuration, List[String])] =
    run(
      jvm("xyz.kd5ujc.scarab.node.LogExitProbe", List(end)),
      List(if stream == Filled.Closed then event("listening") else full),
      _.trigger,
      _ => IO.monotonic,
      stream
    )

  /** The summary of a probe's end: its first line in flight, blocked before the trigger, and its
    * two last lines (the end's own and `finished`) queued behind it.
    */
  private val probed =
    "scarab: the log closed with lines unwritten: its stdout sink 2 queued lines discarded, a line in flight unconfirmed"

  test(
    "a stall exit with stdout a pipe nobody reads ends with exit code 4, and says what was lost"
  ) {
    probe("stall").map { (code, took, rest) =>
      assertEquals(code, 4)
      assert(took < Bound, took)
      assert(rest.contains(probed), rest.mkString("\n"))
    }
  }

  test("a fatal error with stdout a pipe nobody reads ends with the fault's exit code, 7") {
    probe("fatal").map { (code, took, rest) =>
      assertEquals(code, 7)
      assert(took < Bound, took)
      assert(rest.contains(probed), rest.mkString("\n"))
    }
  }

  test(
    "with stdout and stderr both pipes nobody reads, a stall exit and a fatal error still end, each with its exit code"
  ) {
    // what the log left unwritten is said on stderr, so here it is lost
    List("stall" -> 4, "fatal" -> 7).traverse_ { (end, wanted) =>
      probe(end, Filled.Both).map { (code, took, rest) =>
        assertEquals(code, wanted, end)
        assert(took < Bound, (end, took))
        assertEquals(rest, List(Full), end)
      }
    }
  }

  test(
    "with stdout a closed pipe, a run's lines fail there, each counted, and it ends with its exit code"
  ) {
    probe("fatal", Filled.Closed).map { (code, took, rest) =>
      assertEquals(code, 7)
      assert(took < Bound, took)
      // the probe's three lines: `listening`, the fault's and `finished`
      assertEquals(
        rest.filter(_.startsWith("scarab: ")),
        List(
          "scarab: the log's stdout sink could not write a line (java.io.IOException: Broken pipe); its lines are dropped until it takes one again",
          "scarab: the log closed with its stdout sink failing, after it dropped 3 lines"
        )
      )
    }
  }

  test(
    "the node, with stdout a pipe nobody reads, ends with exit code 0: the writer left blocked holds no thread the JVM waits for"
  ) {
    val seconds = 3
    StorageTestKit.tempDir.use { dir =>
      val follow = List(
        "follow",
        "--genesis-dir",
        "fixtures/eras/genesis",
        "--db",
        (dir / "db").toString,
        "--peer",
        "127.0.0.1:1",
        "--seconds",
        seconds.toString,
        "--log-stderr",
        "json",
        "--log-severity",
        "stderr:*=Debug"
      )
      // the run's countdown of `--seconds` starts once the `started` line is out: the end is timed
      // from there, whether the pipe was full before it or after; it is full before the end, so the
      // `finished` line at least is a write in flight at the closing
      run(
        jvm("xyz.kd5ujc.scarab.node.Main", follow),
        List(full, event("started")),
        _ => IO.unit,
        read => IO.fromOption(read.lift(1))(new IllegalStateException("no started line"))
      ).map { (code, took, rest) =>
        assertEquals(code, 0)
        assert(took < seconds.seconds + Bound, took)
        assert(
          rest.exists(
            _.matches(
              "scarab: the log closed with lines unwritten: its stdout sink (\\d+ queued lines discarded, )?a line in flight unconfirmed"
            )
          ),
          rest.mkString("\n")
        )
      }
    }
  }

  /** The node, following a peer that is not there until it is stopped. */
  private def following(db: String, more: String*): List[String] =
    jvm(
      "xyz.kd5ujc.scarab.node.Main",
      List(
        "follow",
        "--genesis-dir",
        "fixtures/eras/genesis",
        "--db",
        db,
        "--peer",
        "127.0.0.1:1",
        "--log-stderr",
        "json",
        "--log-severity",
        "stderr:*=Debug"
      ) ++ more
    )

  test(
    "the node, with stdout and stderr both pipes nobody reads, ends on SIGTERM, as when what reads a container's output hangs"
  ) {
    StorageTestKit.tempDir.use { dir =>
      run(
        following((dir / "db").toString, "--log-file", s"/dev/fd/$Aside"),
        List(full, event("started")),
        _.terminate,
        _ => IO.monotonic,
        Filled.Every
      ).map { (code, took, rest) =>
        assertEquals(code, 128 + 15)
        assert(took < Bound, took)
        // the summary was waited for to its bound after the deadline, so stderr took nothing
        assert(took >= 5.seconds + 1.second, took)
        assert(rest.forall(line => !line.contains("scarab: ")), rest.mkString("\n"))
      }
    }
  }

  test(
    "the node, with stdout a pipe nobody reads, ends on SIGTERM, and says what was lost"
  ) {
    StorageTestKit.tempDir.use { dir =>
      run(
        following((dir / "db").toString),
        List(full, event("started")),
        _.terminate,
        _ => IO.monotonic
      ).map { (code, took, rest) =>
        assertEquals(code, 128 + 15)
        assert(took < Bound, took)
        assert(
          rest.exists(
            _.startsWith("scarab: the log closed with lines unwritten: its stdout sink ")
          ),
          rest.mkString("\n")
        )
      }
    }
  }

  test(
    "a start that fails with stderr a pipe nobody reads still ends, with exit code 1: its line on stderr is waited for only for a bound"
  ) {
    StorageTestKit.tempDir.use { dir =>
      val follow = List(
        "follow",
        "--genesis-dir",
        (dir / "no-genesis").toString,
        "--db",
        (dir / "db").toString,
        "--peer",
        "127.0.0.1:1",
        "--log-stderr",
        "json"
      )
      // the failure's line on stdout comes just before its line on stderr, which blocks, as the
      // stderr sink's write of the same line does
      run(
        jvm("xyz.kd5ujc.scarab.node.Main", follow),
        List(event("error")),
        _ => IO.unit,
        read => IO.pure(read.max),
        Filled.Stderr
      ).map { (code, took, rest) =>
        assertEquals(code, 1)
        assert(took < 1.second + Bound, took)
        assert(rest.forall(_.startsWith("{")), rest.mkString("\n"))
      }
    }
  }
