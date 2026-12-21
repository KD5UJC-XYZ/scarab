// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Defer
import cats.effect.kernel.{Fiber, Outcome, Poll, Temporal}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.network.Fibers

import ReceiptTasks.{Phase, Producer, ReceiptState, Stopped}

/** The node's owners of accepted writes, which outlive the client that submitted them
  * (`ReceiptTasks`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/ReceiptTasks.hs`). A
  * handler submits inside [[withReceiptSubmission]]; once the writer has accepted its write, it
  * hands what is left, the wait for the write and the settlement after it, to [[forkReceipt]]
  * inside [[withReceiptTransfer]], and returns. [[withReceiptTasks]] encloses the node's use of
  * them: on a normal end it closes admission, waits for the submitting handlers and joins the
  * receipts; on a fault it stops both.
  *
  * Its state is the part of `S` that `receipts` focuses on, in the state the fetch shares, so that
  * a failure is recorded in the same transaction as the claim it abandons, and the runtime reads
  * whether it closes in its own transactions, as the reference reads `receiptClosing` there.
  *
  * A producer runs masked, as the reference's runs under `mask_`: only the waits it marks as
  * blocking, through its [[ReceiptTasks.Producer]], let in its caller's cancellation and the
  * scope's abort, as only a blocking STM transaction or call is interruptible under `mask_`. So the
  * writer's acceptance and the transfer to a receipt owner cannot be parted. The abort's stop is
  * [[ReceiptTasks.Stopped]], raised at the producer's next blocking wait whatever its caller's
  * mask, where the reference throws `ThreadKilled` to its thread.
  *
  * A receipt ends with a value: its fault, an `E`, is recorded as the first failure and raised in
  * the fiber of [[withReceiptTasks]], which stops the rest first. Only the first counts; one
  * recorded while the scope aborts is expected and dropped (`recordFailure`).
  */
final class ReceiptTasks[F[_], S <: AnyRef, E](
    shared: Shared[F, S],
    receipts: Lens[S, ReceiptState[F, E]],
    faults: Faults[E]
)(using F: Temporal[F]):

  /** Suspends a program built from the scope's effects, for [[Fibers.scoped]]. */
  private given Defer[F] with
    def defer[X](fa: => F[X]): F[X] = F.unit.flatMap(_ => fa)

  private def put(state: S, part: ReceiptState[F, E]): S =
    if part eq receipts.get(state) then state else receipts.replace(part)(state)

  private def quiet[A](state: S, value: A): (S, A, Readiness.Notice) =
    (state, value, Readiness.Notice.Quiet)

  /** `receiptClosing` as part of a transaction. */
  def closingIn(state: S): Boolean = receipts.get(state).phase != Phase.Open

  /** `atomically receiptClosing`. */
  def closing: F[Boolean] = shared.get.map(closingIn)

  private def abortingIn(state: S): Boolean = receipts.get(state).phase == Phase.Aborting

  /** `recordFailure` (`ReceiptTasks.hs:101-104` at ee9649b0) as part of a transaction: the first
    * failure closes admission; one recorded while aborting, or after another, is dropped.
    */
  def recordFailureIn(state: S, fault: E): S =
    val part = receipts.get(state)
    if part.phase == Phase.Aborting || part.failure.isDefined then state
    else put(state, part.copy(phase = Phase.Closing, failure = Some(fault)))

  /** `withReceiptSubmission` (`ReceiptTasks.hs:59-63` at ee9649b0). */
  def withReceiptSubmission(action: Producer[F, S] ?=> F[Unit]): F[Unit] =
    withReceiptSubmissionResult(action).void

  /** `withReceiptSubmissionResult` (`ReceiptTasks.hs:65-83` at ee9649b0): `action` as a producer,
    * registered in the transaction that checks admission is open, and unregistered once it ends;
    * `None` if admission is closed. The whole runs masked: `action` is interruptible only at the
    * blocking waits it runs through its [[Producer]]. An abort stops it there with [[Stopped]],
    * which reaches the caller once the producer is unregistered.
    */
  def withReceiptSubmissionResult[A](action: Producer[F, S] ?=> F[A]): F[Option[A]] =
    F.uncancelable(poll =>
      shared
        .commit(state =>
          val part = receipts.get(state)
          if part.phase != Phase.Open then quiet(state, none[BigInt])
          else
            quiet(
              put(
                state,
                part.copy(nextId = part.nextId + 1, producers = part.producers + part.nextId)
              ),
              part.nextId.some
            )
        )
        .flatMap(
          _.traverse(id =>
            action(using Producer(poll, shared, abortingIn, recordFailureIn(_, faults.cancelled)))
              .guarantee(
                shared.commit(state =>
                  val part = receipts.get(state)
                  quiet(put(state, part.copy(producers = part.producers - id)), ())
                )
              )
          )
        )
    )

  /** `withReceiptTransfer` (`ReceiptTasks.hs:85-99` at ee9649b0): `transfer` installs the accepted
    * write's receipt owner and returns, in the producer's mask. If it fails first, its fault is
    * recorded and the exact accepted claim released by `abandonAccepted`, in one transaction, and
    * `None` says the fatal teardown owns the write. So is it if a blocking wait of `transfer` is
    * where the abort's stop, or the caller's cancellation, reaches it, as the reference catches
    * `ThreadKilled` there: the stop is dropped as the scope aborts, the cancellation is recorded as
    * [[Faults.cancelled]], and the cancellation goes on, a cancelled fiber not returning. Only a
    * producer transfers, in its mask, which this adds nothing to: its own `uncancelable` would
    * leave `transfer` 's blocking waits uninterruptible.
    */
  def withReceiptTransfer[A](abandonAccepted: S => (S, Readiness.Notice))(
      transfer: (Handle[F, E], Raise[F, Stopped.type]) ?=> F[A]
  )(using @scala.annotation.unused producer: Producer[F, S]): F[Option[A]] =
    def failed(fault: E): F[Option[A]] =
      shared.commit(state =>
        val (after, notice) = abandonAccepted(recordFailureIn(state, fault))
        (after, none[A], notice)
      )
    Fibers
      .scoped[F, E, Either[Stopped.type, A]](faults.defect)(
        Handle
          .allow[Stopped.type](transfer.map(_.asRight[Stopped.type]))
          .rescue(stopped => F.pure(stopped.asLeft[A]))
      )
      .onCancel(failed(faults.cancelled).void)
      .flatMap {
        case Left(fault)         => failed(fault)
        case Right(Left(_))      => failed(faults.cancelled)
        case Right(Right(value)) => F.pure(value.some)
      }

  /** `forkReceipt` (`ReceiptTasks.hs:106-128` at ee9649b0): `action` as a receipt of the node, on a
    * fiber of its own that starts only once it is installed, so that a fast receipt cannot end
    * before it is. Called by a registered producer after the writer's acceptance; a closing scope
    * still takes it. A receipt that ends well leaves at once; one that fails records its fault, and
    * so does one cancelled but by the abort, as [[Faults.cancelled]]: the reference's child catches
    * every exception of its action, an asynchronous one included, and records it.
    */
  def forkReceipt(action: Handle[F, E] ?=> F[Unit]): F[Unit] =
    F.uncancelable(_ =>
      F.deferred[BigInt]
        .flatMap(started =>
          F.start(
            started.get.flatMap(id =>
              runReceipt(action)
                .flatMap(
                  _.fold[F[Unit]](
                    fault => shared.commit(state => quiet(recordFailureIn(state, fault), ())),
                    _ =>
                      shared.commit(state =>
                        val part = receipts.get(state)
                        quiet(put(state, part.copy(children = part.children - id)), ())
                      )
                  )
                )
            )
          ).flatMap(child =>
            shared
              .commit(state =>
                val part = receipts.get(state)
                quiet(
                  put(
                    state,
                    part.copy(
                      nextId = part.nextId + 1,
                      children = part.children.updated(part.nextId, child)
                    )
                  ),
                  part.nextId
                )
              )
              .flatMap(started.complete)
              .void
              .onError(_ => child.cancel)
          )
        )
    )

  /** A receipt's action on a fiber of its own, joined at once, and how it ended: its value, or its
    * fault, a defect, or its own cancellation as a fault. The receipt's cancellation, the abort's,
    * cancels the action and ends the receipt there.
    */
  private def runReceipt(action: Handle[F, E] ?=> F[Unit]): F[Either[E, Unit]] =
    F.uncancelable(poll =>
      F.start(Fibers.scoped[F, E, Unit](faults.defect)(action))
        .flatMap(running => poll(running.join).onCancel(running.cancel))
    ).flatMap(ended)

  /** How a fiber of the scope ended, as a value: what it gave, an exception it raised as a defect,
    * and its cancellation as [[Faults.cancelled]].
    */
  private def ended[A](outcome: Outcome[F, Throwable, Either[E, A]]): F[Either[E, A]] =
    outcome match
      case Outcome.Succeeded(result) => result
      case Outcome.Errored(cause)    => F.pure(faults.defect(cause).asLeft)
      case Outcome.Canceled()        => F.pure(faults.cancelled.asLeft)

  /** `withReceiptTasks` (`ReceiptTasks.hs:130-174` at ee9649b0): `action`, then the normal drain:
    * admission closes, the producers end and the receipts are joined. The first failure recorded,
    * while `action` runs or while the scope drains, ends both and is raised; a failure of `action`
    * itself, or its cancellation, aborts: the producers are stopped and the receipts cancelled.
    */
  def withReceiptTasks[A](action: F[A])(using Raise[F, E]): F[A] =
    F.uncancelable(poll =>
      val failure: F[E] =
        shared.await[E, E](state => receipts.get(state).failure.map(quiet(state, _)))(F.pure)
      val producersGone: F[List[Fiber[F, Throwable, Unit]]] =
        shared.await[List[Fiber[F, Throwable, Unit]], List[Fiber[F, Throwable, Unit]]](state =>
          val part = receipts.get(state)
          Option.when(part.producers.isEmpty)(quiet(state, part.children.values.toList))
        )(F.pure)
      // A receipt joined while the scope is live ends unless the abort cancels it; one that ended
      // otherwise fails the scope as the reference's supervisor would.
      val joined: F[Unit] =
        producersGone.flatMap(
          _.traverse_(
            _.join
              .map(_.map(_.asRight[E]))
              .flatMap(ended)
              .flatMap(
                _.fold(
                  fault => shared.commit(state => quiet(recordFailureIn(state, fault), ())),
                  _ => F.unit
                )
              )
          )
        ) >>
          shared.await[Unit, Unit](state =>
            val part = receipts.get(state)
            Option.when(part.failure.isEmpty)(
              quiet(put(state, part.copy(children = Map.empty)), ())
            )
          )(F.pure)
      val closed: F[Unit] =
        shared.commit(state =>
          val part = receipts.get(state)
          quiet(
            if part.phase == Phase.Open then put(state, part.copy(phase = Phase.Closing))
            else state,
            ()
          )
        )
      val supervised: F[Either[E, A]] =
        poll(F.race(failure, action)).flatMap {
          case Left(fault) => F.pure(fault.asLeft[A])
          case Right(result) =>
            closed >> poll(F.race(failure, joined)).map(_.as(result))
        }
      supervised
        .guaranteeCase {
          case Outcome.Succeeded(done) => done.flatMap(_.fold(_ => abort, _ => F.unit))
          case Outcome.Errored(_) | Outcome.Canceled() => abort
        }
        .flatMap(Fibers.land(_))
    )

  /** `abort`: admission closes, every producer is stopped at its next blocking wait and waited for,
    * and every receipt is cancelled and joined.
    */
  private def abort: F[Unit] =
    shared.commit(state =>
      val part = receipts.get(state)
      quiet(put(state, part.copy(phase = Phase.Aborting)), ())
    ) >>
      shared
        .await[List[Fiber[F, Throwable, Unit]], List[Fiber[F, Throwable, Unit]]](state =>
          val part = receipts.get(state)
          Option.when(part.producers.isEmpty)(quiet(state, part.children.values.toList))
        )(F.pure)
        .flatMap(_.traverse_(_.cancel)) >>
      shared.commit(state =>
        val part = receipts.get(state)
        quiet(put(state, part.copy(children = Map.empty)), ())
      )

object ReceiptTasks:
  /** Whether new producers are admitted (`closing` and `aborting`, `ReceiptTasks.hs:39-42` at
    * ee9649b0): open; closing, accepted writes still draining; or aborting, when the faults of
    * cancelled receipts are expected and not recorded.
    */
  enum Phase derives CanEqual:
    case Open, Closing, Aborting

  /** `ReceiptState` (`ReceiptTasks.hs:38-51` at ee9649b0): the phase; the next identity of a
    * producer or receipt, never sent; the running producers, which the abort's phase stops; each
    * installed receipt; and the first failure, kept until the scope ends.
    */
  final case class ReceiptState[F[_], E](
      phase: Phase,
      nextId: BigInt,
      producers: Set[BigInt],
      children: Map[BigInt, Fiber[F, Throwable, Unit]],
      failure: Option[E]
  )

  object ReceiptState:
    /** `newReceiptTasks` (`ReceiptTasks.hs:53-54` at ee9649b0). */
    def empty[F[_], E]: ReceiptState[F, E] =
      ReceiptState(Phase.Open, BigInt(0), Set.empty, Map.empty, None)

  /** The scope stopped a producer: its abort, which the reference delivers as `ThreadKilled` to the
    * producer's thread (`ReceiptTasks.hs:160-168` at ee9649b0).
    */
  case object Stopped

  /** A producer's blocking waits: what lets its caller's cancellation and the scope's abort into a
    * producer that runs masked, as a blocking STM transaction or call is interruptible under the
    * reference's `mask_`. Made only by [[ReceiptTasks.withReceiptSubmissionResult]], with its own
    * `poll`: a wait inside another `uncancelable` of the producer's lets in the abort, not the
    * cancellation.
    */
  final class Producer[F[_], S <: AnyRef] private[ReceiptTasks] (
      poll: Poll[F],
      shared: Shared[F, S],
      aborting: S => Boolean,
      cancelled: S => S
  )(using F: Temporal[F]):

    /** A blocking transaction over the shared state, as an STM transaction that retries: it waits
      * until `attempt` answers, which is committed and given to `answer` in the producer's mask; or
      * the caller's cancellation, or the abort's [[Stopped]], ends the wait first, with nothing
      * committed.
      */
    def await[A, B](attempt: S => Option[(S, A, Readiness.Notice)])(answer: A => F[B])(using
        Raise[F, Stopped.type]
    ): F[B] =
      shared.awaitWithin[Either[Stopped.type, A], B](poll)(state =>
        if aborting(state) then Some((state, Stopped.asLeft[A], Readiness.Notice.Quiet))
        else
          attempt(state).map((after, value, notice) => (after, value.asRight[Stopped.type], notice))
      )(_.fold(Raise[F, Stopped.type].raise, answer))

    /** A blocking call outside the shared state, such as the writer's admission, which must take
      * effect wholly or not at all when it is cancelled. It runs on a fiber of its own, and only
      * the wait for it is interruptible. The abort cancels it and raises [[Stopped]], unless it
      * ended first, whose result is kept for the next blocking wait to stop. The caller's
      * cancellation cancels it too; if it ended first, its result can no longer be handed on, as a
      * cancelled fiber does not go on: `undo` of the result then runs in one transaction with the
      * cancellation recorded as the scope's failure, as the transfer's handler would record it and
      * release the accepted write (`withReceiptTransfer`, `ReceiptTasks.hs:85-99` at ee9649b0). A
      * call that cancels itself is taken as stopped.
      */
    def interruptible[A](call: F[A])(undo: A => S => (S, Readiness.Notice))(using
        Raise[F, Stopped.type]
    ): F[A] =
      val stopped: F[Unit] =
        shared.await[Unit, Unit](state =>
          Option.when(aborting(state))((state, (), Readiness.Notice.Quiet))
        )(F.pure)
      def undone(running: Fiber[F, Throwable, A]): F[Unit] =
        running.cancel >> running.join.flatMap {
          case Outcome.Succeeded(result) =>
            result.flatMap(value =>
              shared.commit(state =>
                val (after, notice) = undo(value)(cancelled(state))
                (after, (), notice)
              )
            )
          case Outcome.Errored(_) | Outcome.Canceled() => F.unit
        }
      F.start(call)
        .flatMap(running =>
          poll(F.race(stopped, running.join)).onCancel(undone(running)).flatMap {
            case Left(()) =>
              running.cancel >> running.join
                .flatMap(ended(_, Raise[F, Stopped.type].raise(Stopped)))
            case Right(outcome) => ended(outcome, Raise[F, Stopped.type].raise(Stopped))
          }
        )

    /** A call's end: its value, its error as it came, or, cancelled, `cancelled`. */
    private def ended[A](outcome: Outcome[F, Throwable, A], cancelled: F[A]): F[A] =
      outcome.fold(cancelled, F.raiseError, identity)
