// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.lane

import cats.Functor
import cats.effect.Concurrent
import cats.effect.std.{Queue, QueueSource}
import cats.syntax.all.*

/** The critical end of a bounded hand-off to a lower lane: it offers, and never waits ([ADR
  * 0029](../../../../../../../../../docs/adr/0029-lanes-the-critical-path-never-waits.md)). Only
  * `tryOffer` is exposed, never the queue's `offer`, and a full queue is a value
  * ([[Handoff.Offered.Full]]) the critical component handles: it skips, defers or counts.
  */
final class Handoff[F[_]: Functor, A] private (queue: Queue[F, A]) extends NonWaiting:
  def tryOffer(a: A): F[Handoff.Offered] =
    queue.tryOffer(a).map(if _ then Handoff.Offered.Taken else Handoff.Offered.Full)

object Handoff:
  /** What became of an offer. */
  enum Offered:
    /** The lower lane's queue took it. */
    case Taken

    /** The queue was full: the value is not in it. */
    case Full

  /** A queue of at most `capacity` values: its critical end, and the end the lower lane takes from,
    * which may wait.
    */
  def bounded[F[_]: Concurrent, A](capacity: Capacity): F[(Handoff[F, A], QueueSource[F, A])] =
    Queue.bounded[F, A](capacity).map(q => (new Handoff(q), q))

  /** How many values a hand-off's queue holds: at least one. */
  opaque type Capacity = Int

  object Capacity:
    def apply(n: Int): Option[Capacity] = Option.when(n > 0)(n)

    extension (c: Capacity) def value: Int = c
