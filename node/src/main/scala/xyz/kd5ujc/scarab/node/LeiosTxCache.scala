// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.Monoid
import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.consensus.leios.fetch.ArrivalBytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  InsertBodySummary,
  LeiosTxCacheIndex,
  TxArrivalPrior,
  TxState,
  VersionWord16
}
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.LeiosEb

/** The node's LeiosTxCache (`LeiosTxCache`, `Ouroboros/Consensus/Leios/TxCache/API.hs:85-153` at
  * ouroboros-consensus d6856cd1, the reference implementation's handle `newPureLeiosTxCache`,
  * `Leios/TxCache.hs:52-93`): the in-memory index of the recent endorser blocks' bodies and
  * transactions ([[LeiosTxCacheIndex]]) behind one reference, each operation one atomic update of
  * it. A transaction is recorded with nothing when it is fetched (`()`) and with the major protocol
  * version it was validated under ([[VersionWord16]]) when the mempool, the forge or the voting
  * thread applied it.
  *
  * Its sites, as the reference's: a body under the fetch logic's lock, or the forge's before its
  * write, and the transactions of each write once it landed (`MiniProtocol/LeiosFetch/Client/
  * Replies.hs`); the transactions the voting thread validated in full (`recordTxCache`,
  * `Leios/Voting.hs:489-497` at ee9649b0); and it is evicted as the fetch state is pruned to the
  * ledger's immutable tip (`pruneLeiosFetchToImmTip`, `MiniProtocol/LeiosFetch/Kernel.hs:643-670`).
  */
final class LeiosTxCache[F[_]: Sync] private (index: Ref[F, LeiosTxCache.Index]):
  /** `evictOlderThan` `slot`; what it evicts is dropped. */
  def evictOlderThan(slot: Word64): F[Unit] = index.update(_.evictOlderThan(slot)._1)

  /** `insertBody` of `eb` 's body at `point`: what the cache held of its transactions, and where
    * each landed at a retained point, by its offset in the body.
    */
  def insertBody(
      point: EbPoint,
      eb: LeiosEb
  ): F[(Option[InsertBodySummary], SortedMap[Int, TxLocation])] =
    index.modify(_.insertBody(point, eb.transactions.toVector.map(_._1)))

  /** `insertLandedTxs`: a write landed these transactions at `point`, each at its offset in the
    * body, all with the state `state`. Nothing where the point is not retained.
    */
  def insertLandedTxs(
      point: EbPoint,
      txs: Iterable[(Int, LeiosTxHash)],
      state: LeiosTxCache.State
  ): F[Unit] = index.update(LeiosTxCache.landed(_, point, txs, state))

  /** [[insertLandedTxs]] of transactions each with its own state, in one step. */
  def insertLanded(
      point: EbPoint,
      txs: Iterable[(Int, LeiosTxHash, LeiosTxCache.State)]
  ): F[Unit] =
    index.update(txs.foldLeft(_) { case (acc, (off, h, state)) =>
      acc.insertLandedTx(point, off, h, state)._1
    })

  /** [[insertLandedTxs]] of transactions of these sizes, and their bytes by what the cache held of
    * each as it was recorded: of one that comes twice, the second is redundant (`insertLandedTxs`,
    * ouroboros-consensus ea09ca5b `Ouroboros/Consensus/Leios/TxCache.hs:81-88`, whose clients
    * classify an answer once its write landed).
    */
  def insertArrived(
      point: EbPoint,
      txs: Vector[(Int, LeiosTxHash, BytesSize)],
      state: LeiosTxCache.State
  ): F[ArrivalBytes] =
    index.modify(before =>
      txs.foldLeft((before, Monoid[ArrivalBytes].empty)) { case ((acc, arrived), (off, h, size)) =>
        val (after, prior) = acc.insertLandedTx(point, off, h, state)
        (after, arrived |+| LeiosTxCache.arrival(prior, size))
      }
    )

  /** `classifyTxs` (ouroboros-consensus ee9649b0 `Leios/TxCache/API.hs:125`): the bytes of these
    * transactions by what the cache holds of them now.
    */
  def classifyTxs(point: EbPoint, txs: Vector[(LeiosTxHash, BytesSize)]): F[ArrivalBytes] =
    index.get.map(_.classifyTxs(point, txs))

  /** [[insertLandedTxs]] of transactions validated under `protVer`, and how many of them it newly
    * records so: not one of a point no longer retained, nor one already held so.
    */
  def insertValidatedCounted(
      point: EbPoint,
      txs: Iterable[(Int, LeiosTxHash)],
      protVer: VersionWord16
  ): F[Int] =
    val state = TxState.Validated(protVer)
    index.modify { before =>
      val after = LeiosTxCache.landed(before, point, txs, state)
      val held = Some(state)
      (after, txs.count((_, h) => after.lookupTx(h) == held && before.lookupTx(h) != held))
    }

  /** `withLookupTx`: the index as one read sees it, to look transactions up in. */
  def lookup: F[LeiosTxHash => Option[LeiosTxCache.State]] = index.get.map(i => i.lookupTx)

  /** The index, for tests and introspection. */
  def snapshot: F[LeiosTxCache.Index] = index.get

object LeiosTxCache:
  type Index = LeiosTxCacheIndex[Unit, VersionWord16]
  type State = TxState[Unit, VersionWord16]

  private def landed(
      index: Index,
      point: EbPoint,
      txs: Iterable[(Int, LeiosTxHash)],
      state: State
  ): Index =
    txs.foldLeft(index) { case (acc, (off, h)) => acc.insertLandedTx(point, off, h, state)._1 }

  /** `bucketTxArrival` (ouroboros-consensus ea09ca5b
    * `Ouroboros/Consensus/Leios/TxCache/API.hs:189-193`): the bytes of a transaction by what the
    * cache held of it before.
    */
  private def arrival(prior: TxArrivalPrior, size: BytesSize): ArrivalBytes = prior match
    case TxArrivalPrior.Evicted   => ArrivalBytes.evicted(size)
    case TxArrivalPrior.WasAbsent => ArrivalBytes.good(size)
    case TxArrivalPrior.WasHeld   => ArrivalBytes.extra(size)

  /** An empty cache (`emptyLeiosTxCacheIndex`). */
  def create[F[_]: Sync]: F[LeiosTxCache[F]] =
    Ref.of[F, Index](LeiosTxCacheIndex.empty).map(new LeiosTxCache(_))
