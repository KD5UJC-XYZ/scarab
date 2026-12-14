// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.mtl.Raise
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Fill the transaction at `offset` of a body from the bytes another endorser block holds
  * (`LocalFill`, `Storage/LeiosDB/API.hs:173-175` at 2416493b).
  */
final case class LocalFill(offset: Int, source: TxLocation)

/** The status of a row of the volatile partition: the `status` column of the reference's
  * `leios.vol.db` (`Storage/LeiosDB/Impl/SQLite/Schema.hs:20-23` at 2416493b). A row is
  * [[Volatile]] when announced; [[Certified]] once a certifying block that becomes immutable
  * promotes its endorser block (the reference's pinned row, awaiting the copier); [[Copied]] once
  * the copier copied the endorser block into the immutable partition; and [[Marked]] once a
  * collection marked it for the sweeper, which removes the hash from the volatile partition when
  * all its rows are marked. The store's own collection marks and sweeps in one write, so a row is
  * marked only as read from a reference's database whose sweep had not run.
  */
enum EbStatus(val code: Byte) derives CanEqual:
  case Volatile extends EbStatus(0)
  case Certified extends EbStatus(1)
  case Copied extends EbStatus(2)
  case Marked extends EbStatus(3)

object EbStatus:
  def fromCode(code: Byte): Option[EbStatus] = values.find(_.code == code)

/** A record of the Leios store that does not decode. */
enum LeiosRecord derives CanEqual:
  case Format, PointKey, PointValue, TxKey

/** Why an operation on the Leios store failed. */
enum LeiosStoreError extends DomainError:
  /** An endorser-block hash that is not 32 bytes: the store's keys hold `PackedBytes 32` hashes. */
  case HashLength(found: Int)

  /** The directory holds a RocksDB database whose column families are not the store's. */
  case ForeignDatabase(families: Vector[Bytes])

  /** The store's format record is missing. */
  case FormatMissing

  /** The store records another format or version (`found`, as stored): it is not opened, and
    * nothing is migrated.
    */
  case UnknownFormat(found: Bytes)

  /** A stored record that does not decode (`key`, as stored). */
  case Corrupt(record: LeiosRecord, key: Bytes)

  /** A stored body that does not decode. */
  case CorruptBody(hash: EbHash, cause: LeiosEb.Error)

  /** An import of `point`, whose body or written transactions are not those the store holds for its
    * hash: it holds one set per hash (#1690).
    */
  case PointStatesDiffer(point: EbPoint)

  /** Endorser blocks to promote that neither partition holds whole. */
  case IncompleteClosures(points: NonEmptyVector[EbPoint])

  /** The store was released. */
  case Closed

  /** RocksDB or the operating system failed. */
  case Io(cause: Throwable)

  def message: String = this match
    case HashLength(n) => s"an endorser-block hash of $n bytes, not 32"
    case ForeignDatabase(found) =>
      s"not a Leios store: its column families are ${found.map(_.hex).mkString(", ")}"
    case FormatMissing => "the Leios store has no format record"
    case UnknownFormat(found) =>
      val expected = RocksLeiosStore.FormatRecord.hex
      s"the Leios store records format ${found.hex}, this build reads $expected"
    case Corrupt(record, key) => s"a Leios store record ($record) does not decode at key ${key.hex}"
    case CorruptBody(hash, e) => s"the stored body of ${hash.bytes.hex} does not decode: $e"
    case PointStatesDiffer(point) =>
      s"the store cannot keep ${point.hash.bytes.hex} at slot ${point.slot.toBigInt}: another of its " +
        "points holds another body or other transactions"
    case IncompleteClosures(points) =>
      val named = points.map(p => s"${p.hash.bytes.hex} at slot ${p.slot.toBigInt}")
      s"no complete closure to promote for ${named.toVector.mkString(", ")}"
    case Closed => "the Leios store is closed"
    case Io(e)  => s"the Leios store failed: ${e.getMessage}"

/** The store of endorser blocks: their points, bodies and transactions, mirroring the reference's
  * `LeiosDbReader` and `LeiosDbWriter` (ouroboros-consensus d6856cd1
  * `Storage/LeiosDB/API.hs:82-171`). Writes are serialised, as the reference's single write queue
  * serialises them, and return once they are done, as its `Promise` s do. A write never says which
  * endorser blocks it completed: what is acquired, and at which point, is for LeiosFetch to know
  * (`API.hs:157-159`).
  *
  * A point's row is its own, but the layout still holds one body and one closure per hash, where
  * the reference holds them per point (#1688). So a body written at a point finds held what another
  * point of its hash holds, and says so.
  */
trait LeiosStore[F[_]]:
  /** Store a body at this point, recording the point in the volatile partition whether or not the
    * body is held already, and fill what it can from local bytes in the same write (`writeEbBody`,
    * `sqlInsertEbBody`, ouroboros-consensus d6856cd1 `Storage/LeiosDB/API.hs:125-153` and
    * `Impl/SQLite/Insert.hs:67-157`): `txs`, the transactions the writer holds, by offset, each
    * written as [[writeTxs]] would; and at the other offsets the `fills`, each copied only if the
    * source's bytes hash to the transaction this body lists there. Fills allocate the closure,
    * whether they fill anything or not.
    *
    * The bytes of `txs` must hash to the transactions the body lists at their offsets: it is not
    * checked. Returns the offsets at which the point holds its transactions once the write is done:
    * those filled or given, and those held already.
    *
    * Nothing is written, and no offset returned, at a point promotion passed
    * ([[promoteToImmutable]]).
    */
  def writeEbBody(
      point: EbPoint,
      body: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  )(using Raise[F, LeiosStoreError]): F[SortedSet[Int]]

  /** Store transactions of the endorser block at this point in its volatile closure, by offset,
    * allocating the closure if none is (`writeTxs`, `sqlInsertTxs`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/API.hs:154-169` and `Impl/SQLite/Insert.hs:159-206`). All are dropped if the
    * volatile partition holds no body at the point; one is dropped if its offset is not in the
    * body, or its size is not the one the body declares. Nothing else is checked: the bytes must
    * hash to the transaction the body lists at their offset.
    */
  def writeTxs(point: EbPoint, txs: SortedMap[Int, Bytes])(using Raise[F, LeiosStoreError]): F[Unit]

  /** The body as stored, its encoding (`lookupEbBody`): the volatile partition's if it holds it at
    * this very point, and otherwise the immutable one's, which is found by the point's hash, as
    * that partition keeps a row of the hash's newest slot and not of the certified one (#1688).
    */
  def lookupEbBody(point: EbPoint)(using Raise[F, LeiosStoreError]): F[Option[Bytes]]

  /** The transactions' hashes and bytes in body order, if the closure is complete
    * (`lookupEbClosure`): the volatile partition's if it holds the body at this very point and its
    * whole closure, and otherwise the immutable partition's, if it holds the body and every
    * transaction, as it does for an endorser block copied whole, evicted and fetched again in part.
    * The closure block application applies.
    */
  def lookupEbClosure(point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[Vector[(LeiosTxHash, Bytes)]]]

  /** The closure if the node has downloaded it, as the reference's reader gives it
    * (`lookupEbClosure`, `Impl/SQLite.hs:227-239` at ouroboros-consensus 2416493b): none while the
    * volatile partition holds the body at this point and not its whole closure (the reference's
    * `Missing`, which an endorser block enters with its body, `Impl/SQLite/Insert.hs:143-150`, and
    * leaves when its closure is complete, `:312-320`, or it is swept, `Impl/SQLite.hs:453-457`),
    * and otherwise the closure of the partition that holds the body, the volatile one first
    * (`sqlLookupEbClosure`, `Impl/SQLite/Read.hs:136-139`), if every transaction is written in it.
    * That is the reference's answer for what the store holds once each write has landed; around a
    * write, the reference's reader, which reads `Missing` apart from the partitions, can answer
    * nothing a moment longer. It differs from [[lookupEbClosure]] only for an endorser block copied
    * whole, evicted and fetched again in part, which it reads as not downloaded while the volatile
    * partition holds that body. That pin's forger reads it to decide whether it certifies
    * (`decideLeiosCertify`, `NodeKernel/Forge.hs:344-360`); Scarab's certifies without it, as
    * rc-2026w49's, and reads it to tell whether the certifying block can carry transactions. The
    * closure the forger applies, also for a block it prepares, is [[lookupEbClosure]]'s.
    */
  def lookupDownloadedEbClosure(point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[Vector[(LeiosTxHash, Bytes)]]]

  /** The transactions at the given offsets that the endorser block at this point holds
    * (`batchRetrieveTxs`, ouroboros-consensus d6856cd1 `Storage/LeiosDB/API.hs:98-102`): an offset
    * the body does not list, or whose transaction is not written, is absent. They are read from the
    * partition [[lookupEbBody]] reads the body from.
    */
  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[F, LeiosStoreError]
  ): F[SortedMap[Int, Bytes]]

  /** Every point of the volatile partition, by slot (`testScanEbPoints`). */
  def scanEbPoints(using Raise[F, LeiosStoreError]): F[Vector[EbPoint]]

  /** The points at or after `slot` whose closure is complete, oldest first
    * (`scanCompleteEbClosuresNotOlderThanSlot`, `sqlScanBodiedPointsSince`,
    * `Impl/SQLite/Read.hs:170-182` at 2416493b): the points of the volatile partition whose body
    * and whole closure it holds.
    */
  def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[F, LeiosStoreError]
  ): F[Vector[EbPoint]]

  /** Collect what is older than `slot` (`leiosDbGarbageCollect`, `sql_gc_mark` and `sweepEbBatch`):
    * the hashes all of whose rows are [[EbStatus.Marked]] go from the volatile partition, and so do
    * those with a row older than `slot` unless one of their rows is [[EbStatus.Certified]] or at or
    * after `slot`: their rows, body and closure. The immutable partition keeps what was copied.
    */
  def garbageCollect(slot: Word64)(using Raise[F, LeiosStoreError]): F[Unit]

  /** Promote the points' endorser blocks (`leiosDbPromoteToImmutable`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/API.hs:59-68`): the immutable partition holds each whole once the write is
    * done, and collection never takes it from there. One it holds whole already is left as it is.
    * If the store holds any of them in part or not at all, nothing is promoted and
    * [[LeiosStoreError.IncompleteClosures]] names those, as the reference throws.
    *
    * Promotion then has passed `slot`, the last promoted block's: for the rest of the run a write
    * at an older point is dropped, as the immutable chain does not need it, unless the point's row
    * is pinned ([[EbStatus.Certified]]) and waits for its closure, as an imported store or one of
    * an earlier build can hold it (`isPromoted`, `Impl/SQLite.hs:287-290`).
    */
  def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
      Raise[F, LeiosStoreError]
  ): F[Unit]

  /** Keep the endorser blocks that immutable blocks certify and the store does not hold whole:
    * every row of each point's hash is pinned ([[EbStatus.Certified]]), so no collection takes what
    * is held, and the write that completes the closure copies it to the immutable partition. A
    * point the store does not hold has no row to keep. The reference has no such state: it cuts its
    * immutable store before the block that certifies such a one ([[ChainStorage]]'s open, #1688).
    */
  def keepIncomplete(points: NonEmptyVector[EbPoint])(using Raise[F, LeiosStoreError]): F[Unit]
