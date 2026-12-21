// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.{Applicative, Functor}
import cats.effect.Async
import cats.effect.std.Semaphore
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.txHashOrdering
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  BytesSize,
  EbFetchState,
  EbState,
  LeiosAcquisition,
  LeiosFetchLogic,
  LeiosFetchRequest,
  LeiosFetchStaticEnv,
  LeiosJobId,
  LeiosJobPool,
  LeiosReceiptSettlement,
  LeiosTxsReplyFault,
  TxState,
  VersionWord16
}
import xyz.kd5ujc.scarab.network.NetworkError
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetchFault, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{
  BodyWriteReceipt,
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LocalFill,
  TxWriteReceipt
}

/** What the node does with a LeiosFetch answer, and with an endorser block it forged
  * (`MiniProtocol/LeiosFetch/Client/Replies.hs:284-777` of ouroboros-consensus d6856cd1): checked,
  * accounted for in the fetch logic's state, written to `store`, and reported as acquired at its
  * point once the write has landed and the store confirmed it there. What the store did not confirm
  * is never reported, nor recorded in the transaction cache: a point promotion passed and left out
  * has nothing to fetch any more, and a transaction it did not confirm is fetched again
  * (`Client/Replies.hs:725-803,845-934,1108-1195` at ee9649b0).
  *
  * An answer that is not what was asked for raises [[NetworkError.LeiosFetchInvalidReply]], which
  * ends the connection. The store's failure is the node's own: it goes to `fatal`, which stops the
  * node, and is never charged to the peer.
  *
  * An answer is settled before the next one of its peer is taken: the client waits for its write to
  * land. A write that started, and what is recorded and reported once it lands, are one
  * uncancelable step, so a peer that goes meanwhile loses nothing of it.
  *
  * A write takes one of `slots`, which the node's writers share, and gives it back as it lands; an
  * answer waits for one, cancelably ([[LeiosFetchArrival.WriterQueueDepth]]).
  *
  * Not mirrored (#1573): what arrived is not traced.
  *
  * @param mempool
  *   the transactions of a body the node's mempool holds (`lfcMempoolTxs`), written with the body
  *   rather than fetched
  * @param prevalidate
  *   where a voting node offers a peer's transactions for pre-validation ([[LeiosPrevalidation]],
  *   an Improvement, #79), once their write landed; the offer only queues them
  */
final class LeiosFetchArrival[F[_], P](
    shared: LeiosFetchShared[F, P],
    store: LeiosStore[F],
    env: LeiosFetchStaticEnv,
    fatal: LeiosStoreError => F[Unit],
    slots: Semaphore[F],
    mempool: LeiosMempoolTxs[F],
    prevalidate: Option[(EbPoint, Vector[(Int, LeiosTxHash, Bytes)]) => F[Unit]] = None
)(using F: Async[F]):
  import LeiosFetchArrival.{BodyDisposition, ForgedWrite, checkedEb, landedAt, references, word32}

  /** `processLeiosBlock` (`Client/Replies.hs:284-386` at d6856cd1) of the bytes `peer` sent for
    * `request`. Their hash is checked first: these bytes either are the endorser block asked for or
    * they are not. They are decoded and held to the ledger's bounds at the point before the state
    * is taken, which the answers of every peer share.
    *
    * Under the state the request is refunded and the body judged. A refused body is held with
    * nothing to fetch, so that neither its closure nor the same bytes sent again cost anything more
    * at this point; it is never written, reported or offered onward. A body pruned meanwhile, or
    * settled first by another answer, is dropped. The size the peer offered is checked last, so
    * that the body is still taken: dropping it would let a peer deny the node an endorser block by
    * misstating its own offer.
    */
  def block(peer: LeiosPeerLifetimeId[P], request: LeiosFetchRequest.Block, bytes: Bytes)(using
      Raise[F, NetworkError]
  ): F[Unit] =
    val point = request.point
    val sent = BytesSize.wrap(bytes.size.toLong)
    val received = EbHash.fromBytes(Blake2b.hash256.hash(bytes))
    for
      _ <- fault(LeiosFetchFault.BodyHashMismatch(point, received)).unlessA(received == point.hash)
      verdict = checkedEb(request, sent, bytes)
      disposition <- shared.outstanding.evalModify { o =>
        val cleaned = LeiosFetchLogic.refundEbRequest(peer, point, request.offeredSize, o)
        verdict match
          case Left(refused) =>
            F.pure(
              (
                cleaned.acquireEbBody(point, LeiosJobPool.empty),
                BodyDisposition.Refused(refused): BodyDisposition
              )
            )
          case Right(eb) =>
            o.ebState.get(point).map(_.fetch) match
              case Some(EbFetchState.NoBody) =>
                shared.txCache
                  .insertBody(point, eb)
                  .map((_, located) => (cleaned, BodyDisposition.ToWrite(eb, located)))
              case Some(EbFetchState.BodyAcquired(_)) | None =>
                F.pure((cleaned, BodyDisposition.Discarded))
      }
      _ <- shared.wake
      _ <- disposition match
        case BodyDisposition.Refused(refused)     => fault[Unit](refused)
        case BodyDisposition.Discarded            => F.unit
        case BodyDisposition.ToWrite(eb, located) => writeBody(point, eb, located)
      _ <- fault(
        LeiosFetchFault.BlockWrongSize(point, word32(request.offeredSize), word32(sent))
      ).whenA(sent != request.offeredSize)
    yield ()

  /** `processLeiosBlockTxs` (`Client/Replies.hs:650-735` at d6856cd1) of the transactions `peer`
    * sent for `request`. The number of them and the size of every job are checked first, without
    * hashing, so that a peer that sends too much is punished even for a job completed since. Only
    * jobs still pending are hashed and written. The state is not held through either, so it may be
    * stale by then, harmlessly: a completed job never becomes pending again, and a transaction
    * written again is the same bytes.
    *
    * The request is refunded as soon as it is read, as a body's is; its jobs stay this peer's until
    * the write lands. Nothing is written where no job is pending any more (`NotSubmitted`,
    * `Client/Replies.hs:1065-1067` at ee9649b0). Transactions the store refused for their size are
    * the peer's fault, raised once the rest is settled: the commitment of each job is checked
    * before, so this is not expected (`Client/Replies.hs:1112-1115` at ee9649b0).
    */
  def blockTxs(
      peer: LeiosPeerLifetimeId[P],
      request: LeiosFetchRequest.BlockTxs,
      txs: Vector[Bytes]
  )(using Raise[F, NetworkError]): F[Unit] =
    val point = request.point
    val batchBytes = BytesSize.wrap(txs.foldLeft(0L)(_ + _.size.toLong))
    def checked[A](result: Either[LeiosTxsReplyFault, A]): F[A] =
      result.fold(cause => fault(LeiosFetchArrival.txsFault(point, cause)), F.pure)
    for
      aligned <- checked(LeiosFetchLogic.alignedReply(request, txs))
      _ <- request.jobs.toSortedMap.toVector.traverse_((i, job) =>
        checked(LeiosFetchLogic.checkJobSize(aligned, LeiosJobId(i), job))
      )
      refunded <- shared.outstanding.updateAndGet(
        LeiosFetchLogic.refundTxRequest(peer, batchBytes, _)
      )
      _ <- shared.wake
      ingested <- LeiosFetchLogic
        .pendingJobs(request, refunded)
        .toVector
        .flatTraverse((i, job) =>
          checked(LeiosFetchLogic.checkJobCommitment(aligned, LeiosJobId(i), job))
        )
      _ <- NonEmptyVector
        .fromVector(ingested)
        .fold(
          settleTxs(peer, request, TxWriteReceipt.BodyPresent(SortedSet.empty, SortedSet.empty))
        )(
          writeTxs(peer, request, _)
        )
    yield ()

  /** The transactions `ingested` of a request written, then what the store says of them settled
    * ([[settleTxs]]).
    */
  private def writeTxs(
      peer: LeiosPeerLifetimeId[P],
      request: LeiosFetchRequest.BlockTxs,
      ingested: NonEmptyVector[(Int, LeiosTxHash, Bytes)]
  )(using Raise[F, NetworkError]): F[Unit] =
    val point = request.point
    landed(
      store.writeTxs(point, SortedMap.from(ingested.iterator.map((off, _, bytes) => off -> bytes)))
    ) { receipt =>
      val (confirmed, wrongSize) = receipt match
        case TxWriteReceipt.BodyUnavailable => (SortedSet.empty[Int], SortedSet.empty[Int])
        case TxWriteReceipt.BodyPresent(held, refused) => (held, refused)
      val held = ingested.filter((off, _, _) => confirmed(off))
      // once the write landed, so that the cache holds a transaction only once the store does
      shared.txCache.insertLandedTxs(
        point,
        held.map((off, h, _) => off -> h),
        TxState.Inserted(())
      ) *>
        // and pre-validation likewise records a transaction only where a write landed it
        prevalidate.traverse_(_(point, held)) *>
        settleTxs(peer, request, receipt) *>
        NonEmptyVector
          .fromVector(wrongSize.toVector)
          .traverse_(offsets => fault[Unit](LeiosFetchFault.TxsWrongSize(point, offsets)))
    }

  /** `acquireForgedEb` (`Client/Replies.hs:576-648` at d6856cd1): an endorser block the node's own
    * forge produced, announced by `anc`, taken in as one that arrived with no peer. Its body goes
    * into the transaction cache and is written together with its whole closure; once that landed,
    * the closure's transactions are recorded as validated under the forge's version, the endorser
    * block is held with no job left, and what was not yet reported at its point is. Its bytes are
    * not checked: the forge built the body from these very transactions.
    *
    * The announcement first takes its election's focus, as a peer's would, unless the election is
    * pruned or focused already, and before anything is written (`registerAnnouncement`, which
    * `submitForge` of `withLeiosFetchWorkers` waits for, `Kernel.hs:569-591, 660-673` at ee9649b0):
    * so the election is focused whatever the write then reports. One already pruned is neither
    * cached nor written (`submitForge`). At a point the store has nothing at, promotion having
    * passed it, nothing is recorded or reported, and nothing is fetched there. One pruned during
    * the write is left alone, whatever the store says. A write confirmed in part at a point still
    * current is the store's defect, which stops the node (`settleForgedEb`,
    * `Client/Replies.hs:839-934` at ee9649b0).
    */
  def forged(anc: LeiosAnnouncementToFocus, eb: ForgedLeiosEb): F[Unit] =
    val el = anc.fields.election
    val point = EbPoint(el.slot, eb.point.hash)
    val refs = references(eb.body)
    val written = shared.txCache.insertBody(point, eb.body) *> landed(
      store
        .writeEbBody(
          point,
          eb.body,
          Vector.empty,
          SortedMap.from(eb.closure.toVector.zipWithIndex.map { case ((_, bytes), off) =>
            off -> bytes
          })
        )
        .flatMap(forgedWrite(point, refs.keySet, _))
    ) {
      case ForgedWrite.Held =>
        shared.txCache.insertLandedTxs(
          point,
          refs.view.mapValues(_._1),
          TxState.Validated(eb.txsProtVer)
        ) *>
          shared.settle(
            _.holdForgedEb(
              el,
              point.hash,
              BytesSize.wrap(eb.body.encodedSize),
              LeiosFetchArrival.closureBytes(eb.body)
            )
          ) *> shared.wake
      case ForgedWrite.Retired =>
        shared.settle(o => (LeiosReceiptSettlement.retireForged(point, o), Vector.empty)) *>
          shared.wake
    }
    shared.outstanding.modify(_.announced(anc.fields, anc.onset)).flatMap(shared.wake.whenA(_)) *>
      shared.outstanding.get.map(_.isPruned(point.slot)).ifM(F.unit, written)

  /** What the write of a forged endorser block listing `offsets` left at its point. */
  private def forgedWrite(
      point: EbPoint,
      offsets: scala.collection.Set[Int],
      receipt: BodyWriteReceipt
  )(using Raise[F, LeiosStoreError]): F[ForgedWrite] =
    shared.outstanding.get.map(_.isPruned(point.slot)).flatMap { pruned =>
      receipt match
        case BodyWriteReceipt.BodyPresent(held) if !pruned =>
          val confirmed = offsets & held
          if confirmed.sizeIs == offsets.size then F.pure(ForgedWrite.Held)
          else
            LeiosStoreError
              .ForgedWriteIncomplete(point, offsets.size, confirmed.size)
              .raise[F, ForgedWrite]
        case BodyWriteReceipt.BodyPresent(_) | BodyWriteReceipt.BodyUnavailable =>
          F.pure(ForgedWrite.Retired)
    }

  /** `writeBodyWithLocalTxs` (`Client/Replies.hs:480-556` at d6856cd1), then [[settleBody]]: the
    * body written with those of its transactions the node holds, so that none of them is fetched:
    * those its mempool holds, and the others that landed at another endorser block (`located`),
    * which the store copies from there. One the mempool holds is given rather than copied: its
    * bytes are in memory. The store writes one given only at the size the body declares for it, and
    * copies one only if the bytes it finds hash to the transaction the body lists. Those the
    * mempool gave that the write landed are recorded as validated under the mempool's version,
    * before the closure is reported, so that a vote it wakes finds them tagged.
    */
  private def writeBody(
      point: EbPoint,
      eb: LeiosEb,
      located: SortedMap[Int, TxLocation]
  ): F[Unit] =
    val refs = references(eb)
    mempool(SortedSet.from(refs.values.map(_._1))).flatMap { pool =>
      val pooled = refs.flatMap { case (off, (hash, _)) => pool.held.get(hash).map(off -> _) }
      val fills = (located -- pooled.keySet).toVector.map(LocalFill(_, _))
      landed(store.writeEbBody(point, eb, fills, pooled)) {
        case BodyWriteReceipt.BodyPresent(held) =>
          val validated = landedAt(refs, pooled.keySet & held)
          pool.protVer.traverse_(v =>
            shared.txCache.insertLandedTxs(point, validated, TxState.Validated(v))
          ) *>
            settleBody(point, eb, held)
        case BodyWriteReceipt.BodyUnavailable =>
          shared.settle(o =>
            (LeiosReceiptSettlement.retireUnavailable(point, o), Vector.empty)
          ) *> shared.wake
      }
    }

  /** `settleBody` (`Client/Replies.hs:398-478` at d6856cd1): the body is held at its point, with
    * jobs for the transactions the point does not hold yet, and what is acquired is reported.
    * Nothing where the point was pruned meanwhile, or another answer with the body settled first.
    *
    * The store confirmed the body as its write committed, which keeps nothing there: a promotion
    * and a collection since can have taken it before this report is read, as [[LeiosAcquisition]]
    * allows (`Client/Replies.hs:710-724` at ee9649b0).
    */
  private def settleBody(point: EbPoint, eb: LeiosEb, held: SortedSet[Int]): F[Unit] =
    val refs = references(eb)
    val jobs = LeiosJobPool.of(env.maxJobBytesSize, env.maxJobTxCount, refs -- held)
    shared.settle(o =>
      o.ebState.get(point) match
        case Some(EbState(onset, EbFetchState.NoBody)) =>
          val body = LeiosAcquisition.Eb(
            point,
            BytesSize.wrap(eb.encodedSize),
            LeiosFetchArrival.closureBytes(eb),
            AcquiredFrom.Fetched(onset)
          )
          (
            o.acquireEbBody(point, jobs),
            body +: Option.when(jobs.isEmpty)(LeiosAcquisition.EbTxs(point)).toVector
          )
        case Some(EbState(_, EbFetchState.BodyAcquired(_))) | None => (o, Vector.empty)
    ) *> shared.txCache.insertLandedTxs(
      point,
      landedAt(refs, held),
      TxState.Inserted(())
    ) *> shared.wake

  /** `settleTxs` (`Client/Replies.hs:1108-1181` at ee9649b0): the request's jobs whose every
    * transaction the store confirmed are retired, the others fetched again, and the closure
    * reported if this left the point no job. Where the store has no body at the point, or refused
    * transactions for their size, nothing more is fetched there and nothing is reported.
    */
  private def settleTxs(
      peer: LeiosPeerLifetimeId[P],
      request: LeiosFetchRequest.BlockTxs,
      receipt: TxWriteReceipt
  ): F[Unit] =
    val point = request.point
    def jobsOf(states: SortedMap[EbPoint, EbState]): Option[LeiosJobPool] =
      states.get(point).map(_.fetch).flatMap {
        case EbFetchState.BodyAcquired(jobs) => Some(jobs)
        case EbFetchState.NoBody             => None
      }
    shared.settle { o =>
      def settled(confirmed: SortedSet[Int]) =
        LeiosReceiptSettlement.settleTxRequest(peer, request, confirmed, o)
      receipt match
        case TxWriteReceipt.BodyUnavailable =>
          val next = LeiosReceiptSettlement.retireUnavailable(point, settled(SortedSet.empty))
          (next, Vector.empty)
        case TxWriteReceipt.BodyPresent(confirmed, wrongSize) if wrongSize.nonEmpty =>
          (LeiosReceiptSettlement.abandonClosure(point, settled(confirmed)), Vector.empty)
        case TxWriteReceipt.BodyPresent(confirmed, _) =>
          val next = settled(confirmed)
          val completed =
            jobsOf(o.ebState).exists(!_.isEmpty) && jobsOf(next.ebState).exists(_.isEmpty)
          (next, Option.when(completed)(LeiosAcquisition.EbTxs(point)).toVector)
    } *> shared.wake

  /** `write` on a slot of the writers' queue, waited for cancelably, then `settle` of what it gave,
    * write and settling one uncancelable step. The slot is given back as the write lands.
    *
    * The store's failure goes to `fatal` on a fiber of its own, as the reference's writer thread
    * reports its own failure whatever becomes of the client that submitted the write
    * (`leiosdb-writer`, `Storage/LeiosDB/Impl/SQLite.hs:302-322` at d6856cd1): a client stopped
    * during the write neither hides the failure nor waits for its report. It stops the node, so the
    * slot of a write that failed is not given back.
    */
  private def landed[A](write: Raise[F, LeiosStoreError] ?=> F[A])(settle: A => F[Unit]): F[Unit] =
    F.uncancelable(poll =>
      poll(slots.acquire) *> Handle
        .allow[LeiosStoreError](write.map(_.asRight[LeiosStoreError]))
        .rescue(e => F.pure(e.asLeft[A]))
        .flatMap(
          _.fold(
            e => F.start(fatal(e)).flatMap(reporting => poll(reporting.joinWithUnit)),
            a => slots.release *> settle(a)
          )
        )
    )

  private def fault[A](f: LeiosFetchFault)(using Raise[F, NetworkError]): F[A] =
    NetworkError.LeiosFetchInvalidReply(f).raise[F, A]

object LeiosFetchArrival:
  /** What is done with a body, decided while the state is held (`BodyDisposition`,
    * `Client/Replies.hs:388-396` at d6856cd1).
    */
  private enum BodyDisposition:
    /** Beyond its point's bounds, or undecodable, so never written. */
    case Refused(fault: LeiosFetchFault)

    /** No longer wanted. */
    case Discarded

    /** Wanted, with where the transaction cache knows its transactions to be. */
    case ToWrite(eb: LeiosEb, located: SortedMap[Int, TxLocation])

  /** What the write of an endorser block of the node's own forge left at its point. */
  private enum ForgedWrite:
    /** The body and every transaction, at a point still current. */
    case Held

    /** Nothing to report: the point is pruned, or the store has no body there. */
    case Retired

  /** `validateLeiosBlock` (`Client/Replies.hs:468-490` at e77b540d): the body held to its point's
    * bound, then decoded, then the transactions it lists held to the closure's, then its largest
    * reference to the bound `maxTxSize` gives (`ExnLeiosTxDefinitelyTooBig`), all before the body
    * is cached or any job made.
    */
  private def checkedEb(
      request: LeiosFetchRequest.Block,
      sent: BytesSize,
      bytes: Bytes
  ): Either[LeiosFetchFault, LeiosEb] =
    val point = request.point
    val bounds = request.bounds
    if sent > bounds.body then
      Left(LeiosFetchFault.BlockTooBig(point, word32(sent), word32(bounds.body)))
    else
      LeiosEb.decode(bytes).leftMap(LeiosFetchFault.BlockUndecodable(point, _)).flatMap { eb =>
        // a `Word64` sum of at most `maxTxsPerEndorserBlock` 32-bit sizes, so it never wraps
        val closure = eb.transactions.foldLeft(0L)(_ + _._2.toLong)
        // `lebMaxSizeOfReferencedTx` of the body: its largest reference, zero for none
        val largest =
          Word64.fromUnsigned(eb.transactions.foldLeft(0L)((m, ref) => m.max(ref._2.toLong)))
        if closure > bounds.txs.toLong then
          Left(LeiosFetchFault.ClosureTooBig(point, closure, word32(bounds.txs)))
        else if largest.toBigInt > bounds.referencedTx.toBigInt then
          Left(LeiosFetchFault.TxDefinitelyTooBig(point, largest, bounds.referencedTx))
        else Right(eb)
      }

  private def txsFault(point: EbPoint, cause: LeiosTxsReplyFault): LeiosFetchFault = cause match
    case LeiosTxsReplyFault.WrongCount(requested, arrived) =>
      LeiosFetchFault.TxsCountMismatch(point, arrived, requested)
    case LeiosTxsReplyFault.JobByteSizeMismatch(job) =>
      LeiosFetchFault.JobByteSizeMismatch(point, job.toInt)
    case LeiosTxsReplyFault.JobCommitmentMismatch(job) =>
      LeiosFetchFault.JobCommitmentMismatch(point, job.toInt)

  /** The body's transactions by offset (`refs`, `Client/Replies.hs:476` at d6856cd1). */
  def references(eb: LeiosEb): SortedMap[Int, (LeiosTxHash, BytesSize)] =
    SortedMap.from(eb.transactions.toVector.zipWithIndex.map { case ((hash, size), offset) =>
      offset -> (hash, BytesSize.wrap(size.toLong))
    })

  /** The body's transactions at `offsets`. */
  private def landedAt(
      refs: SortedMap[Int, (LeiosTxHash, BytesSize)],
      offsets: scala.collection.Set[Int]
  ): Vector[(Int, LeiosTxHash)] =
    offsets.toVector.flatMap(off => refs.get(off).map((h, _) => off -> h))

  /** `lebTxsSize` of the body: the sum of the sizes it lists. */
  private def closureBytes(eb: LeiosEb): BigInt =
    eb.transactions.foldLeft(BigInt(0))(_ + _._2.toLong)

  private def word32(size: BytesSize): Word32 = Word32.wrap(size.toLong)

  /** `writerQueueDepth` (`Storage/LeiosDB/Impl/SQLite/WriteQueue.hs:163-176` at ouroboros-consensus
    * d6856cd1): a slot for each of 20 upstream peers' fetch clients, 3 for the forge, 4 for
    * maintenance and 2 to spare. The reference frees a slot as its writer takes the write; here it
    * is held until the write lands (a Deviation, 2026-11-21).
    */
  val WriterQueueDepth: Long = 29

/** Of the transactions asked for, those the node's mempool holds (`lfcMempoolTxs`,
  * `Client/Replies.hs:163-165` at ouroboros-consensus d6856cd1).
  */
trait LeiosMempoolTxs[F[_]]:
  def apply(txs: SortedSet[LeiosTxHash]): F[LeiosMempoolTxs.Held]

object LeiosMempoolTxs:
  /** The bytes of those held, by hash, and the major protocol version the mempool validated them
    * all under, none where it names none (`LeiosMempoolTxs` there).
    */
  final case class Held(held: SortedMap[LeiosTxHash, Bytes], protVer: Option[VersionWord16])

  /** `leiosTxsInMempool` of the mempool whose index `readIndex` reads, once a body. */
  def of[F[_]: Functor](readIndex: F[LeiosTxIndex]): LeiosMempoolTxs[F] =
    txs =>
      readIndex.map(index =>
        Held(SortedMap.from(txs.view.flatMap(h => index.txs.get(h).map(h -> _))), index.protVer)
      )

  /** `noMempoolTxsAndVersion0` (`Client/Replies.hs:571-574` at d6856cd1): nothing held. */
  def none[F[_]: Applicative]: LeiosMempoolTxs[F] =
    _ => Applicative[F].pure(Held(SortedMap.empty, None))
