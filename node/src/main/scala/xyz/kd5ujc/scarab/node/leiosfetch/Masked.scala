// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{Concurrent, Deferred}
import cats.effect.syntax.all.*
import cats.mtl.Handle
import cats.syntax.all.*
import scala.util.NotGiven

import Masked.Stopped

/** A program under the reference's `mask_`: the thread the fetch's handlers run on
  * (`processLeiosBlockTxs`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:979-999`). An asynchronous exception reaches such a
  * thread only where it blocks. [[Masked.run]] runs the whole region on a fiber that nothing
  * cancels, and its caller's cancellation, or the abort of a scope it is registered with, stops it
  * at a blocking wait of this class: the region ends there, its finalizers run.
  *
  * What can go on goes on, the stop pending: only an attempt made after the stop, and without an
  * answer, is stopped, as a thread woken from `retry` runs again before an exception can land.
  * cats-effect does not tell whether an effect would block, so [[blocking]] takes the attempt that
  * does not wait beside the wait. Any other wait in a region, such as a bare `Deferred.get`, is not
  * interruptible: whoever stops the region waits for it. A finalizer waits so.
  *
  * A region is a straight line, as every handler of the reference is:
  *   - it cannot catch its stop, which [[run]] gives to its caller; only
  *     [[ReceiptTasks.withReceiptTransfer]] turns one into its fault. A stop stays: a wait after
  *     that is stopped too. As the reference's `ThreadKilled` is an exception, so is the stop
  *     inside: a handler of every `Throwable` around a wait would hide it, and must not be written;
  *   - it does not fork or race its own steps. A fiber it starts can be cancelled between them, so
  *     the writer's acceptance could be parted from its transfer. The types do not refuse this.
  */
final class Masked[F[_]] private (stopping: Deferred[F, Stopped], stop: Handle[F, Stopped])(using
    F: Concurrent[F]
):

  /** A blocking transaction, as an STM transaction that retries: `attempt` is run until it answers,
    * and a stop ends it only after a run that had no answer, nothing committed.
    */
  def atomically[S <: AnyRef, A](shared: Shared[F, S])(attempt: Shared.Transaction[S, A]): F[A] =
    answered(shared.attempted(attempt).map(_.leftMap(_.as(none[A]))))

  /** A blocking call outside the shared state, such as the writer's admission: `attempt` is its try
    * that does not wait, and `None` says it would block, when `wait` is run and a stop may end it.
    * `wait` must take effect wholly or, cancelled, not at all: one that ended as it was stopped
    * keeps its result. One that cancels itself is taken as stopped.
    */
  def blocking[A](attempt: F[Option[A]])(wait: F[A]): F[A] =
    answered(attempt.map(_.toRight(wait.map(_.some))))

  /** `throwTo` of the scope's abort (`ReceiptTasks.hs:168` at ee9649b0). */
  private[leiosfetch] def abort: F[Unit] = stopping.complete(Stopped.Aborted).void

  /** `transfer`, or `stopped` if a stop ends it: for [[ReceiptTasks.withReceiptTransfer]] alone. */
  private[leiosfetch] def transferring[A](transfer: F[A])(stopped: F[A]): F[A] =
    stop.handleWith(transfer)(_ => stopped)

  /** Runs `attempt` until it answers, waiting between the runs as it tells. The stop is read before
    * the run, so that an answer that came before the stop is found.
    */
  private def answered[A](attempt: F[Either[F[Option[A]], A]]): F[A] =
    F.untilDefinedM(
      stopping.tryGet.flatMap(stopped =>
        attempt.flatMap {
          case Right(answer) => F.pure(answer.some)
          case Left(wait)    => stopped.fold(interruptible(wait))(stop.raise)
        }
      )
    )

  /** `wait`, which a stop cancels: `None` if it was, or if it asks for another attempt. */
  private def interruptible[A](wait: F[Option[A]]): F[Option[A]] =
    F.racePair(wait, stopping.get).flatMap {
      case Left((ended, watching)) =>
        watching.cancel >> ended.embed(stop.raise(Stopped.Cancelled))
      case Right((waiting, _)) => waiting.cancel >> waiting.join.flatMap(_.embed(F.pure(None)))
    }

object Masked:
  /** Why a region ended at a blocking wait: the reference's `ThreadKilled`, thrown to the thread by
    * its owner's cancellation, or by the abort of the scope it is registered with
    * (`ReceiptTasks.hs:160-168` at ee9649b0).
    */
  enum Stopped derives CanEqual:
    case Cancelled, Aborted

  /** `mask_ body`: its value, or what stopped it. The caller waits for the region to end, whatever
    * stops it. A cancelled caller ends cancelled and loses the result, as a thread does that is
    * interrupted as it leaves `mask_`; what needs the result is in the region.
    *
    * A caller inside an `uncancelable` of its own is the reference's `uninterruptibleMask`: its
    * cancellation is not heard. A region inside a region would hear neither the outer one's caller
    * nor its abort, so it is refused: a nested `mask_` uses the region it is in.
    */
  def run[F[_], A](body: Masked[F] ?=> F[A])(using
      F: Concurrent[F],
      unmasked: NotGiven[Masked[F]]
  ): F[Either[Stopped, A]] =
    F.deferred[Stopped]
      .flatMap(stopping =>
        val region = Handle
          .allow[Stopped](
            F.unit
              .flatMap(_ => body(using new Masked(stopping, summon)))
              .map(_.asRight[Stopped])
          )
          .rescue(by => F.pure(by.asLeft[A]))
        F.uncancelable(poll =>
          F.start(F.uncancelable(_ => region))
            .flatMap(running =>
              poll(running.join)
                .onCancel(stopping.complete(Stopped.Cancelled) >> running.join.void)
            )
        )
      )
      .flatMap(_.embed(F.pure(Stopped.Cancelled.asLeft[A])))
