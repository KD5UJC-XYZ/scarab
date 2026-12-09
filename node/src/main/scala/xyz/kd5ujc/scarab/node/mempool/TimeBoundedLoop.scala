// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.Monad
import cats.effect.Clock
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration

/** Time-bounded iteration (`Ouroboros/Consensus/Util/TimeBoundedLoop.hs`, ouroboros-consensus
  * d6856cd1): single-threaded iterative time budgeting, which never stops a step in flight, so the
  * elapsed time can exceed the budget by at most one step.
  */
object TimeBoundedLoop:

  /** Why a time-capped loop stopped (`DoneType`). */
  enum Done derives CanEqual:
    /** The time budget was exhausted before the end was reached. */
    case TimeoutReached

    /** The end was reached before the time budget was exhausted. */
    case EndReached

  /** The final state, the number of steps taken to it, and why the loop stopped. */
  final case class Result[A](value: A, steps: Int, done: Done)

  /** `iterateUntilOrTimeout`: run `step` on the state from `initial` until `endReached` holds of it
    * or the monotonic time since the start reaches `ttl`, checked before each step: the end first,
    * then the budget. An end that holds of `initial` returns it at once with no step.
    */
  def iterateUntilOrTimeout[F[_]: Monad: Clock, A](
      ttl: FiniteDuration,
      endReached: A => Boolean,
      step: A => F[A]
  )(initial: A): F[Result[A]] =
    Clock[F].monotonic.flatMap { start =>
      (initial, 0).tailRecM[F, Result[A]] { (state, n) =>
        if endReached(state) then Result(state, n, Done.EndReached).asRight[(A, Int)].pure[F]
        else
          Clock[F].monotonic.flatMap { now =>
            if now - start >= ttl then
              Result(state, n, Done.TimeoutReached).asRight[(A, Int)].pure[F]
            else step(state).map(next => (next, n + 1).asLeft[Result[A]])
          }
      }
    }

  /** `revalidateUntilTimeout` 's loop (`Mempool/Query.hs:137-177`, ouroboros-consensus d6856cd1):
    * `step` folds `items` from `initial`, `perStep` of them a step, until all are folded or the
    * budget is exhausted: the accumulator of the prefix reached, the items left, and why it
    * stopped.
    */
  def foldChunksOrTimeout[F[_]: Monad: Clock, S, E](
      ttl: FiniteDuration,
      perStep: Int,
      step: (S, Vector[E]) => F[S]
  )(initial: S, items: Vector[E]): F[Result[(S, Vector[E])]] =
    iterateUntilOrTimeout[F, (S, Vector[E])](
      ttl,
      _._2.isEmpty,
      (acc, remaining) =>
        val (now, later) = remaining.splitAt(perStep.max(1))
        step(acc, now).map(_ -> later)
    )(initial -> items)

  /** `foldOrTimeout`: fold `action` over `elements` from `initial`, one element a step, until they
    * are all consumed or the budget is exhausted: the accumulator, the elements left, the steps and
    * why it stopped.
    */
  def foldOrTimeout[F[_]: Monad: Clock, B, A](
      ttl: FiniteDuration,
      action: (B, A) => F[B]
  )(initial: B, elements: List[A]): F[(B, List[A], Int, Done)] =
    iterateUntilOrTimeout[F, (List[A], B)](
      ttl,
      _._1.isEmpty,
      {
        case (x :: rest, acc) => action(acc, x).map(rest -> _)
        // unreachable: the end predicate holds of an empty list first
        case (Nil, acc) => (List.empty[A] -> acc).pure[F]
      }
    )(elements -> initial).map(r => (r.value._2, r.value._1, r.steps, r.done))
