// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.Monad
import cats.data.NonEmptyVector
import cats.effect.Poll
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** Fill the transaction at `offset` of a body from the bytes another endorser block holds
  * (`LocalFill`, `Storage/LeiosDB/API.hs:173-175` at 2416493b).
  */
final case class LocalFill(offset: Int, source: TxLocation)

/** What a body's write proves once it has committed (`BodyWriteReceipt`,
  * `Storage/LeiosDB/API.hs:194-202` at ouroboros-consensus ee9649b0). It is read from the partition
  * the point's reads go to, in order with promotions and truncations: evidence of that moment, not
  * a pin, as a later promotion can retire the point.
  */
enum BodyWriteReceipt derives CanEqual:
  /** That partition has no body at the point: promotion passed the point and left it out. */
  case BodyUnavailable

  /** The body is there, and so are its transactions at these offsets. */
  case BodyPresent(held: SortedSet[Int])

/** What a write of transactions proves once it has committed, of the offsets given with it only
  * (`TxWriteReceipt`, `Storage/LeiosDB/API.hs:204-214` at ouroboros-consensus ee9649b0). The
  * reference's is a record of both sets and whether the body is present; without a body both are
  * empty, so that is a case of its own here.
  */
enum TxWriteReceipt derives CanEqual:
  /** The partition the point's reads go to has no body there when the receipt is read, so nothing
    * is confirmed. A write may still have committed: a promotion that passed the point over between
    * the commit and the read sends its reads to the immutable partition.
    */
  case BodyUnavailable

  /** The body is there. `confirmed` are the offsets whose transaction is held, at the size the body
    * declares and given with that size; `wrongSize` those the body lists and that were given with
    * another, of which nothing is written. An offset in neither was not proved written: an empty
    * `wrongSize` does not say that all of them landed.
    */
  case BodyPresent(confirmed: SortedSet[Int], wrongSize: SortedSet[Int])

/** A write to the volatile partition at a point, which gives a receipt `R` once it has committed
  * (`LeiosDbWriter`, ouroboros-consensus ee9649b0 `Storage/LeiosDB/API.hs:138-192`).
  */
enum LeiosWrite[R]:
  /** Store a body at this point, recording the point in the volatile partition whether or not the
    * body is held already, and fill what it can from local bytes in the same write (`writeEbBody`,
    * `sqlInsertEbBody`, ouroboros-consensus d6856cd1 `Storage/LeiosDB/API.hs:125-153` and
    * `Impl/SQLite/Insert.hs:67-157`): `txs`, the transactions the writer holds, by offset, each
    * written as [[Txs]] would; and at the other offsets the `fills`, each copied only if the
    * source's bytes hash to the transaction this body lists there.
    *
    * The bytes of `txs` must hash to the transactions the body lists at their offsets: it is not
    * checked.
    *
    * Nothing is written at a point promotion passed ([[LeiosStore.promoteToImmutable]]). The
    * receipt is read once the write has committed, from the partition the point's reads then go to
    * (`Storage/LeiosDB/API.hs:164-167` at ee9649b0): the offsets the point holds there, filled,
    * given or held already. So a point the immutable partition holds is confirmed from it with
    * nothing written, and one promotion passed and left out is unavailable, also where that
    * promotion came after the write.
    */
  case EbBody(
      point: EbPoint,
      body: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  ) extends LeiosWrite[BodyWriteReceipt]

  /** [[EbBody]], giving what the write itself found rather than a receipt read once it has
    * committed (`writeEbBody` of cardano-node 12.0.0, ouroboros-consensus ea09ca5b
    * `Storage/LeiosDB/Impl/SQLite.hs:272-275` and `Impl/SQLite/Insert.hs:74-90`): the offsets the
    * volatile partition holds at the point, filled, given or held already, and none at a point
    * promotion had passed when the write ran. A promotion that passes the point after the write
    * takes nothing from them.
    */
  case EbBodyOffsets(
      point: EbPoint,
      body: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  ) extends LeiosWrite[SortedSet[Int]]

  /** Store transactions of the endorser block at this point, and only there, by offset in the
    * volatile partition (`writeTxs`, `sqlInsertTxs`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/API.hs:154-169` and `Impl/SQLite/Insert.hs:159-206`). All are dropped if the
    * volatile partition holds no body at the point; one is dropped if its offset is not in the
    * body, or its size is not the one the body declares. Nothing else is checked: the bytes must
    * hash to the transaction the body lists at their offset. The receipt is read as [[EbBody]]'s
    * is, and says which of those given the point holds (`Storage/LeiosDB/API.hs:188-190` at
    * ee9649b0).
    */
  case Txs(point: EbPoint, txs: SortedMap[Int, Bytes]) extends LeiosWrite[TxWriteReceipt]

  /** [[Txs]], done once the write has committed, with no receipt read (`writeTxs` of cardano-node
    * 12.0.0, ouroboros-consensus ea09ca5b `Storage/LeiosDB/Impl/SQLite.hs:276-279`): at once at a
    * point promotion had passed when the write ran. What the point holds is not told.
    */
  case TxsLanded(point: EbPoint, txs: SortedMap[Int, Bytes]) extends LeiosWrite[Unit]

  def point: EbPoint

/** What an accepted write gives once it is done (`Promise`, ouroboros-consensus ee9649b0
  * `Storage/LeiosDB/API.hs:216-223`): `result`, which can be waited for more than once. The failure
  * is a value in it and is raised where it is awaited, so that another fiber than the submitter's
  * may wait (ADR 0017). Not waiting hides no failure: a failed write stops the store's writer
  * ([[LeiosStore.writerFailure]]).
  */
final class LeiosPromise[F[_], A](result: F[Either[LeiosStoreError, A]]):
  def await(using F: Monad[F], raise: Raise[F, LeiosStoreError]): F[A] =
    result.flatMap(_.fold(_.raise[F, A], F.pure))

/** What an offer of a write that does not wait gives ([[LeiosStore.trySubmit]]). */
enum LeiosSubmission[F[_], A]:
  /** The write is in the writer's queue. */
  case Accepted(promise: LeiosPromise[F, A])

  /** The queue is full: the write was not submitted. */
  case Full()

/** A record of the Leios store that does not decode. */
enum LeiosRecord derives CanEqual:
  case PointKey, TxKey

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

  /** Endorser blocks to promote that neither partition holds whole at their point. */
  case IncompleteClosures(points: NonEmptyVector[EbPoint])

  /** The store confirmed only `confirmed` of the `expected` transactions of an endorser block the
    * node forged, written whole at a point that is still current (`ExnLeiosForgedWriteIncomplete`,
    * `MiniProtocol/LeiosFetch/Client/Replies.hs:354-367` of ouroboros-consensus ee9649b0): a defect
    * of the store, never a peer's.
    */
  case ForgedWriteIncomplete(point: EbPoint, expected: Int, confirmed: Int)

  /** The directory an import works in holds what it may not remove: a store someone moved there, or
    * the stores of an import cut short while it put the new one in place. An open refuses the
    * directory too when it holds anything without the import's marker, as it may hold the only copy
    * of the store.
    */
  case StageOccupied(stage: Path)

  /** The directory is a link to one that is empty or not there. A new store is renamed into its
    * place, which would be the link's own, and the store of another database that has the same link
    * would be this one's too.
    */
  case LinkWithoutStore(dir: Path)

  /** The store was released. */
  case Closed

  /** A write failed with `cause` and stopped the store's writer before it served this one: the
    * store takes no write any more (the seal of `submitJob`, ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/SQLite/WriteQueue.hs:105-155`).
    */
  case WriterStopped(cause: LeiosStoreError)

  /** RocksDB or the operating system failed. */
  case Io(cause: Throwable)

  def message: String = this match
    case HashLength(n) => s"an endorser-block hash of $n bytes, not 32"
    case ForeignDatabase(found) =>
      s"not a Leios store: its column families are ${found.map(_.hex).mkString(", ")}"
    case FormatMissing => "the Leios store has no format record"
    case UnknownFormat(found) =>
      val expected = LeiosStoreLayout.FormatRecord.hex
      s"the Leios store records format ${found.hex}, this build reads $expected"
    case Corrupt(record, key) => s"a Leios store record ($record) does not decode at key ${key.hex}"
    case StageOccupied(stage) =>
      s"an import works in $stage, which may hold a Leios store to keep: move it away first"
    case LinkWithoutStore(dir) =>
      s"$dir links to no Leios store, and none is made behind a link: put a real directory there"
    case CorruptBody(hash, e) => s"the stored body of ${hash.bytes.hex} does not decode: $e"
    case IncompleteClosures(points) =>
      val named = points.map(p => s"${p.hash.bytes.hex} at slot ${p.slot.toBigInt}")
      s"no complete closure to promote for ${named.toVector.mkString(", ")}"
    case ForgedWriteIncomplete(p, expected, confirmed) =>
      s"the Leios store confirmed $confirmed of the $expected transactions of the forged endorser block ${p.hash.bytes.hex} at slot ${p.slot.toBigInt}"
    case Closed => "the Leios store is closed"
    case WriterStopped(cause) =>
      s"the Leios store writes nothing more, since a write failed: ${cause.message}"
    case Io(e) => s"the Leios store failed: ${e.getMessage}"

/** The store of endorser blocks: their points, bodies and transactions, mirroring the reference's
  * `LeiosDbReader` and `LeiosDbWriter` (ouroboros-consensus d6856cd1
  * `Storage/LeiosDB/API.hs:82-171`). Writes go to one writer through one queue, as the reference's
  * do ([[submit]]). A write never says which endorser blocks it completed: what is acquired, and at
  * which point, is for LeiosFetch to know (`API.hs:157-159`).
  *
  * Every point holds its own body and transactions, also when another point names the same endorser
  * block. The reads of a point older than the promoted slot, which [[promoteToImmutable]] moves, go
  * to the immutable partition, which holds an endorser block at the point it was certified at, and
  * those of any other point to the volatile one; neither stands in for the other (`API.hs:82-87`).
  */
trait LeiosStore[F[_]]:
  /** Hand `write` to the store's writer (`submitJob`, ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/SQLite/WriteQueue.hs:105-155`). This ends once the write is accepted, in
    * a queue of [[LeiosWriter.Depth]] whose slots are free again as the writer takes their jobs;
    * the promise waits for the write to commit and gives its receipt. Writes are served in the
    * order they are accepted, and one accepted is served also if nobody waits for it, or if the
    * store is released meanwhile.
    *
    * It waits only while the queue is full. Only that wait can be canceled, through `poll`, that of
    * the `uncancelable` the caller is in: a write that was accepted always gives its promise, and a
    * submission canceled first writes nothing.
    */
  def submit[R](write: LeiosWrite[R], poll: Poll[F])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosPromise[F, R]]

  /** [[submit]] if it would not wait, and otherwise [[LeiosSubmission.Full]]. */
  def trySubmit[R](write: LeiosWrite[R])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosSubmission[F, R]]

  /** Wait until every write accepted before has landed (`Flush`, ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/SQLite/WriteQueue.hs:83-85`).
    */
  def flush(using Raise[F, LeiosStoreError]): F[Unit]

  /** Completes with the failure of the write that stopped the store's writer, whether or not anyone
    * waits for that write, and never otherwise. The node stops on it, as the reference's writer
    * thread is linked to its node (`leiosdb-writer`, ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/SQLite.hs:326-342`). The store's release gives it too
    * ([[RocksLeiosStore.resource]]).
    */
  def writerFailure: F[LeiosStoreError]

  /** The body at this point, as received (`lookupEbBody`), if the store holds one there. */
  def lookupEbBody(point: EbPoint)(using Raise[F, LeiosStoreError]): F[Option[Bytes]]

  /** The hashes and bytes of the transactions at this point in body order, if each of them is
    * written (`lookupEbClosure`). The closure block application applies.
    */
  def lookupEbClosure(point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[Vector[(LeiosTxHash, Bytes)]]]

  /** The transactions at the given offsets that the endorser block at this point holds
    * (`batchRetrieveTxs`, ouroboros-consensus d6856cd1 `Storage/LeiosDB/API.hs:98-102`): an offset
    * the body does not list, or whose transaction is not written, is absent.
    */
  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[F, LeiosStoreError]
  ): F[SortedMap[Int, Bytes]]

  /** [[batchRetrieveTxs]] of each of `batches` in turn, all through one read of the store: the
    * store at one moment and the one partition that read goes to, so each batch gives what one
    * [[batchRetrieveTxs]] of every offset of `batches` gives of its own, whatever is written,
    * promoted or collected meanwhile. `step` takes each batch's transactions as it is read, from
    * `zero`, while the read holds the store open, whose release waits for it; the batches after one
    * whose step fails are not read. The reference reads a request's offsets in one
    * [[batchRetrieveTxs]] (`serveTxs`); this lets the LeiosFetch server stop part way (approved
    * deviation, #1968).
    */
  def foldTxBatches[S](point: EbPoint, batches: Vector[SortedSet[Int]], zero: S)(
      step: (S, SortedMap[Int, Bytes]) => F[S]
  )(using Raise[F, LeiosStoreError]): F[S]

  /** Every point of the volatile partition, by slot (`testScanEbPoints`). */
  def scanEbPoints(using Raise[F, LeiosStoreError]): F[Vector[EbPoint]]

  /** The points at or after `slot` whose closure is complete, by slot
    * (`scanCompleteEbClosuresNotOlderThanSlot`, `sqlScanCompleteEbPointsSince`, ouroboros-consensus
    * d6856cd1 `Storage/LeiosDB/Impl/SQLite/Read.hs:59-96`), each in the partition its reads go to:
    * those of the immutable one always, as only whole endorser blocks are promoted.
    */
  def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[F, LeiosStoreError]
  ): F[Vector[EbPoint]]

  /** Delete the volatile endorser blocks older than the promoted slot, in jobs of the store's
    * writer (`garbageCollect`, ouroboros-consensus d6856cd1 `Storage/LeiosDB/API.hs:55-58`). The
    * immutable partition keeps what was promoted.
    */
  def garbageCollect(using Raise[F, LeiosStoreError]): F[Unit]

  /** Promote the endorser blocks at these points (`leiosDbPromoteToImmutable`, ouroboros-consensus
    * d6856cd1 `Storage/LeiosDB/API.hs:59-68`): the immutable partition holds each whole, at its
    * point, once the write is done, and collection never takes it from there. One it holds already
    * is left as it is. If the volatile partition does not hold one of the others whole at its
    * point, nothing is promoted and [[LeiosStoreError.IncompleteClosures]] names those, as the
    * reference throws.
    *
    * The promoted slot then moves to `slot`, the last promoted block's, never back: a write at an
    * older point is dropped from then on, as the immutable chain does not need it.
    */
  def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
      Raise[F, LeiosStoreError]
  ): F[Unit]

  /** Delete the immutable endorser blocks at or after `slot`, the immutable chain's tip's, and set
    * the promoted slot to it, also back (`leiosDbTruncateImmutable`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/API.hs:69-76`): a block of the immutable chain certifies only an endorser
    * block announced before its tip. The chain database does this as it opens, before anything
    * reads the store, so that the immutable partition does not run ahead of the chain, as a crash
    * between a promotion and its blocks leaves it. The volatile partition keeps its endorser
    * blocks, so one deleted here that is still there is promoted again, and any other is fetched
    * again.
    */
  def truncateImmutable(slot: Word64)(using Raise[F, LeiosStoreError]): F[Unit]

  /** Whether the immutable partition holds the endorser block at this point whole: its body and the
    * transaction at every offset the body lists (`isImmutable`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/API.hs:103-105`). The reference asks only for the body's row
    * (`sqlIsImmutable`, `Impl/SQLite/Read.hs:166-174`); a promotion writes a whole endorser block
    * in one batch, so the two agree on any store this build wrote. The partition is read whatever
    * the promoted slot: the chain database's open asks before its cut sets that slot to the tip.
    */
  def isImmutable(point: EbPoint)(using Raise[F, LeiosStoreError]): F[Boolean]

  /** Whether the store holds the mark that every block of the immutable chain was checked against
    * it. The reference keeps no such mark: see [[LeiosStore.ChainMark]].
    */
  def chainMark(using Raise[F, LeiosStoreError]): F[LeiosStore.ChainMark]

  /** Record or remove the mark that every block of the immutable chain was checked against the
    * store, forced to disk with every write before it.
    */
  def markChain(mark: LeiosStore.ChainMark)(using Raise[F, LeiosStoreError]): F[Unit]

object LeiosStore:
  /** Whether every block of the immutable chain was checked against the store, each block that
    * certifies an endorser block finding it in the immutable partition. The chain database checks
    * every block at its open when the store holds no mark, and records the mark once that check and
    * any cut it made are on disk; with the mark it checks the newest chunk alone, since each
    * promotion is forced to disk before its blocks are appended. The reference checks the newest
    * chunk after a clean stop and every chunk after any other (`maybeValidateAll`, ouroboros-
    * consensus-diffusion d6856cd1 `Node.hs`); Scarab keeps no clean-stop marker, so this mark
    * stands in for one (decision D5 of #1688).
    */
  enum ChainMark derives CanEqual:
    case Checked, Unchecked
