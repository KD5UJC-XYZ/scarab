// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.NonEmptyVector
import cats.effect.kernel.{Async, Outcome}
import cats.effect.syntax.all.*
import cats.mtl.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  BytesSize,
  LeiosAcquisition,
  LeiosJobId,
  LeiosJobPool,
  TxState,
  VersionWord16
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  AlreadyEmitted,
  ArrivalBytes,
  BlockTxSources,
  ClosureCompletion,
  EbProgress,
  FetchConfig,
  FetchEvent,
  FetchOutstanding,
  FetchRequest,
  LeiosTxsReplyFault,
  ReplyChecks
}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.node.LeiosTxCache
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetchFault, LeiosTxHash, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosEb,
  LeiosPromise,
  LeiosStore,
  LeiosStoreError,
  LeiosSubmission,
  LeiosWrite,
  LocalFill,
  TxWriteReceipt
}

import FetchFacts.{BodyAdmission, BodyWork}
import ReceiptTasks.Producer
import Replies.{Handled, References, Submission}

/** What the node does with a LeiosFetch answer, and with an endorser block it forged
  * (`MiniProtocol/LeiosFetch/Client/Replies.hs:462-1198` of ouroboros-consensus ee9649b0; its
  * `LeiosFetchClientContext`, `256-291`, is this class's parameters).
  *
  * An answer is checked first, by itself. A body that passes goes to the node's two body workers
  * ([[FetchFacts.bodies]]), which prepare, write and settle it, so the peer's handler neither waits
  * for the mempool nor for the writer. Transactions are handed to the writer by the handler and
  * settled by a receipt of the node's ([[ReceiptTasks]]). Either way what is acquired is told once
  * the store confirmed it, and a peer that goes meanwhile takes nothing of it along.
  *
  * An answer an honest peer would not send is raised as its [[LeiosFetchFault]], which ends the
  * connection. The store's failure is the node's own: it fails the body workers' or the receipts'
  * scope, which stops the node, and is never charged to the peer.
  *
  * `outstanding` is locked before the facts change, never after, and nothing waits for room or for
  * the writer while it is held.
  *
  * @param emit
  *   tells the rest of the node what was acquired; called under `outstanding`, so it must not wait
  * @param now
  *   the time since the start of the chain, by which an acquisition's age is told
  * @param storeFault
  *   the store's failure as a fault of the node's owned work
  * @param prevalidate
  *   where a voting node offers a peer's transactions for pre-validation (`LeiosPrevalidation`, an
  *   Improvement, #79), once their write landed; the offer only queues them
  */
final class Replies[F[_], P, A, G, E](
    config: FetchConfig,
    outstanding: MVar[F, FetchOutstanding[P]],
    facts: FetchFacts[F, P, A, G, E],
    cache: LeiosTxCache[F],
    localReuse: LocalReuse[F],
    store: LeiosStore[F],
    emit: Vector[LeiosAcquisition] => F[Unit],
    now: F[FiniteDuration],
    observe: FetchEvent[P] => F[Unit],
    storeFault: LeiosStoreError => E,
    prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]]
)(using F: Async[F]):

  /** `processLeiosBlock` (`Client/Replies.hs:495-527` at ee9649b0) of the bytes `peer` sent for
    * `request`. A body that is the one asked for and is refused is held with nothing to fetch, so
    * that it is not asked for again; it is never written or told of. The size the peer offered is
    * checked last, once the body is the node's: dropping it would let a peer deny the node an
    * endorser block by misstating its own offer.
    */
  def block(ownership: ReplyOwnership[P], peer: P, request: FetchRequest.Body, bytes: Bytes)(using
      Raise[F, LeiosFetchFault]
  ): F[Handled] =
    val point = request.point
    val sent = BytesSize.wrap(bytes.size.toLong)
    F.delay(Replies.validated(request, bytes, ReferenceBuild.Leios))
      .flatMap {
        case Left(fault) =>
          val held = fault match
            case LeiosFetchFault.BodyHashMismatch(_, _) => F.unit
            case _ => outstanding.update(_.acquireEbBody(point, LeiosJobPool.empty))
          held *> observe(FetchEvent.BlockArrived(peer, point, ArrivalBytes.invalid(sent))) *>
            fault.raise[F, Handled]
        case Right(eb) =>
          Masked
            .run(
              facts.receipts.withReceiptSubmissionResult(
                now.flatMap(delivered(ownership, peer, point, eb, _))
              )
            )
            .flatMap {
              // the node's own queue failed, which its supervisor tells; the peer did nothing wrong
              case Right(Some(BodyAdmission.Closed)) =>
                observe(FetchEvent.BlockArrived(peer, point, ArrivalBytes.evicted(sent)))
                  .as(Handled.Done)
              case Right(Some(_)) =>
                LeiosFetchFault
                  .BlockWrongSize(point, word32(request.offeredSize), word32(sent))
                  .raise[F, Unit]
                  .whenA(sent != request.offeredSize)
                  .as(Handled.Done)
              case Right(None) => F.pure(Handled.Done)
              case Left(_)     => F.pure(Handled.Stopped)
            }
      }
      .guarantee(facts.atomically(ownership.abandonUnsubmitted))

  /** `processDecodedLeiosBlock` 's `enqueue` (`Client/Replies.hs:548-600` at ee9649b0): the body
    * handed to the body workers, or dropped where nobody wants it. While both are taken it waits,
    * `outstanding` let go, and looks again.
    */
  private def delivered(
      ownership: ReplyOwnership[P],
      peer: P,
      point: EbPoint,
      eb: LeiosEb,
      at: FiniteDuration
  )(using Masked[F]): F[BodyAdmission] =
    def work =
      facts.admitBody(
        point,
        ownership.claimBody,
        token =>
          val released = facts.runtime.settleLocalBody[[X] =>> ReplyOwnership.Step[P, X]](
            point,
            token
          )
          BodyWork(
            useful(ownership, peer, point, eb, at).guarantee(facts.atomically(released)),
            released
          )
      )
    def dropped(admission: BodyAdmission, bytes: BytesSize => ArrivalBytes): F[BodyAdmission] =
      observe(FetchEvent.BlockArrived(peer, point, bytes(BytesSize.wrap(eb.encodedSize))))
        .as(admission)
    outstanding
      .evalModify(o =>
        (o.ebState.get(point).map(_.progress) match
          case None                    => F.pure(BodyAdmission.Retired)
          case Some(EbProgress.NoBody) => work
          case Some(EbProgress.BodyAcquired(_) | EbProgress.ReceivingFromForge(_)) =>
            F.pure(BodyAdmission.Owned)
        ).tupleLeft(o)
      )
      .flatMap {
        case queued @ BodyAdmission.Queued => facts.readiness.signal.as(queued)
        case BodyAdmission.Full =>
          facts
            .awaitBodyCapacity(point)
            .flatMap(
              _.fold(
                _ => F.pure(BodyAdmission.Closed),
                _ => delivered(ownership, peer, point, eb, at)
              )
            )
        case retired @ BodyAdmission.Retired => dropped(retired, ArrivalBytes.evicted)
        case owned @ BodyAdmission.Owned     => dropped(owned, ArrivalBytes.extra)
        case closed @ BodyAdmission.Closed   => F.pure(closed)
      }

  /** `runUsefulBody` (`Client/Replies.hs:635-682` at ee9649b0), in the worker that took the body.
    * Whether it is still wanted is looked at again once its local transactions are ready, as the
    * source may be waited for. A transaction the mempool gave is written, not copied.
    */
  private def useful(
      ownership: ReplyOwnership[P],
      peer: P,
      point: EbPoint,
      eb: LeiosEb,
      at: FiniteDuration
  )(using Raise[F, E]): F[Unit] =
    val refs = Replies.references(eb)
    val unused = dropUnused(peer, point, eb)
    def write(prepared: LocalReuse.PreparedTxs): F[Unit] =
      for
        cached <- cache.insertBody(point, eb)
        (summary, located) = cached
        fills = (located -- prepared.bytes.keySet).toVector.map(LocalFill(_, _))
        written <- F.uncancelable(poll =>
          store.submit(LeiosWrite.EbBody(point, eb, fills, prepared.bytes), poll)(using
            storeFaults
          ) <* facts.atomically(ownership.accepted)
        )
        _ <- observe(
          FetchEvent.TxSources(
            point,
            BlockTxSources(
              fills.size,
              prepared.bytes.size,
              refs.size - fills.size - prepared.bytes.size
            ),
            summary
          )
        )
        _ <- settleBody(peer, point, eb, at, prepared.validated, written)
        _ <- facts.atomically(ownership.settled)
      yield ()
    stillNeeded(point).ifM(
      localReuse
        .prepare(LocalReuse.Closing(facts.closing, facts.awaitClosing), refs)
        .flatMap(prepared => stillNeeded(point).ifM(write(prepared), unused)),
      unused
    )

  /** `bodyStillNeeded` (`Client/Replies.hs:684-690` at ee9649b0). */
  private def stillNeeded(point: EbPoint): F[Boolean] =
    outstanding.read.map(_.ebState.get(point).map(_.progress).contains(EbProgress.NoBody))

  /** `traceUnusedBody` (`Client/Replies.hs:692-702` at ee9649b0). */
  private def dropUnused(peer: P, point: EbPoint, eb: LeiosEb): F[Unit] =
    val size = BytesSize.wrap(eb.encodedSize)
    outstanding.read.flatMap(o =>
      val bytes = o.ebState.get(point).map(_.progress) match
        case Some(EbProgress.BodyAcquired(_) | EbProgress.ReceivingFromForge(_)) =>
          ArrivalBytes.extra(size)
        case Some(EbProgress.NoBody) | None => ArrivalBytes.evicted(size)
      observe(FetchEvent.BlockArrived(peer, point, bytes))
    )

  /** `settleBody` (`Client/Replies.hs:725-799` at ee9649b0), once the body's write is durable: the
    * body is held, with jobs for the transactions the point does not hold, and what is acquired is
    * told. Nothing where the point was pruned meanwhile, another answer settled first, or the
    * node's own forge now writes the point, whose write alone settles it.
    *
    * The store confirmed the body as its write committed, which keeps nothing there: a collection
    * since can have taken it before the acquisition is read, as [[LeiosAcquisition]] allows.
    */
  private def settleBody(
      peer: P,
      point: EbPoint,
      eb: LeiosEb,
      at: FiniteDuration,
      validated: Map[LeiosTxHash, VersionWord16],
      written: LeiosPromise[F, BodyWriteReceipt]
  )(using Raise[F, E]): F[Unit] =
    val refs = Replies.references(eb)
    def arrived(bytes: BytesSize => ArrivalBytes): FetchEvent[P] =
      FetchEvent.BlockArrived(peer, point, bytes(BytesSize.wrap(eb.encodedSize)))
    def first(
        o: FetchOutstanding[P],
        onset: Option[FiniteDuration],
        held: SortedSet[Int]
    ): (FetchOutstanding[P], Vector[LeiosAcquisition], Vector[FetchEvent[P]]) =
      val jobs = FetchOutstanding.jobPool(config, refs -- held)
      val begun = o
        .acquireEbBody(point, jobs)
        .beginCoverage(
          point,
          Replies.bytesOf(refs),
          Replies.bytesOf(refs.filter((i, _) => held(i)))
        )
      val (next, summary) =
        if jobs.isEmpty then begun.finishCoverage(point, ClosureCompletion.Fetched)
        else (begun, None)
      (
        next,
        bodyAcquired(point, eb, AcquiredFrom.Fetched(onset)) +:
          Option.when(jobs.isEmpty)(LeiosAcquisition.EbTxs(point)).toVector,
        Vector(
          arrived(ArrivalBytes.good),
          FetchEvent.BlockAcquired(point, onset.map(at - _))
        ) ++ Option.when(jobs.isEmpty)(FetchEvent.BlockTxsAcquired(point, onset.map(at - _))) ++
          summary.map(FetchEvent.ClosureCompleted(point, _))
      )
    written.await(using F, storeFaults).flatMap { receipt =>
      val held = receipt match
        case BodyWriteReceipt.BodyPresent(offsets) => offsets
        case BodyWriteReceipt.BodyUnavailable      => SortedSet.empty[Int]
      settle(o =>
        def notFirst(bytes: BytesSize => ArrivalBytes) =
          (o, Vector.empty[LeiosAcquisition], Vector(arrived(bytes)))
        (receipt, o.ebState.get(point)) match
          case (BodyWriteReceipt.BodyUnavailable, _) =>
            (o.retireUnavailable(point), Vector.empty, Vector(arrived(ArrivalBytes.evicted)))
          case (BodyWriteReceipt.BodyPresent(_), None) => notFirst(ArrivalBytes.evicted)
          case (BodyWriteReceipt.BodyPresent(_), Some(tracked)) =>
            tracked.progress match
              case EbProgress.NoBody => first(o, tracked.onset, held)
              case EbProgress.BodyAcquired(_) | EbProgress.ReceivingFromForge(_) =>
                notFirst(ArrivalBytes.extra)
      ).flatMap(events =>
        recordConfirmed(point, refs, validated, held) *> facts.readiness.signal *>
          events.traverse_(observe)
      )
    }

  /** `submitForgedEb` (`Client/Replies.hs:815-838` at ee9649b0): an endorser block of the node's
    * own forge written with its whole closure. This ends once the writer has accepted the write;
    * what it gives waits for the receipt, and is whether the point holds the endorser block. If the
    * receipt fails it never ends, and the scope's failure ends whoever waits. None says that the
    * node closes and nothing was written.
    */
  def submitForged(point: EbPoint, eb: ForgedLeiosEb)(using
      raise: Raise[F, E]
  ): F[Option[F[Boolean]]] =
    val closure = SortedMap.from(eb.closure.toVector.zipWithIndex.map { case ((_, bytes), off) =>
      off -> bytes
    })
    F.deferred[Boolean].flatMap { completed =>
      def submission(using Producer[F]): F[Either[LeiosStoreError, Unit]] =
        now.flatMap(at =>
          cache.insertBody(point, eb.body) *>
            submitted(LeiosWrite.EbBody(point, eb.body, Vector.empty, closure)).flatMap(
              _.traverse(written =>
                facts.receipts.forkReceipt(
                  settleForged(point, eb, at, written).flatMap(completed.complete).void
                )
              )
            )
        )
      Masked.run(facts.receipts.withReceiptSubmissionResult(submission)).flatMap {
        case Right(Some(Right(())))   => F.pure(completed.get.some)
        case Right(Some(Left(error))) => raise.raise(storeFault(error))
        case Right(None) | Left(_)    => F.pure(None)
      }
    }

  /** `settleForgedEb` (`Client/Replies.hs:845-937` at ee9649b0), once the write is durable: the
    * endorser block is held with no job left, and what of it was not told yet is. Whether the point
    * is pruned is looked at before the receipt, so that a late one brings nothing back. A write
    * confirmed in part at a point still current is a failure of the node's own.
    */
  private def settleForged(
      point: EbPoint,
      eb: ForgedLeiosEb,
      at: FiniteDuration,
      written: LeiosPromise[F, BodyWriteReceipt]
  )(using raise: Raise[F, E]): F[Boolean] =
    val refs = Replies.references(eb.body)
    type Settled = Either[LeiosStoreError, (Boolean, Vector[FetchEvent[P]])]
    def whole(
        o: FetchOutstanding[P]
    ): (FetchOutstanding[P], Vector[LeiosAcquisition], Settled) =
      val (held, emitted) = o.settleReceivingFromForge(point)
      val age = o.ebState.get(point).flatMap(_.onset).map(at - _)
      val body = (
        bodyAcquired(point, eb.body, AcquiredFrom.Forged),
        FetchEvent.BlockAcquired(point, age)
      )
      val txs = (LeiosAcquisition.EbTxs(point), FetchEvent.BlockTxsAcquired(point, age))
      val told: Vector[(LeiosAcquisition, FetchEvent[P])] = emitted match
        case Some(AlreadyEmitted.Nothing)               => Vector(body, txs)
        case Some(AlreadyEmitted.Body)                  => Vector(txs)
        case Some(AlreadyEmitted.BodyAndClosure) | None => Vector.empty
      val (next, summary) =
        if told.isEmpty then (held, None)
        else
          held
            .beginForgedCoverage(point, Replies.bytesOf(refs))
            .finishCoverage(point, ClosureCompletion.Forged)
      (
        next,
        told.map(_._1),
        Right((true, told.map(_._2) ++ summary.map(FetchEvent.ClosureCompleted(point, _))))
      )
    written
      .await(using F, storeFaults)
      .flatMap(receipt =>
        settle[Settled](o =>
          def nothing(next: FetchOutstanding[P]) =
            (next, Vector.empty[LeiosAcquisition], Right((false, Vector.empty)))
          if o.isPruned(point.slot) || !o.ebState.contains(point) then nothing(o)
          else
            receipt match
              case BodyWriteReceipt.BodyUnavailable => nothing(o.retireReceivingFromForge(point))
              case BodyWriteReceipt.BodyPresent(held) =>
                val confirmed = refs.keySet & held
                if confirmed.sizeIs == refs.size then whole(o)
                else
                  val fault =
                    LeiosStoreError.ForgedWriteIncomplete(point, refs.size, confirmed.size)
                  (o, Vector.empty, Left(fault))
        )
      )
      .flatMap(_.leftMap(storeFault).fold(raise.raise, F.pure))
      .flatMap((confirmed, events) =>
        recordConfirmed(
          point,
          refs,
          refs.values.map((hash, _) => hash -> eb.txsProtVer).toMap,
          refs.keySet
        ).whenA(confirmed) *> facts.readiness.signal *> events.traverse_(observe).as(confirmed)
      )

  /** `processLeiosBlockTxs` (`Client/Replies.hs:970-1112` at ee9649b0) of the transactions `peer`
    * sent for `request`. A fault the store finds only once the write is settled is told to `late`,
    * for the client that sent them if it still runs (`throwTo owner`, `1079-1080`).
    *
    * Whoever owns the request's jobs is decided once: a write that was not submitted gives them
    * back here, one that was accepted leaves them to its receipt, whatever fails afterwards.
    */
  def transactions(
      ownership: ReplyOwnership[P],
      peer: P,
      request: FetchRequest.Transactions,
      txs: Vector[Bytes],
      late: LeiosFetchFault => F[Unit]
  )(using Raise[F, LeiosFetchFault]): F[Handled] =
    val unsubmitted = facts.atomically(ownership.abandonUnsubmitted)
    val released =
      outstanding.update(_.settleTxRequest(peer, request, SortedSet.empty)) *> unsubmitted *>
        facts.readiness.signal
    def arrived(bytes: ArrivalBytes): F[Unit] =
      observe(FetchEvent.TxsArrived(peer, request.point, bytes)) *> facts.readiness.signal
    Masked
      .run(
        facts.receipts
          .withReceiptSubmissionResult(submission(ownership, peer, request, txs, late))
          .guaranteeCase {
            case Outcome.Succeeded(ended) =>
              ended.flatMap {
                case Some(Submission.ReceiptOwned(_) | Submission.AcceptedAborting) => F.unit
                case Some(
                      Submission.Invalid(_) | Submission.Refused | Submission.NotSubmitted(_)
                    ) | None =>
                  released
              }
            case Outcome.Errored(_) | Outcome.Canceled() => released
          }
          .flatTap {
            case Some(Submission.ReceiptOwned(bytes)) => arrived(bytes)
            case Some(Submission.NotSubmitted(bytes)) => arrived(bytes)
            case Some(Submission.Invalid(_) | Submission.Refused | Submission.AcceptedAborting) |
                None =>
              F.unit
          }
          .guarantee(unsubmitted)
      )
      .flatMap {
        case Right(Some(Submission.Invalid(fault))) => fault.raise[F, Handled]
        case Right(_)                               => F.pure(Handled.Done)
        case Left(_)                                => F.pure(Handled.Stopped)
      }

  /** `submit` (`Client/Replies.hs:1010-1089` at ee9649b0). The number of transactions and every
    * job's size are checked first, without hashing, so that a peer that sends too much is ended
    * even for a job completed since. Only jobs still pending are hashed and written; reading them
    * before writing is harmless, as a job completed never becomes pending again.
    */
  private def submission(
      ownership: ReplyOwnership[P],
      peer: P,
      request: FetchRequest.Transactions,
      txs: Vector[Bytes],
      late: LeiosFetchFault => F[Unit]
  )(using Producer[F]): F[Submission] =
    val point = request.point
    val jobs = request.jobs.toSortedMap
    def invalid(fault: LeiosTxsReplyFault): F[Submission] =
      val bytes = BytesSize.wrap(txs.foldLeft(0L)(_ + _.size.toLong))
      observe(FetchEvent.TxsArrived(peer, point, ArrivalBytes.invalid(bytes)))
        .as(Submission.Invalid(Replies.txsFault(point, fault)))
    val sized = ReplyChecks
      .aligned(request.jobs, txs)
      .flatTap(aligned =>
        jobs.toVector.traverse_((id, job) => ReplyChecks.checkJobSize(aligned, LeiosJobId(id), job))
      )
    def checked(aligned: SortedMap[Int, Bytes], at: FiniteDuration): F[Submission] =
      outstanding.read.flatMap { o =>
        val (pending, discardedAs) = o.ebState.get(point).map(_.progress) match
          case Some(EbProgress.BodyAcquired(pool)) =>
            (pool.restrictToPending(jobs), ArrivalBytes.extra(_))
          case Some(EbProgress.ReceivingFromForge(_)) => (jobs.empty, ArrivalBytes.extra(_))
          // pruned meanwhile, and perhaps announced again since: transactions are asked for only
          // once the body is held
          case Some(EbProgress.NoBody) | None => (jobs.empty, ArrivalBytes.evicted(_))
        val discarded =
          discardedAs((jobs -- pending.keySet).values.map(_.bytes).foldLeft(BytesSize.zero)(_ + _))
        pending.toVector
          .flatTraverse((id, job) => ReplyChecks.checkJobCommitment(aligned, LeiosJobId(id), job))
          .fold(invalid, ingest(ownership, peer, request, _, discarded, at, late))
      }
    now.flatMap(at => sized.fold(invalid, checked(_, at)))

  /** The checked transactions of the pending jobs handed to the writer, unless another answer's
    * submission has them, and a receipt installed for the write.
    */
  private def ingest(
      ownership: ReplyOwnership[P],
      peer: P,
      request: FetchRequest.Transactions,
      validated: Vector[(Int, LeiosTxHash, Bytes)],
      discarded: ArrivalBytes,
      at: FiniteDuration,
      late: LeiosFetchFault => F[Unit]
  )(using Producer[F]): F[Submission] =
    val point = request.point
    val listed = validated.map((off, hash, raw) => off -> (hash, BytesSize.wrap(raw.size.toLong)))
    def write: F[Submission] =
      cache
        .classifyTxs(point, listed.map(_._2))
        .flatMap(arrival =>
          submitted(
            LeiosWrite.Txs(point, SortedMap.from(validated.map((off, _, raw) => off -> raw)))
          ).flatMap {
            // the node's own failure: its receipts' scope tells it and stops the node
            case Left(error) =>
              facts.receipts.recordFailure(storeFault(error)).as(Submission.Refused)
            case Right(written) =>
              facts.receipts
                .withReceiptTransfer(facts.abandoning(ownership.abandonAccepted))(
                  facts.atomically(ownership.accepted) *>
                    facts.receipts.forkReceipt(
                      settleTxs(peer, request, at, SortedMap.from(listed), offered, written, late)
                        .guarantee(facts.atomically(ownership.settled))
                    )
                )
                .map(
                  _.fold(Submission.AcceptedAborting)(_ =>
                    Submission.ReceiptOwned(arrival |+| discarded)
                  )
                )
          }
        )
    // the transactions' bytes are kept past the writer's acceptance only for a node that votes
    def offered: SortedSet[Int] => F[Unit] =
      prevalidate.fold((_: SortedSet[Int]) => F.unit)(offer =>
        confirmed => offer(point, validated.filter((off, _, _) => confirmed(off)))
      )
    def extra = ArrivalBytes.extra(listed.map(_._2._2).foldLeft(BytesSize.zero)(_ + _))
    if validated.isEmpty then F.pure(Submission.NotSubmitted(discarded))
    else
      facts
        .atomically(ownership.claimUseful)
        .ifM(write, F.pure(Submission.NotSubmitted(discarded |+| extra)))

  /** `settleTxs` (`Client/Replies.hs:1118-1187` at ee9649b0), once the write is durable: a job
    * whose every transaction the store confirmed is done, any other is fetched again, and the
    * closure is told if this left the point no job. Where the store has no body at the point
    * nothing more is fetched there. Transactions it refused for their size are the peer's fault,
    * which the commitments checked before rule out: nothing more is fetched and nothing is told.
    */
  private def settleTxs(
      peer: P,
      request: FetchRequest.Transactions,
      at: FiniteDuration,
      listed: SortedMap[Int, (LeiosTxHash, BytesSize)],
      offered: SortedSet[Int] => F[Unit],
      written: LeiosPromise[F, TxWriteReceipt],
      late: LeiosFetchFault => F[Unit]
  )(using Raise[F, E]): F[Unit] =
    val point = request.point
    def jobsOf(o: FetchOutstanding[P]): Option[LeiosJobPool] =
      o.ebState.get(point).map(_.progress).collect { case EbProgress.BodyAcquired(jobs) => jobs }
    written.await(using F, storeFaults).flatMap { receipt =>
      val (confirmed, wrongSize) = receipt match
        case TxWriteReceipt.BodyUnavailable => (SortedSet.empty[Int], SortedSet.empty[Int])
        case TxWriteReceipt.BodyPresent(held, refused) => (held, refused)
      val landed = listed.filter((off, _) => confirmed(off))
      settle(o =>
        val settled = o
          .confirmCoverage(point, landed.map { case (off, (_, size)) => off -> size })
          .settleTxRequest(peer, request, confirmed)
        val completed =
          jobsOf(o).exists(!_.isEmpty) && jobsOf(settled).exists(_.isEmpty)
        receipt match
          case TxWriteReceipt.BodyUnavailable =>
            (settled.retireUnavailable(point), Vector.empty, Vector.empty)
          case TxWriteReceipt.BodyPresent(_, _) if wrongSize.nonEmpty =>
            (settled.abandonClosure(point), Vector.empty, Vector.empty)
          case TxWriteReceipt.BodyPresent(_, _) if completed =>
            val (next, summary) = settled.finishCoverage(point, ClosureCompletion.Fetched)
            val age = settled.ebState.get(point).flatMap(_.onset).map(at - _)
            (
              next,
              Vector(LeiosAcquisition.EbTxs(point)),
              FetchEvent.BlockTxsAcquired(point, age) +:
                summary.map(FetchEvent.ClosureCompleted(point, _)).toVector
            )
          case TxWriteReceipt.BodyPresent(_, _) => (settled, Vector.empty, Vector.empty)
      ).flatMap(events =>
        recordConfirmed(point, landed, Map.empty, landed.keySet) *>
          offered(confirmed) *> facts.readiness.signal *> events.traverse_(observe)
      ) *> NonEmptyVector
        .fromVector(wrongSize.toVector)
        .traverse_(offsets => late(LeiosFetchFault.TxsWrongSize(point, offsets)))
    }

  /** `write` handed to the store's writer from a region: while the writer's queue is full it waits,
    * where whatever stops the region stops it. The store's refusal is a value, for the region to
    * end with.
    */
  private def submitted[R](write: LeiosWrite[R])(using
      region: Producer[F]
  ): F[Either[LeiosStoreError, LeiosPromise[F, R]]] =
    Handle
      .allow[LeiosStoreError](
        region
          .blocking(
            store.trySubmit(write).map {
              case LeiosSubmission.Accepted(promise) => promise.some
              case LeiosSubmission.Full()            => None
            }
          )(F.uncancelable(store.submit(write, _)))
          .map(_.asRight[LeiosStoreError])
      )
      .rescue(error => F.pure(error.asLeft))

  /** A settlement, its acquisitions told under the lock that orders them, and what it gives: the
    * state and what was told of it cannot be parted by a cancellation (`modifyMVarMasked`,
    * `Client/Replies.hs:741-744` at ee9649b0).
    */
  private def settle[X](
      change: FetchOutstanding[P] => (FetchOutstanding[P], Vector[LeiosAcquisition], X)
  ): F[X] =
    F.uncancelable(_ =>
      outstanding.evalModify(o =>
        val (next, acquired, value) = change(o)
        emit(acquired).as((next, value))
      )
    )

  /** `recordConfirmedBodyTxs` (`Client/Replies.hs:943-959` at ee9649b0): the transactions the store
    * confirmed at the point, each validated where it was captured so. Nothing where the cache has
    * let the point go, which takes nothing from the receipt.
    */
  private def recordConfirmed(
      point: EbPoint,
      refs: References,
      validated: Map[LeiosTxHash, VersionWord16],
      held: collection.Set[Int]
  ): F[Unit] =
    cache.insertLanded(
      point,
      refs.toVector.collect {
        case (off, (hash, _)) if held(off) =>
          (off, hash, validated.get(hash).fold(TxState.Inserted(()))(TxState.Validated(_)))
      }
    )

  private def bodyAcquired(point: EbPoint, eb: LeiosEb, from: AcquiredFrom): LeiosAcquisition =
    LeiosAcquisition.Eb(
      point,
      BytesSize.wrap(eb.encodedSize),
      Replies.bytesOf(Replies.references(eb)).toBigInt,
      from
    )

  private def storeFaults(using raise: Raise[F, E]): Raise[F, LeiosStoreError] =
    raise.contramap(storeFault)

  private def word32(size: BytesSize): Word32 = Word32.wrap(size.toLong)

object Replies:
  /** What became of the handling of an answer that is no fault of its peer. */
  enum Handled derives CanEqual:
    /** It ended, whether or not the answer was of use. */
    case Done

    /** The receipts' scope stopped it as the node fails, which ends the client too: the reference
      * throws to the client's own thread (`ReceiptTasks.hs:160-168` at ee9649b0).
      */
    case Stopped

  /** A body's transactions by offset (`refs`, `Client/Replies.hs:797` at ee9649b0). */
  type References = SortedMap[Int, (LeiosTxHash, BytesSize)]

  def references(eb: LeiosEb): References =
    SortedMap.from(eb.transactions.toVector.zipWithIndex.map { case ((hash, size), offset) =>
      offset -> (hash, BytesSize.wrap(size.toLong))
    })

  /** `lebTxsSize` of a body, or of some of its transactions: a sum of at most `maxTxsPerEb` 32-bit
    * sizes, which does not wrap a `Word64`.
    */
  private[node] def bytesOf(refs: References): Word64 =
    Word64.fromUnsigned(refs.values.foldLeft(0L)((sum, ref) => sum + ref._2.toLong))

  /** Who owns the jobs of an answer's request once its handler has run (`TxSubmission`,
    * `Client/Replies.hs:964-967` at ee9649b0), with what an answer without a write came to and what
    * arrived.
    */
  private enum Submission:
    /** An answer no honest peer sends. */
    case Invalid(fault: LeiosFetchFault)

    /** The store failed and took nothing; the node stops. */
    case Refused

    /** Nothing of it was needed. */
    case NotSubmitted(arrived: ArrivalBytes)

    /** The writer took it, and a receipt of the node settles it. */
    case ReceiptOwned(arrived: ArrivalBytes)

    /** The writer took it, and no receipt could be installed: the node stops. */
    case AcceptedAborting

  /** `validateLeiosBlock` (`Client/Replies.hs:470-490` at ee9649b0): the bytes hash to the endorser
    * block asked for, are within its bound, decode as `build` reads them, and list transactions
    * within theirs, in this order.
    */
  def validated(
      request: FetchRequest.Body,
      bytes: Bytes,
      build: ReferenceBuild
  ): Either[LeiosFetchFault, LeiosEb] =
    val point = request.point
    val bounds = request.bounds
    val received = EbHash.fromBytes(Blake2b.hash256.hash(bytes))
    val sent = BytesSize.wrap(bytes.size.toLong)
    for
      _ <- Either.cond(
        received == point.hash,
        (),
        LeiosFetchFault.BodyHashMismatch(point, received)
      )
      _ <- Either.cond(
        sent <= bounds.body,
        (),
        LeiosFetchFault
          .BlockTooBig(point, Word32.wrap(sent.toLong), Word32.wrap(bounds.body.toLong))
      )
      eb <- LeiosEb.decode(bytes, build).leftMap(LeiosFetchFault.BlockUndecodable(point, _))
      sizes = eb.transactions.toVector.map(_._2.toLong)
      closure = sizes.sum
      _ <- Either.cond(
        closure <= bounds.txs.toLong,
        (),
        LeiosFetchFault.ClosureTooBig(point, closure, Word32.wrap(bounds.txs.toLong))
      )
      largest = Word64.fromUnsigned(sizes.foldLeft(0L)(_.max(_)))
      _ <- Either.cond(
        largest.toBigInt <= bounds.referencedTx.toBigInt,
        (),
        LeiosFetchFault.TxDefinitelyTooBig(point, largest, bounds.referencedTx)
      )
    yield eb

  private[node] def txsFault(point: EbPoint, cause: LeiosTxsReplyFault): LeiosFetchFault =
    cause match
      case LeiosTxsReplyFault.WrongCount(requested, arrived) =>
        LeiosFetchFault.TxsCountMismatch(point, arrived, requested)
      case LeiosTxsReplyFault.JobByteSizeMismatch(job) =>
        LeiosFetchFault.JobByteSizeMismatch(point, job.toInt)
      case LeiosTxsReplyFault.JobCommitmentMismatch(job) =>
        LeiosFetchFault.JobCommitmentMismatch(point, job.toInt)
