// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.kernel.{Deferred, Ref, Temporal}
import cats.syntax.all.*
import scala.util.NotGiven

import Shared.{Cell, Transaction, Waited}

/** One state that the fetch's parts share, changed only by whole transactions, as the reference's
  * STM changes its `TVar` s (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Runtime.hs`,
  * `OwnedWork.hs`, `ReceiptTasks.hs`). Each transaction is one `modify` of a `Ref`, published with
  * the coordinator's signal by [[Readiness.publish]]: what the reference does in one `atomically`
  * over several variables is one function of this state here.
  *
  * A transaction that cannot go on yet waits on the state, as STM's `retry` does: [[await]] runs it
  * again on each change. A change wakes every waiter; a transaction that changes nothing returns
  * the very state it was given, and wakes no one, as STM retries a transaction only on a write.
  */
final class Shared[F[_], S <: AnyRef] private (
    cell: Ref[F, Cell[F, S]],
    val readiness: Readiness[F]
)(using
    F: Temporal[F]
):

  /** The state now. */
  def get: F[S] = cell.get.map(_.state)

  /** One transaction, its signal, and then the waiters it woke, with nothing between that can be
    * cancelled.
    */
  def commit[A](change: S => (S, A, Readiness.Notice)): F[A] =
    F.uncancelable(_ =>
      readiness
        .publish(cell)(held =>
          val (after, value, notice) = change(held.state)
          if after eq held.state then (held, ((value, None), notice))
          else (Cell(after, None), ((value, held.watching), notice))
        )
        .flatMap((value, woken) => woken.traverse_(_.complete(())).as(value))
    )

  /** A write that no waiter reads: it signals and wakes no one. */
  def write[A](change: S => (S, A)): F[A] =
    cell.modify(held =>
      val (after, value) = change(held.state)
      (held.copy(state = after), value)
    )

  /** [[write]] with the coordinator's signal, as one step. */
  def announce[A](change: S => (S, A, Readiness.Notice)): F[A] =
    readiness.publish(cell)(held =>
      val (after, value, notice) = change(held.state)
      (held.copy(state = after), (value, notice))
    )

  /** Runs `attempt` until it answers, as STM retries a transaction: a run with no answer changes
    * nothing and waits for the next change. Only that wait can be cancelled: an answer is committed
    * and given to `answer`, which runs before anything else can cancel. A [[Masked]] region waits
    * with [[Masked.atomically]] instead, where a stop reaches it.
    */
  def await[A, B](attempt: Transaction[S, A])(answer: A => F[B])(using
      unmasked: NotGiven[Masked[F]]
  ): F[B] =
    F.uncancelable(poll =>
      F.untilDefinedM(attempted(attempt).flatMap {
        case Right(value)  => answer(value).map(_.some)
        case Left(changed) => poll(changed).as(None)
      })
    )

  /** One run of `attempt`, for a caller already masked: its answer, committed, or the wait for the
    * next change. That wait is registered in the step of the run, so no change after it is missed.
    */
  private[leiosfetch] def attempted[A](attempt: Transaction[S, A]): F[Either[F[Unit], A]] =
    F.deferred[Unit]
      .flatMap(fresh =>
        readiness.publish(cell)(held =>
          attempt(held.state) match
            case None =>
              val watcher = held.watching.getOrElse(fresh)
              (
                held.copy(watching = Some(watcher)),
                (Waited.Retry(watcher), Readiness.Notice.Quiet)
              )
            case Some((after, value, notice)) =>
              if after eq held.state then (held, (Waited.Done(value, None), notice))
              else (Cell(after, None), (Waited.Done(value, held.watching), notice))
        )
      )
      .flatMap {
        case Waited.Done(value, woken) =>
          woken.traverse_(_.complete(())).as(value.asRight)
        case Waited.Retry(watcher) => F.pure(watcher.get.asLeft)
      }

  /** What the waiters wait on, for a test of when they are woken. */
  private[leiosfetch] def watcher: F[Option[Deferred[F, Unit]]] = cell.get.map(_.watching)

object Shared:
  /** A transaction that may have to wait: the state it leaves, its answer and its signal, or `None`
    * where STM retries.
    */
  type Transaction[S, A] = S => Option[(S, A, Readiness.Notice)]

  /** The state and the waiters to wake at its next change. */
  final case class Cell[F[_], S](state: S, watching: Option[Deferred[F, Unit]])

  private enum Waited[F[_], A]:
    case Done(value: A, woken: Option[Deferred[F, Unit]])
    case Retry(watcher: Deferred[F, Unit])

  /** The state, shared from now on, publishing to `readiness`. */
  def create[F[_], S <: AnyRef](initial: S, readiness: Readiness[F])(using
      F: Temporal[F]
  ): F[Shared[F, S]] =
    F.ref(Cell[F, S](initial, None)).map(new Shared(_, readiness))
