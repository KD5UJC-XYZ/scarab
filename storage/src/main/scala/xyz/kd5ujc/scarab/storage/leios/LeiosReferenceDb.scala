// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.leios

import cats.{Functor, Order}
import cats.effect.{Async, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.{Files, Path}
import java.sql.{Connection, ResultSet}
import org.sqlite.SQLiteConfig
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{EbStatus, LeiosEb, LeiosStoreError, RocksLeiosStore}

/** The reference node's Leios database: the SQLite files `leios.vol.db` and `leios.imm.db` in its
  * database directory (ouroboros-consensus d6856cd1 `Ouroboros/Consensus/Node.hs:1316-1320` of
  * `ouroboros-consensus-diffusion`), read into the [[RocksLeiosStore]], so that a node can start
  * from a reference node's endorser blocks. Offline only: the node itself never opens SQLite.
  *
  * Only the W49 schema (rc-2026w49, `Storage/LeiosDB/Impl/SQLite/Schema.hs:21-47` at d6856cd1) is
  * read. Both files hold one table, `ebs`, with one row per point: its slot and hash, a written
  * marker per transaction (`txWritten`), the body's `txBounds`, the body as received and the
  * closure, each transaction at its bound and zeroes where none is written
  * (`Impl/SQLite/Insert.hs:139-153`). A file without the markers, such as the earlier three-table
  * schema of rc-2026w47, is refused when the database is found ([[found]]), before any store is
  * staged ([[Error.UnsupportedSchema]]).
  *
  * Import reads each file into the same partition of the store: every point, with its body's length
  * as its size and, in the volatile file, the ordinary volatile status; every body; and every
  * marked transaction at its offset, one that begins with a zero byte included. It refuses
  * different states for points that share a native hash key (#1690). It writes neither file nor
  * anything beside them while neither has a write-ahead log with frames (see `Access`). Each file
  * is read inside one read transaction ([[snapshot]]). Supply a stopped source or a frozen copy of
  * the whole database. SQLite's immutable mode skips locking and change detection, and acquiring
  * the two partitions is not a cross-file transaction. The import fills a new store and replaces
  * the previous one only once both files are read ([[RocksLeiosStore.replacing]]).
  */
object LeiosReferenceDb:
  /** The two files of the reference's Leios database. */
  enum Partition(val file: String) derives CanEqual:
    case Volatile extends Partition("leios.vol.db")
    case Immutable extends Partition("leios.imm.db")

  /** Why the reference's database was not read. */
  enum Error extends DomainError:
    case Store(cause: LeiosStoreError)

    /** SQLite failed on the partition's file. */
    case Sql(partition: Partition, cause: Throwable)

    /** One of the two files exists and the other does not. */
    case PartitionMissing(partition: Partition)

    /** A file whose `ebs` has no written-transaction markers (`txWritten`): not the W49 schema. */
    case UnsupportedSchema(partition: Partition)

    /** A hash of `found` bytes where the schema holds 32. */
    case BadHash(partition: Partition, found: Int)

    /** A slot outside a 64-bit word. */
    case BadSlot(partition: Partition, hash: EbHash, slot: BigInt)

    case MissingPointRow(partition: Partition, rowId: Long)
    case BadStorageClasses(partition: Partition, rowId: Long)
    case IncompleteImmutable(point: EbPoint, offset: Int)
    case BodyBytesChanged(point: EbPoint)
    case BodyHashMismatch(point: EbPoint)
    case MarkerCount(point: EbPoint, expected: Int, found: Int)
    case TransactionHashMismatch(point: EbPoint, offset: Int)
    case UnmarkedData(point: EbPoint, offset: Int)
    case DistinctPointStates(first: EbPoint, second: EbPoint)

    case BadBody(partition: Partition, hash: EbHash, cause: LeiosEb.Error)

    /** A body's `txBounds` that are not the bounds of its transactions' declared sizes. */
    case BoundsDisagree(partition: Partition, hash: EbHash)

    /** A closure whose size is not the sum of the declared sizes. */
    case ClosureSize(partition: Partition, hash: EbHash, expected: Long, found: Int)

    def message: String = this match
      case Store(e)  => e.message
      case Sql(p, e) => s"${p.file}: ${e.getMessage}"
      case PartitionMissing(p) =>
        s"${p.file} is missing beside the other file of the Leios database"
      case UnsupportedSchema(p) =>
        s"${p.file}: its ebs table has no txWritten column, the written-transaction markers; " +
          "only the W49 LeiosDB schema (rc-2026w49) is supported, not rc-2026w47's"
      case BadHash(p, n) => s"${p.file}: an endorser-block hash of $n bytes, not 32"
      case BadSlot(p, hash, slot) =>
        s"${p.file}: ${hash.bytes.hex} at slot $slot, outside a 64-bit word"
      case BadStorageClasses(p, id) =>
        s"${p.file}: row $id must have an INTEGER slot and BLOB hash, markers, bounds, body and closure"
      case IncompleteImmutable(p, offset) =>
        s"leios.imm.db: ${p.hash.bytes.hex} at slot ${p.slot.toBigInt} is missing transaction $offset"
      case MissingPointRow(p, id) => s"${p.file}: point row $id is missing from its read snapshot"
      case BodyBytesChanged(p) =>
        s"the native decoder cannot preserve the body bytes at ${p.slot.toBigInt}/${p.hash.bytes.hex}"
      case BodyHashMismatch(p) =>
        s"the body at ${p.slot.toBigInt} does not hash to ${p.hash.bytes.hex}"
      case MarkerCount(p, expected, found) =>
        s"the ${p.hash.bytes.hex} body lists $expected transactions but has $found written markers"
      case TransactionHashMismatch(p, offset) =>
        s"the written transaction at ${p.hash.bytes.hex} offset $offset has the wrong hash"
      case UnmarkedData(p, offset) =>
        s"the unmarked transaction at ${p.hash.bytes.hex} offset $offset contains data"
      case DistinctPointStates(first, second) =>
        s"the native store cannot preserve different closure states for ${first.hash.bytes.hex} at slots ${first.slot.toBigInt} and ${second.slot.toBigInt}"
      case BadBody(p, hash, e) => s"${p.file}: the body of ${hash.bytes.hex} does not decode: $e"
      case BoundsDisagree(p, hash) =>
        s"${p.file}: the txBounds of ${hash.bytes.hex} are not its transactions' declared sizes"
      case ClosureSize(p, hash, expected, found) =>
        s"${p.file}: the closure of ${hash.bytes.hex} holds $found bytes, its bounds $expected"

  /** What an import read. */
  final case class Counts(points: Long, bodies: Long, transactions: Long):
    def +(other: Counts): Counts =
      Counts(points + other.points, bodies + other.bodies, transactions + other.transactions)

  object Counts:
    val zero: Counts = Counts(0, 0, 0)

  /** A directory that holds the reference's Leios database in the W49 schema, as [[found]] found
    * it: what [[importInto]] reads.
    */
  opaque type Source = Path

  /** The reference's Leios database in `dir`, if it has one: both its files, each in the W49
    * schema, or `None` with neither. One file without the other is refused, and so is a file
    * without the written-transaction markers.
    */
  def found[F[_]: Async](dir: Path)(using Raise[F, Error]): F[Option[Source]] =
    Partition.values.toVector
      .traverse(p => Files.forAsync[F].exists(dir / p.file).map(p -> _))
      .flatMap { exists =>
        exists.collectFirst { case (p, false) => p } match
          case Some(missing) if exists.exists(_._2) =>
            Error.PartitionMissing(missing).raise[F, Option[Source]]
          case Some(_) => Async[F].pure(None)
          case None =>
            Partition.values.toVector
              .traverse_(p => opened(dir, p).use(marked(_, p)))
              .as(Some(dir))
      }

  // --- import ---

  /** The store's partition of the file's. */
  private def held(partition: Partition): RocksLeiosStore.Partition = partition match
    case Partition.Volatile  => RocksLeiosStore.Partition.Volatile
    case Partition.Immutable => RocksLeiosStore.Partition.Immutable

  /** Read the reference's database `source` into `store`. */
  def importInto[F[_]: Async](source: Source, store: RocksLeiosStore[F])(using
      Raise[F, Error]
  ): F[Counts] =
    given Raise[F, LeiosStoreError] = storeRaise[F]
    // each file read in one transaction, its schema checked again in it
    def read[A](partition: Partition)(use: Connection => F[A]): F[A] =
      opened(source, partition).use(c => snapshot(c, partition)(marked(c, partition) *> use(c)))
    read(Partition.Volatile)(vol => read(Partition.Immutable)(imm => importMarked(vol, imm, store)))

  /** The file of `partition` in `dir`, as `Access` says it is opened. */
  private def opened[F[_]: Async](dir: Path, partition: Partition)(using
      Raise[F, Error]
  ): Resource[F, Connection] =
    val files = Files.forAsync[F]
    val wal = dir / (partition.file + "-wal")
    Resource
      .eval(files.exists(wal).ifM(files.size(wal).map(_ > 0), Async[F].pure(false)))
      .flatMap(frames =>
        connection[F](
          dir / partition.file,
          partition,
          if frames then Access.ReadOnly else Access.Immutable
        )
      )

  /** Refuse a file whose `ebs` has no `txWritten` column (`ebsTable`, `Schema.hs:35-47` at
    * d6856cd1).
    */
  private def marked[F[_]: Async](c: Connection, partition: Partition)(using
      Raise[F, Error]
  ): F[Unit] =
    rows(c, partition, "SELECT 1 FROM pragma_table_info('ebs') WHERE name = 'txWritten'")(_ =>
      ()
    ).compile.last
      .flatMap(column =>
        Async[F].unlessA(column.isDefined)(Error.UnsupportedSchema(partition).raise[F, Unit])
      )

  private final case class MarkedRow(
      partition: Partition,
      slot: Long,
      hash: Bytes,
      written: Bytes,
      bounds: Bytes,
      body: Bytes,
      txs: Bytes
  )

  /** W49 SQLite/Schema.hs:21-47 and Insert.hs:139-153,195-204 (d6856cd1). The sorted point streams
    * let us compare one previous hash's state across both partitions. Different written sets at the
    * same hash cannot share the native body's hash-only lookup (#1690).
    */
  private def importMarked[F[_]: Async](
      vol: Connection,
      imm: Connection,
      store: RocksLeiosStore[F]
  )(using
      Raise[F, Error],
      Raise[F, LeiosStoreError]
  ): F[Counts] =
    def scan(c: Connection, partition: Partition): Stream[F, MarkedRow] =
      // The reference has an index by (slot, hash), not by hash. Sort only hash/rowid:
      // including the closure in ORDER BY's projection makes SQLite spool every payload.
      val byId = Resource.make(
        blocking(partition)(
          c.prepareStatement(
            """SELECT ebSlot, ebHashBytes, txWritten, txBounds, body, txs,
              |       typeof(ebSlot) = 'integer' AND typeof(ebHashBytes) = 'blob'
              |       AND typeof(txWritten) = 'blob' AND typeof(txBounds) = 'blob'
              |       AND typeof(body) = 'blob' AND typeof(txs) = 'blob'
              |FROM ebs WHERE rowid = ?""".stripMargin
          )
        )
      )(statement => Async[F].blocking(statement.close()))
      Stream.resource(byId).flatMap { statement =>
        rows(c, partition, "SELECT rowid FROM ebs ORDER BY ebHashBytes")(_.getLong(1)).evalMap {
          id =>
            blocking(partition) {
              statement.setLong(1, id)
              scala.util.Using.resource(statement.executeQuery()) { r =>
                if !r.next() then Left(Error.MissingPointRow(partition, id))
                else if !r.getBoolean(7) then Left(Error.BadStorageClasses(partition, id))
                else
                  Right(
                    MarkedRow(
                      partition,
                      r.getLong(1),
                      Bytes.wrap(blob(r, 2)),
                      Bytes.wrap(blob(r, 3)),
                      Bytes.wrap(blob(r, 4)),
                      Bytes.wrap(blob(r, 5)),
                      Bytes.wrap(blob(r, 6))
                    )
                  )
              }
            }.flatMap(checked(_))
        }
      }
    given Order[MarkedRow] = Order.from((a, b) => a.hash.compareTo(b.hash))
    scan(vol, Partition.Volatile)
      .interleaveOrdered(scan(imm, Partition.Immutable))
      .evalMapAccumulate(Option.empty[(EbPoint, Bytes, SortedMap[Int, Bytes])]) { (previous, row) =>
        for
          parsed <- checked(markedBody(row))
          (point, eb, txs) = parsed
          _ <- previous
            .collect {
              case (first, body, held)
                  if first.hash == point.hash && (body != row.body || held != txs) =>
                Error.DistinctPointStates(first, point)
            }
            .traverse_(_.raise[F, Unit])
          _ <- row.partition match
            case Partition.Volatile =>
              store.importVolatile(Vector((point, eb.encodedSize, EbStatus.Volatile)))
            case Partition.Immutable => store.importImmutable(Vector(point -> eb.encodedSize))
          _ <- store.importBody(held(row.partition), point.hash, eb, Some(txs))
        yield (Some((point, row.body, txs)), Counts(1L, 1L, txs.size.toLong))
      }
      .map(_._2)
      .compile
      .fold(Counts.zero)(_ + _)

  /** Read.hs:100-114,293-303 at d6856cd1. The written markers are independent of the transaction
    * bytes. Every unmarked slice is still the original zeroblob (Insert.hs:143-151).
    */
  private def markedBody(row: MarkedRow): Either[Error, (EbPoint, LeiosEb, SortedMap[Int, Bytes])] =
    for
      hash <- hashOf(row.partition, row.hash.toArray)
      unsigned = BigInt(row.slot) & ((BigInt(1) << 64) - 1)
      slot <- Word64.from(unsigned).leftMap(_ => Error.BadSlot(row.partition, hash, unsigned))
      point = EbPoint(slot, hash)
      eb <- LeiosEb.decodeReferences(row.body).leftMap(Error.BadBody(row.partition, hash, _))
      _ <- Either.cond(eb.encoded == row.body, (), Error.BodyBytesChanged(point))
      _ <- Either.cond(
        Blake2b.hash256.hash(row.body) == row.hash,
        (),
        Error.BodyHashMismatch(point)
      )
      _ <- Either.cond(
        eb.txBounds.contains(row.bounds),
        (),
        Error.BoundsDisagree(row.partition, hash)
      )
      _ <- Either.cond(
        eb.size == row.written.size,
        (),
        Error.MarkerCount(point, eb.size, row.written.size)
      )
      total = eb.bounds.lastOption.getOrElse(0L)
      _ <- Either.cond(
        total == row.txs.size.toLong,
        (),
        Error.ClosureSize(row.partition, hash, total, row.txs.size)
      )
      txs <- eb.transactions.toVector
        .zip(eb.bounds.zip(eb.bounds.drop(1)))
        .zipWithIndex
        .foldLeftM(SortedMap.empty[Int, Bytes]) {
          case (held, (((txHash, _), (start, end)), offset)) =>
            val tx = row.txs.slice(start.toInt, end.toInt)
            if row.written.lift(offset).exists(_ != 0) then
              Either.cond(
                LeiosEb.hashTx(tx) == txHash,
                held.updated(offset, tx),
                Error.TransactionHashMismatch(point, offset)
              )
            else if row.partition == Partition.Immutable then
              Left(Error.IncompleteImmutable(point, offset))
            else Either.cond(tx.toArray.forall(_ == 0), held, Error.UnmarkedData(point, offset))
        }
    yield (point, eb, txs)

  /** Run all scans of one partition inside one read transaction (`dbWithTransaction`). An
    * immutable-mode connection requires the source file to remain frozen throughout the run.
    */
  private[leios] def snapshot[F[_]: Async, A](c: Connection, partition: Partition)(use: F[A])(using
      Raise[F, Error]
  ): F[A] =
    Resource
      .make(blocking(partition) {
        c.setAutoCommit(false)
        // a deferred transaction takes its snapshot at its first read: take it now
        scala.util.Using.resource(c.createStatement())(
          _.executeQuery("SELECT count(*) FROM sqlite_master").close()
        )
      })(_ => Async[F].blocking(c.rollback()).attempt.void)
      .surround(use)

  private def checked[F[_]: Async, A](result: Either[Error, A])(using Raise[F, Error]): F[A] =
    result.fold(_.raise[F, A], Async[F].pure)

  /** A blob column; a `NULL` in a `NOT NULL` column reads as no bytes, which the checks refuse. */
  private def blob(r: ResultSet, column: Int): Array[Byte] =
    Option(r.getBytes(column)).getOrElse(Array.emptyByteArray)

  private def hashOf(partition: Partition, raw: Array[Byte]): Either[Error, EbHash] =
    Either.cond(
      raw.length == LeiosEb.HashBytes,
      EbHash.fromBytes(Bytes.wrap(raw)),
      Error.BadHash(partition, raw.length)
    )

  // --- SQLite ---

  private def storeRaise[F[_]](using outer: Raise[F, Error]): Raise[F, LeiosStoreError] =
    new Raise[F, LeiosStoreError]:
      def functor: Functor[F] = outer.functor
      def raise[E2 <: LeiosStoreError, A](e: E2): F[A] = outer.raise(Error.Store(e))

  private def blocking[F[_]: Async, A](
      partition: Partition
  )(body: => A)(using Raise[F, Error]): F[A] =
    Async[F]
      .blocking(body)
      .attempt
      .flatMap(_.fold(e => Error.Sql(partition, e).raise[F, A], Async[F].pure))

  /** How a file is opened: read-only, and as immutable while it has no write-ahead log to read. A
    * read-only connection to a file in WAL mode creates the `-shm` and `-wal` files beside it, and
    * cannot where the directory is read-only. A log with frames holds commits the file does not, so
    * a source that has one is read through it, read-only.
    */
  private enum Access derives CanEqual:
    case ReadOnly, Immutable

  private def connection[F[_]: Async](path: Path, partition: Partition, access: Access)(using
      Raise[F, Error]
  ): Resource[F, Connection] =
    Resource.make(blocking(partition) {
      val config = new SQLiteConfig()
      config.setReadOnly(true)
      val url = access match
        case Access.Immutable => "jdbc:sqlite:" + path.toNioPath.toUri.toString + "?immutable=1"
        case Access.ReadOnly  => "jdbc:sqlite:" + path.toString
      config.createConnection(url)
    })(c => Async[F].blocking(c.close()))

  /** The rows of `query`, read one at a time. */
  private def rows[F[_]: Async, A](c: Connection, partition: Partition, query: String)(
      read: ResultSet => A
  )(using Raise[F, Error]): Stream[F, A] =
    val F = Async[F]
    for
      statement <- Stream.resource(
        Resource.make(blocking(partition)(c.createStatement()))(s => F.blocking(s.close()))
      )
      results <- Stream.resource(
        Resource.make(blocking(partition)(statement.executeQuery(query)))(r =>
          F.blocking(r.close())
        )
      )
      row <- Stream
        .repeatEval(blocking(partition)(Option.when(results.next())(read(results))))
        .unNoneTerminate
    yield row
