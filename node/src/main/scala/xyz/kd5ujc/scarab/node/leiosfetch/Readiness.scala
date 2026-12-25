// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Monoid
import cats.effect.kernel.{Clock, Deferred, Poll, Ref, Temporal}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.fetch.{MonotonicTime, TimeSpan}

import Readiness.{Signal, Timer, WakeReason}

/** One signal for the fetch coordinator that there is something to look at: signals given before it
  * is taken are one (`Readiness`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Wait.hs:28-51`).
  *
  * Whoever changes what the coordinator reads does it through [[publish]], which signals after the
  * change with nothing between them that can be cancelled or fail. The reference does both in one
  * transaction; with the signal after the change, a coordinator that takes the signal sees the
  * change, and one that saw the change early is only woken once more. A signal given while the
  * coordinator plans stays for its next wait.
  *
  * It has one waiter. A second one is safe, as each signal is taken once, but which of them takes
  * it is not determined.
  */
final class Readiness[F[_]] private (signals: Ref[F, Signal[F]])(using F: Temporal[F]):

  /** Gives the signal, if it is not given already (`notifyReadiness`, `Wait.hs:46-51` at ee9649b0).
    */
  def signal: F[Unit] = signals.flatModify {
    case pending @ Signal.Pending() => (pending, F.unit)
    case Signal.Clear(next)         => (Signal.Pending(), next.complete(()).void)
  }

  /** Changes `cell` by the transition `change` and gives the signal if its [[Readiness.Notice]]
    * says so, as one step that cannot be cancelled: the reference changes the state and notifies in
    * one transaction (`releaseAttempt`, `Runtime.hs:625-631` at ee9649b0), so the coordinator never
    * misses a change that was published. Every producer publishes through it. The change is one
    * `modify`, so nothing that can fail runs between it and the signal: a change that fails changes
    * nothing.
    */
  def publish[S, A](cell: Ref[F, S])(change: S => (S, (A, Readiness.Notice))): F[A] =
    F.uncancelable(_ =>
      cell.modify(change).flatMap {
        case (result, Readiness.Notice.Notify) => signal.as(result)
        case (result, Readiness.Notice.Quiet)  => result.pure[F]
      }
    )

  /** Waits for the signal and takes it, with no timer (`awaitReadiness`, `Wait.hs:39-44` at
    * ee9649b0). Only the wait can be cancelled: once the signal is taken, it is returned.
    */
  def await: F[Unit] = F.uncancelable(poll => F.untilDefinedM(poll(pending) >> take(None)).void)

  /** Waits for the signal, for `deadline` or for half a second, whichever is first, and takes the
    * signal if it is given (`waitForWakeup`, `Wait.hs:76-125` at ee9649b0). The signal goes before
    * a deadline that is due, and a deadline before the fallback at the same instant. With either
    * there already, no timer is set; the one that is set ends with the wait, however it ends.
    *
    * A deadline that is due returns at once, so the caller deals with it before it waits again. The
    * wait ends when its timer does, which may be before the target, as the reference's may: the
    * time is not given, and the caller reads the clock and looks at every deadline whatever woke
    * it.
    *
    * Only the wait itself can be cancelled. A signal it took is returned to the caller, as the
    * reference's transaction returns the reason with the signal it takes; a caller cancelled after
    * that has it, as an exception after the reference's `atomically` has.
    */
  def waitForWakeup(deadline: Option[MonotonicTime]): F[WakeReason] =
    F.uncancelable(poll =>
      for
        started <- Readiness.now[F]
        fallback = started + Readiness.FallbackInterval
        (target, onTimer) = deadline.filter(_ <= fallback) match
          case Some(at) => (at, WakeReason.DeadlineDue)
          case None     => (fallback, WakeReason.Idle)
        immediate <- take(Option.when(target <= started)(onTimer))
        reason <- immediate.fold(timerAt(target).flatMap(waitFor(poll, _, onTimer)))(_.pure[F])
      yield reason
    )

  /** The signal or the timer, the signal first if both are there. A wait the signal ended goes on,
    * with the same timer, if another waiter took the signal.
    */
  private def waitFor(poll: Poll[F], timer: Timer[F], onTimer: WakeReason): F[WakeReason] =
    F.untilDefinedM(poll(F.race(pending, timer.ended)).flatMap {
      case Left(())  => take(None)
      case Right(()) => take(Some(onTimer))
    }).onCancel(timer.stop)
      .onError(_ => timer.stop)
      .flatTap(_ => timer.stop)

  /** A timer for `target` (`withTimerAt`, `Wait.hs:114-125` at ee9649b0). The timer's own fiber
    * reads the clock and sets it for the time left then, or ends at once if the target has passed,
    * as the reference reads the clock where it registers the timer. A timer that cannot be set ends
    * the wait with its error, as the reference's registration raises in the waiter.
    */
  private def timerAt(target: MonotonicTime): F[Timer[F]] =
    F.deferred[Either[Throwable, Unit]]
      .flatMap(ended =>
        F.start(
          Readiness
            .now[F]
            .flatMap(now => F.sleep((target - now).toFiniteDurationCeiling).unlessA(target <= now))
            .attempt
            .flatMap(ended.complete)
            .void
        ).map(fiber => Timer(ended.get.rethrow, fiber.cancel))
      )

  /** Ends once the signal is given, and leaves it. */
  private def pending: F[Unit] = signals.get.flatMap {
    case Signal.Pending()   => F.unit
    case Signal.Clear(next) => next.get
  }

  /** Takes the signal and says so if it is given, and gives `otherwise` if it is not: one step, as
    * the reference takes it in the transaction that chooses the reason (`consume`, `Wait.hs:93-96`
    * at ee9649b0).
    */
  private def take(otherwise: Option[WakeReason]): F[Option[WakeReason]] =
    F.deferred[Unit]
      .flatMap(next =>
        signals.modify {
          case Signal.Pending()        => (Signal.Clear(next), Some(WakeReason.Signalled))
          case clear @ Signal.Clear(_) => (clear, otherwise)
        }
      )

object Readiness:
  /** The wait without a deadline (`addTime 0.5 started`, `Wait.hs:89` at ee9649b0). */
  val FallbackInterval: TimeSpan = TimeSpan.of(500.millis)

  /** What ended a wait (`WakeReason`, `Wait.hs:53-63` at ee9649b0). The reference returns with it
    * whether the signal was taken (`Wakeup`, `Wait.hs:65-74`), which it is for [[Signalled]] and
    * for no other.
    */
  enum WakeReason derives CanEqual:
    /** The signal, which was taken. */
    case Signalled

    /** The deadline the caller gave. */
    case DeadlineDue

    /** Half a second without either. */
    case Idle

    /** `readinessConsumed`. */
    def tookSignal: Boolean = this match
      case Signalled          => true
      case DeadlineDue | Idle => false

  /** Whether a change is one for the coordinator to look at (`notifyReadiness` in the transaction,
    * or not). Two changes notify if either does.
    */
  enum Notice derives CanEqual:
    case Notify, Quiet

  object Notice:
    given Monoid[Notice] = Monoid.instance(
      Quiet,
      {
        case (Quiet, Quiet) => Quiet
        case _              => Notify
      }
    )

  /** A signal that nobody took yet, or none, with what the next one completes. */
  private enum Signal[F[_]]:
    case Pending()
    case Clear(next: Deferred[F, Unit])

  /** A timer that is set: it ends at its target, and is stopped when the wait ends. */
  private final case class Timer[F[_]](ended: F[Unit], stop: F[Unit])

  /** One whose signal is not given (`newReadiness`, `Wait.hs:34-37` at ee9649b0). */
  def create[F[_]](using F: Temporal[F]): F[Readiness[F]] =
    F.deferred[Unit].flatMap(next => F.ref[Signal[F]](Signal.Clear(next))).map(new Readiness(_))

  private def now[F[_]: Clock: cats.Functor]: F[MonotonicTime] =
    Clock[F].monotonic.map(MonotonicTime.of)
