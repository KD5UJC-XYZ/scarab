// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.OptionT
import cats.effect.kernel.{Outcome, Resource, Temporal}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import monocle.Lens
import scala.collection.immutable.SortedSet
import scala.util.control.NoStackTrace
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.LocalWrites
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  OwnedWork,
  Work,
  WorkAdmission,
  WorkCapacities,
  WorkClosed
}
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.node.LeiosAnnouncementToFocus
import xyz.kd5ujc.scarab.node.forge.AnnouncedEb
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosStoreError

import ReceiptTasks.{Producer, ReceiptState}
import Admission.Unadmitted
import WriteReceipts.{Fault, ForgedWork, Held}

/** The writes of the node's fetch that the store's writer has yet to settle: what is being written,
  * which the decision asks no peer for ([[LocalWrites]]), and the node's receipt tasks, each owning
  * one accepted write ([[ReceiptTasks]]). One state holds both, so that a receipt that cannot be
  * installed records its failure and gives its claim up in one step, as `withReceiptTransfer` asks
  * (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/ReceiptTasks.hs:96-99`).
  *
  * It holds the node's two queues of owned work too: the accepted announcements to focus, 128 of
  * them, and the endorser blocks the node forged, four, each in its place until its write is
  * settled (`lfkAnnouncements` and `lfkForged`, `Kernel.hs:284-286` at ee9649b0). So a forged
  * endorser block is queued, its announcement with it, and claimed in one step.
  *
  * Whoever claims holds the fetch logic's state (`outstanding`) first, as the decision does while
  * it reads [[writes]]: the claim and what the answer changes there are one step to it. A claim is
  * given up without that state, after what settled it: a decision between the two sees the work
  * settled and still owned, and asks for nothing. So the decision is woken after each release.
  */
final class WriteReceipts[F[_]] private (shared: Shared[F, Held[F]])(using F: Temporal[F]):
  private val tasks: ReceiptTasks[F, Held[F], Fault] =
    ReceiptTasks(
      shared,
      Lens[Held[F], ReceiptState[F, Fault]](_.receipts)(r => _.copy(receipts = r)),
      WriteReceipts.faults
    )

  private val announcements: OwnedWorkers[F, Held[F], Bytes, LeiosAnnouncementToFocus] =
    OwnedWorkers(
      shared,
      Lens[Held[F], OwnedWork[Bytes, LeiosAnnouncementToFocus]](_.announcements)(q =>
        _.copy(announcements = q)
      ),
      _.closing
    )

  private val forged: OwnedWorkers[F, Held[F], EbPoint, ForgedWork] =
    OwnedWorkers(
      shared,
      Lens[Held[F], OwnedWork[EbPoint, ForgedWork]](_.forged)(q => _.copy(forged = q)),
      _.closing
    )

  /** What the node is writing now. */
  def writes: F[LocalWrites] = shared.get.map(_.writes)

  /** Whether the node's fetch closes (`workClosing`, `Kernel.hs:281-283` at ee9649b0): it stops
    * normally, its queues draining, or its receipts' scope takes no write in any more. Nothing is
    * admitted or asked of a peer then.
    */
  def closing: F[Boolean] = shared.get.map(_.closing)

  /** `enqueueLeiosAnnouncement` (`Kernel.hs:553-567` at ee9649b0), tried once: `anc`, announced by
    * the header of hash `header`, queued for its election's focus.
    */
  def admitAnnouncement(header: Bytes, anc: LeiosAnnouncementToFocus): F[Admission[F]] =
    attempted(held => OptionT(announcements.submitIn(held, header, anc)).map(_._1))

  /** The queues' part of `onForgedLeiosEb` (`Kernel.hs:612-636` at ee9649b0), tried once: the
    * announcement `anc` of `eb` queued for its election's focus and, unless its point is `pruned`,
    * `eb` queued to be written, all or neither. The entry that is new claims its point
    * (`claimLocalForge`, `Runtime.hs:805-810`), so no decision from this step on asks a peer for
    * any of it, though a request decided before may still be sent; one that joins another, or finds
    * its point written already, claims nothing.
    */
  def admitForged(
      anc: LeiosAnnouncementToFocus,
      eb: AnnouncedEb,
      pruned: Boolean
  ): F[Admission[F]] =
    val point = eb.announcing.fields.point
    attempted(held =>
      OptionT(announcements.submitIn(held, eb.announcing.headerHash, anc)).flatMap(
        (announced, focus) =>
          if pruned then OptionT.some(announced)
          else
            OptionT(forged.submitIn(announced, point, ForgedWork(eb, focus))).map(
              (queued, admission) =>
                if admission.newlyOwned then queued.writing(queued.writes.forged(point))
                else queued
            )
      )
    )

  /** One run of an admission: the state it leaves, none while a queue is full. */
  private def attempted(
      admit: Held[F] => OptionT[[A] =>> Either[WorkClosed.type, A], Held[F]]
  ): F[Admission[F]] =
    shared
      .attempted[Either[Unadmitted, Unit]](held =>
        admit(held).value match
          case Left(WorkClosed) =>
            val why = if held.closing then Unadmitted.Closing else Unadmitted.Failed
            Some((held, why.asLeft, Readiness.Notice.Quiet))
          case Right(admitted) =>
            admitted.map(after => (after, ().asRight, Readiness.Notice.Quiet))
      )
      .map(_.fold(Admission.Full(_), _.fold(Admission.Refused(_), _ => Admission.Admitted())))

  /** The forged endorser blocks written before the immutable tip's slot forgotten (`pruneCompleted`
    * of `lfkForged`, `Kernel.hs:816` at ee9649b0); those not settled stay.
    */
  def prunedForged(immTip: Word64): F[Unit] =
    forged.pruneCompleted(_.slot.toBigInt >= immTip.toBigInt)

  /** Of `works`, those nobody was writing, which are the caller's now (`claimUseful`,
    * `Runtime.hs:550-561` at ee9649b0).
    */
  def claim(works: SortedSet[Work[EbPoint]]): F[SortedSet[Work[EbPoint]]] =
    shared.commit { held =>
      val (writes, taken) = held.writes.claimed(works)
      (held.writing(writes), taken, Readiness.Notice.Quiet)
    }

  /** The claims given up (`settleReceipt`, `Runtime.hs:589-594` at ee9649b0). */
  def release(works: SortedSet[Work[EbPoint]]): F[Unit] = writing(_.released(works))

  private def writing(change: LocalWrites => LocalWrites): F[Unit] =
    shared.commit(held => (held.writing(change(held.writes)), (), Readiness.Notice.Quiet))

  /** [[ReceiptTasks.withReceiptSubmissionResult]]. */
  def submitting[A](action: Producer[F] ?=> F[A])(using Masked[F]): F[Option[A]] =
    tasks.withReceiptSubmissionResult(action)

  /** A receipt of an accepted write of `works`, installed by [[ReceiptTasks.withReceiptTransfer]]:
    * one that cannot be is the node's failure, which gives the claims up with it.
    */
  def transferred(works: SortedSet[Work[EbPoint]])(
      receipt: Raise[F, LeiosStoreError] ?=> F[Unit]
  )(using Producer[F]): F[Unit] =
    tasks
      .withReceiptTransfer(held =>
        (held.writing(held.writes.released(works)), Readiness.Notice.Quiet)
      )(forked(receipt))
      .void

  /** [[ReceiptTasks.forkReceipt]] of an accepted write, whose failure is the node's. */
  def forked(receipt: Raise[F, LeiosStoreError] ?=> F[Unit]): F[Unit] =
    tasks.forkReceipt(fault ?=> receipt(using fault.contramap(Fault.Storage(_))))

  /** The store refused a write: the node's failure, as a write that failed is. */
  def refused(cause: LeiosStoreError): F[Unit] =
    shared.commit(held =>
      (tasks.recordFailureIn(held, Fault.Storage(cause)), (), Readiness.Notice.Quiet)
    )

  /** The receipts' scope ([[ReceiptTasks.withReceiptTasks]]) and inside it the workers of the two
    * queues, for the life of the resource, which encloses whatever submits
    * (`withLeiosFetchWorkers`, `Kernel.hs:643-686` at ee9649b0). What was queued before is taken in
    * once they run. Its release closes admission and waits for what is queued and the accepted
    * writes to be settled, or, where the user of the resource failed or was cancelled, stops them.
    * The first failure ends the scope as it happens, and stops the node through `fatal` or
    * `defect`.
    *
    * @param register
    *   focuses a queued announcement's election
    * @param acquire
    *   hands a forged endorser block to the store's writer, its announcement registered: its result
    *   waits for the write to be settled, and says whether the point then holds it. Its claim is
    *   given up after that, whatever it comes to, then `wake` run
    */
  def supervised(
      register: LeiosAnnouncementToFocus => F[Unit],
      acquire: AnnouncedEb => F[F[Boolean]],
      wake: F[Unit]
  )(
      fatal: LeiosStoreError => F[Unit],
      defect: Throwable => F[Unit]
  ): Resource[F, Unit] =
    Resource
      .makeCase(
        F.deferred[Unit]
          .flatMap(ending =>
            Handle
              .allow[Fault](
                tasks.withReceiptTasks(
                  announcements.withOwnedWork(WriteReceipts.faults)((_, anc) =>
                    register(anc).as(F.pure(false))
                  )(
                    forged.withOwnedWork(WriteReceipts.faults)((point, work) =>
                      submitForge(point, work, acquire, wake)
                    )(ending.get.guarantee(closeWork))
                  )
                )
              )
              .rescue {
                case Fault.Storage(cause) => fatal(cause)
                case Fault.Defect(cause)  => defect(cause)
              }
              .handleErrorWith(defect)
              .start
              .tupleLeft(ending)
          )
      )((running, exit) =>
        val (ending, scope) = running
        (exit match
          case Resource.ExitCase.Succeeded => ending.complete(()) >> scope.join.void
          case Resource.ExitCase.Errored(_) | Resource.ExitCase.Canceled => scope.cancel
        ).guarantee(ended)
      )
      .void

  /** `submitForge` (`Kernel.hs:660-681` at ee9649b0): `acquire`, once the announcement queued with
    * the endorser block is registered. Where the announcements' queue failed first, whose failure
    * is told already, nothing is written.
    */
  private def submitForge(
      point: EbPoint,
      work: ForgedWork,
      acquire: AnnouncedEb => F[F[Boolean]],
      wake: F[Unit]
  ): F[F[Boolean]] =
    val released = writing(_.forgeReleased(point)) *> wake
    Handle
      .allow[WorkClosed.type](announcements.awaitAdmission(work.focus).as(true))
      .rescue(_ => F.pure(false))
      .ifM(acquire(work.eb), F.pure(F.pure(false)))
      .guaranteeCase {
        case Outcome.Succeeded(_)                    => F.unit
        case Outcome.Errored(_) | Outcome.Canceled() => released
      }
      .map(_.guarantee(released))

  /** `lfkWorkClosing := True` (`Kernel.hs:654` at ee9649b0). */
  private def closeWork: F[Unit] =
    shared.commit(held => (held.copy(workClosing = true), (), Readiness.Notice.Quiet))

  /** The scope is over, however it ended and whether or not it had begun to run: nothing is
    * admitted any more, and the claims of forged endorser blocks no worker came to are given up
    * (`localForges = mempty`, `Kernel.hs:656` at ee9649b0).
    */
  private def ended: F[Unit] =
    shared.commit(held =>
      (
        held.writing(held.writes.forgesReleased).copy(workClosing = true),
        (),
        Readiness.Notice.Quiet
      )
    )

  /** Once no answer is being submitted and no accepted write is left to settle, or the scope
    * failed: with what, for a test.
    */
  private[node] def quiescent: F[Option[Fault]] =
    shared.await[Option[Fault], Option[Fault]](held =>
      val receipts = held.receipts
      Option.when(
        receipts.failure.isDefined || (receipts.producers.isEmpty && receipts.children.isEmpty)
      )((held, receipts.failure, Readiness.Notice.Quiet))
    )(F.pure)

  /** The announcements queued, oldest first, taken from the queue as its worker would, for a test
    * that runs none.
    */
  private[node] def takenAnnouncements: F[Vector[LeiosAnnouncementToFocus]] =
    shared.commit { held =>
      val taken = Vector.unfold(held.announcements)(
        _.take.toOption.flatten.map { case (left, (_, anc, _)) => (anc, left) }
      )
      val left = OwnedWork.empty[Bytes, LeiosAnnouncementToFocus](held.announcements.capacity)
      (held.copy(announcements = left), taken, Readiness.Notice.Quiet)
    }

object WriteReceipts:
  /** Why the receipts' scope failed, which stops the node. */
  enum Fault:
    /** The store refused or failed a write. */
    case Storage(cause: LeiosStoreError)

    /** An exception of a receipt, or a receipt that ended without settling. */
    case Defect(cause: Throwable)

  /** A receipt cancelled while its scope ran on: nothing in the node does that. */
  case object ReceiptCancelled
      extends RuntimeException("a receipt of the Leios store was cancelled")
      with NoStackTrace

  /** A queued key with no entry to take (`withOwnedWorkN` 's `error`, `OwnedWork.hs:177-178` at
    * ee9649b0): no transition of a queue makes one.
    */
  case object NoOwnedWork
      extends RuntimeException("a queued key of the Leios fetch has no entry")
      with NoStackTrace

  private val faults: Faults[Fault] =
    Faults(Fault.Defect(_), Fault.Defect(ReceiptCancelled), Fault.Defect(NoOwnedWork))

  /** An endorser block the node forged, and the admission of its announcement, whose registration
    * it is written after (`lfkForged` 's payload, `Kernel.hs:632` at ee9649b0).
    */
  final case class ForgedWork(eb: AnnouncedEb, focus: WorkAdmission[Bytes])

  /** What is being written, the receipts, and the two queues, the announcements by their headers'
    * hashes.
    *
    * @param workClosing
    *   whether the node stops, its queues draining (`lfkWorkClosing`, `Kernel.hs` at ee9649b0)
    */
  final case class Held[F[_]](
      writes: LocalWrites,
      receipts: ReceiptState[F, Fault],
      announcements: OwnedWork[Bytes, LeiosAnnouncementToFocus],
      forged: OwnedWork[EbPoint, ForgedWork],
      workClosing: Boolean
  ):
    /** `workClosing` (`Kernel.hs:281-283` at ee9649b0). */
    def closing: Boolean = workClosing || receipts.phase != ReceiptTasks.Phase.Open

    private[WriteReceipts] def writing(next: LocalWrites): Held[F] =
      if next eq writes then this else copy(writes = next)

  /** Nothing being written or queued, and admission open. */
  def create[F[_]](capacities: WorkCapacities = WorkCapacities.default)(using
      F: Temporal[F]
  ): F[WriteReceipts[F]] =
    Readiness
      .create[F]
      .flatMap(
        Shared.create(
          Held[F](
            LocalWrites.none,
            ReceiptState.empty,
            OwnedWork.empty(capacities.metadata),
            OwnedWork.empty(capacities.forged),
            workClosing = false
          ),
          _
        )
      )
      .map(new WriteReceipts(_))
