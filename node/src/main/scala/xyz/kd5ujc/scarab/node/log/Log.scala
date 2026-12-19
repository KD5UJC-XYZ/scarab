// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import cats.{Applicative, Apply, Monad}
import cats.data.NonEmptyList
import cats.mtl.Tell
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.{FollowerEvent, FollowerEvents, SchedulingStats}
import xyz.kd5ujc.scarab.node.InboundEvents
import xyz.kd5ujc.scarab.node.lane.Lane
import xyz.kd5ujc.scarab.node.forge.{ForgeEvent, ForgeEvents}
import xyz.kd5ujc.scarab.node.log.Traced.{FollowerLine, Scheduled, Timed}
import xyz.kd5ujc.scarab.node.mempool.{MempoolEvent, MempoolEvents}
import xyz.kd5ujc.scarab.node.metrics.EventSink
import xyz.kd5ujc.scarab.storage.{StorageEvent, StorageEvents}
import scala.concurrent.duration.*

/** The log, as a capability: cats-mtl's `Tell` of [[Line]]s, the write side of a writer. A `Line`
  * is built only in this package, from an event through its [[Traced]] instance, so what reaches
  * the log is always a typed event with a kind, a namespace and a severity. The interpreter that
  * routes the lines to the sinks is [[LogRouter]]; a test can collect them with any `Tell`, such as
  * a `WriterT`.
  */
type Log[F[_]] = Tell[F, Line]

object Log:
  def apply[F[_]](using log: Log[F]): Log[F] = log

  /** The log a component of lane `L` is given (ADR 0029): a critical component only the
    * [[CriticalLog]] of a certified interpreter, any other component any log.
    */
  type In[L <: Lane, F[_]] = L match
    case Lane.Critical   => CriticalLog[F]
    case Lane.Serving    => Log[F]
    case Lane.Background => Log[F]

  /** A log that drops every line. */
  def none[F[_]: Applicative]: Log[F] = new Tell[F, Line]:
    def functor = Applicative[F]
    def tell(line: Line): F[Unit] = Applicative[F].unit

  /** The log for a caller whose next step depends on whether the log took a line (ADR 0028). The
    * call site states what a drop means: `offer` gives `dropped` with the sinks whose queue was
    * full, and `queued` when no sink's queue was: every sink that admits the line took it into its
    * queue, or none admits it, or the log is closing, when no sink takes a line and none drops it
    * for want of room. It never waits for a write: the outcome is known when the line is offered.
    */
  trait Accounted[F[_]]:
    def offer[A](line: Line)(queued: A, dropped: Dropped => A): F[A]

  /** The sinks whose queue was full when a line was offered: the line is not in them. */
  final case class Dropped(sinks: NonEmptyList[Sink])

  /** Any of the node's event sinks (`StorageEvents`, `ForgeEvents`, `ConnectionEvents`, ...) as the
    * log of their events.
    */
  def sink[S[_[_]], E, F[_]](using sink: EventSink[S, E], traced: Traced[E], log: Log[F]): S[F] =
    sink.of[F](log.emit(_))

  /** The follower's events. With `sched`, the lines that close an epoch carry the scheduling
    * measurements of that epoch (`maxTimerLatenessMs`, `longestStepMs`, ...); `Immutable` (one per
    * block, for the metrics) has no line.
    */
  def follower[F[_]: Monad](sched: Option[SchedulingStats[F]])(using
      log: Log[F]
  ): FollowerEvents[F] =
    case e: (FollowerEvent.EpochValidated | FollowerEvent.ByronEpochValidated |
          FollowerEvent.LedgerEpoch) =>
      sched
        .traverse(_.window)
        .flatMap(report =>
          log.emit(Scheduled[FollowerLine](e, report))(using Traced.withScheduling[FollowerLine])
        )
    case FollowerEvent.Immutable(_) => Monad[F].unit
    case e: FollowerLine            => log.emit[FollowerLine](e)

  /** The forger's events, then `also`'s: a line the forger held keeps the time it was made. */
  def forge[F[_]: Apply](also: ForgeEvents[F])(using log: Log[F]): ForgeEvents[F] =
    new ForgeEvents[F]:
      def emit(event: ForgeEvent) = log.emit(event) *> also.emit(event)
      override def emitAt(at: java.time.Instant, event: ForgeEvent) =
        log.emit(Timed(event, at)) *> also.emitAt(at, event)

  /** The storage's events, and the reference's line beside each snapshot written ([[LedgerLines]]):
    * both edges of `TookSnapshot` built only where `wanted` asks for it, as the mempool's lines.
    */
  def storage[F[_]: Applicative](wanted: EventKind => Boolean)(using
      log: Log[F]
  ): StorageEvents[F] = new StorageEvents[F]:
    def emit(event: StorageEvent): F[Unit] = event match
      case StorageEvent.SnapshotStarted(_) if !wanted(EventKind.TookSnapshot) => Applicative[F].unit
      case StorageEvent.SnapshotWritten(_, Some(at), _, millis) =>
        log.emit(event) *> Applicative[F].whenA(wanted(EventKind.TookSnapshot))(
          log.tell(LedgerLines.snapshot(at, Some(millis.millis)))
        )
      case e => log.emit(e)

  /** The mempool's events, and the reference's line beside each that has one ([[MempoolLines]]),
    * built only where `wanted` asks for its kind, as the removals' line; a resynchronisation that
    * dropped nothing (one per block) has no line.
    */
  def mempool[F[_]: Applicative](wanted: EventKind => Boolean)(using
      log: Log[F]
  ): MempoolEvents[F] =
    case MempoolEvent.Synced(_, _, 0)                                      => Applicative[F].unit
    case MempoolEvent.Invalidated(_, _, _) if !wanted(EventKind.RemoveTxs) => Applicative[F].unit
    case e => log.emit(e) *> MempoolLines.beside(e, wanted).traverse_(log.tell)

  /** The Genesis traces. */
  def genesis[F[_]](using log: Log[F]): xyz.kd5ujc.scarab.node.GenesisEvents[F] =
    event => log.emit(event)

  /** The inbound governor's events, each with the connection's remote address. */
  def inbound[F[_]](using log: Log[F]): InboundEvents[F] =
    (remote, event) => log.emit[NodeEvent](NodeEvent.Inbound(remote, event))
