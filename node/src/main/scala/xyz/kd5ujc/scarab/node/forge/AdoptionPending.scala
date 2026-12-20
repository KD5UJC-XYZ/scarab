// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{Ref, Temporal}
import cats.effect.syntax.all.*
import cats.syntax.all.*
import java.time.{Duration, Instant}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes

/** The forging fiber's wait for chain selection's verdict on its own block, watched by a timer
  * beside it ([ADR 0029, amendment of 2026-12-16, section
  * 2](../../../../../../../../../docs/adr/0029-lanes-the-critical-path-never-waits.md#amendment-2026-12-16-the-open-questions-settled)).
  *
  * The wait is the reference's: without a deadline, as its forging thread waits on `blockProcessed`
  * (ouroboros-consensus d6856cd1
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel/Forge.hs`
  * 657-659). Nothing here ends or changes it. A timer runs beside it until the threshold, the onset
  * of the slot after the block's; if the wait is still pending then, the timer offers one
  * [[ForgeEvent.AdoptionPending]] for the block and counts it. The reference has no such warning:
  * an approved Deviation.
  *
  * One `Ref` holds the block now waiting, the count of the waits found pending and the gauge's
  * source, so that the counter and the gauge, read from it at a scrape ([[view]]), never disagree
  * with the state. The timer and the outcome each change it in one `modify`, and each acts only on
  * the block it names: only one of them finds the state it acts on, so no block is counted twice
  * and the gauge is never left set.
  *
  * @param pause
  *   Called at the points where a test suspends the timer or the waiting fiber
  *   ([[Forger.Point.AdoptionDue]], [[Forger.Point.AdoptionCrossed]],
  *   [[Forger.Point.AdoptionEnded]]); nothing in the node.
  */
final class AdoptionPending[F[_]: Temporal] private (
    state: Ref[F, AdoptionPending.State],
    events: ForgeEvents[F],
    now: F[Instant],
    pause: Forger.Point => F[Unit]
):
  import AdoptionPending.*

  private val F = Temporal[F]

  /** `wait`, the forging fiber's wait for the verdict on `block`, with the timer beside it until
    * `threshold`. However the wait ends (a verdict, a selection without one, a failure, a
    * cancellation), its end moves the block's state to done before the timer is cancelled, so a
    * timer held after its `modify` cannot keep the gauge set. Only the wait itself can be
    * cancelled: from the wait's start to its end's `modify`, no cancellation can leave the block
    * waiting with its timer gone.
    */
  def watch[A](block: Block, threshold: Instant)(wait: F[A]): F[A] =
    F.uncancelable(poll =>
      now.flatMap(since =>
        state.update(State.begin(block, since)) *>
          F.background(timer(block, threshold))
            .surround(
              poll(wait).guarantee(
                state.update(State.end(block)) *> pause(Forger.Point.AdoptionEnded(block.slot))
              )
            )
      )
    )

  /** Until the clock reads `threshold`: a clock set back during a sleep is read again on waking,
    * and the timer sleeps on, so a wait is never found pending before its slot's onset.
    */
  private def reaching(threshold: Instant): F[Unit] =
    now.flatMap(at =>
      if at.isBefore(threshold) then F.sleep(until(at, threshold)) *> reaching(threshold)
      else F.unit
    )

  /** The count of the waits found pending at their threshold, and how long the block whose wait was
    * found pending has waited now (zero when none is), for the metrics at a scrape.
    */
  def view: F[View] = (state.get, now).mapN((s, at) => View(s.crossings, s.pendingAt(at)))

  /** Until the threshold, then, in one region the outcome's cancellation cannot enter: the `modify`
    * that finds the wait still pending, and if it did, the offer of the line. The offer never waits
    * (ADR 0028), so the region is bounded.
    */
  private def timer(block: Block, threshold: Instant): F[Unit] =
    reaching(threshold) *>
      F.uncancelable(_ =>
        pause(Forger.Point.AdoptionDue(block.slot)) *>
          now.flatMap(at => state.modify(State.cross(block, at))).flatMap {
            case Some(waited) =>
              pause(Forger.Point.AdoptionCrossed(block.slot)) *>
                events.emit(ForgeEvent.AdoptionPending(block.slot, block.hash, waited))
            case None => F.unit
          }
      )

object AdoptionPending:
  /** The forged block whose verdict is awaited: its slot and its header's hash. */
  final case class Block(slot: BigInt, hash: Bytes)

  /** The wait for the verdict on one block. */
  enum Wait:
    /** The verdict is awaited since `since`, and the threshold has not been found passed. */
    case Waiting(block: Block, since: Instant)

    /** The verdict is awaited since `since`, and the timer found it still pending at the threshold:
      * the gauge's source.
      */
    case Crossed(block: Block, since: Instant)

    /** The wait has ended, with a verdict or without one. */
    case Done(block: Block)

  /** The block waiting now, or the last one (none before the first), and how many waits the timer
    * found still pending at their threshold.
    */
  final case class State(current: Option[Wait], crossings: Long):
    /** How long the block whose wait was found pending has waited at `at`; zero when none is. */
    def pendingAt(at: Instant): FiniteDuration = current match
      case Some(Wait.Crossed(_, since))                         => between(since, at)
      case Some(Wait.Waiting(_, _)) | Some(Wait.Done(_)) | None => 0.nanos

  object State:
    val empty: State = State(None, 0L)

    /** The wait for `block` begins at `since`. */
    def begin(block: Block, since: Instant)(s: State): State =
      s.copy(current = Some(Wait.Waiting(block, since)))

    /** The timer at the threshold, at `at`: a wait for `block` still waiting becomes crossed and is
      * counted, and how long it has waited is returned; anything else is left as it is.
      */
    def cross(block: Block, at: Instant)(s: State): (State, Option[FiniteDuration]) =
      s.current match
        case Some(Wait.Waiting(`block`, since)) =>
          (State(Some(Wait.Crossed(block, since)), s.crossings + 1), Some(between(since, at)))
        case Some(Wait.Waiting(_, _)) | Some(Wait.Crossed(_, _)) | Some(Wait.Done(_)) | None =>
          (s, None)

    /** The outcome: a wait for `block`, waiting or crossed, is done; anything else is left as it
      * is.
      */
    def end(block: Block)(s: State): State = s.current match
      case Some(Wait.Waiting(`block`, _)) | Some(Wait.Crossed(`block`, _)) =>
        s.copy(current = Some(Wait.Done(block)))
      case Some(Wait.Waiting(_, _)) | Some(Wait.Crossed(_, _)) | Some(Wait.Done(_)) | None => s

  /** What the metrics show: the waits found pending at their threshold
    * (`scarab_forge_adoption_pending_total`), and how long the block whose wait was found pending
    * has waited (`scarab_forge_adoption_pending_seconds`), zero when none is.
    */
  final case class View(crossings: Long, pending: FiniteDuration)

  /** The time from `from` to `to`, none if `to` is not later. */
  private def between(from: Instant, to: Instant): FiniteDuration =
    Duration.between(from, to).toNanos.max(0L).nanos

  private def until(at: Instant, threshold: Instant): FiniteDuration = between(at, threshold)

  def create[F[_]: Temporal](
      events: ForgeEvents[F],
      now: F[Instant],
      pause: Forger.Point => F[Unit]
  ): F[AdoptionPending[F]] =
    Ref.of[F, State](State.empty).map(new AdoptionPending(_, events, now, pause))
