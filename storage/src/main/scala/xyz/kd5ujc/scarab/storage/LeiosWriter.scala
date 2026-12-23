// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Concurrent, Deferred, Poll, Ref}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.Queue

/** The one writer of a Leios store and its bounded queue (`WriteQueue`, `submitJob` and
  * `startWriter`, `Storage/LeiosDB/Impl/SQLite/WriteQueue.hs:94-155` and `Impl/SQLite.hs:237-351`
  * at ouroboros-consensus ee9649b0). A fiber serves the jobs one at a time, in the order they were
  * accepted. A job is accepted once it is in the queue, which holds `depth` of them besides the one
  * being served: its slot is free again as the writer takes it, not when its write lands. While the
  * queue is full a submission waits, in turn; that is the backpressure.
  *
  * Any failure of a job stops the writer: a failed write is not survivable. The job's own promise
  * gives the failure; every other job in the queue, every submission that waits and every later one
  * is answered [[LeiosStoreError.WriterStopped]], and [[failure]] completes, whether or not anyone
  * waits for the job. After [[shutdown]] they are answered [[LeiosStoreError.Closed]].
  *
  * The queue, the submissions that wait and the seal are one state, changed in one step each, as
  * the reference checks its seal and queues in one transaction: no job is queued behind the seal
  * and none is left without an answer. A submission is canceled only while it waits. The writer
  * asks a job that had to wait whether its submitter took the slot it was given
  * ([[LeiosWriter.Entry]]), so that a canceled submission is never written, and one that is written
  * always returned its promise.
  *
  * The jobs run in an error scope of their own on the writer's fiber, and what they give reaches
  * the submitter as a value (ADR 0017). The fiber cannot be canceled: only a failure or
  * [[shutdown]] ends it.
  */
private[storage] final class LeiosWriter[F[_]] private (
    state: Ref[F, LeiosWriter.State[F]],
    failed: Deferred[F, LeiosStoreError],
    ended: Deferred[F, Unit],
    depth: Int
)(using F: Concurrent[F]):
  import LeiosWriter.*

  /** Hand `work` to the writer, waiting while the queue is full; only that wait is cancelable,
    * through `poll`, the caller's own. An accepted job is served whatever becomes of the submitter.
    */
  def submit[A](poll: Poll[F])(work: Raise[F, LeiosStoreError] ?=> F[A])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosPromise[F, A]] =
    writing(work).flatMap(job =>
      accepted(job, poll).flatMap(_.fold(_.raise[F, Unit], F.pure)).as(LeiosPromise(job.answer.get))
    )

  /** [[submit]] if it would not wait, and otherwise nothing: the job is not queued. */
  def trySubmit[A](work: Raise[F, LeiosStoreError] ?=> F[A])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosSubmission[F, A]] =
    writing(work).flatMap(job =>
      state
        .flatModify(
          offered[LeiosSubmission[F, A]](job, _)((full, _) =>
            full -> F.pure(LeiosSubmission.Full().asRight)
          )(LeiosSubmission.Accepted(LeiosPromise(job.answer.get)))
        )
        .flatMap(_.fold(_.raise[F, LeiosSubmission[F, A]], F.pure))
    )

  /** [[submit]], then what the job gave; the job is served also if this is canceled meanwhile. */
  def awaited[A](work: Raise[F, LeiosStoreError] ?=> F[A])(using Raise[F, LeiosStoreError]): F[A] =
    F.uncancelable(poll => submit(poll)(work).flatMap(promise => poll(promise.await)))

  /** Completes with the failure that stopped the writer; never if none does. */
  def failure: F[LeiosStoreError] = failed.get

  /** Stop the writer once it has served every job accepted before, and wait for its end; nothing to
    * do if a failure stopped it (`close`, `Impl/SQLite.hs:161-173` at ouroboros-consensus
    * ee9649b0).
    */
  def shutdown: F[Unit] =
    F.uncancelable(poll => accepted(Job.Stop(), poll)) *> ended.get

  private def writing[A](work: Raise[F, LeiosStoreError] ?=> F[A]): F[Job.Write[F, A]] =
    F.deferred[Either[LeiosStoreError, A]].map(Job.Write(scoped(work), _))

  /** `work` in an error scope of its own, an exception that is not ours being the store's too. */
  private def scoped[A](
      work: Raise[F, LeiosStoreError] ?=> F[A]
  ): F[Either[LeiosStoreError, A]] =
    F.unit
      .flatMap(_ =>
        Handle
          .allow[LeiosStoreError](work.map(_.asRight[LeiosStoreError]))
          .rescue(e => F.pure(e.asLeft[A]))
      )
      .handleError(LeiosStoreError.Io(_).asLeft[A])

  /** The step of offering `job` to the queue: `taken` where it is accepted, `full` where there is
    * no room, and the seal's cause.
    */
  private def offered[A](job: Job[F], from: State[F])(
      full: (State.Open[F], Queue[Parked[F]]) => (State[F], F[Either[LeiosStoreError, A]])
  )(taken: A): (State[F], F[Either[LeiosStoreError, A]]) =
    from match
      case State.Idle(next) =>
        State.Open(Queue.empty, Queue.empty) ->
          next.complete(Entry(job, F.pure(Claim.Taken))).as(taken.asRight)
      case State.Open(jobs, parked) if jobs.sizeIs < depth =>
        State.Open(jobs :+ Entry(job, F.pure(Claim.Taken)), parked) -> F.pure(taken.asRight)
      case open @ State.Open(_, parked)   => full(open, parked)
      case sealedBy @ State.Sealed(cause) => sealedBy -> F.pure(cause.asLeft)

  /** `job` in the queue, waited for through `poll`; or why the writer takes none. */
  private def accepted(job: Job[F], poll: Poll[F]): F[Either[LeiosStoreError, Unit]] =
    (F.deferred[Either[LeiosStoreError, Unit]], F.deferred[Claim]).flatMapN { (admitted, claim) =>
      val waiting = Parked(Entry(job, claim.get), admitted)
      // no region of its own (`flatModify`), in which the caller's `poll` would do nothing
      state
        .modify(
          offered(job, _)((open, parked) =>
            open.copy(parked = parked :+ waiting) ->
              // the claim is made where the submission can no longer be canceled
              (poll(admitted.get).onCancel(
                claim.complete(Claim.Abandoned) *> withdrawn(waiting)
              ) <* claim.complete(Claim.Taken))
          )(())
        )
        .flatten
    }

  /** Take back a submission that was canceled, with the slot it may have been given since. */
  private def withdrawn(waiting: Parked[F]): F[Unit] =
    state.flatModify {
      case State.Open(jobs, parked) =>
        filled(jobs.filterNot(_ eq waiting.entry), parked.filterNot(_ eq waiting))
      case other => other -> F.unit
    }

  /** The queue with the submissions that wait let in, oldest first, as far as there is room. */
  private def filled(jobs: Queue[Entry[F]], parked: Queue[Parked[F]]): (State[F], F[Unit]) =
    val (let, left) = parked.splitAt(depth - jobs.size)
    State.Open(jobs ++ let.map(_.entry), left) -> let.traverse_(_.admitted.complete(().asRight))

  /** The next job, waited for; its slot is free. None once the writer is sealed. */
  private def next: F[Option[Entry[F]]] =
    F.deferred[Entry[F]]
      .flatMap(arrived =>
        state.flatModify {
          case State.Open(jobs, parked) =>
            jobs.dequeueOption.fold[(State[F], F[Option[Entry[F]]])](
              State.Idle(arrived) -> arrived.get.map(_.some)
            )((entry, rest) => filled(rest, parked).map(_.as(entry.some)))
          case idle @ State.Idle(waiting) => idle -> waiting.get.map(_.some)
          case s: State.Sealed[F]         => s -> F.pure(None)
        }
      )

  /** Serve jobs until one fails or asks to stop. */
  private def serve: F[Unit] =
    F.tailRecM(())(_ =>
      next.flatMap {
        case None => F.pure(().asRight)
        case Some(entry) =>
          entry.claim.flatMap {
            case Claim.Taken     => served(entry.job)
            case Claim.Abandoned => F.pure(().asLeft)
          }
      }
    )

  /** Serve `job`: left to go on, right to end. */
  private def served(job: Job[F]): F[Either[Unit, Unit]] = job match
    case Job.Stop() => seal(LeiosStoreError.Closed).as(().asRight)
    case write: Job.Write[F, a] =>
      write.work.flatMap {
        case Right(given_) => write.answer.complete(given_.asRight).as(().asLeft)
        case Left(e)       =>
          // sealed first, so that whoever learns of the failure finds the writer stopped
          (seal(LeiosStoreError.WriterStopped(e)) *> write.answer.complete(e.asLeft) *>
            failed.complete(e)).as(().asRight)
      }

  /** Take no job any more, and answer `cause` to those not served and those that wait. */
  private def seal(cause: LeiosStoreError): F[Unit] =
    state.getAndSet(State.Sealed(cause)).flatMap {
      case State.Open(jobs, parked) =>
        jobs.traverse_(_.job.refused(cause)) *>
          parked.traverse_(_.admitted.complete(cause.asLeft))
      case State.Idle(_) | State.Sealed(_) => F.unit
    }

object LeiosWriter:
  /** The jobs the queue holds (`writerQueueDepth`, `Impl/SQLite/WriteQueue.hs:167-180` at
    * ouroboros-consensus ee9649b0): one for each of 20 upstream peers' fetch clients, 3 for the
    * forge, 4 for maintenance and 2 to spare.
    */
  val Depth: Int = 20 + 3 + 4 + 2

  /** A writer that serves its queue of `depth` jobs until its [[LeiosWriter.shutdown]], which the
    * caller owes it.
    */
  private[storage] def start[F[_]](depth: Int)(using F: Concurrent[F]): F[LeiosWriter[F]] =
    (
      F.ref[State[F]](State.Open(Queue.empty, Queue.empty)),
      F.deferred[LeiosStoreError],
      F.deferred[Unit]
    ).flatMapN { (state, failed, ended) =>
      val writer = new LeiosWriter[F](state, failed, ended, depth)
      F.uncancelable(_ => writer.serve *> ended.complete(()).void).start.as(writer)
    }

  /** What the writer is asked (`WriteJob`, `Impl/SQLite/WriteQueue.hs:58-92` at ouroboros-consensus
    * ee9649b0). A flush is a write of nothing, and a batch of a collection a write as any other.
    */
  private enum Job[F[_]]:
    /** Run `work` and answer what it gave. */
    case Write[G[_], A](
        work: G[Either[LeiosStoreError, A]],
        answer: Deferred[G, Either[LeiosStoreError, A]]
    ) extends Job[G]

    /** Serve no job after this one. */
    case Stop[G[_]]() extends Job[G]

  private object Job:
    extension [F[_]](job: Job[F])(using F: Concurrent[F])
      /** Answer a job that is not served. */
      def refused(cause: LeiosStoreError): F[Unit] = job match
        case Write(_, answer) => answer.complete(cause.asLeft).void
        case Stop()           => F.unit

  /** Whether a submission that waited took the slot it was given, or was canceled first. */
  private enum Claim derives CanEqual:
    case Taken, Abandoned

  /** A job in the queue. `claim` is known at once for one that did not wait; for one that did, as
    * soon as its submitter, which has been woken, runs.
    */
  private final class Entry[F[_]](val job: Job[F], val claim: F[Claim])

  /** A submission that waits for room, and where it is told that it has it, or that the writer
    * stopped.
    */
  private final class Parked[F[_]](
      val entry: Entry[F],
      val admitted: Deferred[F, Either[LeiosStoreError, Unit]]
  )

  private enum State[F[_]]:
    /** The queue is empty and the writer waits for the next job at `next`. */
    case Idle(next: Deferred[F, Entry[F]])

    /** The jobs accepted and not taken, oldest first, and the submissions that wait, only while
      * there is no room.
      */
    case Open(jobs: Queue[Entry[F]], parked: Queue[Parked[F]])

    /** The writer has stopped, and this is what a submission is answered. */
    case Sealed(cause: LeiosStoreError)
