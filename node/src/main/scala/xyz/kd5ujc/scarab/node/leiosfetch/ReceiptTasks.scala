// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Defer
import cats.effect.kernel.{Fiber, Outcome, Temporal}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.network.Fibers

import ReceiptTasks.{Phase, Producer, ReceiptState}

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
  * A producer is a [[Masked]] region, as the reference's runs under `mask_`, registered with this
  * scope: the scope's abort reaches it at its blocking waits, as its caller's cancellation does, so
  * the writer's acceptance and the transfer to a receipt owner cannot be parted.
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

  /** `recordFailure` (`ReceiptTasks.hs:101-104` at ee9649b0) as part of a transaction: the first
    * failure closes admission; one recorded while aborting, or after another, is dropped.
    */
  def recordFailureIn(state: S, fault: E): S =
    val part = receipts.get(state)
    if part.phase == Phase.Aborting || part.failure.isDefined then state
    else put(state, part.copy(phase = Phase.Closing, failure = Some(fault)))

  /** [[recordFailureIn]] as a transaction of its own. */
  def recordFailure(fault: E): F[Unit] =
    shared.commit(state => quiet(recordFailureIn(state, fault), ()))

  /** `withReceiptSubmission` (`ReceiptTasks.hs:59-63` at ee9649b0). */
  def withReceiptSubmission(action: Producer[F] ?=> F[Unit])(using Masked[F]): F[Unit] =
    withReceiptSubmissionResult(action).void

  /** `withReceiptSubmissionResult` (`ReceiptTasks.hs:65-83` at ee9649b0): `action` as a producer,
    * registered in the transaction that checks admission is open, and unregistered once it ends;
    * `None` if admission is closed.
    *
    * It runs in the caller's region, so that its result is the region's whatever has stopped it:
    * the handler decides from it who owns the assignment (`Client/Replies.hs:981-998`). The region
    * is registered as the reference registers its thread, so the scope's abort stops whichever wait
    * it blocks in.
    */
  def withReceiptSubmissionResult[A](action: Producer[F] ?=> F[A])(using
      region: Masked[F]
  ): F[Option[A]] =
    F.bracket(
      shared.commit(state =>
        val part = receipts.get(state)
        if part.phase != Phase.Open then quiet(state, none[BigInt])
        else
          quiet(
            put(
              state,
              part.copy(
                nextId = part.nextId + 1,
                producers = part.producers.updated(part.nextId, region)
              )
            ),
            part.nextId.some
          )
      )
    )(_.traverse(_ => action(using ReceiptTasks.producer(region))))(
      _.traverse_(id =>
        shared.commit(state =>
          val part = receipts.get(state)
          quiet(put(state, part.copy(producers = part.producers - id)), ())
        )
      )
    )

  /** `withReceiptTransfer` (`ReceiptTasks.hs:85-99` at ee9649b0): `transfer` installs the accepted
    * write's receipt owner and returns. If it fails first, its fault is recorded and the exact
    * accepted claim released by `abandonAccepted`, in one transaction, and `None` says the fatal
    * teardown owns the write. So is it if a blocking wait of `transfer` is where a stop reaches it,
    * as the reference catches `ThreadKilled` there: recorded as [[Faults.cancelled]], and dropped
    * if the scope aborts. Only a producer transfers.
    */
  def withReceiptTransfer[A](abandonAccepted: S => (S, Readiness.Notice))(
      transfer: Handle[F, E] ?=> F[A]
  )(using producer: Producer[F]): F[Option[A]] =
    F.uncancelable(_ =>
      Fibers
        .scoped[F, E, A](faults.defect)(
          producer.transferring(transfer)(Raise[F, E].raise(faults.cancelled))
        )
        .flatMap(
          _.fold(
            fault =>
              shared.commit(state =>
                val (after, notice) = abandonAccepted(recordFailureIn(state, fault))
                (after, none[A], notice)
              ),
            value => F.pure(value.some)
          )
        )
    )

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
      // the action's failure is its fiber's value: raised there, it would escape to the runtime where
      // the action fails before anyone joins it (FIB-1)
      F.start(action.attempt)
        .flatMap(running =>
          val supervised: F[Either[E, A]] =
            poll(F.race(failure, running.join.flatMap(_.embed(poll(F.canceled) >> F.never))))
              .flatMap {
                case Left(fault)        => F.pure(fault.asLeft[A])
                case Right(Left(cause)) => F.raiseError(cause)
                case Right(Right(result)) =>
                  closed >> poll(F.race(failure, joined)).map(_.as(result))
              }
          // The action's own handlers run first, as the reference's `onException abort` follows
          // the action's: a region it runs is stopped by the cancellation.
          val aborted: F[Unit] = running.cancel >> abort
          supervised
            .guaranteeCase {
              case Outcome.Succeeded(done) => done.flatMap(_.fold(_ => aborted, _ => F.unit))
              case Outcome.Errored(_) | Outcome.Canceled() => aborted
            }
            .flatMap(Fibers.land(_))
        )
    )

  /** `abort` (`ReceiptTasks.hs:160-174` at ee9649b0): admission closes and the scope aborts, in one
    * step; every producer is stopped at its next blocking wait and waited for, and every receipt is
    * cancelled and joined.
    */
  private def abort: F[Unit] =
    shared
      .commit(state =>
        val part = receipts.get(state)
        quiet(put(state, part.copy(phase = Phase.Aborting)), part.producers.values.toList)
      )
      .flatMap(_.traverse_(_.abort)) >>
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
    * producer or receipt, never sent; the regions of the running producers, for the abort to stop;
    * each installed receipt; and the first failure, kept until the scope ends.
    */
  final case class ReceiptState[F[_], E](
      phase: Phase,
      nextId: BigInt,
      producers: Map[BigInt, Masked[F]],
      children: Map[BigInt, Fiber[F, Throwable, Unit]],
      failure: Option[E]
  )

  object ReceiptState:
    /** `newReceiptTasks` (`ReceiptTasks.hs:53-54` at ee9649b0). */
    def empty[F[_], E]: ReceiptState[F, E] =
      ReceiptState(Phase.Open, BigInt(0), Map.empty, Map.empty, None)

  /** A region registered with the scope ([[ReceiptTasks.withReceiptSubmissionResult]]): a
    * [[Masked]] whose blocking waits the scope's abort stops too.
    */
  opaque type Producer[F[_]] <: Masked[F] = Masked[F]

  private def producer[F[_]](region: Masked[F]): Producer[F] = region
