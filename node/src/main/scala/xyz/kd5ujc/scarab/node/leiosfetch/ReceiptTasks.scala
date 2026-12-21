// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Defer
import cats.effect.kernel.{Fiber, Outcome, Poll, Temporal}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import monocle.Lens
import xyz.kd5ujc.scarab.network.Fibers

import ReceiptTasks.{Phase, Producer, Producing, ReceiptState, Stopped}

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
  * A producer runs as the reference's runs under `mask_`, on a fiber of its own that nothing
  * cancels: its caller's cancellation, heard where the caller's `poll` lets it in, and the scope's
  * abort are each delivered as a stop, [[ReceiptTasks.Stopped]], which the producer meets only at
  * the waits it marks as blocking through its [[ReceiptTasks.Producer]], as a `throwTo` to a thread
  * under `mask_` lands only at a blocking STM transaction or call. Until then it is pending: a call
  * that has returned keeps its result and the producer goes on, so the writer's acceptance and the
  * transfer to a receipt owner cannot be parted.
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

  /** Whether producer `id` was stopped, by its caller's cancellation or by the abort. */
  private def stoppedIn(id: BigInt)(state: S): Boolean =
    receipts.get(state).producers.get(id).contains(Producing.Stopped)

  /** `abort` 's first transaction (`ReceiptTasks.hs:161-164` at ee9649b0): admission closes, the
    * scope aborts, and every producer is stopped, as the reference throws `ThreadKilled` to each.
    */
  private def abortingIn(state: S): S =
    val part = receipts.get(state)
    put(
      state,
      part.copy(
        phase = Phase.Aborting,
        producers = part.producers.view.mapValues(_ => Producing.Stopped).toMap
      )
    )

  /** The caller of producer `id` was cancelled: a `throwTo` of `ThreadKilled` to it. */
  private def stopIn(id: BigInt)(state: S): S = producingIn(id, Producing.Stopped)(state)

  /** Producer `id` met its stop, which is delivered once, as a `throwTo` is. */
  private def metIn(id: BigInt)(state: S): S = producingIn(id, Producing.Running)(state)

  private def producingIn(id: BigInt, producing: Producing)(state: S): S =
    val part = receipts.get(state)
    if part.producers.get(id).exists(_ != producing) then
      put(state, part.copy(producers = part.producers.updated(id, producing)))
    else state

  /** `recordFailure` (`ReceiptTasks.hs:101-104` at ee9649b0) as part of a transaction: the first
    * failure closes admission; one recorded while aborting, or after another, is dropped.
    */
  def recordFailureIn(state: S, fault: E): S =
    val part = receipts.get(state)
    if part.phase == Phase.Aborting || part.failure.isDefined then state
    else put(state, part.copy(phase = Phase.Closing, failure = Some(fault)))

  /** `withReceiptSubmission` (`ReceiptTasks.hs:59-63` at ee9649b0). */
  def withReceiptSubmission(poll: Poll[F])(action: Producer[F, S] ?=> F[Unit])(using
      Raise[F, Stopped.type]
  ): F[Unit] =
    withReceiptSubmissionResult(poll)(action).void

  /** `withReceiptSubmissionResult` (`ReceiptTasks.hs:65-83` at ee9649b0): `action` as a producer,
    * registered in the transaction that checks admission is open, and unregistered once it ends;
    * `None` if admission is closed.
    *
    * The caller is masked and gives its `poll`, which says where its cancellation may land: only
    * while it waits for the producer, as only a blocking wait is interruptible under the
    * reference's `mask_`; a caller that is not masked takes one with `uncancelable`. `action` runs
    * on a fiber of its own, which nothing cancels. The caller's cancellation stops it, and the
    * caller waits for it to end: the producer meets the stop at its next blocking wait, as
    * [[Stopped]], or ends first. So does the abort's stop, whatever the caller's mask. A stop that
    * ends the producer reaches the caller through its `Raise`, once the producer is unregistered. A
    * `poll` that lets nothing in, of a caller inside a further `uncancelable`, is the reference's
    * `uninterruptibleMask`: the caller's cancellation is not heard, and only the abort stops its
    * producer.
    */
  def withReceiptSubmissionResult[A](poll: Poll[F])(action: Producer[F, S] ?=> F[A])(using
      Raise[F, Stopped.type]
  ): F[Option[A]] =
    shared
      .commit(state =>
        val part = receipts.get(state)
        if part.phase != Phase.Open then quiet(state, none[BigInt])
        else
          quiet(
            put(
              state,
              part.copy(
                nextId = part.nextId + 1,
                producers = part.producers.updated(part.nextId, Producing.Running)
              )
            ),
            part.nextId.some
          )
      )
      .flatMap(
        _.traverse(id =>
          F.start(
            F.unit
              .flatMap(_ => action(using Producer(shared, stoppedIn(id), metIn(id))))
              .guarantee(
                shared.commit(state =>
                  val part = receipts.get(state)
                  quiet(put(state, part.copy(producers = part.producers - id)), ())
                )
              )
          ).flatMap(producer =>
            poll(producer.join)
              .onCancel(shared.commit(state => quiet(stopIn(id)(state), ())) >> producer.join.void)
              .flatMap(_.fold(Raise[F, Stopped.type].raise(Stopped), F.raiseError, identity))
          )
        )
      )

  /** `withReceiptTransfer` (`ReceiptTasks.hs:85-99` at ee9649b0): `transfer` installs the accepted
    * write's receipt owner and returns, in the producer's mask. If it fails first, its fault is
    * recorded and the exact accepted claim released by `abandonAccepted`, in one transaction, and
    * `None` says the fatal teardown owns the write. So is it if a blocking wait of `transfer` is
    * where a stop reaches it, as the reference catches `ThreadKilled` there: the abort's is dropped
    * as the scope aborts, and the caller's cancellation is recorded as [[Faults.cancelled]]. Only a
    * producer transfers. A transfer that cancels itself is recorded as cancelled too.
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
      F.start(action)
        .flatMap(running =>
          val supervised: F[Either[E, A]] =
            poll(F.race(failure, running.join.flatMap(_.embed(poll(F.canceled) >> F.never))))
              .flatMap {
                case Left(fault) => F.pure(fault.asLeft[A])
                case Right(result) =>
                  closed >> poll(F.race(failure, joined)).map(_.as(result))
              }
          // The action's own handlers run first, as the reference's `onException abort` follows
          // the action's: a producer it runs hears the cancellation through its caller's `poll`.
          val aborted: F[Unit] = running.cancel >> abort
          supervised
            .guaranteeCase {
              case Outcome.Succeeded(done) => done.flatMap(_.fold(_ => aborted, _ => F.unit))
              case Outcome.Errored(_) | Outcome.Canceled() => aborted
            }
            .flatMap(Fibers.land(_))
        )
    )

  /** `abort` (`ReceiptTasks.hs:160-174` at ee9649b0): admission closes and every producer is
    * stopped, in one step before anything waits; then the producers, which meet their stop at their
    * next blocking wait, are waited for, and every receipt is cancelled and joined.
    */
  private def abort: F[Unit] =
    shared.commit(state => quiet(abortingIn(state), ())) >>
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
    * producer or receipt, never sent; the running producers, each running or stopped; each
    * installed receipt; and the first failure, kept until the scope ends.
    */
  final case class ReceiptState[F[_], E](
      phase: Phase,
      nextId: BigInt,
      producers: Map[BigInt, Producing],
      children: Map[BigInt, Fiber[F, Throwable, Unit]],
      failure: Option[E]
  )

  object ReceiptState:
    /** `newReceiptTasks` (`ReceiptTasks.hs:53-54` at ee9649b0). */
    def empty[F[_], E]: ReceiptState[F, E] =
      ReceiptState(Phase.Open, BigInt(0), Map.empty, Map.empty, None)

  /** Whether a producer was told to stop: the reference's `ThreadId`, the target of a `throwTo`, as
    * the state that `throwTo` leaves for the producer's next blocking wait.
    */
  enum Producing derives CanEqual:
    case Running, Stopped

  /** A producer was stopped at a blocking wait: by the scope's abort, or by its caller's
    * cancellation, each a `ThreadKilled` to the producer's thread in the reference
    * (`ReceiptTasks.hs:160-168` at ee9649b0).
    */
  case object Stopped

  /** A producer's blocking waits: the only points where a stop reaches it, as a `throwTo` lands at
    * a blocking STM transaction or call of a thread under `mask_`. A stop is met once: a producer
    * that handles its [[Stopped]] goes on, and its later waits block, as a thread that caught
    * `ThreadKilled` goes on. Made only by [[ReceiptTasks.withReceiptSubmissionResult]].
    */
  final class Producer[F[_], S <: AnyRef] private[ReceiptTasks] (
      shared: Shared[F, S],
      stopped: S => Boolean,
      met: S => S
  )(using F: Temporal[F]):

    /** A blocking transaction over the shared state, as an STM transaction that retries: it waits
      * until `attempt` answers, which is committed and given to `answer`; or a stop, met in the
      * same step, ends the wait first with [[Stopped]], nothing committed.
      */
    def await[A, B](attempt: S => Option[(S, A, Readiness.Notice)])(answer: A => F[B])(using
        Raise[F, Stopped.type]
    ): F[B] =
      shared.await[Either[Stopped.type, A], B](state =>
        if stopped(state) then Some((met(state), Stopped.asLeft[A], Readiness.Notice.Quiet))
        else
          attempt(state).map((after, value, notice) => (after, value.asRight[Stopped.type], notice))
      )(_.fold(Raise[F, Stopped.type].raise, answer))

    /** A blocking call outside the shared state, such as the writer's admission, which must take
      * effect wholly or not at all when it is cancelled. A stop cancels it and raises [[Stopped]],
      * unless it ended first: a call that has returned keeps its result, and the stop stays pending
      * for the next blocking wait. A call that cancels itself is taken as stopped.
      */
    def interruptible[A](call: F[A])(using Raise[F, Stopped.type]): F[A] =
      val stop: F[Unit] =
        shared.await[Unit, Unit](state =>
          Option.when(stopped(state))((state, (), Readiness.Notice.Quiet))
        )(F.pure)
      F.racePair(stop, call).flatMap {
        case Left((_, running)) =>
          running.cancel >> running.join.flatMap {
            case Outcome.Canceled() =>
              shared.commit(state => (met(state), (), Readiness.Notice.Quiet)) >>
                Raise[F, Stopped.type].raise(Stopped)
            case ended => ended.embed(Raise[F, Stopped.type].raise(Stopped))
          }
        case Right((waiting, outcome)) =>
          waiting.cancel >> ended(outcome, Raise[F, Stopped.type].raise(Stopped))
      }

    /** A call's end: its value, its error as it came, or, cancelled, `cancelled`. */
    private def ended[A](outcome: Outcome[F, Throwable, A], cancelled: F[A]): F[A] =
      outcome.fold(cancelled, F.raiseError, identity)
