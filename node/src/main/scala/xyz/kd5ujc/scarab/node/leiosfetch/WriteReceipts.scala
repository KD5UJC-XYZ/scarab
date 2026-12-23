// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.kernel.{Resource, Temporal}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import monocle.Lens
import scala.collection.immutable.SortedSet
import scala.util.control.NoStackTrace
import xyz.kd5ujc.scarab.consensus.leios.LocalWrites
import xyz.kd5ujc.scarab.consensus.leios.fetch.Work
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.storage.LeiosStoreError

import ReceiptTasks.{Producer, ReceiptState}
import WriteReceipts.{Fault, Held}

/** The writes of the node's fetch that the store's writer has yet to settle: what is being written,
  * which the decision asks no peer for ([[LocalWrites]]), and the node's receipt tasks, each owning
  * one accepted write ([[ReceiptTasks]]). One state holds both, so that a receipt that cannot be
  * installed records its failure and gives its claim up in one step, as `withReceiptTransfer` asks
  * (ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/ReceiptTasks.hs:96-99`).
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

  /** What the node is writing now. */
  def writes: F[LocalWrites] = shared.get.map(_.writes)

  /** Whether the scope takes no write in any more ([[ReceiptTasks.closing]]). */
  def closing: F[Boolean] = tasks.closing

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

  /** `claimLocalForge` (`Runtime.hs:805-810` at ee9649b0). */
  def claimForge(point: EbPoint): F[Unit] = writing(_.forged(point))

  /** `releaseLocalForge` (`Runtime.hs:816-821` at ee9649b0). */
  def releaseForge(point: EbPoint): F[Unit] = writing(_.forgeReleased(point))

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

  /** The receipts' scope ([[ReceiptTasks.withReceiptTasks]]) for the life of the resource, which
    * encloses whatever submits. Its release closes admission and waits for the accepted writes to
    * be settled, or, where the user of the resource failed or was cancelled, stops them. The first
    * failure ends the scope as it happens, and stops the node through `fatal` or `defect`.
    */
  def supervised(
      fatal: LeiosStoreError => F[Unit],
      defect: Throwable => F[Unit]
  ): Resource[F, Unit] =
    Resource
      .makeCase(
        F.deferred[Unit]
          .flatMap(ending =>
            Handle
              .allow[Fault](tasks.withReceiptTasks(ending.get))
              .rescue {
                case Fault.Storage(cause) => fatal(cause)
                case Fault.Defect(cause)  => defect(cause)
              }
              .handleErrorWith(defect)
              .start
              .tupleLeft(ending)
          )
      ) {
        case ((ending, scope), Resource.ExitCase.Succeeded) =>
          ending.complete(()) >> scope.join.void
        case ((_, scope), Resource.ExitCase.Errored(_) | Resource.ExitCase.Canceled) => scope.cancel
      }
      .void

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

  /** A queued key with no entry: these receipts have no queue of owned work. */
  case object NoOwnedWork
      extends RuntimeException("the receipts of the Leios store own no queue")
      with NoStackTrace

  private val faults: Faults[Fault] =
    Faults(Fault.Defect(_), Fault.Defect(ReceiptCancelled), Fault.Defect(NoOwnedWork))

  /** What is being written, and the receipts. */
  final case class Held[F[_]](writes: LocalWrites, receipts: ReceiptState[F, Fault]):
    private[WriteReceipts] def writing(next: LocalWrites): Held[F] =
      if next eq writes then this else copy(writes = next)

  /** Nothing being written, and admission open. */
  def create[F[_]](using F: Temporal[F]): F[WriteReceipts[F]] =
    Readiness
      .create[F]
      .flatMap(Shared.create(Held[F](LocalWrites.none, ReceiptState.empty), _))
      .map(new WriteReceipts(_))
