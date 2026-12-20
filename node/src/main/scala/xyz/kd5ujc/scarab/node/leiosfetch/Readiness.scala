// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.kernel.{Clock, Deferred, Ref, Temporal}
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.fetch.{MonotonicTime, TimeSpan}

import Readiness.{Signal, WakeReason}

/** One signal for the fetch coordinator that there is something to look at: signals given before it
  * is taken are one (`Readiness`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Wait.hs:28-51`).
  *
  * Whoever changes what the coordinator reads publishes the change first and signals after it. The
  * reference does both in one transaction; with the signal after the change, a coordinator that
  * takes the signal sees the change, and one that saw the change early is only woken once more. A
  * signal given while the coordinator plans stays for its next wait.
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

  /** Waits for the signal and takes it, with no timer (`awaitReadiness`, `Wait.hs:39-44` at
    * ee9649b0).
    */
  def await: F[Unit] = (pending >> take).iterateUntil(identity).void

  /** Waits for the signal, for `deadline` or for half a second, whichever is first, and takes the
    * signal if it is given (`waitForWakeup`, `Wait.hs:76-125` at ee9649b0). The signal goes before
    * a deadline that is due, and a deadline before the fallback at the same instant. With either
    * there already, no timer is set; the one that is set ends with the wait, however it ends.
    *
    * A deadline that is due returns at once, so the caller deals with it before it waits again. The
    * time is not given: the caller reads the clock, and looks at every deadline whatever woke it.
    */
  def waitForWakeup(deadline: Option[MonotonicTime]): F[WakeReason] =
    for
      started <- Readiness.now[F]
      fallback = started + Readiness.FallbackInterval
      (target, onTimer) = deadline.filter(_ <= fallback) match
        case Some(at) => (at, WakeReason.DeadlineDue)
        case None     => (fallback, WakeReason.Idle)
      reason <- F.tailRecM(started)(wakeAt(target, onTimer))
    yield reason

  /** One look at the signal and the clock, and a wait for either if neither is there. The signal is
    * looked at again when the timer ends, and the wait goes on if another waiter took it.
    */
  private def wakeAt(target: MonotonicTime, onTimer: WakeReason)(
      now: MonotonicTime
  ): F[Either[MonotonicTime, WakeReason]] =
    take.flatMap {
      case true                   => WakeReason.Signalled.asRight.pure[F]
      case false if target <= now => onTimer.asRight.pure[F]
      case false =>
        F.race(pending, F.sleep((target - now).toFiniteDurationCeiling)) >> Readiness
          .now[F]
          .map(_.asLeft)
    }

  /** Ends once the signal is given, and leaves it. */
  private def pending: F[Unit] = signals.get.flatMap {
    case Signal.Pending()   => F.unit
    case Signal.Clear(next) => next.get
  }

  /** Takes the signal, if it is given. */
  private def take: F[Boolean] =
    F.deferred[Unit]
      .flatMap(next =>
        signals.modify {
          case Signal.Pending()        => (Signal.Clear(next), true)
          case clear @ Signal.Clear(_) => (clear, false)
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

  /** A signal that nobody took yet, or none, with what the next one completes. */
  private enum Signal[F[_]]:
    case Pending()
    case Clear(next: Deferred[F, Unit])

  /** One whose signal is not given (`newReadiness`, `Wait.hs:34-37` at ee9649b0). */
  def create[F[_]](using F: Temporal[F]): F[Readiness[F]] =
    F.deferred[Unit].flatMap(next => F.ref[Signal[F]](Signal.Clear(next))).map(new Readiness(_))

  private def now[F[_]: Clock: cats.Functor]: F[MonotonicTime] =
    Clock[F].monotonic.map(MonotonicTime.of)
