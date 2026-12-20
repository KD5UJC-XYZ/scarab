// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

import cats.effect.std.QueueSource
import cats.effect.{Concurrent, Deferred, Ref}
import cats.syntax.all.*

/** The critical end of a bounded hand-off to a lower lane: it offers, and never waits ([ADR
  * 0029](../../../../../../../../../docs/adr/0029-lanes-the-critical-path-never-waits.md)). Only
  * `tryOffer` is exposed, never an `offer` that waits for room, and a full hand-off is a value
  * ([[Handoff.Offered.Full]]) the critical component handles: it skips, defers or counts.
  */
final class Handoff[F[_]: Concurrent, A] private (state: Ref[F, Handoff.Held[F, A]])
    extends NonWaiting:
  def tryOffer(a: A): F[Handoff.Offered] = state.flatModify(_.offered(a))

object Handoff:
  /** What became of an offer. */
  enum Offered:
    /** The hand-off took it, for the lower lane to take. */
    case Taken

    /** The hand-off was full: the value is not in it. */
    case Full

  /** A hand-off of at most `capacity` values: its critical end, and the end the lower lane takes
    * from, which may wait.
    *
    * It is not a `Queue.bounded`, whose `tryOffer` does not keep to what a critical component needs
    * (cats-effect 3.7.1 `Queue.scala`): at a capacity of 1 it takes a value for each waiting taker
    * before it looks at the room. At a capacity of 2 to 65,533 in an `Async` effect it is a ring,
    * whose index goes wrong after 2^31^ values unless the capacity is a power of two, when an offer
    * never returns.
    */
  def bounded[F[_]: Concurrent, A](capacity: Capacity): F[(Handoff[F, A], QueueSource[F, A])] =
    Ref[F]
      .of(Held[F, A](capacity, Vector.empty, None))
      .map(state => (new Handoff(state), new Lower(state)))

  /** What a hand-off holds: at most `capacity` values, the oldest first, and the wake-up of the
    * fibers that wait for one, if any does. A taker is never counted as room, and no value is set
    * aside for it: it takes its value itself, so one canceled before it does leaves nothing behind.
    */
  private final case class Held[F[_], A](
      capacity: Capacity,
      values: Vector[A],
      idle: Option[Deferred[F, Unit]]
  ):
    def offered(a: A)(using F: Concurrent[F]): (Held[F, A], F[Offered]) =
      if values.sizeIs < capacity then
        (
          copy(values = values :+ a, idle = None),
          idle.traverse_(_.complete(())).as(Offered.Taken)
        )
      else (this, F.pure(Offered.Full))

    def taken: (Held[F, A], Option[A]) =
      values match
        case a +: rest => (copy(values = rest), Some(a))
        case _         => (this, None)

  /** The lower lane's end. */
  private final class Lower[F[_], A](state: Ref[F, Held[F, A]])(using F: Concurrent[F])
      extends QueueSource[F, A]:
    /** Waits for a value. It can be canceled only while it waits, when it has taken none. */
    val take: F[A] =
      F.uncancelable(poll =>
        ().tailRecM(_ =>
          F.deferred[Unit]
            .flatMap(fresh =>
              state.modify { held =>
                held.taken match
                  case (rest, Some(a)) => (rest, F.pure(a.asRight[Unit]))
                  case (_, None) =>
                    val wake = held.idle.getOrElse(fresh)
                    (held.copy(idle = Some(wake)), poll(wake.get).map(_.asLeft[A]))
              }
            )
            .flatten
        )
      )

    val tryTake: F[Option[A]] = state.modify(_.taken)

    val size: F[Int] = state.get.map(_.values.size)

  /** How many values a hand-off holds: at least one. */
  opaque type Capacity = Int

  object Capacity:
    def apply(n: Int): Option[Capacity] = Option.when(n > 0)(n)

    extension (c: Capacity) def value: Int = c
