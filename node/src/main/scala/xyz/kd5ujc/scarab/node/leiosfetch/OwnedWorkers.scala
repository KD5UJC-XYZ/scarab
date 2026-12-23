// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.Defer
import cats.effect.kernel.{Outcome, Temporal}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import monocle.Lens
import scala.util.NotGiven
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  OwnedWork,
  QueuedWithoutOwner,
  Ticket,
  WorkAdmission,
  WorkClosed
}
import xyz.kd5ujc.scarab.network.Fibers

/** A queue of work the node owns, held in the state the fetch shares, and the workers that run it
  * (`OwnedWork`, ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/OwnedWork.hs`).
  *
  * The queue is the part of `S` that `work` focuses on, so that its admission composes with the
  * rest of that state in one transaction, as the reference composes `submitWork` with the runtime's
  * facts in one `atomically`. The `…In` forms are those parts of a transaction; the others run one
  * each. `closing` is whether the node closes (`externallyClosing`), read from the same state.
  *
  * The transactions a caller can block in are values, [[submission]], [[capacity]] and
  * [[admitted]], as the reference's are `STM`: a caller that is not masked waits with [[submit]],
  * [[awaitCapacity]] and [[awaitAdmission]], and a [[Masked]] region runs the same transaction with
  * [[Masked.atomically]], where a stop reaches it.
  */
final class OwnedWorkers[F[_], S <: AnyRef, K, V](
    shared: Shared[F, S],
    work: Lens[S, OwnedWork[K, V]],
    closing: S => Boolean
)(using F: Temporal[F]):

  /** Suspends a program built from the scope's effects, for [[Fibers.scoped]]. */
  private given Defer[F] with
    def defer[X](fa: => F[X]): F[X] = F.unit.flatMap(_ => fa)

  private def put(state: S, queue: OwnedWork[K, V]): S =
    if queue eq work.get(state) then state else work.replace(queue)(state)

  /** `submitWork` as part of a transaction: the state with the entry admitted, or `None` while the
    * queue is full, for the transaction to wait for a change.
    */
  def submitIn(
      state: S,
      key: K,
      payload: V
  ): Either[WorkClosed.type, Option[(S, WorkAdmission[K])]] =
    work
      .get(state)
      .submit(key, payload, closing(state))
      .map(_.map((queue, admission) => (put(state, queue), admission)))

  /** `canSubmitWork` as part of a transaction. */
  def canSubmitIn(state: S, key: K): Either[WorkClosed.type, Boolean] =
    work.get(state).canSubmit(key, closing(state))

  /** `pruneCompleted` as part of a transaction. */
  def pruneIn(state: S, keep: K => Boolean): S = put(state, work.get(state).pruneCompleted(keep))

  /** `submitWork`: the admission, waiting while the queue is full. */
  def submission(
      key: K,
      payload: V
  ): Shared.Transaction[S, Either[WorkClosed.type, WorkAdmission[K]]] =
    state =>
      submitIn(state, key, payload) match
        case Left(closed) => Some((state, closed.asLeft, Readiness.Notice.Quiet))
        case Right(None)  => None
        case Right(Some((after, admission))) =>
          Some((after, admission.asRight, Readiness.Notice.Quiet))

  /** `atomically (submitWork …)`. */
  def submit(key: K, payload: V)(using
      Raise[F, WorkClosed.type],
      NotGiven[Masked[F]]
  ): F[WorkAdmission[K]] =
    shared.await(submission(key, payload))(Fibers.land(_))

  /** `atomically (canSubmitWork …)`. */
  def canSubmit(key: K)(using Raise[F, WorkClosed.type]): F[Boolean] =
    shared.get.flatMap(state =>
      canSubmitIn(state, key).fold(Raise[F, WorkClosed.type].raise, F.pure)
    )

  /** `canSubmitWork … >>= check`: waits until a new entry for the key would be admitted. */
  def capacity(key: K): Shared.Transaction[S, Either[WorkClosed.type, Unit]] =
    state => ready(state, canSubmitIn(state, key))

  /** `atomically (canSubmitWork … >>= check)`. */
  def awaitCapacity(key: K)(using Raise[F, WorkClosed.type], NotGiven[Masked[F]]): F[Unit] =
    shared.await(capacity(key))(Fibers.land(_))

  /** `awaitAdmission`: waits until the admitted entry's first phase has ended, and is refused if
    * the queue fails first.
    */
  def admitted(
      admission: WorkAdmission[K]
  ): Shared.Transaction[S, Either[WorkClosed.type, Unit]] =
    state => ready(state, work.get(state).answered(admission))

  /** `atomically (awaitAdmission …)`. */
  def awaitAdmission(
      admission: WorkAdmission[K]
  )(using Raise[F, WorkClosed.type], NotGiven[Masked[F]]): F[Unit] =
    shared.await(admitted(admission))(Fibers.land(_))

  /** `check` of what was read of the state, which it leaves. */
  private def ready(
      state: S,
      read: Either[WorkClosed.type, Boolean]
  ): Option[(S, Either[WorkClosed.type, Unit], Readiness.Notice)] =
    read
      .traverse(Option.when(_)(()))
      .map(result => (state, result, Readiness.Notice.Quiet))

  /** `atomically (pruneCompleted …)`. */
  def pruneCompleted(keep: K => Boolean): F[Unit] =
    shared.commit(state => (pruneIn(state, keep), (), Readiness.Notice.Quiet))

  /** `withOwnedWork` (`OwnedWork.hs:125-138` at ee9649b0): one worker, and nothing to abandon. */
  def withOwnedWork[E, A](faults: Faults[E])(
      process: (K, V) => Handle[F, E] ?=> F[F[Boolean]]
  )(action: F[A])(using Raise[F, E]): F[A] =
    withOwnedWorkN(
      OwnedWorkers.Workers.One,
      faults,
      (_, _) => state => (state, Readiness.Notice.Quiet)
    )(
      process
    )(action)

  /** `withOwnedWorkN` (`OwnedWork.hs:140-210` at ee9649b0): `workers` workers run the queue while
    * `action` runs, then the queue drains: it admits nothing new and its admitted entries settle.
    *
    * Each worker takes an entry, runs `process` on it to its first phase, answers the entry's
    * waiters, runs the settlement `process` returned, and lets the entry go, its key remembered as
    * done if the settlement confirmed it. A worker that fails marks the queue failed and ends with
    * its fault as a value; the first fault cancels the other workers and `action`, aborts the queue
    * and is raised here. An abort, on a fault or when `action` fails or is cancelled, abandons
    * every entry, queued or running, through `abandon` in the same transaction as it empties the
    * queue.
    *
    * The workers start cancelable whatever the caller's mask, as the reference unmasks them.
    */
  def withOwnedWorkN[E, A](
      workers: OwnedWorkers.Workers,
      faults: Faults[E],
      abandon: (K, V) => S => (S, Readiness.Notice)
  )(process: (K, V) => Handle[F, E] ?=> F[F[Boolean]])(action: F[A])(using Raise[F, E]): F[A] =
    F.uncancelable(poll =>
      F.start(Fibers.failFast(List.fill(workers.count)(worker(faults, process))))
        .flatMap(group =>
          // The group ends only with a worker's fault; a group that ends otherwise while the scope
          // is live is a fault too, as an exception the reference's link would carry.
          val failure: F[E] = group.join.flatMap {
            case Outcome.Succeeded(ended) => ended.flatMap(_.fold(F.pure, _ => F.never))
            case Outcome.Errored(cause)   => F.pure(faults.defect(cause))
            case Outcome.Canceled()       => F.pure(faults.cancelled)
          }
          val drained: F[Unit] =
            shared.await[Unit, Unit](state =>
              Option.when(work.get(state).drained)((state, (), Readiness.Notice.Quiet))
            )(F.pure)
          val stopping: F[Unit] =
            shared
              .commit(state => (put(state, work.get(state).draining), (), Readiness.Notice.Quiet))
          val supervised: F[Either[E, A]] =
            poll(F.race(failure, action)).flatMap {
              case Left(fault) => F.pure(fault.asLeft[A])
              case Right(result) =>
                stopping >> poll(F.race(failure, drained)).map(_.as(result))
            }
          supervised
            .guaranteeCase {
              case Outcome.Succeeded(done) => done.flatMap(_.fold(_ => abort(abandon), _ => F.unit))
              case Outcome.Errored(_) | Outcome.Canceled() => abort(abandon)
            }
            .guarantee(group.cancel)
            .flatMap(Fibers.land(_))
        )
    )

  /** One worker: entries one after another, until one fails. A queued key with no queued entry ends
    * it with [[Faults.ownerless]], as the reference's worker dies of its `error`, the queue not
    * marked failed by it (`OwnedWork.hs:173-181` at ee9649b0).
    */
  private def worker[E](
      faults: Faults[E],
      process: (K, V) => Handle[F, E] ?=> F[F[Boolean]]
  ): F[Either[E, Unit]] =
    val next: F[Either[E, Unit]] =
      shared
        .await[Either[E, (K, V, Ticket)], Either[E, (K, V, Ticket)]](state =>
          work.get(state).take match
            case Left(QueuedWithoutOwner) =>
              Some((state, faults.ownerless.asLeft, Readiness.Notice.Quiet))
            case Right(taken) =>
              taken
                .map((queue, entry) => (put(state, queue), entry.asRight, Readiness.Notice.Quiet))
        )(F.pure)
        .flatMap(
          _.fold(
            fault => F.pure(fault.asLeft[Unit]),
            (key, payload, ticket) => run(faults, process)(key, payload, ticket)
          )
        )
    next.iterateWhile(_.isRight)

  /** One entry: its first phase, its waiters answered, its settlement, and the entry let go; or the
    * queue failed with its fault (`OwnedWork.hs:182-198` at ee9649b0). The entry runs on a fiber of
    * its own, joined at once, so that its cancellation while the scope is live is read as a fault,
    * [[Faults.cancelled]], as the reference's worker catches the asynchronous exception that
    * interrupted it; the worker's own cancellation, by the scope's abort, cancels the entry with
    * it.
    */
  private def run[E](
      faults: Faults[E],
      process: (K, V) => Handle[F, E] ?=> F[F[Boolean]]
  )(key: K, payload: V, ticket: Ticket): F[Either[E, Unit]] =
    F.uncancelable(poll =>
      F.start(entry(faults, process)(key, payload, ticket))
        .flatMap(running => poll(running.join).onCancel(running.cancel))
    ).flatMap {
      case Outcome.Succeeded(ended) => ended
      case Outcome.Errored(cause)   => F.pure(faults.defect(cause).asLeft[Unit])
      case Outcome.Canceled()       => F.pure(faults.cancelled.asLeft[Unit])
    }.flatTap(
      _.fold(
        _ =>
          shared
            .commit(state => (put(state, work.get(state).failed), (), Readiness.Notice.Quiet)),
        _ => F.unit
      )
    )

  /** The entry's first phase, its waiters answered, its settlement, and the entry let go. */
  private def entry[E](
      faults: Faults[E],
      process: (K, V) => Handle[F, E] ?=> F[F[Boolean]]
  )(key: K, payload: V, ticket: Ticket): F[Either[E, Unit]] =
    Fibers
      .scoped[F, E, Unit](faults.defect)(
        process(key, payload).flatMap(settle =>
          shared.commit(state =>
            (put(state, work.get(state).accepted(key, ticket)), (), Readiness.Notice.Quiet)
          ) >> settle.flatMap(confirmed =>
            shared.commit(state =>
              (
                put(state, work.get(state).settled(key, ticket, confirmed)),
                (),
                Readiness.Notice.Quiet
              )
            )
          )
        )
      )

  /** `abort`: the queue emptied and failed, each entry abandoned, in one transaction. */
  private def abort(abandon: (K, V) => S => (S, Readiness.Notice)): F[Unit] =
    shared.commit(state =>
      val (queue, abandoned) = work.get(state).aborted
      val (after, notice) = abandoned.foldLeft((put(state, queue), Readiness.Notice.Quiet)) {
        case ((acc, told), (key, payload)) =>
          val (next, notice) = abandon(key, payload)(acc)
          (next, told |+| notice)
      }
      (after, (), notice)
    )

object OwnedWorkers:
  /** How many workers run a queue: at least one (`withOwnedWorkN`, `OwnedWork.hs:156` at ee9649b0,
    * which calls `error` otherwise).
    */
  opaque type Workers = Int

  object Workers:
    def from(count: Int): Option[Workers] = Option.when(count > 0)(count)
    val One: Workers = 1

    /** The body workers (`withBodyWorkers`, `Client/Replies.hs:629-633` at ee9649b0). */
    val Bodies: Workers = 2

    extension (workers: Workers) def count: Int = workers
