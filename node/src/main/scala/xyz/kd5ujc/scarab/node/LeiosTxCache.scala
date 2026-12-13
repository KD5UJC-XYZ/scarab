// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncingHeader,
  InsertBodySummary,
  LeiosTxCacheIndex,
  ReferencesTxsByHash,
  VersionWord16
}
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.protocol.{EbHash, LeiosTxHash}
import xyz.kd5ujc.scarab.storage.LeiosEb

/** The node's LeiosTxCache (`LeiosTxCache`, `LeiosTxCache.hs` at ouroboros-consensus 2416493b, the
  * reference implementation's handle `newPureLeiosTxCache`, `:84-123`): the in-memory index of the
  * recent endorser blocks' announcements, bodies and transactions ([[LeiosTxCacheIndex]]) behind
  * one reference, each operation one atomic update of it. A transaction is recorded with nothing
  * when it is fetched (`()`) and with the major protocol version it was validated under
  * ([[VersionWord16]], rc-2026w49's key, ouroboros-consensus a65b396b) when the mempool, the forge
  * or the voting thread applied it; a body is recorded as the store holds it ([[LeiosEb]]), which
  * lists its transactions.
  *
  * Its sites, as the reference's: an announcement is inserted where the node first takes it
  * (`recordAnnouncementInTxCache`, `LeiosDemoLogic.hs:179-187`, from
  * `processAnnouncementCentrally`, `:1830`); a novel body under the fetch logic's lock
  * (`insertBody`, `:1003-1012`); a peer's transactions unapplied, and the mempool's applied with
  * the mempool's version (`processLeiosBlockTxs`, `:1561-1572`); the closure's transactions the
  * voting thread validated in full (`recordValidated`, `LeiosVoting.hs:558-565`); and the
  * announcements older than the slot the Leios store is collected at are evicted first
  * (`cdbsLeiosEvictTxCache`, `Background.hs:551-559`).
  */
final class LeiosTxCache[F[_]: Sync] private (index: Ref[F, LeiosTxCache.Index]):
  import LeiosTxCache.given

  /** `insertAnnouncement` of the header `rb` of `slot` announcing `eb`; what it evicts is dropped.
    */
  def insertAnnouncement(slot: BigInt, rb: RbHash, eb: EbHash): F[Unit] =
    index.update(_.insertAnnouncement(slot, rb, eb)._1)

  /** `recordAnnouncementInTxCache` (`LeiosDemoLogic.hs:179-187` at 2416493b): the announcement of
    * `anc`, keyed by its endorser block's slot, the announcing header's hash and the endorser
    * block's hash. A header's hash is a Blake2b-256 digest, so it is always an [[RbHash]].
    */
  def announced(anc: AnnouncingHeader): F[Unit] =
    val point = anc.fields.point
    RbHash
      .fromBytes(anc.headerHash)
      .traverse_(rb => insertAnnouncement(point.slot.toBigInt, rb, point.hash))

  /** `evictOlderThan` `slot`; what it evicts is dropped. */
  def evictOlderThan(slot: BigInt): F[Unit] = index.update(_.evictOlderThan(slot)._1)

  /** `insertBody` of `eb`'s body, with what its transactions were before. */
  def insertBody(eb: EbHash, body: LeiosEb): F[Option[InsertBodySummary]] =
    index.modify(_.insertBody(eb, body))

  /** Transactions a write landed, not known to be applied, in one update. One recorded as applied
    * already stays so (`insertLandedTxs` of `TxInserted`, `Leios/TxCache/API.hs:125-141` of
    * ouroboros-consensus d6856cd1).
    */
  def insertUnapplied(txs: Iterable[LeiosTxHash]): F[Unit] =
    index.update(i =>
      txs.foldLeft(i)((acc, h) =>
        acc.lookupTx(h) match
          case Some(Right(_))       => acc
          case Some(Left(_)) | None => acc.insertUnappliedTx(h, ())._1
      )
    )

  /** `withLockedInsertAppliedTx` of transactions validated under `protVer`, in one update. */
  def insertApplied(txs: Iterable[LeiosTxHash], protVer: VersionWord16): F[Unit] =
    index.update(i => txs.foldLeft(i)(_.insertAppliedTx(_, protVer)))

  /** [[insertApplied]], and how many of `txs` it newly records as validated under `protVer`: not
    * one the index no longer tracks (its endorser blocks evicted), which `insertAppliedTx` leaves
    * out, nor one it already held so.
    */
  def insertAppliedCounted(txs: Iterable[LeiosTxHash], protVer: VersionWord16): F[Int] =
    index.modify { before =>
      val after = txs.foldLeft(before)(_.insertAppliedTx(_, protVer))
      val held = Right(protVer)
      (
        after,
        txs.count(h => after.lookupTx(h).contains(held) && !before.lookupTx(h).contains(held))
      )
    }

  /** `withLookupTx`: the index as one read sees it, to look transactions up in. */
  def lookup: F[LeiosTxHash => Option[Either[Unit, VersionWord16]]] =
    index.get.map(i => i.lookupTx)

  /** The index, for tests and introspection. */
  def snapshot: F[LeiosTxCache.Index] = index.get

object LeiosTxCache:
  type Index = LeiosTxCacheIndex[Unit, VersionWord16, LeiosEb]

  /** A body's transactions are those its entries list, in its order. */
  given ReferencesTxsByHash[LeiosEb] = _.transactions.toVector.map(_._1)

  /** An empty cache (`emptyLeiosTxCacheIndex`). */
  def create[F[_]: Sync]: F[LeiosTxCache[F]] =
    Ref.of[F, Index](LeiosTxCacheIndex.empty).map(new LeiosTxCache(_))
