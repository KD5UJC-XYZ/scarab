// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{Async, Poll, Ref, Resource}
import cats.effect.std.{Mutex, SecureRandom, Semaphore, UUIDGen}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.channels.{FileChannel, FileLock}
import java.nio.charset.StandardCharsets.US_ASCII
import java.nio.file.{Files, NoSuchFileException, StandardCopyOption, StandardOpenOption}
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Arrays
import org.rocksdb.{
  ColumnFamilyDescriptor,
  ColumnFamilyHandle,
  ColumnFamilyOptions,
  DBOptions,
  Options,
  ReadOptions,
  RocksDB,
  WriteBatch,
  WriteOptions
}
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosTxHash, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The Leios store in RocksDB, at `leios/` in the node's database directory, beside the chain and
  * UTxO stores and not part of the ledger snapshot. A prototype format of the Leios testnet build,
  * unstable like the build's other layouts: a store of another format or version is refused, never
  * migrated. What it holds on disk is [[LeiosStoreLayout]]'s: the reference's two partitions, each
  * with a row per point.
  *
  * Which partition answers for a point is decided by its slot, as the reference decides it
  * (`readPartition`, ouroboros-consensus d6856cd1 `Storage/LeiosDB/Impl/SQLite/Read.hs:115-139`):
  * the immutable one if the point is older than the promoted slot, and otherwise the volatile one.
  * The promoted slot is the one the latest promotion reached ([[promoteToImmutable]]); writes at an
  * older point are dropped, and a collection deletes the volatile rows older than it. It is not on
  * disk: an open takes the slot after the newest immutable point (`initialPromotedSlot`,
  * `Impl/SQLite/Maintenance.hs:234-245`), and the chain database then sets it to its immutable
  * tip's ([[truncateImmutable]]).
  *
  * One fiber writes to the volatile partition, from one bounded queue ([[LeiosWriter]]), as the
  * reference's does: the writes submitted, the batches of a collection, a flush and the end of the
  * store are its jobs. Promotions and the truncation of the immutable partition are not: they are
  * serialised apart from it (`promotions`), as the reference runs them on a connection of their
  * own, so that no write waits for a promotion's copies. What a write reports is read once it has
  * committed, under `confirmation`, which a promotion holds only while it moves the slot and a
  * truncation while it deletes and moves it (`confirmationVar`, ouroboros-consensus ee9649b0
  * `Storage/LeiosDB/Impl/SQLite.hs:127-130,285-299`): so no receipt is read from a partition the
  * point's reads no longer go to, or between a deletion and the slot that goes with it. The locks
  * are taken in one order, `promotions`, then a permit of `gate`, then `confirmation`, which is the
  * only one the writer takes. Each write is one atomic batch with RocksDB's write-ahead log on, a
  * collection one for each [[RocksLeiosStore.GcBatch]] rows: the store has no checkpoint to be
  * rebuilt from. The log is not synced at every write, so a crash of the process loses no write,
  * and power loss can lose the latest writes while the store recovers to a consistent state, as the
  * reference's SQLite files run in WAL mode with `synchronous = normal`
  * (`Impl/SQLite/Connection.hs`). A read sees the store at one moment, through a RocksDB snapshot
  * ([[RocksLeiosStore.View]]), as the reference reads inside one SQLite transaction. Every read,
  * promotion and truncation holds a permit of `gate` while it runs. The release takes all of them,
  * then waits for the writer to serve what it had accepted, so the database is never closed under a
  * call, and no accepted write is lost. A first open holds an exclusive lock of the operating
  * system on `<dir>.lock`, beside the store, while it makes, syncs, checks and opens the store
  * ([[RocksLeiosStore.firstOpen]]), after the permit of that file among the process's opens
  * ([[LeiosStoreLocks]], which the caller makes once for the process and gives every open); the
  * lock file is not part of the store, as the reference's SQLite files have SQLite's own locking.
  */
final class RocksLeiosStore[F[_]] private (
    db: RocksDB,
    families: RocksLeiosStore.Families,
    private val writer: LeiosWriter[F],
    promotions: Mutex[F],
    confirmation: Mutex[F],
    gate: Semaphore[F],
    released: Ref[F, Boolean],
    promotedSlot: Ref[F, Word64]
)(using F: Async[F])
    extends LeiosStore[F]:
  import LeiosStoreLayout.*
  import RocksLeiosStore.*

  private val writeOptions = new WriteOptions()

  // a write that is on disk once it returns, with every write before it
  private val syncedOptions = new WriteOptions().setSync(true)

  // what a write reads: the latest state, since the writes of a partition are serialised
  private val latest = new ReadOptions()

  private def run[A](body: => Either[LeiosStoreError, A])(using Raise[F, LeiosStoreError]): F[A] =
    F.blocking(body).attempt.flatMap {
      case Right(Right(a)) => F.pure(a)
      case Right(Left(e))  => e.raise[F, A]
      case Left(e)         => LeiosStoreError.Io(e).raise[F, A]
    }

  /** `use` while the store is open, holding a permit of `gate`. */
  private def opened[A](use: F[A])(using Raise[F, LeiosStoreError]): F[A] =
    gate.permit.surround(released.get.flatMap {
      case true  => LeiosStoreError.Closed.raise[F, A]
      case false => use
    })

  /** A write to the volatile partition, given the promoted slot, for a job of the writer. A
    * promotion can move the slot while it runs, as in the reference: what it then leaves at an
    * older point, the next collection deletes.
    */
  private def writing[A](body: ReadOptions ?=> Word64 => Either[LeiosStoreError, A])(using
      Raise[F, LeiosStoreError]
  ): F[A] =
    promotedSlot.get.flatMap(slot => run(body(using latest)(slot)))

  /** [[writing]], then the receipt of what it gave: `confirm` reads the partition the reads of
    * `point` go to once the write has committed, and neither the promoted slot nor what a
    * truncation deletes changes meanwhile (`confirmation`). The slot is read again for it, as a
    * promotion may have passed the point since the write looked at it. `committed` runs between the
    * two.
    */
  private def receipted[A, R](point: EbPoint, committed: F[Unit])(
      write: ReadOptions ?=> Word64 => Either[LeiosStoreError, A]
  )(
      confirm: ReadOptions ?=> (Partition, A) => Either[LeiosStoreError, R]
  )(using Raise[F, LeiosStoreError]): F[R] =
    writing(write).flatMap(written =>
      committed *> confirmation.lock.surround(
        promotedSlot.get
          .flatMap(slot => run(confirm(using latest)(readsOf(point, slot), written)))
      )
    )

  /** `use` with a [[View]]: every read made through it sees the store at the moment it was taken. A
    * view taken by a write's caller does not see that write.
    */
  private[storage] def viewing[A](use: View => F[A])(using Raise[F, LeiosStoreError]): F[A] =
    promotedSlot.get.flatMap(viewingFrom(_)(use))

  /** [[viewing]], for a reader that found the promoted slot at `slot` before the view is taken. */
  private[storage] def viewingFrom[A](slot: Word64)(use: View => F[A])(using
      Raise[F, LeiosStoreError]
  ): F[A] =
    opened(viewed(slot).use(use))

  /** A view taken now, for a call that holds its permit of `gate` ([[opened]]). */
  private def viewed(slot: Word64)(using Raise[F, LeiosStoreError]): Resource[F, View] =
    Resource
      .make(run(Right {
        val snapshot = db.getSnapshot()
        snapshot -> new ReadOptions().setSnapshot(snapshot)
      })) { (snapshot, options) =>
        F.blocking {
          options.close()
          db.releaseSnapshot(snapshot)
        }
      }
      .map((_, options) => new View(options, slot))

  private def in[A](view: View)(body: ReadOptions ?=> Either[LeiosStoreError, A])(using
      Raise[F, LeiosStoreError]
  ): F[A] =
    run(body(using view.options))

  // --- records ---

  private def get(family: Family, key: Array[Byte])(using read: ReadOptions): Option[Array[Byte]] =
    Option(db.get(families(family), read, key))

  private def has(family: Family, key: Array[Byte])(using read: ReadOptions): Boolean =
    db.keyExists(families(family), read, key)

  /** One pass over the records of `family` from `from`, at most `most`, while `keep` holds of their
    * keys. A value is read only if `step` takes it.
    */
  private def fold[A](
      family: Family,
      from: Array[Byte],
      keep: Array[Byte] => Boolean,
      zero: A,
      most: Int = Int.MaxValue
  )(
      step: (A, Array[Byte], () => Array[Byte]) => Either[LeiosStoreError, A]
  )(using read: ReadOptions): Either[LeiosStoreError, A] =
    Using.resource(db.newIterator(families(family), read)) { it =>
      @tailrec def go(acc: A, left: Int): Either[LeiosStoreError, A] =
        if left > 0 && it.isValid && keep(it.key) then
          step(acc, it.key, () => it.value) match
            case Right(next) =>
              it.next()
              go(next, left - 1)
            case stopped => stopped
        else Right(acc)
      it.seek(from)
      val result = go(zero, most)
      it.status()
      result
    }

  private def commit(ops: Vector[Op]): Unit = commitWith(writeOptions, ops)

  /** [[commit]], on disk with every write before it once it returns. */
  private def commitSynced(ops: Vector[Op]): Unit = commitWith(syncedOptions, ops)

  private def commitWith(options: WriteOptions, ops: Vector[Op]): Unit =
    Using.resource(new WriteBatch()) { batch =>
      ops.foreach {
        case Op.Put(family, key, value)        => batch.put(families(family), key, value)
        case Op.Delete(family, key)            => batch.delete(families(family), key)
        case Op.DeleteRange(family, from, end) => batch.deleteRange(families(family), from, end)
      }
      db.write(options, batch)
    }

  /** The points of a partition from `slot` on and older than `end`, by slot and at most `most`,
    * each with its key.
    */
  private def pointsIn(
      within: Partition,
      slot: Word64,
      end: Option[Word64],
      most: Int = Int.MaxValue
  )(using
      ReadOptions
  ): Either[LeiosStoreError, Vector[(PointKey, EbPoint)]] =
    val older = end.map(slotKey)
    fold(
      within.ebs,
      slotKey(slot),
      key => older.forall(Arrays.compareUnsigned(key, _) < 0),
      Vector.empty[(PointKey, EbPoint)],
      most
    )((acc, key, _) => PointKey.decode(key).map(acc :+ _))

  /** The references of the body at a point, if the partition holds one there. */
  private def body(within: Partition, point: EbPoint, key: PointKey)(using
      ReadOptions
  ): Either[LeiosStoreError, Option[LeiosEb]] =
    get(within.ebs, key).traverse(references(point, _))

  /** The references of the stored body `raw` of a point: what the store holds was admitted under
    * its node's build, so it is read by the decoder without the count's bound.
    */
  private def references(point: EbPoint, raw: Array[Byte]): Either[LeiosStoreError, LeiosEb] =
    LeiosEb
      .decodeReferences(Bytes.wrap(raw), ReferenceBuild.Leios)
      .leftMap(LeiosStoreError.CorruptBody(point.hash, _))

  /** The offsets of the transactions written at a point. */
  private def offsets(within: Partition, key: PointKey)(using
      ReadOptions
  ): Either[LeiosStoreError, SortedSet[Int]] =
    offsetsFrom(within, key, 0, isTxOf(key))

  /** The offsets of the transactions written at a point between two offsets, both included. */
  private def offsetsBetween(within: Partition, key: PointKey, first: Int, last: Int)(using
      ReadOptions
  ): Either[LeiosStoreError, SortedSet[Int]] =
    val end = txKey(key, last)
    offsetsFrom(within, key, first, Arrays.compareUnsigned(_, end) <= 0)

  private def offsetsFrom(
      within: Partition,
      key: PointKey,
      first: Int,
      keep: Array[Byte] => Boolean
  )(using ReadOptions): Either[LeiosStoreError, SortedSet[Int]] =
    fold(within.txs, txKey(key, first), keep, SortedSet.empty[Int])((held, k, _) =>
      txOffset(k).map(held + _)
    )

  /** Whether the volatile partition holds at a point every transaction its body `eb` lists. */
  private def holdsAll(eb: LeiosEb, key: PointKey)(using
      ReadOptions
  ): Either[LeiosStoreError, Boolean] =
    offsets(Partition.Volatile, key).map(_.sizeIs == eb.size)

  /** The transactions written at a point, by offset. */
  private def transactions(within: Partition, key: PointKey)(using
      ReadOptions
  ): Either[LeiosStoreError, SortedMap[Int, Bytes]] =
    fold(within.txs, txKey(key, 0), isTxOf(key), SortedMap.empty[Int, Bytes])((held, k, tx) =>
      txOffset(k).map(held.updated(_, Bytes.wrap(tx())))
    )

  /** The body at a point and its transactions in order, if the partition holds every one the body
    * lists (`completeClosureAt`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/Impl/SQLite/Read.hs:184-203`).
    */
  private def whole(within: Partition, point: EbPoint, key: PointKey)(using
      ReadOptions
  ): Either[LeiosStoreError, Option[(LeiosEb, Vector[Bytes])]] =
    body(within, point, key).flatMap(
      _.flatTraverse(eb =>
        transactions(within, key).map(held =>
          (0 until eb.size).toVector.traverse(held.get).map(eb -> _)
        )
      )
    )

  // --- writes ---

  def submit[R](write: LeiosWrite[R], poll: Poll[F])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosPromise[F, R]] = submitThen(write, poll)(F.unit)

  /** [[submit]], running `committed` once the write has and before its receipt is read, if it has
    * one.
    */
  private[storage] def submitThen[R](write: LeiosWrite[R], poll: Poll[F])(committed: F[Unit])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosPromise[F, R]] =
    keyOf(write.point).flatMap(key => writer.submit(poll)(landed(write, key, committed)))

  def trySubmit[R](write: LeiosWrite[R])(using
      Raise[F, LeiosStoreError]
  ): F[LeiosSubmission[F, R]] =
    keyOf(write.point).flatMap(key => writer.trySubmit(landed(write, key, F.unit)))

  def flush(using Raise[F, LeiosStoreError]): F[Unit] = writer.awaited(F.unit)

  def writerFailure: F[LeiosStoreError] = writer.failure

  /** The point's key. A point that has none is its submitter's error, refused before the queue: the
    * failure of a job stops the writer.
    */
  private def keyOf(point: EbPoint)(using Raise[F, LeiosStoreError]): F[PointKey] =
    PointKey.of(point).fold(_.raise[F, PointKey], F.pure)

  /** The writer's job for `write`. */
  private def landed[R](write: LeiosWrite[R], key: PointKey, committed: F[Unit])(using
      Raise[F, LeiosStoreError]
  ): F[R] = write match
    case LeiosWrite.EbBody(point, eb, fills, txs) =>
      receipted(point, committed)(insertedUnlessPromoted(point, key, eb, fills, txs))((within, _) =>
        confirmedBody(within, key)
      )
    case LeiosWrite.EbBodyOffsets(point, eb, fills, txs) =>
      writing(insertedUnlessPromoted(point, key, eb, fills, txs)).flatTap(_ => committed)
    case LeiosWrite.Txs(point, txs) =>
      receipted(point, committed)(promoted =>
        if isPromoted(point, promoted) then Right(None) else insertedTxs(point, key, txs)
      )((within, stored) => confirmedTxs(within, point, key, stored, txs))
    case LeiosWrite.TxsLanded(point, txs) =>
      writing(promoted =>
        if isPromoted(point, promoted) then Right(()) else insertedTxs(point, key, txs).void
      ).flatTap(_ => committed)

  /** [[insertedBody]], or nothing written at a point promotion has passed. */
  private def insertedUnlessPromoted(
      point: EbPoint,
      key: PointKey,
      eb: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  )(promoted: Word64)(using ReadOptions): Either[LeiosStoreError, SortedSet[Int]] =
    if isPromoted(point, promoted) then Right(SortedSet.empty)
    else insertedBody(key, eb, fills, txs)

  /** The offsets the volatile partition holds at the point once the body is written. */
  private def insertedBody(
      key: PointKey,
      eb: LeiosEb,
      fills: Vector[LocalFill],
      txs: SortedMap[Int, Bytes]
  )(using ReadOptions): Either[LeiosStoreError, SortedSet[Int]] =
    val held = has(Family.VolEbs, key)
    (if held then offsets(Partition.Volatile, key) else Right(SortedSet.empty[Int])).map {
      written =>
        // a transaction given is taken before a fill at its offset, also when its size drops it
        val sized = txs.filter((o, tx) => eb.declared(o).contains(tx.size.toLong))
        val filled = fills.foldLeft(SortedMap.empty[Int, Bytes]) { (acc, fill) =>
          if acc.contains(fill.offset) || txs.contains(fill.offset) || written(fill.offset) then acc
          else filledFrom(eb, fill).fold(acc)(acc.updated(fill.offset, _))
        }
        val fresh = (filled ++ sized).filterNot((o, _) => written(o))
        commit(
          Option.unless(held)(Op.Put(Family.VolEbs, key, eb.encoded.toArray)).toVector ++
            puts(Partition.Volatile, key, fresh)
        )
        written ++ fresh.keySet
    }

  /** The point's body, if it is there and so the transactions were written. */
  private def insertedTxs(point: EbPoint, key: PointKey, txs: SortedMap[Int, Bytes])(using
      ReadOptions
  ): Either[LeiosStoreError, Option[LeiosEb]] =
    body(Partition.Volatile, point, key).map(
      _.map { eb =>
        val sized = txs.filter((o, tx) => eb.declared(o).contains(tx.size.toLong))
        commit(puts(Partition.Volatile, key, sized))
        eb
      }
    )

  /** The body's presence at a point and the offsets it holds there (`sqlConfirmBody`,
    * ouroboros-consensus ee9649b0 `Storage/LeiosDB/Impl/SQLite/Read.hs:152-165`).
    */
  private def confirmedBody(within: Partition, key: PointKey)(using
      ReadOptions
  ): Either[LeiosStoreError, BodyWriteReceipt] =
    if has(within.ebs, key) then offsets(within, key).map(BodyWriteReceipt.BodyPresent(_))
    else Right(BodyWriteReceipt.BodyUnavailable)

  private def puts(within: Partition, key: PointKey, txs: SortedMap[Int, Bytes]): Vector[Op] =
    txs.toVector.map((o, tx) => Op.Put(within.txs, txKey(key, o), tx.toArray))

  /** The bytes a fill copies, if the volatile partition holds at the source's point a transaction
    * of the declared size whose hash is the one the body lists at the fill's offset
    * (`readLocalFills` and `readFromSource`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/Impl/SQLite/Insert.hs:100-135`).
    */
  private def filledFrom(eb: LeiosEb, fill: LocalFill)(using ReadOptions): Option[Bytes] =
    for
      (listed, declared) <- eb.transactions.get(fill.offset)
      if fill.source.offset >= 0
      key <- PointKey.of(fill.source.point).toOption
      raw <- get(Family.VolTxs, txKey(key, fill.source.offset))
      tx = Bytes.wrap(raw)
      if tx.size.toLong == declared.toLong && LeiosEb.hashTx(tx).bytes == listed.bytes
    yield tx

  /** Of the transactions `txs` given for a point, those it holds and those given with another size
    * than the body declares, read over the span of the offsets the body lists (`sqlConfirmTxs`,
    * ouroboros-consensus ee9649b0 `Storage/LeiosDB/Impl/SQLite/Read.hs:167-190`). `read` is the
    * point's body, if the write read it: the point names the body, so any partition's is the same.
    */
  private def confirmedTxs(
      within: Partition,
      point: EbPoint,
      key: PointKey,
      read: Option[LeiosEb],
      txs: SortedMap[Int, Bytes]
  )(using ReadOptions): Either[LeiosStoreError, TxWriteReceipt] =
    read
      .fold(body(within, point, key))(eb => Right(Option.when(has(within.ebs, key))(eb)))
      .flatMap(
        _.fold[Either[LeiosStoreError, TxWriteReceipt]](Right(TxWriteReceipt.BodyUnavailable)) {
          eb =>
            val listed = txs.keySet.filter(eb.declared(_).isDefined).to(SortedSet)
            val (sized, wrongSize) =
              listed.partition(o => eb.declared(o) == txs.get(o).map(_.size.toLong))
            (sized.headOption, sized.lastOption).tupled
              .traverse(offsetsBetween(within, key, _, _))
              .map(held => TxWriteReceipt.BodyPresent(held.fold(sized)(sized & _), wrongSize))
        }
      )

  /** Collection, as jobs of the writer, each deleting up to [[GcBatch]] rows before the promoted
    * slot of its own turn, until none is left; the writes queued meanwhile run in between
    * (`sqlGarbageCollect`, ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/SQLite/Maintenance.hs:225-232`).
    */
  def garbageCollect(using Raise[F, LeiosStoreError]): F[Unit] =
    collectBatch.flatMap(deleted => F.whenA(deleted == GcBatch)(garbageCollect))

  /** One job of a collection: the number of rows it deleted. */
  private[storage] def collectBatch(using Raise[F, LeiosStoreError]): F[Int] =
    writer.awaited(writing { promoted =>
      pointsIn(Partition.Volatile, Word64.fromUnsigned(0L), Some(promoted), GcBatch).map { rows =>
        commit(
          rows.flatMap((key, _) =>
            Vector(
              Op.Delete(Family.VolEbs, key),
              Op.DeleteRange(Family.VolTxs, txKey(key, 0), txsEnd(key))
            )
          )
        )
        rows.size
      }
    })

  /** Promote the points' endorser blocks, all of them or none, in one batch
    * (`sqlPromoteToImmutable`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/Impl/SQLite/Maintenance.hs:95-168`). One the immutable partition has a row of
    * needs no copy, whatever the volatile one still holds of it. Any other is copied from the
    * volatile partition at its point, and is incomplete if that does not hold it whole there: then
    * nothing is written, and the promoted slot stays. Otherwise the slot moves to `slot`, never
    * back, once the copies are committed, so that the reads it sends to the immutable partition
    * find them. Only that move excludes the receipts of writes (`Maintenance.hs:139-143` at
    * ee9649b0), and a promotion canceled before it leaves its copies and the slot where it was.
    */
  def promoteToImmutable(slot: Word64, points: Vector[EbPoint])(using
      Raise[F, LeiosStoreError]
  ): F[Unit] =
    promoteToImmutableThen(slot, points)(F.unit)

  /** [[promoteToImmutable]], running `copied` once the copies are written and before the promoted
    * slot moves.
    */
  private[storage] def promoteToImmutableThen(slot: Word64, points: Vector[EbPoint])(
      copied: F[Unit]
  )(using Raise[F, LeiosStoreError]): F[Unit] =
    promotions.lock.surround(
      opened(
        promotedSlot.get.flatMap(
          viewed(_).use(in(_)(copyToImmutable(points.distinct)))
        ) *> copied *> confirmation.lock.surround(
          promotedSlot.update(promoted => if isOlder(promoted, slot) then slot else promoted)
        )
      )
    )

  private def copyToImmutable(points: Vector[EbPoint])(using
      ReadOptions
  ): Either[LeiosStoreError, Unit] =
    points
      .foldLeftM((Vector.empty[Op], Vector.empty[EbPoint])) { case ((ops, lacking), point) =>
        PointKey.of(point).flatMap { key =>
          if has(Family.ImmEbs, key) then Right((ops, lacking))
          else
            whole(Partition.Volatile, point, key).map(
              _.fold((ops, lacking :+ point))((eb, txs) =>
                (
                  (ops :+ Op.Put(Family.ImmEbs, key, eb.encoded.toArray)) ++
                    txs.zipWithIndex
                      .map((tx, o) => Op.Put(Family.ImmTxs, txKey(key, o), tx.toArray)),
                  lacking
                )
              )
            )
        }
      }
      .flatMap((ops, lacking) =>
        NonEmptyVector
          .fromVector(lacking)
          .fold[Either[LeiosStoreError, Unit]](Right(if ops.nonEmpty then commitSynced(ops)))(
            lacking => Left(LeiosStoreError.IncompleteClosures(lacking))
          )
      )

  /** Delete the immutable rows at or after `slot` and set the promoted slot to it, one uncancelable
    * step that no receipt is read during (`sqlTruncateImmutable`, ouroboros-consensus ee9649b0
    * `Storage/LeiosDB/Impl/SQLite/Maintenance.hs:185-211`).
    */
  def truncateImmutable(slot: Word64)(using Raise[F, LeiosStoreError]): F[Unit] =
    truncateImmutableThen(slot)(F.unit, F.unit)

  /** [[truncateImmutable]], running `deleted` between the deletion and the move of the slot, where
    * no receipt is read, and `truncated` once receipts are read again and before another change of
    * the immutable partition begins.
    */
  private[storage] def truncateImmutableThen(slot: Word64)(deleted: F[Unit], truncated: F[Unit])(
      using Raise[F, LeiosStoreError]
  ): F[Unit] =
    promotions.lock.surround(
      opened(
        confirmation.lock.surround(
          F.uncancelable(_ =>
            run {
              given ReadOptions = latest
              pointsIn(Partition.Immutable, slot, None, most = 1).map(found =>
                // forced to disk, as the open that cuts here may be followed by a chain that grows
                // past these slots with no other forced write
                if found.nonEmpty then
                  commitSynced(
                    Vector(Family.ImmEbs, Family.ImmTxs)
                      .map(Op.DeleteRange(_, slotKey(slot), endKey))
                  )
              )
            } *> deleted *> promotedSlot.set(slot)
          )
        ) *> truncated
      )
    )

  // --- reads ---

  /** Read a point in the partition its reads go to, `row` giving nothing where that does not
    * answer. A promotion may overtake a read of the volatile partition: the view was taken before
    * the writes that completed the endorser block, or after the collection that deleted it. So if
    * the volatile partition gives nothing and promotion has passed the point by now, the immutable
    * one is read, in a view taken anew, which holds what that promotion put there (`readPartition`,
    * ouroboros-consensus d6856cd1 `Storage/LeiosDB/Impl/SQLite/Read.hs:115-139`, whose second read
    * is a transaction of its own).
    */
  private def readAt[A](view: View, point: EbPoint)(
      row: ReadOptions ?=> (Partition, PointKey) => Either[LeiosStoreError, Option[A]]
  )(using Raise[F, LeiosStoreError]): F[Option[A]] =
    placed(view, point)(row).use(found => F.pure(found.map(_._2)))

  /** [[readAt]]'s read, with the view it was made through, the one given or the one taken anew,
    * which lives as long as the resource: what else is read through it is read in the same store.
    */
  private def placed[A](view: View, point: EbPoint)(
      row: ReadOptions ?=> (Partition, PointKey) => Either[LeiosStoreError, Option[A]]
  )(using Raise[F, LeiosStoreError]): Resource[F, Option[(View, A)]] =
    def from(seen: View, within: Partition): F[Option[(View, A)]] =
      in(seen)(PointKey.of(point).flatMap(row(within, _))).map(_.map(seen -> _))
    if isPromoted(point, view.promoted) then Resource.eval(from(view, Partition.Immutable))
    else
      Resource.eval(from(view, Partition.Volatile)).flatMap {
        case None =>
          Resource
            .eval(promotedSlot.get)
            .flatMap(now =>
              if isPromoted(point, now) then viewed(now).evalMap(from(_, Partition.Immutable))
              else Resource.pure(None)
            )
        case found => Resource.pure(found)
      }

  /** Where the reads of the transactions at `point` go, decided once: the view and the partition
    * that hold its body, as [[readAt]] finds them, or none, and then no transaction is held.
    */
  private def txsAt(view: View, point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): Resource[F, Option[TxsAt]] =
    placed(view, point)((within, key) => Right(Option.when(has(within.ebs, key))(within -> key)))
      .map(_.map { case (seen, (within, key)) => TxsAt(seen, within, key) })

  /** The transactions at `offsets` where `at` says they are. */
  private def txsOf(at: Option[TxsAt], offsets: SortedSet[Int])(using
      Raise[F, LeiosStoreError]
  ): F[SortedMap[Int, Bytes]] =
    at.fold(F.pure(SortedMap.empty[Int, Bytes]))(at =>
      in(at.view)(
        Right(
          SortedMap.from(
            offsets.iterator
              .filter(_ >= 0)
              .flatMap(o => get(at.within.txs, txKey(at.key, o)).map(raw => o -> Bytes.wrap(raw)))
          )
        )
      )
    )

  def lookupEbBody(point: EbPoint)(using Raise[F, LeiosStoreError]): F[Option[Bytes]] =
    viewing(lookupEbBodyIn(_, point))

  private[storage] def lookupEbBodyIn(view: View, point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[Bytes]] =
    readAt(view, point)((within, key) => Right(get(within.ebs, key).map(Bytes.wrap)))

  def lookupEbClosure(point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[Vector[(LeiosTxHash, Bytes)]]] =
    viewing(lookupEbClosureIn(_, point))

  private[storage] def lookupEbClosureIn(view: View, point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[Vector[(LeiosTxHash, Bytes)]]] =
    readAt(view, point)((within, key) =>
      whole(within, point, key).map(
        _.map((eb, txs) => eb.transactions.toVector.map(_._1).zip(txs))
      )
    )

  def batchRetrieveTxs(point: EbPoint, offsets: SortedSet[Int])(using
      Raise[F, LeiosStoreError]
  ): F[SortedMap[Int, Bytes]] =
    viewing(batchRetrieveTxsIn(_, point, offsets))

  private[storage] def batchRetrieveTxsIn(view: View, point: EbPoint, offsets: SortedSet[Int])(using
      Raise[F, LeiosStoreError]
  ): F[SortedMap[Int, Bytes]] =
    txsAt(view, point).use(txsOf(_, offsets))

  def foldTxBatches[S](point: EbPoint, batches: Vector[SortedSet[Int]], zero: S)(
      step: (S, SortedMap[Int, Bytes]) => F[S]
  )(using Raise[F, LeiosStoreError]): F[S] =
    viewing(view =>
      txsAt(view, point).use(at =>
        batches.foldM(zero)((s, batch) => txsOf(at, batch).flatMap(step(s, _)))
      )
    )

  def scanEbPoints(using Raise[F, LeiosStoreError]): F[Vector[EbPoint]] =
    points(Partition.Volatile)

  /** The points a partition has a row of, by slot, whichever partition their reads go to. */
  private[storage] def points(within: Partition)(using
      Raise[F, LeiosStoreError]
  ): F[Vector[EbPoint]] =
    viewing(in(_)(pointsIn(within, Word64.fromUnsigned(0L), None).map(_.map(_._2))))

  def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
      Raise[F, LeiosStoreError]
  ): F[Vector[EbPoint]] =
    viewing(scanCompleteIn(_, slot))

  private[storage] def scanCompleteIn(view: View, slot: Word64)(using
      Raise[F, LeiosStoreError]
  ): F[Vector[EbPoint]] =
    // every point the immutable partition has is older than any the volatile one answers for
    val unpromoted = if isOlder(slot, view.promoted) then view.promoted else slot
    in(view)(for
      immutable <- pointsIn(Partition.Immutable, slot, Some(view.promoted))
      complete <- fold(Family.VolEbs, slotKey(unpromoted), _ => true, Vector.empty[EbPoint])(
        (found, raw, stored) =>
          for
            (key, point) <- PointKey.decode(raw)
            eb <- references(point, stored())
            held <- holdsAll(eb, key)
          yield if held then found :+ point else found
      )
    yield immutable.map(_._2) ++ complete)

  // --- what the import writes ---

  /** Store an endorser block read from a partition of the reference's database: its body and the
    * transactions written there, at its point, in one batch. It refuses only a hash that is not 32
    * bytes.
    */
  private[storage] def importEb(
      within: Partition,
      point: EbPoint,
      eb: LeiosEb,
      txs: SortedMap[Int, Bytes]
  )(using Raise[F, LeiosStoreError]): F[Unit] =
    keyOf(point).flatMap(key =>
      writer.awaited(
        run(Right(commit(Op.Put(within.ebs, key, eb.encoded.toArray) +: puts(within, key, txs))))
      )
    )

  /** Force every write so far to disk. The store's writes are not synced one by one, so a store
    * that is to replace another is forced first ([[RocksLeiosStore.staging]]).
    */
  private[storage] def forced(using Raise[F, LeiosStoreError]): F[Unit] =
    flush *> opened(run(Right(db.syncWal())))

  /** What a partition holds at a point, whichever its reads go to: the body and the transactions.
    */
  private[storage] def stored(within: Partition, point: EbPoint)(using
      Raise[F, LeiosStoreError]
  ): F[Option[(Bytes, SortedMap[Int, Bytes])]] =
    viewing(
      in(_)(
        PointKey
          .of(point)
          .flatMap(key =>
            get(within.ebs, key)
              .traverse(raw => transactions(within, key).map(Bytes.wrap(raw) -> _))
          )
      )
    )

  def isImmutable(point: EbPoint)(using Raise[F, LeiosStoreError]): F[Boolean] =
    opened(run {
      given ReadOptions = latest
      PointKey
        .of(point)
        .flatMap(key =>
          body(Partition.Immutable, point, key).flatMap(
            _.fold(Right(false))(eb =>
              // the offsets the body lists, each of them, as `lookupEbClosure` reads them
              offsets(Partition.Immutable, key).map(_ == SortedSet.from(0 until eb.size))
            )
          )
        )
    })

  def chainMark(using Raise[F, LeiosStoreError]): F[LeiosStore.ChainMark] =
    opened(run {
      given ReadOptions = latest
      Right(
        if has(Family.Meta, chainCheckedKey) then LeiosStore.ChainMark.Checked
        else LeiosStore.ChainMark.Unchecked
      )
    })

  // behind a flush, as the writes it forces to disk are those that have landed; no job of the
  // writer, whose queue is the volatile partition's: the reference has no such mark
  def markChain(mark: LeiosStore.ChainMark)(using Raise[F, LeiosStoreError]): F[Unit] =
    settled *> opened(
      run(Right(commitSynced(Vector(mark match
        case LeiosStore.ChainMark.Checked =>
          Op.Put(Family.Meta, chainCheckedKey, chainCheckedValue)
        case LeiosStore.ChainMark.Unchecked => Op.Delete(Family.Meta, chainCheckedKey)))))
    )

  /** [[flush]], or nothing where a failed write stopped the writer: no accepted write is left. */
  private def settled(using Raise[F, LeiosStoreError]): F[Unit] =
    Handle
      .allow[LeiosStoreError](flush)
      .rescue {
        case LeiosStoreError.WriterStopped(_) => F.unit
        case other                            => other.raise[F, Unit]
      }

  private def closeOptions(): Unit =
    latest.close()
    writeOptions.close()
    syncedOptions.close()

object RocksLeiosStore:
  import LeiosStoreLayout.{Family, FormatRecord, PointKey, formatKey}

  RocksDB.loadLibrary()

  export LeiosStoreLayout.Partition

  /** The most rows one write of a collection deletes (`gcBatchSize`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/Impl/SQLite/Maintenance.hs:212-216`).
    */
  val GcBatch: Int = 16

  /** The store at one moment: the reads made through a view see a RocksDB snapshot. `promoted` is
    * the promoted slot the reader found before the snapshot was taken.
    */
  private[storage] final class View(
      private[RocksLeiosStore] val options: ReadOptions,
      private[RocksLeiosStore] val promoted: Word64
  )

  /** Where the transactions of a point are read: through `view`, in `within`, which holds its body
    * at `key`.
    */
  private final class TxsAt(val view: View, val within: Partition, val key: PointKey)

  /** The handles, the default family's first, as RocksJava returns them for [[FamilyNames]]. */
  private[storage] final class Families(handles: Vector[ColumnFamilyHandle]):
    def apply(family: Family): ColumnFamilyHandle = handles(family.ordinal + 1)
    val meta: ColumnFamilyHandle = apply(Family.Meta)
    def all: Vector[ColumnFamilyHandle] = handles

  private enum Op:
    case Put(family: Family, key: Array[Byte], value: Array[Byte])
    case Delete(family: Family, key: Array[Byte])
    case DeleteRange(family: Family, from: Array[Byte], end: Array[Byte])

  private def isOlder(slot: Word64, than: Word64): Boolean = slot.toBigInt < than.toBigInt

  /** Whether promotion has passed `point` at the promoted slot `slot`: it is promoted, or the
    * immutable chain does not need it (`isPromoted`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/Impl/SQLite.hs:287-290`).
    */
  private def isPromoted(point: EbPoint, slot: Word64): Boolean = isOlder(point.slot, slot)

  /** The partition the reads of `point` go to at the promoted slot `slot`. */
  private def readsOf(point: EbPoint, slot: Word64): Partition =
    if isPromoted(point, slot) then Partition.Immutable else Partition.Volatile

  private val DefaultFamily: Bytes = Bytes.wrap(RocksDB.DEFAULT_COLUMN_FAMILY)
  private val MetaFamily: Bytes = Bytes.wrap(Family.Meta.label.getBytes(US_ASCII))
  private val FamilyNames: Vector[Bytes] =
    DefaultFamily +: Family.values.toVector.map(f => Bytes.wrap(f.label.getBytes(US_ASCII)))

  /** The native objects an open database uses, closed after it; `create` for a new one. */
  private final class Natives(create: Boolean) extends AutoCloseable:
    val db = new DBOptions().setCreateIfMissing(create).setCreateMissingColumnFamilies(create)
    val families = new ColumnFamilyOptions()
    def close(): Unit =
      families.close()
      db.close()

  /** An open database and its families' handles, closed before it. */
  private final class Opened(val db: RocksDB, val families: Families) extends AutoCloseable:
    def close(): Unit =
      families.all.foreach(_.close())
      db.close()

  private def openAt(dir: java.nio.file.Path, natives: Natives): Opened =
    openWith(FamilyNames, natives)(RocksDB.open(natives.db, dir.toString, _, _))

  // RocksJava returns the handles by filling a list it is given (FUN-2 (b)).
  private def openWith(names: Vector[Bytes], natives: Natives)(
      open: (java.util.List[ColumnFamilyDescriptor], java.util.List[ColumnFamilyHandle]) => RocksDB
  ): Opened =
    val handles = new java.util.ArrayList[ColumnFamilyHandle]()
    val db =
      open(names.map(n => new ColumnFamilyDescriptor(n.toArray, natives.families)).asJava, handles)
    new Opened(db, new Families(handles.asScala.toVector))

  /** Whether the database in `dir` is a store of this build, judged before it is opened for
    * writing. A store of another version can have other families, and it is its version that is
    * reported: its record is judged before its families.
    */
  private def judged(dir: java.nio.file.Path): Either[LeiosStoreError, Unit] =
    val found = Using
      .resource(new Options())(o => RocksDB.listColumnFamilies(o, dir.toString))
      .asScala
      .toVector
      .map(Bytes.wrap)
    Option.when(found.contains(MetaFamily))(recordIn(dir)).flatten match
      case Some(record) if record != FormatRecord => Left(LeiosStoreError.UnknownFormat(record))
      case record =>
        for
          _ <- Either.cond(
            found.toSet == FamilyNames.toSet,
            (),
            LeiosStoreError.ForeignDatabase(found)
          )
          _ <- record.toRight(LeiosStoreError.FormatMissing)
        yield ()

  /** What a directory that a store may be made or opened in holds. */
  private enum Place:
    /** Nothing: it is absent or an empty directory. */
    case Vacant

    /** A store of this build. */
    case Held

  /** What `dir` holds, refused if it is anything but a store of this build or nothing. */
  private def placeAt(dir: java.nio.file.Path): Either[LeiosStoreError, Place] =
    if Files.exists(dir.resolve("CURRENT")) then judged(dir).as(Place.Held)
    else
      Either.cond(
        Files.notExists(dir) || Files.isDirectory(dir) && Using.resource(Files.list(dir))(
          _.findAny().isEmpty
        ),
        Place.Vacant,
        LeiosStoreError.ForeignDatabase(Vector.empty)
      )

  /** The format record of the database in `dir`, whatever its other families: it is opened for
    * reading with the default and the `meta` family alone, and nothing is written to it. RocksDB
    * gives such a reader no guarantee beside a live writer: the node and the import hold the
    * database's ownership ([[DatabaseOwnership]]) before they open this store, so there is none.
    */
  private def recordIn(dir: java.nio.file.Path): Option[Bytes] =
    Using.resource(new Natives(create = false))(natives =>
      Using.resource(
        openWith(Vector(DefaultFamily, MetaFamily), natives)(
          RocksDB.openReadOnly(natives.db, dir.toString, _, _)
        )
      )(opened => Option(opened.db.get(opened.families.meta, formatKey)).map(Bytes.wrap))
    )

  /** Where the first opens of `dir` stage a new store, each in a directory of its own. */
  private[storage] def stagingRoot(dir: java.nio.file.Path): java.nio.file.Path =
    dir.resolveSibling(s"${dir.getFileName}.staging")

  /** The file a staging directory of this store holds, written before anything else in it: only a
    * directory that holds it is ever removed as a leftover of a first open.
    */
  private[storage] val StagingMarker: String = ".scarab-leios-staging"

  /** Make the families and the synced format record of a new store in `stage`, marked as staging.
    */
  private def build(stage: java.nio.file.Path): Unit =
    Files.createDirectories(stage.getParent)
    Files.createDirectory(stage)
    Files.write(stage.resolve(StagingMarker), Array.emptyByteArray)
    Using.resource(new Natives(create = true)) { natives =>
      Using.resource(openAt(stage, natives)) { opened =>
        Using.resource(new WriteOptions().setSync(true))(sync =>
          opened.db.put(opened.families.meta, sync, formatKey, FormatRecord.toArray)
        )
      }
    }

  /** Where the store of a directory is.
    *
    * @param named
    *   The directory as it was given; the lock is beside it.
    * @param at
    *   The directory `named` links to, if it is a link. A new store is renamed into its place, so
    *   it is staged beside that directory, on the same file system, and the link stays.
    */
  private final class Location(val named: java.nio.file.Path, val at: java.nio.file.Path):
    /** What is there ([[placeAt]]). A link to nothing is refused, and nothing made where it leads:
      * the disk it names may not be mounted.
      */
    def place: Either[LeiosStoreError, Place] =
      if Files.isSymbolicLink(named) && Files.notExists(at) then
        Left(LeiosStoreError.Io(new NoSuchFileException(at.toString)))
      else placeAt(at)

    /** No import was cut short ([[uninterrupted]]) beside the store, nor beside the link. */
    def free: Either[LeiosStoreError, Unit] =
      uninterrupted(at) *> uninterrupted(named)

  private def located[F[_]: Async](dir: Path)(using Raise[F, LeiosStoreError]): F[Location] =
    val named = dir.toNioPath
    Async[F]
      .blocking(
        if Files.isSymbolicLink(named) then
          DatabaseOwnership.followed(named).bimap(_.cause, new Location(named, _))
        else Right(new Location(named, named))
      )
      .attempt
      .flatMap(_.flatten.fold(e => LeiosStoreError.Io(e).raise[F, Location], Async[F].pure))

  /** An import's directory that holds anything without its marker, as an import interrupted while
    * it put its store in place leaves it, is refused before a store is made: the store it moved
    * away may be the only copy.
    */
  private def uninterrupted(dir: java.nio.file.Path): Either[LeiosStoreError, Unit] =
    val root = importRoot(dir)
    Either.cond(
      !Files.exists(root, NOFOLLOW_LINKS) ||
        Files.isRegularFile(root.resolve(ImportMarker), NOFOLLOW_LINKS) ||
        Files.isDirectory(root, NOFOLLOW_LINKS) &&
        Using.resource(Files.list(root))(_.findAny().isEmpty),
      (),
      LeiosStoreError.StageOccupied(Path.fromNioPath(root))
    )

  /** Refuse what an open of the store in `dir` would refuse of it ([[firstOpen]]), nothing written.
    */
  private[storage] def admissible[F[_]: Async](
      dir: Path
  )(using Raise[F, LeiosStoreError]): F[Unit] =
    located(dir).flatMap(location =>
      Async[F]
        .blocking(location.free *> location.place.void)
        .attempt
        .flatMap(
          _.leftMap(LeiosStoreError.Io(_)).flatten.fold(_.raise[F, Unit], Async[F].pure)
        )
    )

  /** Publish `stage` as `dir`, which is absent or an empty directory: an atomic rename. */
  private def publish(stage: java.nio.file.Path, dir: java.nio.file.Path): Unit =
    if Files.isDirectory(dir) then Files.delete(dir)
    Files.move(stage, dir, StandardCopyOption.ATOMIC_MOVE)

  /** Make a rename in `dir`'s parent durable. */
  private def syncParent(dir: java.nio.file.Path): Unit =
    Using.resource(FileChannel.open(dir.toAbsolutePath.getParent, StandardOpenOption.READ))(
      _.force(true)
    )

  /** The lock a first open of `dir` holds: a sibling of `dir` in its parent, not part of the store.
    */
  private[storage] def lockFile(dir: java.nio.file.Path): java.nio.file.Path =
    dir.resolveSibling(s"${dir.getFileName}.lock")

  /** The staging directories of `dir` that first opens left, those that hold the marker. */
  private def stagedLeftovers(dir: java.nio.file.Path): Vector[java.nio.file.Path] =
    val root = stagingRoot(dir)
    if !Files.isDirectory(root) then Vector.empty
    else
      Using.resource(Files.list(root))(
        _.iterator.asScala
          .filter(p => Files.isDirectory(p) && Files.isRegularFile(p.resolve(StagingMarker)))
          .toVector
      )

  /** Remove the staging root of `dir` if nothing is left in it. */
  private def discardRoot(dir: java.nio.file.Path): Unit =
    val root = stagingRoot(dir)
    if Files.isDirectory(root) && Using.resource(Files.list(root))(_.findAny().isEmpty) then
      Files.delete(root)

  /** `open` once `dir` holds a store of this build's families, all under an exclusive lock of the
    * operating system on [[lockFile]], so that first opens, of this process or another, run one at
    * a time. Under the lock, in a straight line: a store already at `dir` (it holds `CURRENT`) has
    * its parent directory synced with `sync`, so that a store a crashed open published is durable
    * before it is taken, and its column families checked; an absent or empty `dir` gets a new
    * store, made in a marked staging directory of its own (`<dir>.staging/<random UUID>`),
    * published by an atomic rename and synced the same way; anything else is refused. The staging
    * directories earlier opens left are removed, on a best effort. The lock is given back once
    * `open` is done.
    *
    * The operating system's record locks belong to the process: within one process a second lock is
    * refused, and closing any channel of the file drops the lock another channel holds. So the
    * opens of one process are serialised first by `locks` ([[LeiosStoreLocks]]), from before the
    * lock file is opened until after it is closed, and the operating-system lock only ever excludes
    * other processes.
    *
    * Ancestors of `dir` that do not exist are made, and each made directory's entry in its parent
    * synced with `sync`, walking up to the first that existed, so that the store's path is durable.
    * The lock is waited for with `attemptLock` (a `tryLock` that finds the lock held gives
    * nothing), pausing between attempts. The open runs where it cannot be cancelled, as a
    * resource's acquisition does, and `poll` is that region's: only the pauses are cancellable
    * through it, so that cancelling an open that waits closes its lock file and gives back its
    * permit, while an open that has made or opened the store always returns it.
    */
  private[storage] def firstOpen[F[_]: Async, A](
      dir: Path,
      locks: LeiosStoreLocks[F],
      sync: java.nio.file.Path => F[Unit],
      attemptLock: FileChannel => F[Option[FileLock]],
      poll: Poll[F]
  )(open: Path => F[A])(using Raise[F, LeiosStoreError]): F[A] =
    located(dir).flatMap(location =>
      firstOpenAt(location, locks, sync, attemptLock, poll)(open(Path.fromNioPath(location.at)))
    )

  /** [[firstOpen]] at `location`. */
  private def firstOpenAt[F[_]: Async, A](
      location: Location,
      locks: LeiosStoreLocks[F],
      sync: java.nio.file.Path => F[Unit],
      attemptLock: FileChannel => F[Option[FileLock]],
      poll: Poll[F]
  )(open: F[A])(using Raise[F, LeiosStoreError]): F[A] =
    val F = Async[F]
    val nio = location.at
    def fail[B](e: LeiosStoreError): F[B] = e.raise[F, B]
    def io[B](body: => B): F[B] =
      F.blocking(body).attempt.flatMap(_.fold(e => fail(LeiosStoreError.Io(e)), F.pure))
    def bestEffort(body: => Unit): F[Unit] = F.blocking(body).attempt.void
    val synced: F[Unit] =
      sync(nio).attempt.flatMap(_.fold(e => fail(LeiosStoreError.Io(e)), F.pure))
    val parent = location.named.toAbsolutePath.getParent
    // the ancestors of the directory given that are missing, outermost first: each is made, then its
    // entry synced
    val ancestors: F[Unit] =
      io(
        Iterator
          .iterate(Option(parent))(_.flatMap(d => Option(d.getParent)))
          .takeWhile(_.exists(Files.notExists(_)))
          .flatten
          .toVector
          .reverse
      ).flatMap { missing =>
        io(Files.createDirectories(parent)) *> missing.traverse_(made =>
          sync(made).attempt.flatMap(_.fold(e => fail(LeiosStoreError.Io(e)), F.pure))
        )
      }
    // The operating-system lock, waited for with `tryLock` so that the wait can be cancelled: a
    // holder in another process may hold it for long.
    def waited(channel: FileChannel, pause: FiniteDuration): F[FileLock] =
      attemptLock(channel).attempt.flatMap {
        case Left(e)           => fail(LeiosStoreError.Io(e))
        case Right(Some(lock)) => F.pure(lock)
        case Right(None) => poll(F.sleep(pause)) *> waited(channel, (pause * 2).min(LockPauseMax))
      }
    // The ancestors are made first, since the lock file lives in the parent. The permit is taken
    // before the lock file is opened and given back after it is closed.
    val locked: Resource[F, FileLock] =
      Resource
        .eval(ancestors *> io(parent.toRealPath().resolve(lockFile(location.named).getFileName)))
        .flatTap(locks.held)
        .flatMap(path =>
          Resource.make(
            io(FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE))
          )(channel => F.blocking(channel.close()))
        )
        .flatMap(channel =>
          Resource.makeFull[F, FileLock](poll => poll(waited(channel, LockPauseMin)))(lock =>
            F.blocking(lock.release())
          )
        )
    val made: F[Unit] =
      SecureRandom
        .javaSecuritySecureRandom[F]
        .flatMap(random => UUIDGen.fromSecureRandom[F](using F, random).randomUUID)
        .flatMap { id =>
          val stage = stagingRoot(nio).resolve(id.toString)
          F.blocking {
            build(stage)
            publish(stage, nio)
            Files.delete(nio.resolve(StagingMarker))
          }.attempt
            .flatMap {
              case Right(()) => synced
              case Left(e) =>
                bestEffort(RocksUtxoStore.deleteTree(stage)) *> fail[Unit](LeiosStoreError.Io(e))
            }
        }
    val prepared: F[Unit] =
      io(location.place).flatMap(_.fold(fail, F.pure)).flatMap {
        case Place.Held   => synced
        case Place.Vacant => made
      }
    // Looking for leftovers and removing them are a best effort: an unreadable staging root keeps
    // no valid store from opening, and what is left goes next time.
    val tidied: F[Unit] =
      F.blocking(stagedLeftovers(nio))
        .attempt
        .map(_.getOrElse(Vector.empty))
        .flatMap(_.traverse_(stage => bestEffort(RocksUtxoStore.deleteTree(stage))))
        *> bestEffort(discardRoot(nio))
    // An import publishes under this lock, its own marker removed only after this check.
    val interrupted: F[Unit] = io(location.free).flatMap(_.fold(fail, F.pure))
    locked.surround(interrupted *> prepared *> tidied *> open)

  // The first and the longest pause between two attempts of a first open at its lock.
  private val LockPauseMin: FiniteDuration = 10.millis
  private val LockPauseMax: FiniteDuration = 1.second

  // Permits of `gate`: one for each call, all of them for the release.
  private val Permits = 1L << 40

  /** Open the store in `dir`, making it if `dir` is absent or an empty directory ([[firstOpen]]). A
    * database whose column families or format record are not this build's, and a directory that
    * holds anything but a database, are refused. `locks` keeps the process's opens apart: the
    * caller makes one for the process and gives it to every open. The release gives the failure of
    * the store's writer to `failed`, reported before or not, and raises it where there is none: an
    * error raised as the use was canceled, or had failed, reaches nobody. `failed` is not to use
    * the store, whose release waits for it.
    */
  def resource[F[_]: Async](
      dir: Path,
      locks: LeiosStoreLocks[F],
      failed: Option[LeiosStoreError => F[Unit]] = None
  )(using
      Raise[F, LeiosStoreError]
  ): Resource[F, RocksLeiosStore[F]] =
    resourceWith(dir, locks, channel => Async[F].blocking(Option(channel.tryLock())), failed)

  /** The directory an import of `dir` works in. It holds [[ImportMarker]] while nothing in it is
    * needed, which is all the time but for the publication: only then is it removed by the next
    * import. One without the marker that is not empty is refused, and so is one with an entry that
    * is not an import's ([[LeiosStoreError.StageOccupied]]): a store someone moved there, or the
    * stores of a publication cut short.
    */
  private[storage] def importRoot(dir: java.nio.file.Path): java.nio.file.Path =
    dir.resolveSibling(s"${dir.getFileName}.import")

  /** The file that says an import's directory can be removed. It is never in a store's own
    * directory, so no store that is moved can carry it.
    */
  private[storage] val ImportMarker: String = ".scarab-leios-import"

  /** Where an import of `dir` builds the store that replaces it, in [[importRoot]]. */
  private[storage] def importStage(dir: java.nio.file.Path): java.nio.file.Path =
    importRoot(dir).resolve("new")

  /** Where an import of `dir` moves the store it replaces, in [[importRoot]]. */
  private def importPrevious(dir: java.nio.file.Path): java.nio.file.Path =
    importRoot(dir).resolve("previous")

  /** A store that replaces the one in `dir` once `fill` succeeds: built from nothing at
    * [[importStage]], forced to disk, then, under the lock of a first open of `dir`
    * ([[firstOpen]]), published in place of the store there by renames, the parent synced. What an
    * interrupted import left in [[importRoot]] is removed first; if `fill` fails, the store in
    * `dir` stays as it was. The store there is moved into [[importRoot]], and deleted once the new
    * one is in its place: an interruption in between can leave no store in `dir`, and both in
    * [[importRoot]], which the next import then refuses to remove.
    */
  private[storage] def replacing[F[_]: Async, A](dir: Path, locks: LeiosStoreLocks[F])(
      fill: RocksLeiosStore[F] => F[A]
  )(using Raise[F, LeiosStoreError]): F[A] =
    staging[F, A](dir, locks)(fill).use(staged => staged.publish.as(staged.value))

  /** A store built at [[importStage]] by `fill` and not yet in place of the one in `dir`:
    * [[publish]] puts it there, as [[replacing]] does. Releasing the resource before publication
    * discards the stage. Until publication the store in `dir` is untouched.
    */
  private[storage] final class Staged[F[_], A](
      val value: A,
      val publish: F[Unit]
  )

  /** [[replacing]] up to its publication: the store is built at [[importStage]] by `fill` (what an
    * interrupted import left there removed first) and forced to disk, and published or discarded by
    * the caller once it knows whether the import it belongs to succeeds.
    */
  private[storage] def staging[F[_]: Async, A](dir: Path, locks: LeiosStoreLocks[F])(
      fill: RocksLeiosStore[F] => F[A]
  )(using Raise[F, LeiosStoreError]): Resource[F, Staged[F, A]] =
    stagingWith(dir, locks, _.forced)(fill)

  /** [[staging]], the filled store forced to disk with `force`. */
  private[storage] def stagingWith[F[_]: Async, A](
      dir: Path,
      locks: LeiosStoreLocks[F],
      force: RocksLeiosStore[F] => F[Unit]
  )(fill: RocksLeiosStore[F] => F[A])(using
      Raise[F, LeiosStoreError]
  ): Resource[F, Staged[F, A]] =
    Resource.eval(located(dir)).flatMap(stagingAt(_, locks, force)(fill))

  /** [[stagingWith]] at `location`. */
  private def stagingAt[F[_]: Async, A](
      location: Location,
      locks: LeiosStoreLocks[F],
      force: RocksLeiosStore[F] => F[Unit]
  )(fill: RocksLeiosStore[F] => F[A])(using
      Raise[F, LeiosStoreError]
  ): Resource[F, Staged[F, A]] =
    val F = Async[F]
    val nio = location.at
    val root = importRoot(nio)
    val stage = importStage(nio)
    val marker = root.resolve(ImportMarker)
    def io[B](body: => B): F[B] =
      F.blocking(body).attempt.flatMap(_.fold(e => LeiosStoreError.Io(e).raise[F, B], F.pure))
    val cleared: F[Unit] = io(RocksUtxoStore.deleteTree(root))
    val marked: F[Unit] = io(Files.write(marker, Array.emptyByteArray)).void
    // what an import leaves with the marker: before its publication, and after it, when the store
    // it published is in place. The marker and the directory are taken as they are, not as a link
    // makes them look
    val building = Set(marker, stage, lockFile(stage), stagingRoot(stage))
    val published = Set(marker, importPrevious(nio), lockFile(stage))
    val unoccupied: F[Unit] =
      io(
        Files.notExists(root, NOFOLLOW_LINKS) || Files.isDirectory(root, NOFOLLOW_LINKS) && {
          val found = Using.resource(Files.list(root))(_.iterator.asScala.toSet)
          found.isEmpty || Files.isRegularFile(marker, NOFOLLOW_LINKS) &&
          (found.subsetOf(building) || found.subsetOf(published) && Files.exists(nio))
        }
      ).flatMap(F.unlessA(_)(LeiosStoreError.StageOccupied(Path.fromNioPath(root)).raise[F, Unit]))
    // From the marker's removal to its return the directory can hold the only copy of a store: a
    // failure in between keeps it.
    def publish(onRelease: Ref[F, F[Unit]]) = F.uncancelable(poll =>
      firstOpenAt[F, Unit](
        location,
        locks,
        target => F.blocking(syncParent(target)),
        channel => F.blocking(Option(channel.tryLock())),
        poll
      )(
        onRelease.set(F.unit) *> io {
          Files.delete(marker)
          syncParent(marker)
          Files.move(nio, importPrevious(nio), StandardCopyOption.ATOMIC_MOVE)
          Files.move(stage, nio, StandardCopyOption.ATOMIC_MOVE)
          syncParent(nio)
        } *> marked *> onRelease.set(cleared)
      )
    )
    // What is there and cannot be replaced is refused before anything is staged, so that the caller
    // has written nothing for it yet, and again under the lock ([[firstOpen]]).
    val replaceable: F[Unit] = io(location.place).flatMap(_.fold(_.raise[F, Unit], _ => F.unit))
    for
      _ <- Resource.eval(replaceable *> unoccupied)
      onRelease <- Resource.make(
        cleared *> io(Files.createDirectories(root)) *> marked *> Ref.of[F, F[Unit]](cleared)
      )(_.get.flatten)
      filled <- Resource.eval(
        resource[F](Path.fromNioPath(stage), locks).use(s => fill(s) <* force(s))
      )
    yield Staged(filled, publish(onRelease))

  /** [[resource]], attempting the first open's lock with `attemptLock`. */
  private[storage] def resourceWith[F[_]: Async](
      dir: Path,
      locks: LeiosStoreLocks[F],
      attemptLock: FileChannel => F[Option[FileLock]],
      failed: Option[LeiosStoreError => F[Unit]] = None
  )(using Raise[F, LeiosStoreError]): Resource[F, RocksLeiosStore[F]] =
    val F = Async[F]
    def fail[A](e: LeiosStoreError): F[A] = e.raise[F, A]
    def io[A](body: => A): F[A] =
      F.blocking(body).attempt.flatMap(_.fold(e => fail(LeiosStoreError.Io(e)), F.pure))

    for
      natives <- Resource.make(F.delay(new Natives(create = false)))(n => F.blocking(n.close()))
      // cancellable only while it waits for the lock ([[firstOpen]])
      opened <- Resource.makeFull[F, Opened](poll =>
        firstOpen[F, Opened](
          dir,
          locks,
          target => F.blocking(syncParent(target)),
          attemptLock,
          poll
        )(at => io(openAt(at.toNioPath, natives)))
      )(o => F.blocking(o.close()))
      db = opened.db
      families = opened.families
      promoted <- Resource.eval(io(initialPromotedSlot(db, families)).flatMap(_.fold(fail, F.pure)))
      promotions <- Resource.eval(Mutex[F])
      confirmation <- Resource.eval(Mutex[F])
      gate <- Resource.eval(Semaphore[F](Permits))
      released <- Resource.eval(Ref.of[F, Boolean](false))
      promotedSlot <- Resource.eval(Ref.of[F, Word64](promoted))
      // released once no call runs, a promotion among them, and then the writer has served what it
      // accepted (`close`, ouroboros-consensus ee9649b0 `Storage/LeiosDB/Impl/SQLite.hs:154-173`);
      // the last writes are forced to disk before the database closes, so that a stop leaves no
      // promotion the immutable store might outlive. A write that was accepted and failed is given to
      // `failed`, or fails the release
      store <- Resource.make(
        LeiosWriter
          .start[F](LeiosWriter.Depth)
          .map(writer =>
            new RocksLeiosStore[F](
              db,
              families,
              writer,
              promotions,
              confirmation,
              gate,
              released,
              promotedSlot
            )
          )
      )(store =>
        F.guarantee(
          F.guarantee(
            gate.acquireN(Permits) *> released.set(true) *>
              F.guarantee(
                store.writer.shutdown.flatMap(
                  _.traverse_(failed.getOrElse(_.raise[F, Unit]))
                ),
                F.blocking(db.syncWal())
              ),
            F.blocking(store.closeOptions())
          ),
          gate.releaseN(Permits)
        )
      )
    yield store

  /** The promoted slot of a store just opened: the one after the newest point the immutable
    * partition holds, 0 if it holds none (`initialPromotedSlot`, ouroboros-consensus d6856cd1
    * `Storage/LeiosDB/Impl/SQLite/Maintenance.hs:234-245`). It may lag the slot the latest
    * promotion reached, which is not on disk, but no point at or after it is promoted.
    */
  private def initialPromotedSlot(
      db: RocksDB,
      families: Families
  ): Either[LeiosStoreError, Word64] =
    Using.resource(db.newIterator(families(Family.ImmEbs))) { it =>
      it.seekToLast()
      val newest = Option.when(it.isValid)(it.key)
      it.status()
      newest
        .traverse(PointKey.decode)
        .map(_.fold(Word64.fromUnsigned(0L))((_, p) => Word64.clamped(p.slot.toBigInt + 1)))
    }
