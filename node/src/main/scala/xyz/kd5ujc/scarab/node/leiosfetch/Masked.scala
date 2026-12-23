// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.Concurrent
import cats.effect.kernel.{Outcome, Poll}
import cats.effect.std.Semaphore
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.syntax.all.*
import scala.util.NotGiven

import Masked.Stopped

/** A program under the reference's `mask_`: the thread the fetch's handlers run on
  * (`processLeiosBlockTxs`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Client/Replies.hs:979-999`). An asynchronous exception reaches such a
  * thread only where it blocks, and the thread may catch it and go on. A cancelled fiber cannot go
  * on, so [[Masked.run]] runs the whole region on a fiber that nothing cancels, and a stop is a
  * value the region is given at a wait, [[Masked.Stopped]].
  *
  * The two that may stop it are kept apart, so neither can be taken for the other:
  *   - its caller's cancellation is one permit of `cancellation`: the wait that raises it keeps the
  *     permit, and any other wait that took it gives it back, so it is delivered once;
  *   - the abort of a scope the region is registered with is a wait of `aborts`, which once over
  *     stays over: every later wait of the registration is stopped too.
  *
  * A stop is looked at only once a wait is known to block, as STM's `retry` is where a masked
  * transaction can be interrupted: what can go on goes on, the stop pending. So a stop that finds a
  * wait has the attempt run once more, as a thread woken from `retry` runs again before an
  * exception can land, and only one that still cannot go on is stopped. cats-effect does not tell
  * whether an effect would block, so [[blocking]] takes the attempt that does not wait beside the
  * wait. Any other wait in a region, such as a bare `Deferred.get`, is not interruptible: no stop
  * ends it, and whoever stops the region waits for it.
  *
  * It belongs to its region: a fiber that outlives the region, such as a receipt, does not use it.
  */
final class Masked[F[_]] private (cancellation: Semaphore[F], aborts: List[F[Unit]])(using
    F: Concurrent[F]
):

  /** The region while it is registered with a scope, whose abort `aborted` waits for. */
  private[leiosfetch] def abortedBy(aborted: F[Unit]): Masked[F] =
    new Masked(cancellation, aborted :: aborts)

  /** A blocking transaction, as an STM transaction that retries: `attempt` is run until it answers,
    * and a stop ends it only after a run that had no answer, nothing committed.
    */
  def atomically[S <: AnyRef, A](shared: Shared[F, S])(attempt: Shared.Transaction[S, A])(using
      Raise[F, Stopped]
  ): F[A] =
    val again: F[Option[A]] = shared.attempted(attempt).map(_.toOption)
    F.uncancelable(poll =>
      F.untilDefinedM(shared.attempted(attempt).flatMap {
        case Right(answer) => F.pure(answer.some)
        case Left(changed) => interruptible(poll)(changed.as(none[A]))(again.map(_.map(_.some)))
      })
    )

  /** A blocking call outside the shared state, such as the writer's admission: `attempt` is its try
    * that does not wait, and `None` says it would block, when `wait` is run and a stop may end it.
    * `wait` must take effect wholly or, cancelled, not at all: one that ended as it was stopped
    * keeps its result, the stop pending for the next. One that cancels itself is taken as stopped.
    */
  def blocking[A](attempt: F[Option[A]])(wait: F[A])(using Raise[F, Stopped]): F[A] =
    F.uncancelable(poll => attempt.flatMap(_.fold(interruptible(poll)(wait)(attempt))(F.pure)))

  /** Whether the caller's cancellation is pending, for a test of what consumed it. */
  private[leiosfetch] def pending: F[Boolean] = cancellation.available.map(_ > 0)

  /** `wait`, which blocks, for a caller masked but for `poll`. The first stop to claim it cancels
    * it, and is raised if `again` still has no answer.
    */
  private def interruptible[A](poll: Poll[F])(wait: F[A])(again: F[Option[A]])(using
      stop: Raise[F, Stopped]
  ): F[A] =
    (F.deferred[Stopped], F.start(wait)).flatMapN((claimed, waiting) =>
      def watch(stopped: Stopped, arrived: F[Unit], giveBack: F[Unit]): F[Unit] =
        F.uncancelable(armed =>
          armed(arrived) >> claimed.complete(stopped).ifM(waiting.cancel, giveBack)
        )
      val watchers =
        watch(Stopped.Cancelled, cancellation.acquire, cancellation.release) ::
          aborts.map(watch(Stopped.Aborted, _, F.unit))
      // The cancellation claimed the wait, which did not end by it.
      val undelivered: F[Unit] =
        claimed.tryGet.flatMap(by => cancellation.release.whenA(by.contains(Stopped.Cancelled)))
      // The watchers have ended before the claim is read.
      watchers
        .traverse_(_.background.void)
        .surround(poll(waiting.join).onCancel(waiting.cancel))
        .onCancel(undelivered)
        .flatMap {
          case Outcome.Succeeded(value) => undelivered >> value
          case Outcome.Errored(cause)   => undelivered >> F.raiseError(cause)
          case Outcome.Canceled() =>
            again
              .onError(_ => undelivered)
              .flatMap(
                _.fold(claimed.tryGet.flatMap(by => stop.raise(by.getOrElse(Stopped.Cancelled))))(
                  undelivered.as(_)
                )
              )
        }
    )

object Masked:
  /** Why a region's blocking wait ended: the reference's `ThreadKilled`, thrown to the thread by
    * its owner's cancellation, or by the abort of the scope it is registered with
    * (`ReceiptTasks.hs:160-168` at ee9649b0).
    */
  enum Stopped derives CanEqual:
    case Cancelled, Aborted

  /** `mask_ body`. The caller waits for the region to end, whatever stops it. Its cancellation is
    * given to the region, whose result it then loses, as a thread loses it that is interrupted as
    * it leaves `mask_`; what needs the result is in the region. It ends cancelled even if the
    * region caught the stop, where the reference's thread returns.
    *
    * A caller inside an `uncancelable` of its own is the reference's `uninterruptibleMask`: its
    * cancellation is not heard. A region inside a region would hear neither the outer one's caller
    * nor its aborts, so it is refused: a nested `mask_` uses the region it is in.
    */
  def run[F[_], A](body: Masked[F] ?=> F[A])(using
      F: Concurrent[F],
      unmasked: NotGiven[Masked[F]]
  ): F[A] =
    (Semaphore[F](0), F.deferred[Either[Throwable, A]])
      .flatMapN((cancellation, ended) =>
        F.uncancelable(poll =>
          F.start(
            F.uncancelable(_ =>
              F.unit
                .flatMap(_ => body(using new Masked(cancellation, Nil)))
                .attempt
                .flatMap(ended.complete)
            )
          ) >> poll(ended.get).onCancel(cancellation.release >> ended.get.void)
        )
      )
      .rethrow
