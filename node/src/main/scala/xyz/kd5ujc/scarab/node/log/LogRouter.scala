// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.io.{FileOutputStream, IOException}
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.time.Instant
import cats.Applicative
import cats.data.{EitherT, NonEmptyList}
import scala.concurrent.duration.*
import scala.util.control.NonFatal
import cats.effect.{Async, Clock, Deferred, Fiber, Ref, Resource, Sync}
import cats.effect.std.{Mutex, Queue}
import cats.mtl.Tell
import cats.syntax.all.*
import xyz.kd5ujc.scarab.node.StallDiagnostics

/** The interpreter of [[Log]]: each line goes to every sink whose settings let it through, in the
  * order the lines come, rendered once per format.
  *
  * Per sink and kind of event, what goes through is decided as trace-dispatcher decides it: the
  * least severity of the most specific namespace that sets one (a `Threshold`, or `Silence`), then,
  * if a namespace sets it, the sampling. The sampling keeps the first line of every `n` of the
  * namespace that sets it. It replaces trace-dispatcher's frequency limiter (hermod-tracing
  * `trace-dispatcher/src/Cardano/Logging/FrequencyLimiter.hs` 48-88: at most so many messages per
  * second, with a budget that starts and stops the limiting and messages that say so) by a count:
  * the lines kept do not depend on timing, so two runs of the same chain keep the same lines and a
  * test can say which, and on a sync, where the per-block `extended` lines come as fast as blocks
  * apply, one line in `n` is the rate a person can read whatever the speed.
  *
  * Logging never waits on a sink (ADR 0028). Each sink has a queue of its own, of the reference's
  * channel size, and a writer of its own that renders each line in the sink's format and writes it,
  * as trace-dispatcher's stdout backend hands each message to a bounded channel that a thread of
  * its own writes (hermod-tracing 3d7aeb85
  * `trace-dispatcher/src/Cardano/Logging/Tracer/Standard.hs` 45-54, 66-81). `tell` offers the line
  * to the queue of each sink that admits it, under a lock held only for those offers, so the lines
  * kept are in the same order in every sink. Where the reference's caller waits on a full channel,
  * a sink whose queue is full drops the line, and only that sink: the count rides on the next line
  * its queue takes, and its writer writes a `logLinesDropped` line just before that line. The drops
  * are also counted by sink ([[Router]]'s `dropped`, the counter `scarab_log_dropped_total`).
  *
  * A sink that cannot take a line (a full disk, a rotation that cannot move a file, a closed pipe)
  * drops it, and its writer goes on. The failure is reported outside the routes ([[SinkReport]]):
  * the first of a streak with its cause, and the number of lines dropped when the sink takes a line
  * again or the log closes. The reports are written by a fiber of their own: a report that cannot
  * be written (stderr a full pipe nobody reads) holds neither a writer nor the log's release.
  *
  * When the log closes, each sink has one deadline to write the lines it accepted (ADR 0028,
  * amendment of 2026-12-16). At the deadline the sink is cut off in one step: the lines still
  * queued are discarded, a write in flight is left unconfirmed and its writer abandoned, never
  * cancelled or joined, since a write blocked in the operating system cannot be. What was lost is
  * counted by sink and said on stderr, under a bound of its own. The sinks stop taking lines in one
  * step, so a line offered as the log closes is in every sink that admits it, or in none; and a
  * write's acknowledgement and its sink's cutoff are one step each, so a write is either done, with
  * its outcome recorded and reported, or unconfirmed (amendment of 2026-12-28).
  */
object LogRouter:
  /** One sink: its format, where its text goes, and per kind (by ordinal) its threshold and its
    * sampling.
    */
  private final case class Route[F[_]](
      sink: Sink,
      format: Format,
      write: String => F[Either[SinkError, Unit]],
      thresholds: Vector[Threshold],
      sampling: Vector[Option[(Scope, Long)]]
  ):
    def admits(line: Line): Boolean = thresholds(line.kind.ordinal).admits(line.severity)

  private def route[F[_]](
      settings: LogSettings,
      sink: Sink,
      format: Format,
      write: String => F[Either[SinkError, Unit]]
  ): Route[F] =
    Route(
      sink,
      format,
      write,
      EventKind.values.toVector.map(settings.threshold(sink, _)),
      EventKind.values.toVector.map(settings.sampling(sink, _))
    )

  /** The open log: the [[Log]] every caller gets, the [[Log.Accounted]] of a caller whose next step
    * depends on whether the log took a line, and `dropped`, the lines each sink's full queue has
    * dropped since the log opened, for the counter.
    */
  trait Router[F[_]] extends Tell[F, Line], Log.Accounted[F]:
    def dropped: F[Map[Sink, Long]]

    /** This log, as a critical component is given it (ADR 0029). */
    def critical: CriticalLog[F]

  /** The log the settings describe, with its sinks open, and the libraries' SLF4J lines routed to
    * it while it is. A sink's failures are reported on stderr.
    */
  def resource[F[_]: Async](settings: LogSettings): Resource[F, Router[F]] =
    reporting(settings, SinkReport.toStderr[F])

  /** The reports that wait to be written: more are lost, and counted. */
  private val ReportsQueued = 64

  /** How long the log's release waits for its last reports to be written. */
  private val ReportsAtRelease = 1.second

  /** The lines a sink's queue holds: the size of trace-dispatcher's channel (`newChan 2048`,
    * `Standard.hs` 66-71).
    */
  private[log] val Queued = 2048

  /** How long each sink has, once the log closes, to write the lines it accepted: the bound
    * `Main.finishedLine` puts on a stall exit's `finished` line (ADR 0028, amendment of
    * 2026-12-16).
    */
  private[log] val Deadline = 5.seconds

  /** How long the release waits for the summary of what the sinks left unwritten. */
  private[log] val SummaryBound = 1.second

  /** [[resource]], with the reports of failing sinks given to `report`, which the release waits for
    * at most `limit`, and the file sink's file-system calls `calls`. The sinks that lead to one
    * destination take turns there ([[Destinations]]), and with them whatever else writes to stderr
    * (the reports, a failed start's line). That turn is the writers' own, never the lock of the
    * fibers that log.
    */
  private[log] def reporting[F[_]: Async](
      settings: LogSettings,
      report: SinkReport => F[Unit],
      limit: FiniteDuration = ReportsAtRelease,
      calls: FileCalls = FileCalls.real
  ): Resource[F, Router[F]] =
    for
      destinations <- Resource.eval(Sync[F].blocking(Destinations.read()))
      outputs <- settings.sinks.traverse { (sink, format) =>
        output[F](sink, settings.file, calls, destinations).map((sink, format, _))
      }
      host <- Resource.eval(hostFor(settings, HostName.lookup[F]))
      log <- routed[F](
        settings,
        outputs,
        report,
        ReportsQueued,
        limit,
        host
      )
      _ <- LibraryLogs.install[F](
        log,
        severity =>
          settings.sinks.exists((sink, _) =>
            settings.threshold(sink, EventKind.Slf4j).admits(severity)
          )
      )
    yield log

  /** The host the lines name, from `lookup` only where a sink writes a format that names it. */
  private[log] def hostFor[F[_]: Applicative](
      settings: LogSettings,
      lookup: F[HostName]
  ): F[HostName] =
    if settings.sinks.exists((_, format) => format.namesHost) then lookup
    else HostName.Unknown.pure[F]

  /** The log over `outputs`, each a sink, its format and where its text goes; the reports of its
    * failing sinks go to `report` through [[SinkReports]] of `capacity`, which the release waits
    * for at most `limit`. Each sink's queue holds `queued` lines, and has `deadline` to write them
    * when the log closes; what the sinks then left unwritten goes to `report`, waited for at most
    * `summary`. When it closes, a sink still failing is reported with the lines it dropped. A line
    * of the reference's format names `host`.
    */
  private[log] def routed[F[_]: Async](
      settings: LogSettings,
      outputs: List[(Sink, Format, String => F[Either[SinkError, Unit]])],
      report: SinkReport => F[Unit],
      capacity: Int,
      limit: FiniteDuration,
      host: HostName,
      queued: Int = Queued,
      deadline: FiniteDuration = Deadline,
      summary: FiniteDuration = SummaryBound
  ): Resource[F, Router[F]] =
    for
      failing <- Resource.eval(Ref.of[F, Map[Sink, Long]](Map.empty))
      reports <- SinkReports.resource[F](
        report,
        capacity,
        limit,
        failing.get.map(_.toList.map(SinkReport.Closed(_, _)))
      )
      mutex <- Resource.eval(Mutex[F])
      counts <- Resource.eval(Ref.of[F, Map[(Sink, Scope), Long]](Map.empty))
      sinks <- Writers.resource[F](
        outputs.map((sink, format, write) => route(settings, sink, format, write)),
        queued,
        deadline,
        summary,
        report,
        Outcomes(failing, reports.offer),
        host,
        mutex
      )
    yield of[F](sinks, mutex, counts)

  /** The reports of failing sinks on their way to `write`, which one fiber of their own calls, one
    * report at a time. Offering one never waits: when `queue` is full it is lost and counted in
    * `lost`, and the count is written after the next report.
    */
  private final class SinkReports[F[_]: Async] private (
      queue: Queue[F, Option[SinkReport]],
      lost: Ref[F, Long],
      done: Deferred[F, Unit]
  ):
    def offer(report: SinkReport): F[Unit] =
      queue.tryOffer(Some(report)).flatMap(lost.update(_ + 1).unlessA(_))

    /** Each report to `write` until the end (`None`). The writer has no other place to say that it
      * failed, so a report it raises on is not written ([[SinkReport.toStderr]] does not raise: a
      * `PrintStream` keeps an error flag), and the fiber ends with a value.
      */
    private def drain(write: SinkReport => F[Unit]): F[Unit] =
      val lostSince =
        lost.getAndSet(0L).flatMap(n => write(SinkReport.Lost(n)).attempt.void.whenA(n > 0))
      queue.take.flatMap {
        case Some(report) => write(report).attempt.void *> lostSince *> drain(write)
        case None         => lostSince *> done.complete(()).void
      }

    /** The `last` reports and the end, waited for at most `limit`. The writer is then abandoned,
      * not waited for: a write blocked on stderr cannot be cancelled.
      */
    private def end(
        last: List[SinkReport],
        limit: FiniteDuration,
        writer: Fiber[F, Throwable, Unit]
    ): F[Unit] =
      Async[F]
        .race(
          last.traverse_(r => queue.offer(Some(r))) *> queue.offer(None) *> done.get,
          Async[F].sleep(limit)
        )
        .void *> Async[F].start(writer.cancel).void

  private object SinkReports:
    def resource[F[_]: Async](
        write: SinkReport => F[Unit],
        capacity: Int,
        limit: FiniteDuration,
        last: F[List[SinkReport]]
    ): Resource[F, SinkReports[F]] =
      for
        reports <- Resource.eval(
          (Queue.bounded[F, Option[SinkReport]](capacity), Ref.of[F, Long](0L), Deferred[F, Unit])
            .mapN(new SinkReports[F](_, _, _))
        )
        _ <- Resource.make(Async[F].start(reports.drain(write)))(writer =>
          last.flatMap(reports.end(_, limit, writer))
        )
      yield reports

  /** What the writers do with the outcome of a write. `failing` holds, per sink that failed its
    * last line, the lines it has dropped since it last took one; a failure is counted, and reported
    * if it starts a streak; a line taken after a streak ends it, and the lines dropped are
    * reported.
    */
  private final case class Outcomes[F[_]: Sync](
      failing: Ref[F, Map[Sink, Long]],
      report: SinkReport => F[Unit]
  ):
    def apply(sink: Sink, written: Either[SinkError, Unit]): F[Unit] =
      written match
        case Right(()) =>
          failing
            .modify(streaks => (streaks - sink, streaks.get(sink)))
            .flatMap(_.traverse_(dropped => report(SinkReport.Recovered(sink, dropped))))
        case Left(error) =>
          failing
            .modify(streaks =>
              (streaks.updated(sink, streaks.getOrElse(sink, 0L) + 1), streaks.contains(sink))
            )
            .flatMap(report(SinkReport.Failed(sink, error)).unlessA(_))

  /** A line on its way to one sink: the line, the time and the thread it was emitted at, and the
    * lines the sink's queue dropped since it took the line before this one, with those a drop
    * notice that failed did not say, which its writer says just before this one.
    */
  private final case class Pending(line: Line, at: Instant, thread: Long, dropped: Long)

  /** What a sink's queue holds: the lines waiting, the lines dropped since the last one it took,
    * with those of a drop notice that failed since, the write its writer has in flight, if any, and
    * the writer's wake-up while it waits for a line.
    */
  private final case class Backlog[F[_]](
      lines: Vector[Pending],
      dropped: Long,
      writing: Option[Writing],
      idle: Option[Deferred[F, Unit]]
  ):
    /** What the sink leaves unwritten if it is cut off now, if anything: the lines queued, and the
      * line whose drop notice is in flight, are discarded; the write in flight is unconfirmed; the
      * drops no line said, and those the discarded lines would have said, are counted.
      */
    def unwritten(sink: Sink): Option[SinkReport.Unwritten] =
      val discarded = lines.size.toLong + writing.fold(0L)(_.after)
      val unsaid = dropped + lines.foldLeft(0L)(_ + _.dropped)
      Option.when(discarded > 0 || writing.isDefined || unsaid > 0)(
        SinkReport.Unwritten(sink, discarded, writing.isDefined, unsaid)
      )

  /** The write a writer has in flight: a line's drop notice, with the line still to write after it,
    * or the line itself.
    */
  private enum Writing:
    case Notice
    case Line

    /** The lines still to write after this one. */
    def after: Long = this match
      case Notice => 1L
      case Line   => 0L

  /** A sink's queue and its writer: one value, so that the cutoff is one step. */
  private sealed trait SinkState[F[_]]
  private object SinkState:
    /** The queue takes lines while it has room. */
    final case class Open[F[_]](backlog: Backlog[F]) extends SinkState[F]

    /** The log is closing: the queue takes no line, and the writer writes those it holds. */
    final case class Draining[F[_]](backlog: Backlog[F]) extends SinkState[F]

    /** Cut off: the queue takes no line, and the writer takes none from it. */
    final case class Cut[F[_]]() extends SinkState[F]

  /** How a sink took a line offered to it. */
  private enum Admission:
    /** Its queue took the line. */
    case Taken

    /** Its queue was full: the line is dropped for it, and counted. */
    case Full

    /** The log is closing: no line is taken any more, and none is counted as dropped. */
    case Closed

  /** What a writer does next. */
  private enum Next[F[_]]:
    case Write[F[_]](line: Pending) extends Next[F]
    case Wait[F[_]](wake: Deferred[F, Unit]) extends Next[F]
    case Drained[F[_]]() extends Next[F]
    case Stop[F[_]]() extends Next[F]

  /** One sink's queue of `capacity` lines and its writer. `refused` counts the lines its full queue
    * dropped; `drained` is completed when the writer has written every line at the log's closing.
    * `deciding` is held for a write's acknowledgement and for the cutoff, neither of which waits
    * under it, so that one comes wholly before the other.
    */
  private final class Writer[F[_]: Async](
      route: Route[F],
      capacity: Int,
      state: Ref[F, SinkState[F]],
      refused: Ref[F, Long],
      drained: Deferred[F, Unit],
      deciding: Mutex[F],
      outcomes: Outcomes[F],
      host: HostName
  ):
    import SinkState.{Cut, Draining, Open}

    def sink: Sink = route.sink
    def admits(line: Line): Boolean = route.admits(line)
    def sampling(kind: EventKind): Option[(Scope, Long)] = route.sampling(kind.ordinal)
    def dropped: F[Long] = refused.get

    /** `line` handed to the queue, if it has room. Never waits. A line the full queue refuses is
      * counted; one offered while the log closes is not: the sink did not drop it for want of room.
      */
    def offer(line: Line, at: Instant, thread: Long): F[Admission] =
      state
        .modify {
          case Open(b) if b.lines.sizeIs < capacity =>
            val taken = b.lines :+ Pending(line, at, thread, b.dropped)
            (Open(b.copy(lines = taken, dropped = 0L, idle = None)), (Admission.Taken, b.idle))
          case Open(b) => (Open(b.copy(dropped = b.dropped + 1)), (Admission.Full, None))
          case other   => (other, (Admission.Closed, None))
        }
        .flatTap {
          case (Admission.Taken, idle) => idle.traverse_(_.complete(()))
          case (Admission.Full, _)     => refused.update(_ + 1)
          case (Admission.Closed, _)   => Sync[F].unit
        }
        .map(_._1)

    /** `line`, stamped as `pending`, made, rendered in the route's format and written by the route;
      * what the making, the rendering or the write raises rather than returns is its failure too.
      */
    private def written(line: => Line, pending: Pending): F[Either[SinkError, Unit]] =
      Sync[F]
        .defer(route.write(Render(route.format, line, pending.at, pending.thread, host)))
        .recover {
          case cause: IOException => SinkError.Write(cause).asLeft
          case NonFatal(cause)    => SinkError.Defect(cause).asLeft
        }

    /** `line` written, then acknowledged in one step that the cutoff cannot divide: `next` is the
      * write the writer has in flight from then on; if the write failed, `unsaid`, the drops it was
      * to say, are kept for a later line the queue takes to say, or for the summary at the cutoff;
      * and its outcome is recorded and reported. A write that returns once the sink was cut off was
      * counted there as unconfirmed, and has no other outcome. Whether the writer goes on, which it
      * does unless the sink was cut off while it wrote.
      */
    private def acknowledged(
        line: => Line,
        pending: Pending,
        next: Option[Writing],
        unsaid: Long
    ): F[Boolean] =
      written(line, pending).flatMap { result =>
        val kept = result.fold(_ => unsaid, _ => 0L)
        deciding.lock.surround(
          state
            .modify[Boolean] {
              case Open(b) => (Open(b.copy(writing = next, dropped = b.dropped + kept)), true)
              case Draining(b) =>
                (Draining(b.copy(writing = next, dropped = b.dropped + kept)), true)
              case Cut() => (Cut(), false)
            }
            .flatTap(outcomes(route.sink, result).whenA(_))
        )
      }

    /** `pending` written: the count of the lines dropped before it, stamped as the line it rides
      * on, then, unless the sink was cut off in the meantime, the line. A count whose notice fails
      * is said once still, later. Whether the writer goes on.
      */
    private def write(pending: Pending): F[Boolean] =
      val line = acknowledged(pending.line, pending, None, 0L)
      if pending.dropped > 0 then
        acknowledged(
          Traced[NodeEvent].line(NodeEvent.LogLinesDropped(route.sink, pending.dropped)),
          pending,
          Some(Writing.Line),
          pending.dropped
        ).ifM(line, Sync[F].pure(false))
      else line

    /** The write a writer starts with for `pending`: its drop notice, if it carries one. */
    private def first(pending: Pending): Option[Writing] =
      Some(if pending.dropped > 0 then Writing.Notice else Writing.Line)

    /** Each line of the queue written, one at a time, until the queue is drained at the log's
      * closing or cut off. Every failure is an outcome, so the fiber ends with a value.
      */
    def run: F[Unit] =
      Deferred[F, Unit].flatMap { wake =>
        state
          .modify {
            case Open(b) =>
              b.lines match
                case next +: rest =>
                  (Open(b.copy(lines = rest, writing = first(next))), Next.Write(next))
                case _ => (Open(b.copy(idle = Some(wake))), Next.Wait(wake))
            case Draining(b) =>
              b.lines match
                case next +: rest =>
                  (Draining(b.copy(lines = rest, writing = first(next))), Next.Write(next))
                case _ => (Draining(b), Next.Drained())
            case Cut() => (Cut(), Next.Stop())
          }
          .flatMap {
            case Next.Write(pending) => write(pending).ifM(run, Sync[F].unit)
            case Next.Wait(wake)     => wake.get *> run
            case Next.Drained()      => drained.complete(()).void
            case Next.Stop()         => Sync[F].unit
          }
      }

    /** The queue takes no more lines, and the writer writes those it holds. Never waits. */
    def shut: F[Unit] =
      state
        .modify {
          case Open(b) => (Draining(b.copy(idle = None)), b.idle)
          case other   => (other, None)
        }
        .flatMap(_.traverse_(_.complete(())))

    /** The writer of a queue that is [[shut]] has `deadline` to write the lines it holds; then the
      * sink is cut off in one step. What it left unwritten, if anything.
      */
    def drain(deadline: FiniteDuration): F[Option[SinkReport.Unwritten]] =
      Async[F].race(drained.get, Async[F].sleep(deadline)) *>
        deciding.lock
          .surround(state.getAndSet(Cut()))
          .map {
            case Open(b)     => b.unwritten(route.sink)
            case Draining(b) => b.unwritten(route.sink)
            case Cut()       => None
          }

  private object Writers:
    /** A writer per route, each started in a fiber of its own. The release shuts every queue under
      * `offers`, the lock the offers of a line are made under, so no line comes between two of
      * them; then the writers drain at once, each under `deadline`, and what they left unwritten
      * goes to `report`, waited for at most `summary`; a writer still writing is abandoned.
      */
    def resource[F[_]: Async](
        routes: List[Route[F]],
        capacity: Int,
        deadline: FiniteDuration,
        summary: FiniteDuration,
        report: SinkReport => F[Unit],
        outcomes: Outcomes[F],
        host: HostName,
        offers: Mutex[F]
    ): Resource[F, List[Writer[F]]] =
      Resource.make(
        routes.traverse(r =>
          (
            Ref.of[F, SinkState[F]](SinkState.Open(Backlog(Vector.empty, 0L, None, None))),
            Ref.of[F, Long](0L),
            Deferred[F, Unit],
            Mutex[F]
          ).mapN(new Writer[F](r, capacity, _, _, _, _, outcomes, host))
            .flatTap(w => Async[F].start(w.run))
        )
      )(writers =>
        offers.lock.surround(writers.traverse_(_.shut)) *> writers
          .traverse(w => Async[F].start(w.drain(deadline)))
          .flatMap(_.traverse(_.joinWithNever))
          .flatMap(left =>
            NonEmptyList
              .fromList(left.flatten)
              .traverse_(left => StallDiagnostics.bounded(summary)(report(SinkReport.Cutoff(left))))
          )
      )

  private def of[F[_]: Sync](
      writers: List[Writer[F]],
      mutex: Mutex[F],
      counts: Ref[F, Map[(Sink, Scope), Long]]
  ): Router[F] = new Router[F]:
    def functor = Applicative[F]

    def critical: CriticalLog[F] = new CriticalLog(this, this)

    def dropped: F[Map[Sink, Long]] =
      writers.traverse(w => w.dropped.map(w.sink -> _)).map(_.toMap)

    /** Whether the sampling of `writer` keeps this line of `kind`: the first of every `n`. */
    private def kept(writer: Writer[F], kind: EventKind): F[Boolean] =
      writer.sampling(kind) match
        case None => Sync[F].pure(true)
        case Some((scope, n)) =>
          counts.modify { seen =>
            val count = seen.getOrElse(writer.sink -> scope, 0L)
            (seen.updated(writer.sink -> scope, count + 1), count % n == 0)
          }

    /** The sinks whose queue was full for `line`, among those that admit and keep it; none once the
      * log is closing, when no sink takes it and none drops it.
      */
    private def refusing(line: Line): F[List[Sink]] =
      writers.filter(_.admits(line)) match
        case Nil      => Sync[F].pure(Nil)
        case admitted =>
          // the time and the thread that emits the line, read where it is emitted, as
          // trace-dispatcher reads `getCurrentTime` and `myThreadId` (trace-dispatcher-2.13.0
          // `Formatter.hs` 85-86); a line held to be written later keeps the time it was made.
          // The lock is held only for the offers, which never wait, and no cancellation falls
          // between them, so the lines kept are in the same order in every sink; the log's closing
          // shuts the queues under the same lock, so every sink takes the line or none does.
          (
            line.time.fold(Clock[F].realTimeInstant)(Sync[F].pure),
            Sync[F].delay(Thread.currentThread.threadId)
          ).flatMapN { (at, thread) =>
            Sync[F].uncancelable(_ =>
              mutex.lock.surround(
                admitted.flatTraverse(w =>
                  kept(w, line.kind).ifM(
                    w.offer(line, at, thread).map {
                      case Admission.Full                     => List(w.sink)
                      case Admission.Taken | Admission.Closed => Nil
                    },
                    Sync[F].pure(Nil)
                  )
                )
              )
            )
          }

    def tell(line: Line): F[Unit] = refusing(line).void

    def offer[A](line: Line)(queued: A, dropped: Log.Dropped => A): F[A] =
      refusing(line).map(NonEmptyList.fromList(_).fold(queued)(s => dropped(Log.Dropped(s))))

  /** Where a sink writes. stdout and stderr are written through their descriptors
    * ([[StandardStream]]), each at the turn of the destination it leads to, encoded as `println`
    * encodes it there when the log opens. A log file that leads to one of the two takes that
    * stream's turn, and never turns over; nor does any other path that is no regular file (a
    * device, a named pipe), which a rotation would replace.
    */
  private def output[F[_]: Async](
      sink: Sink,
      file: Option[FileSink],
      calls: FileCalls,
      destinations: Destinations
  ): Resource[F, String => F[Either[SinkError, Unit]]] =
    sink match
      case Sink.Stdout =>
        Resource.eval(
          Sync[F].delay(standard[F](StandardStream.Out, System.out.charset, destinations.stdout))
        )
      case Sink.Stderr =>
        Resource.eval(
          Sync[F].delay(
            standard[F](StandardStream.Err, System.err.charset, StandardStream.Err.turn)
          )
        )
      case Sink.File =>
        file.fold(
          Resource.pure[F, String => F[Either[SinkError, Unit]]](_ =>
            Sync[F].pure(().asRight[SinkError])
          )
        )(file =>
          Resource
            .eval(
              Sync[F].blocking(
                (
                  destinations.at(Destination.of(file.path)),
                  Files.exists(file.path) && !Files.isRegularFile(file.path)
                )
              )
            )
            .flatMap { (shared, special) =>
              val kept =
                if shared.isDefined || special then file.copy(maxBytes = Long.MaxValue) else file
              RotatingFile.resource[F](kept, calls, shared.getOrElse(new Turn)).map(_.write)
            }
        )

  /** A standard stream's sink: each line and the platform's line separator written to `stream`
    * whole, at `turn`; the `IOException` of the write that fails is its failure, and the next write
    * that returns a success.
    */
  private def standard[F[_]: Sync](
      stream: StandardStream,
      charset: Charset,
      turn: Turn
  ): String => F[Either[SinkError, Unit]] =
    val separator = System.lineSeparator
    text =>
      Sync[F]
        .blocking(stream.write((text + separator).getBytes(charset), turn))
        .attemptNarrow[IOException]
        .map(_.leftMap(SinkError.Write(_)))

  /** [[standard]] over `out`, for the tests' pipes. */
  private[log] def stream[F[_]: Sync](
      out: FileOutputStream,
      charset: Charset
  ): String => F[Either[SinkError, Unit]] =
    val stream = new StandardStream(out)
    standard(stream, charset, stream.turn)

/** Why a sink did not take a line: the file operation that failed, and its cause. */
enum SinkError:
  /** The file could not be opened again after an earlier failure. */
  case Open(cause: IOException)

  /** The file could not be turned over: the close, a move, or the new file failed. */
  case Rotate(cause: IOException)

  /** The line could not be written. */
  case Write(cause: IOException)

  /** The sink's write raised what no sink should: a defect, reported as a failure so that the
    * sink's writer goes on.
    */
  case Defect(cause: Throwable)

  /** The log was closed: a line that comes after it is not written, and the file is not opened
    * again.
    */
  case Released

  def text: String = this match
    case Open(cause)   => s"could not open its file ($cause)"
    case Rotate(cause) => s"could not rotate its file ($cause)"
    case Write(cause)  => s"could not write a line ($cause)"
    case Defect(cause) => s"failed unexpectedly ($cause)"
    case Released      => "was closed"

/** What the router says of a sink that fails, outside the routes. */
enum SinkReport:
  /** The first line `sink` could not take since it last took one, or since it opened. */
  case Failed(sink: Sink, error: SinkError)

  /** `sink` took a line again, after dropping `dropped`. */
  case Recovered(sink: Sink, dropped: Long)

  /** The log closed while `sink` was failing, after it dropped `dropped`. */
  case Closed(sink: Sink, dropped: Long)

  /** `lost` reports could not wait to be written: the ones before were not written yet. */
  case Lost(lost: Long)

  /** The log closed and cut off the sinks that had not written every line they accepted by their
    * deadline, or that dropped lines no later line said: what each left unwritten.
    */
  case Cutoff(left: NonEmptyList[SinkReport.Unwritten])

  /** The text on stderr, as the node's start-up failures are written (`scarab: ...`). */
  def text: String =
    def name(sink: Sink) = sink.toString.toLowerCase
    this match
      case Failed(sink, error) =>
        s"scarab: the log's ${name(sink)} sink ${error.text}; its lines are dropped until it takes one again"
      case Recovered(sink, dropped) =>
        s"scarab: the log's ${name(sink)} sink takes lines again, after dropping $dropped"
      case Closed(sink, dropped) =>
        s"scarab: the log closed with its ${name(sink)} sink failing, after it dropped $dropped lines"
      case Lost(lost) =>
        s"scarab: $lost reports of the log's failing sinks were lost while earlier ones waited to be written"
      case Cutoff(left) =>
        val each = left.toList.map { u =>
          val parts =
            Option.when(u.discarded > 0)(s"${u.discarded} queued lines discarded").toList ++
              Option.when(u.unconfirmed)("a line in flight unconfirmed") ++
              Option.when(u.dropped > 0)(s"${u.dropped} dropped lines not yet said")
          s"its ${name(u.sink)} sink ${parts.mkString(", ")}"
        }
        s"scarab: the log closed with lines unwritten: ${each.mkString("; ")}"

object SinkReport:
  /** What `sink` left unwritten when the log cut it off: the lines still queued, which were
    * `discarded`; whether a write was in flight, `unconfirmed`, since it may have been written in
    * part or in whole, or may still complete; and the lines its full queue `dropped` that no later
    * line it took said.
    */
  final case class Unwritten(sink: Sink, discarded: Long, unconfirmed: Boolean, dropped: Long)

  /** Each report on stderr, directly: not through the stderr sink, which may be off or the one
    * failing.
    */
  def toStderr[F[_]: Sync]: SinkReport => F[Unit] =
    report => Sync[F].blocking(StandardStream.errorln(report.text))

/** The log file of a [[FileSink]], rotated by size, through `calls`. Written by its sink's writer
  * alone, one line at a time, each at `turn`, which a file that is a standard stream shares.
  *
  * The file is held while a line is written: `current` is `Shut` until the line is in, so a failure
  * at any step (a write, a rotation that closed the file and could not move it) leaves it `Shut`,
  * never holding a closed stream, and the next line opens the file again; a full file then turns
  * over again. The release makes it `Released` for good: a write still under way when it comes (one
  * its writer was cut off from at the log's closing) closes the stream it holds, and no line opens
  * the file again.
  */
private[log] final class RotatingFile[F[_]: Sync] private (
    file: FileSink,
    calls: FileCalls,
    turn: Turn,
    current: Ref[F, RotatingFile.State]
):
  import RotatingFile.{Open, Released, Shut}

  private def numbered(i: Int): Path = file.path.resolveSibling(s"${file.path.getFileName}.$i")

  /** A blocking file operation, its `IOException` as the sink's failure `as`. */
  private def io[A](as: IOException => SinkError)(body: => A): F[Either[SinkError, A]] =
    Sync[F].blocking(body).attemptNarrow[IOException].map(_.leftMap(as))

  /** The rotated files move up, from `path.1` to the first free `path.n` (to `path.keep`, the
    * oldest's place, when none is free), then `path` to `path.1`, and a new `path` starts. Only the
    * files below a free place move, so a rotation that failed after some moves takes up where it
    * stopped: `path.1` is free, and nothing moves again.
    */
  private def rotate(open: Open): F[Either[SinkError, Open]] = io(SinkError.Rotate(_)) {
    open.stream.close()
    val free = (1 to file.keep).find(i => !Files.exists(numbered(i))).getOrElse(file.keep)
    (free - 1 to 1 by -1).foreach(i => calls.move(numbered(i), numbered(i + 1)))
    calls.move(file.path, numbered(1))
    calls.open(file)
  }

  /** `bytes` appended. A stream that failed a write is closed, so the next line opens the file
    * again and reads its size; a failure of that close falls in the streak the write's failure
    * begins, which the router reports by its first failure.
    */
  private def append(open: Open, bytes: Array[Byte]): F[Either[SinkError, Open]] =
    io(SinkError.Write(_))(turn(open.stream.write(bytes))).flatMap {
      case Right(()) =>
        Sync[F].pure(open.copy(size = open.size + bytes.length).asRight[SinkError])
      case Left(error) => io(SinkError.Write(_))(open.stream.close()).as(error.asLeft[Open])
    }

  /** `open` held again, or closed if the file was released while it was written. */
  private[log] def settle(open: Open): F[Either[SinkError, Unit]] =
    current
      .modify {
        case Released => (Released, true)
        case _        => (open, false)
      }
      .ifM(io(SinkError.Write(_))(open.stream.close()), Sync[F].pure(().asRight[SinkError]))

  def write(text: String): F[Either[SinkError, Unit]] =
    val bytes = (text + "\n").getBytes(UTF_8)
    def through(held: F[Either[SinkError, Open]]): F[Either[SinkError, Unit]] =
      (for
        open <- EitherT(held)
        ready <- EitherT(
          if open.size > 0 && open.size + bytes.length > file.maxBytes then rotate(open)
          else Sync[F].pure(open.asRight[SinkError])
        )
        written <- EitherT(append(ready, bytes))
        _ <- EitherT(settle(written))
      yield ()).value
    Sync[F].uncancelable { _ =>
      current.modify(state => (state.taken, state)).flatMap {
        case Released          => Sync[F].pure(SinkError.Released.asLeft[Unit])
        case Shut              => through(io(SinkError.Open(_))(calls.open(file)))
        case open @ Open(_, _) => through(Sync[F].pure(open.asRight[SinkError]))
      }
    }

/** The file-system calls of a [[RotatingFile]]: the real ones, or a test's. Each may throw an
  * `IOException`, which the file makes its failure.
  */
private[log] trait FileCalls:
  /** `from` moved to `to`, replacing it. */
  def move(from: Path, to: Path): Unit

  /** The file, appended to, with its directory made if it is missing. */
  def open(file: FileSink): RotatingFile.Open

private[log] object FileCalls:
  val real: FileCalls = new FileCalls:
    def move(from: Path, to: Path): Unit =
      Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
      ()

    def open(file: FileSink): RotatingFile.Open =
      Option(file.path.toAbsolutePath.getParent).foreach(Files.createDirectories(_))
      val size = if Files.exists(file.path) then Files.size(file.path) else 0L
      RotatingFile.Open(new FileOutputStream(file.path.toFile, true), size)

object RotatingFile:
  private[log] sealed trait State:
    /** What the file holds while a line is written: `Shut`, unless it was released. */
    def taken: State = this match
      case Released => Released
      case _        => Shut
  private[log] final case class Open(stream: FileOutputStream, size: Long) extends State
  private[log] case object Shut extends State
  private[log] case object Released extends State

  /** How long the release waits for the file's close. */
  private val CloseBound = 1.second

  /** The file, appended to; the file open at release is closed, and is not opened again. The close
    * is waited for at most [[CloseBound]], and raises what it fails with by then; past it only the
    * wait is given up, so that a file system that takes nothing does not keep the process from its
    * end.
    */
  def resource[F[_]: Async](
      file: FileSink,
      calls: FileCalls = FileCalls.real,
      turn: Turn = new Turn
  ): Resource[F, RotatingFile[F]] =
    Resource
      .make(Sync[F].blocking(calls.open(file)).flatMap(Ref.of[F, State](_))) {
        _.getAndSet(Released).flatMap {
          case Open(stream, _) =>
            Async[F]
              .start(Sync[F].blocking(stream.close()).attempt)
              .flatMap(close => Async[F].race(close.joinWithNever, Async[F].sleep(CloseBound)))
              .flatMap(_.fold(_.liftTo[F], _.pure[F]))
          case Shut | Released => Sync[F].unit
        }
      }
      .map(new RotatingFile[F](file, calls, turn, _))
