// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.io.{FileInputStream, FileOutputStream, IOException}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import cats.data.NonEmptyList
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import io.circe.parser.parse
import xyz.kd5ujc.scarab.consensus.FollowerEvent
import xyz.kd5ujc.scarab.node.{Fatal, FatalReporter}
import xyz.kd5ujc.scarab.protocol.Era

/** Logging never waits on a sink (ADR 0028): a sink that stalls fills only its own queue, the lines
  * its full queue drops are counted and said, and the log's closing gives each sink one deadline,
  * then cuts it off and says what it left unwritten. The sinks' writes are the router's seam; a
  * write that never returns stands for a pipe nobody reads, and under `TestControl` a wait on it
  * would never end, which fails the test.
  */
class LogNeverWaitsSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  import LogSamples.{block, tip}

  private def settings(flags: (String, String)*): LogSettings =
    val many = flags.groupMap(_._1)(_._2).view.mapValues(_.toList).toMap
    LogSettings.parse(many.view.mapValues(_.last).toMap, many).fold(e => fail(e.message), identity)

  private def extended(n: Int): Line =
    Traced[Traced.FollowerLine].line(
      new FollowerEvent.Extended(block.copy(slot = n), BigInt(0), Some(tip), Era.Conway)
    )

  private def emit(log: Log[IO], slots: Range): IO[Unit] =
    slots.toList.traverse_(n => log.tell(extended(n)))

  /** [[emit]], each line once a sink that keeps up has written it (`written` signals its writes):
    * that sink's queue never fills, whatever the scheduler.
    */
  private def paced(log: Log[IO], written: Queue[IO, Unit], slots: Range): IO[Unit] =
    slots.toList.traverse_(n => log.tell(extended(n)) *> written.take)

  /** What a written line says: the slot of an `extended` line, or the count of a `logLinesDropped`
    * line, negated.
    */
  private def said(text: String): Long =
    parse(text)
      .flatMap(json =>
        json.hcursor
          .downField("block")
          .get[Long]("slot")
          .orElse(json.hcursor.get[Long]("dropped").map(-_))
      )
      .fold(e => fail(s"not a line of these tests: $text ($e)"), identity)

  /** A sink that keeps what it is given. */
  private def keeping(kept: Ref[IO, Vector[String]]): String => IO[Either[SinkError, Unit]] =
    text => kept.update(_ :+ text).as(().asRight[SinkError])

  /** [[keeping]], each write signalled on `written`. */
  private def signalling(
      kept: Ref[IO, Vector[String]],
      written: Queue[IO, Unit]
  ): String => IO[Either[SinkError, Unit]] =
    text => keeping(kept)(text) <* written.offer(())

  /** A write that never returns, as a write into a full pipe nobody reads. */
  private val stalled: String => IO[Either[SinkError, Unit]] =
    _ => IO.uncancelable(_ => IO.never)

  /** [[stalled]], with `entered` completed once the first write is under way, so that a test knows
    * which line is in flight and which are queued.
    */
  private def stalling(entered: Deferred[IO, Unit]): String => IO[Either[SinkError, Unit]] =
    text => entered.complete(()) *> stalled(text)

  private val ok = ().asRight[SinkError]

  /** The log over `outputs`, with sink reports to `report`, `queued` lines per queue and `deadline`
    * at its closing.
    */
  private def log(
      outputs: List[(Sink, String => IO[Either[SinkError, Unit]])],
      report: SinkReport => IO[Unit] = _ => IO.unit,
      queued: Int = 2,
      deadline: FiniteDuration = LogRouter.Deadline,
      flags: List[(String, String)] = Nil
  ): Resource[IO, LogRouter.Router[IO]] =
    LogRouter.routed[IO](
      settings(flags*),
      outputs.map((sink, write) => (sink, Format.Json, write)),
      report,
      64,
      1.second,
      HostName.Unknown,
      queued,
      deadline
    )

  test(
    "a sink whose write never returns holds no one: the others take every line, and the count follows when it takes lines again"
  ) {
    TestControl.executeEmbed(
      for
        gate <- Deferred[IO, Unit]
        entered <- Deferred[IO, Unit]
        stdout <- Ref.of[IO, Vector[String]](Vector.empty)
        file <- Ref.of[IO, Vector[String]](Vector.empty)
        written <- Queue.unbounded[IO, Unit]
        filed <- Queue.unbounded[IO, Unit]
        // stdout's first write waits for the gate: the line in flight, then two queued, then 7
        // dropped; its threshold silences `Node`, which the count's line is written in anyway
        held = (text: String) =>
          stdout.get.flatMap(w =>
            (entered.complete(()) *> IO.uncancelable(_ => gate.get)).whenA(w.isEmpty)
          ) *> stdout.update(_ :+ text).as(ok) <* written.offer(())
        result <- log(
          List(Sink.Stdout -> held, Sink.File -> signalling(file, filed)),
          flags = List("log-severity" -> "stdout:Node=Silence")
        ).use { log =>
          for
            start <- IO.monotonic
            _ <- paced(log, filed, 0 until 1) *> entered.get *> paced(log, filed, 1 until 10)
            took <- IO.monotonic.map(_ - start)
            dropped <- log.dropped
            _ <- gate.complete(())
            _ <- written.take.replicateA_(3)
            _ <- emit(log, 10 until 11)
          yield (took, dropped)
        }
        (took, dropped) = result
        out <- stdout.get
        all <- file.get
      yield
        assertEquals(took, Duration.Zero)
        assertEquals(dropped, Map(Sink.Stdout -> 7L, Sink.File -> 0L))
        assertEquals(out.toList.map(said), List(0L, 1L, 2L, -7L, 10L))
        assertEquals(all.toList.map(said), (0L until 11L).toList)
    )
  }

  test("a sink whose queue has room but whose write stalls: logging still never waits") {
    TestControl.executeEmbed(
      log(List(Sink.Stdout -> stalled), queued = LogRouter.Queued).use { log =>
        for
          start <- IO.monotonic
          _ <- emit(log, 0 until 100)
          took <- IO.monotonic.map(_ - start)
          dropped <- log.dropped
        yield
          assertEquals(took, Duration.Zero)
          assertEquals(dropped, Map(Sink.Stdout -> 0L))
      }
    )
  }

  test("an offer says which sinks dropped the line, without waiting for a write") {
    TestControl.executeEmbed(
      for
        file <- Ref.of[IO, Vector[String]](Vector.empty)
        filed <- Queue.unbounded[IO, Unit]
        entered <- Deferred[IO, Unit]
        outcomes <- log(
          List(Sink.Stdout -> stalling(entered), Sink.File -> signalling(file, filed)),
          queued = 1
        ).use { log =>
          def offer(n: Int) =
            log.offer(extended(n))(Option.empty[Log.Dropped], Some(_)) <* filed.take
          (offer(0) <* entered.get, offer(1), offer(2)).mapN(List(_, _, _))
        }
      // the first is in flight, the second queued, the third finds stdout's queue full
      yield assertEquals(
        outcomes,
        List(None, None, Some(Log.Dropped(NonEmptyList.one(Sink.Stdout))))
      )
    )
  }

  test("an offer no sink admits, or that sampling drops, is queued: no sink dropped it") {
    TestControl.executeEmbed(
      log(
        List(Sink.Stdout -> stalled),
        queued = 1,
        flags = List("log-severity" -> "stdout:Chain=Silence")
      ).use { log =>
        (0 until 5).toList
          .traverse(n => log.offer(extended(n))("queued", _ => "dropped"))
          .map(outcomes => assertEquals(outcomes, List.fill(5)("queued")))
      }
    )
  }

  test(
    "a fatal error with stdout's queue full: the halt is signalled at once, the line is in the other sinks, and counted as dropped for stdout"
  ) {
    val fault = Fatal.Defect(new IllegalStateException("injected"))
    TestControl.executeEmbed(
      for
        file <- Ref.of[IO, Vector[String]](Vector.empty)
        halted <- Deferred[IO, Fatal]
        entered <- Deferred[IO, Unit]
        filed <- Queue.unbounded[IO, Unit]
        result <- log(
          List(Sink.Stdout -> stalling(entered), Sink.File -> signalling(file, filed))
        ).use { log =>
          for
            _ <- paced(log, filed, 0 until 1) *> entered.get *> paced(log, filed, 1 until 3)
            reporter <- FatalReporter.create[IO](
              f => log.emit[NodeEvent](NodeEvent.Faulted(f)),
              f => halted.complete(f).void
            )
            start <- IO.monotonic
            _ <- reporter.report(fault)
            signalled <- halted.get
            took <- IO.monotonic.map(_ - start)
            dropped <- log.dropped
          yield (signalled, took, dropped)
        }
        (signalled, took, dropped) = result
        all <- file.get
      yield
        assertEquals(signalled, fault)
        assertEquals(took, Duration.Zero)
        assertEquals(dropped, Map(Sink.Stdout -> 1L, Sink.File -> 0L))
        assertEquals(
          all.flatMap(l => parse(l).toOption.flatMap(_.hcursor.get[String]("event").toOption)),
          Vector("extended", "extended", "extended", "fatal")
        )
    )
  }

  test(
    "cancelled at any step of a report: a claimed fault is halted, and its line is in every sink that admits it"
  ) {
    // the log offers the line inside the step that claims the fault, outside `poll`, since
    // offering never waits (ADR 0028): a cancellation either comes before the claim, and there is
    // no line and no halt, or it finds the line offered and the halt signalled. The runtime checks
    // for cancelation at every step and yields at every second one, so the seeded schedules let
    // the cancel land anywhere in the report.
    val everyStep = cats.effect.unsafe.IORuntimeConfig(1, 2)
    def at(seed: Long): IO[Boolean] =
      val program = for
        halted <- Deferred[IO, Fatal]
        writes <- Ref.of[IO, Vector[Sink]](Vector.empty)
        outputs = List(Sink.Stdout, Sink.File).map(sink =>
          (
            sink,
            Format.Json,
            (text: String) =>
              writes.update(_ :+ sink).whenA(text.contains("\"event\":\"fatal\"")).as(Right(()))
          )
        )
        _ <- LogRouter
          .routed[IO](LogSettings(), outputs, _ => IO.unit, 64, 1.minute, HostName.Unknown)
          .use { log =>
            FatalReporter
              .create[IO](
                fault => log.emit[NodeEvent](NodeEvent.Faulted(fault)),
                fault => halted.complete(fault).void
              )
              .flatMap(_.report(Fatal.Defect(new IllegalStateException("first"))).start)
              .flatMap(_.cancel)
          }
        claimed <- halted.tryGet
        lines <- writes.get
      yield
        assertEquals(
          lines.toSet,
          claimed.fold(Set.empty[Sink])(_ => Set(Sink.Stdout, Sink.File)),
          s"seed $seed"
        )
        claimed.isDefined
      val seeded = java.util.Base64.getEncoder
        .encodeToString(seed.toString.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      TestControl.executeEmbed(program, everyStep, Some(seeded))
    // the schedules reach both sides of the claim
    (1L to 40L).toList.traverse(at).map(claims => assertEquals(claims.toSet, Set(true, false)))
  }

  /** Every sink, stalled. */
  private val allStalled = Sink.values.toList.map(_ -> stalled)

  /** More lines than a queue holds, so that every queue fills. */
  private val many = (0 until LogRouter.Queued + 10).toList.map(extended)

  test("the law: the router's tell completes, in no virtual time, while every sink is stalled") {
    LogLaws
      .tellNeverWaits(log(allStalled, queued = LogRouter.Queued), many)
      .map(assertEquals(_, Duration.Zero))
  }

  test("the law: the router's offer completes, in no virtual time, while every sink is stalled") {
    LogLaws
      .offerNeverWaits(log(allStalled, queued = LogRouter.Queued), many)
      .map(assertEquals(_, Duration.Zero))
  }

  test("the law: the log that drops every line never waits") {
    LogLaws
      .tellNeverWaits(Resource.pure(Log.none[IO]), many)
      .map(assertEquals(_, Duration.Zero))
  }

  /** `log`'s release, timed in virtual time from the log's closing. */
  private def closing(
      log: Resource[IO, LogRouter.Router[IO]],
      use: LogRouter.Router[IO] => IO[Unit]
  ): IO[FiniteDuration] =
    log.allocated.flatMap((router, release) =>
      use(router) *> IO.monotonic.flatMap(start => release *> IO.monotonic.map(_ - start))
    )

  test(
    "at the closing, a stalled sink is cut off at its deadline: its queued lines discarded, its write unconfirmed, the others written"
  ) {
    TestControl.executeEmbed(
      for
        reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        file <- Ref.of[IO, Vector[String]](Vector.empty)
        took <- closing(
          log(
            List(Sink.Stdout -> stalled, Sink.File -> keeping(file)),
            r => reports.update(_ :+ r),
            queued = LogRouter.Queued
          ),
          emit(_, 0 until 6)
        )
        reported <- reports.get
        all <- file.get
      yield
        assertEquals(took, LogRouter.Deadline)
        assertEquals(
          reported,
          Vector(
            SinkReport.Cutoff(
              NonEmptyList.one(SinkReport.Unwritten(Sink.Stdout, 5L, unconfirmed = true, 0L))
            )
          )
        )
        assertEquals(all.toList.map(said), (0L until 6L).toList)
    )
  }

  test("a sink that keeps up is not cut off, and nothing is said at the closing") {
    TestControl.executeEmbed(
      for
        reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        file <- Ref.of[IO, Vector[String]](Vector.empty)
        took <- closing(
          log(List(Sink.File -> keeping(file)), r => reports.update(_ :+ r)),
          emit(_, 0 until 2)
        )
        reported <- reports.get
        all <- file.get
      yield
        assertEquals(took, Duration.Zero)
        assertEquals(reported, Vector.empty)
        assertEquals(all.toList.map(said), List(0L, 1L))
    )
  }

  test("the lines a full queue dropped that no later line said are in the closing's summary") {
    TestControl.executeEmbed(
      for
        reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        gate <- Deferred[IO, Unit]
        entered <- Deferred[IO, Unit]
        written <- Queue.unbounded[IO, Unit]
        held = (_: String) =>
          entered.complete(()) *> IO.uncancelable(_ => gate.get).as(ok) <* written.offer(())
        // one line in flight, two queued, two dropped; the three written, the two not said
        took <- closing(
          log(List(Sink.Stdout -> held), r => reports.update(_ :+ r)),
          log =>
            emit(log, 0 until 1) *> entered.get *> emit(log, 1 until 5) *> gate.complete(()) *>
              written.take.replicateA_(3)
        )
        reported <- reports.get
      yield
        assertEquals(took, Duration.Zero)
        assertEquals(
          reported,
          Vector(
            SinkReport.Cutoff(
              NonEmptyList.one(SinkReport.Unwritten(Sink.Stdout, 0L, unconfirmed = false, 2L))
            )
          )
        )
    )
  }

  test(
    "a write that returns after the cutoff: its writer takes no further line, and the counts stay"
  ) {
    def program(gate: Deferred[IO, Unit], checked: Deferred[IO, Unit]) =
      for
        reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        writes <- Ref.of[IO, Int](0)
        held = (_: String) => writes.update(_ + 1) *> IO.uncancelable(_ => gate.get).as(ok)
        took <- closing(
          log(List(Sink.Stdout -> held), r => reports.update(_ :+ r), queued = 8),
          emit(_, 0 until 4)
        )
        _ <- gate.complete(())
        _ <- checked.get
        reported <- reports.get
        count <- writes.get
      yield (took, reported, count)
    for
      gate <- Deferred[IO, Unit]
      checked <- Deferred[IO, Unit]
      control <- TestControl.execute(program(gate, checked))
      // the closing, its deadline and the write let go after it: every fiber runs as far as it can
      _ <- control.tickAll
      _ <- checked.complete(())
      _ <- control.tickAll
      outcome <- control.results
    yield assertEquals(
      outcome,
      Some(
        Outcome.succeeded[cats.Id, Throwable, (FiniteDuration, Vector[SinkReport], Int)](
          (
            LogRouter.Deadline,
            Vector(
              SinkReport.Cutoff(
                NonEmptyList.one(SinkReport.Unwritten(Sink.Stdout, 3L, unconfirmed = true, 0L))
              )
            ),
            1
          )
        )
      )
    )
  }

  private val full = new IOException("No space left on device")

  test(
    "a write that fails is done: the closing does not wait for it, and it is reported, not discarded"
  ) {
    TestControl.executeEmbed(
      for
        reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        took <- closing(
          log(
            List(Sink.Stdout -> (_ => IO.pure(SinkError.Write(full).asLeft[Unit]))),
            r => reports.update(_ :+ r),
            queued = 8
          ),
          emit(_, 0 until 3)
        )
        reported <- reports.get
      yield
        assertEquals(took, Duration.Zero)
        assertEquals(
          reported,
          Vector(
            SinkReport.Failed(Sink.Stdout, SinkError.Write(full)),
            SinkReport.Closed(Sink.Stdout, 3L)
          )
        )
    )
  }

  test("a stalled stderr: the closing still ends, at the deadline and the summary's bound") {
    TestControl.executeEmbed(
      for
        tried <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        // the reports go to stderr too, which takes nothing: the summary is lost
        report = (r: SinkReport) => tried.update(_ :+ r) *> IO.uncancelable(_ => IO.never[Unit])
        entered <- Deferred[IO, Unit]
        took <- closing(
          log(
            List(Sink.Stderr -> stalling(entered)),
            report,
            flags = List("log-severity" -> "stderr:Chain=Info")
          ),
          log => emit(log, 0 until 1) *> entered.get *> emit(log, 1 until 3)
        )
        summary <- tried.get
      yield
        assertEquals(took, LogRouter.Deadline + LogRouter.SummaryBound)
        assertEquals(
          summary,
          Vector(
            SinkReport.Cutoff(
              NonEmptyList.one(SinkReport.Unwritten(Sink.Stderr, 2L, unconfirmed = true, 0L))
            )
          )
        )
    )
  }

  /** A named pipe in a directory of its own, open for writing, and a reader of it: the reader is
    * opened with the writer, since each waits for the other.
    */
  private val pipe: Resource[IO, (Path, FileOutputStream, FileInputStream)] =
    Resource
      .make(IO.blocking(Files.createTempDirectory("scarab-pipe")))(dir =>
        IO.blocking(Files.deleteIfExists(dir.resolve("stdout"))) *> IO.blocking(Files.delete(dir))
      )
      .evalMap { dir =>
        val fifo = dir.resolve("stdout")
        IO.blocking(new ProcessBuilder("mkfifo", fifo.toString).start().waitFor()).flatMap {
          case 0    => IO.pure(fifo)
          case code => IO.raiseError(new IOException(s"mkfifo exited with $code"))
        }
      }
      .flatMap(fifo =>
        Resource.make(
          (
            IO.blocking(new FileOutputStream(fifo.toFile)),
            IO.blocking(new FileInputStream(fifo.toFile))
          )
            .parMapN((out, in) => (fifo, out, in))
        )((_, out, in) => IO.blocking(in.close()) *> IO.blocking(out.close()))
      )

  test(
    "stdout written into a closed pipe: each write fails and is reported, and the closing does not wait"
  ) {
    pipe.use { (_, out, in) =>
      for
        _ <- IO.blocking(in.close())
        reports <- Ref.of[IO, Vector[SinkReport]](Vector.empty)
        start <- IO.monotonic
        _ <- log(
          List(Sink.Stdout -> LogRouter.stream[IO](out, UTF_8)),
          r => reports.update(_ :+ r),
          queued = 8
        ).use(emit(_, 0 until 3))
        took <- IO.monotonic.map(_ - start)
        reported <- reports.get
      yield
        assert(took < LogRouter.Deadline, took)
        reported match
          case Vector(
                SinkReport.Failed(Sink.Stdout, SinkError.Write(_)),
                SinkReport.Closed(Sink.Stdout, 3L)
              ) =>
            ()
          case other => fail(s"reports: $other")
    }
  }

  test("on one stream, a write that fails and then one that succeeds: failed, then recovered") {
    pipe.use { (fifo, out, first) =>
      for
        seen <- Queue.unbounded[IO, SinkReport]
        read <- log(List(Sink.Stdout -> LogRouter.stream[IO](out, UTF_8)), seen.offer, queued = 8)
          .use { log =>
            for
              _ <- IO.blocking(first.close())
              _ <- emit(log, 0 until 1)
              failed <- seen.take
              // a reader again: the writer's stream is the same, and its next write returns
              second <- IO.blocking(new FileInputStream(fifo.toFile))
              line <- (emit(log, 1 until 2) *> seen.take).flatMap(recovered =>
                IO.blocking(
                  new java.io.BufferedReader(new java.io.InputStreamReader(second, UTF_8))
                    .readLine()
                ).guarantee(IO.blocking(second.close()))
                  .map(line => (failed, recovered, line))
              )
            yield line
          }
        (failed, recovered, line) = read
      yield
        failed match
          case SinkReport.Failed(Sink.Stdout, SinkError.Write(_)) => ()
          case other                                              => fail(s"report: $other")
        assertEquals(recovered, SinkReport.Recovered(Sink.Stdout, 1L))
        assertEquals(said(line), 1L)
    }
  }

  test("the summary of what the sinks left unwritten, on stderr") {
    assertEquals(
      SinkReport
        .Cutoff(
          NonEmptyList.of(
            SinkReport.Unwritten(Sink.Stdout, 2048L, unconfirmed = true, 0L),
            SinkReport.Unwritten(Sink.File, 0L, unconfirmed = false, 3L)
          )
        )
        .text,
      "scarab: the log closed with lines unwritten: its stdout sink 2048 queued lines discarded, a line in flight unconfirmed; its file sink 3 dropped lines not yet said"
    )
  }
