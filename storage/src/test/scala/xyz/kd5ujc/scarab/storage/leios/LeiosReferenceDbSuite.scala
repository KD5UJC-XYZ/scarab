// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.leios

import cats.data.NonEmptyVector
import cats.effect.{IO, Resource}
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import java.sql.Connection
import org.sqlite.SQLiteConfig
import munit.CatsEffectSuite
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{DecodeField, DecodeSite, LedgerDecodeError}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, RocksLeiosStore}
import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{point as _, *}

/** The import of the reference's Leios database (`leios.vol.db`, `leios.imm.db`) in the W49 schema
  * (ouroboros-consensus d6856cd1 `Storage/LeiosDB/Impl/SQLite/Schema.hs`): a database written as
  * the reference writes it reads as the reference reads it, what does not fit the schema's
  * invariants is refused, and a database of another schema is refused before anything is staged.
  */
class LeiosReferenceDbSuite extends CatsEffectSuite:
  import LeiosReferenceDbSuite.*

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** What the store reads at `point`: the body, its whole closure and the transactions written. */
  private def readAt(s: RocksLeiosStore[IO], point: EbPoint): IO[Read] =
    ok(
      (
        s.lookupEbBody(point),
        s.lookupEbClosure(point).map(_.map(_.map(_._2))),
        s.batchRetrieveTxs(point, SortedSet.from(0 until 4))
      ).mapN(Read.apply)
    )

  /** What the store reads at each of `points`, and the points of its volatile partition. */
  private def contents(
      s: RocksLeiosStore[IO],
      points: Vector[EbPoint]
  ): IO[(Vector[EbPoint], Vector[Read])] =
    (ok(s.scanEbPoints), points.traverse(readAt(s, _))).tupled

  dirs.test("W49 partitions preserve bodies, points and explicitly written offsets after reopen") {
    dir =>
      val volTxs = Vector(Bytes.wrap(Array[Byte](0, 7)), tx(1), tx(2))
      val volEb = LeiosEb.of(NonEmptyVector.fromVectorUnsafe(volTxs))
      val immTxs = Vector(tx(3))
      val immEb = LeiosEb.of(NonEmptyVector.fromVectorUnsafe(immTxs))
      val vHash = LeiosEb.hashOf(volEb.transactions.toVector)
      val iHash = LeiosEb.hashOf(immEb.transactions.toVector)
      val from = dir / "reference"
      for
        _ <- IO.blocking {
          Using.resource(open(from / "leios.vol.db")) { c =>
            w49Schema(c)
            for s <- List(15L, 21L) do
              insertMarked(
                c,
                s,
                volEb,
                Array[Byte](1, 0, 1),
                volTxs(0).toArray ++ new Array[Byte](volTxs(1).size) ++ volTxs(2).toArray
              )
          }
          Using.resource(open(from / "leios.imm.db")) { c =>
            w49Schema(c)
            insertMarked(c, 4L, immEb, Array[Byte](1), immTxs(0).toArray)
          }
        }
        counts <- store(dir / "result").use(imported(from, _))
        points = Vector(point(15, vHash), point(21, vHash), point(4, iHash))
        (volatile, read) <- store(dir / "result").use(contents(_, points))
        promoted <- store(dir / "result").use(pointsIn(_, RocksLeiosStore.Partition.Immutable))
      yield
        assertEquals(counts, LeiosReferenceDb.Counts(3, 3, 5))
        assertEquals(promoted, points.takeRight(1))
        // the immutable partition's point is not scanned: a closure read from there is whole
        assertEquals(volatile, points.take(2))
        val partial = Read(Some(volEb.encoded), None, SortedMap(0 -> volTxs(0), 2 -> volTxs(2)))
        val whole = Read(Some(immEb.encoded), Some(immTxs), SortedMap(0 -> immTxs(0)))
        assertEquals(read, Vector(partial, partial, whole))
  }

  dirs.test("a slot past 2^63, bound as SQLite's signed integer, reads as its 64 bits") { dir =>
    val from = dir / "ref"
    val eb = body(1)
    for
      _ <- IO.blocking {
        Using.resource(open(from / "leios.vol.db")) { c =>
          w49Schema(c)
          insertMarked(c, -2L, eb, Array[Byte](1), tx(0).toArray)
        }
        Using.resource(open(from / "leios.imm.db"))(w49Schema)
      }
      points <- store(dir / "result").use(s => imported(from, s) *> ok(s.scanEbPoints))
    yield assertEquals(
      points.map(_.slot.toBigInt),
      Vector((BigInt(1) << 64) - 2)
    )
  }

  dirs.test("W49 rejects inconsistent markers, bounds, body hashes and written payloads") { dir =>
    import LeiosReferenceDb.{Error, Partition}
    val txs = Vector(tx(0), tx(1))
    val eb = LeiosEb.of(NonEmptyVector.fromVectorUnsafe(txs))
    val hash = LeiosEb.hashOf(eb.transactions.toVector)
    val point = EbPoint(slot(3), hash)
    val closure = txs.flatMap(_.toArray).toArray
    val cases = Vector(
      ("txWritten = x'01'", Error.MarkerCount(point, 2, 1)),
      ("txBounds = x'00'", Error.BoundsDisagree(Partition.Volatile, hash)),
      ("txs = x'00'", Error.ClosureSize(Partition.Volatile, hash, closure.length.toLong, 1)),
      ("txWritten = x'0001'", Error.UnmarkedData(point, 0)),
      ("txs = zeroblob(length(txs))", Error.TransactionHashMismatch(point, 0)),
      (
        "ebHashBytes = zeroblob(32)",
        Error.BodyHashMismatch(EbPoint(slot(3), EbHash.fromBytes(Bytes.wrap(new Array[Byte](32)))))
      )
    )
    cases.zipWithIndex.traverse_ { case ((edit, expected), index) =>
      val from = dir / index.toString
      for
        _ <- IO.blocking {
          Using.resource(open(from / "leios.vol.db")) { c =>
            w49Schema(c)
            insertMarked(c, 3L, eb, Array[Byte](1, 1), closure)
            Using.resource(c.createStatement())(_.executeUpdate("UPDATE ebs SET " + edit))
          }
          Using.resource(open(from / "leios.imm.db"))(w49Schema)
        }
        result <- store(from / "result").use(attemptImport(from, _))
      yield assertEquals(result, Left(expected))
    }
  }

  dirs.test("W49 SQLite dynamic storage classes are checked before JDBC coercion") { dir =>
    val edits = Vector(
      "ebSlot = 'wrong'",
      "ebHashBytes = CAST(ebHashBytes AS TEXT)",
      "txWritten = '1'",
      "txBounds = CAST(txBounds AS TEXT)",
      "body = CAST(body AS TEXT)",
      "txs = CAST(txs AS TEXT)"
    )
    val eb = body(1)
    edits.zipWithIndex.traverse_ { (edit, index) =>
      val from = dir / index.toString
      for
        _ <- IO.blocking {
          Using.resource(open(from / "leios.vol.db")) { c =>
            w49Schema(c)
            insertMarked(c, 3L, eb, Array[Byte](1), tx(0).toArray)
            Using.resource(c.createStatement())(_.executeUpdate("UPDATE ebs SET " + edit))
          }
          Using.resource(open(from / "leios.imm.db"))(w49Schema)
        }
        result <- store(from / "result").use(attemptImport(from, _))
      yield assertEquals(
        result,
        Left(LeiosReferenceDb.Error.BadStorageClasses(LeiosReferenceDb.Partition.Volatile, 1L))
      )
    }
  }

  dirs.test("W49 stored references reject a repeated transaction key") { dir =>
    val from = dir / "ref"
    val ref = LeiosEb.hashTx(tx(0)) -> word32(tx(0).size.toLong)
    val raw = LeiosEb.encode(Vector(ref, ref))
    val hash = EbHash.fromBytes(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(raw))
    for
      _ <- IO.blocking {
        Using.resource(open(from / "leios.vol.db")) { c =>
          w49Schema(c)
          insertBody(c, 1L, raw, Array[Byte](0, 0))
        }
        Using.resource(open(from / "leios.imm.db"))(w49Schema)
      }
      result <- store(dir / "result").use(attemptImport(from, _))
    yield result match
      case Left(LeiosReferenceDb.Error.BadBody(LeiosReferenceDb.Partition.Volatile, found, _)) =>
        assertEquals(found, hash)
      case other => fail(s"expected invalid W49 body, got $other")
  }

  dirs.test("a 12.0 import refuses a body of more references than a block has transactions") {
    dir =>
      // `guardMaxTxsPerBlock` after the references (`Dijkstra/Block/Endorser.hs:75-79`,
      // cardano-ledger 89d02d31)
      def of(count: Int): LeiosEb =
        val refs = Vector.tabulate(count)(i =>
          LeiosEb.hashTx(Bytes(Vector((i >> 16).toByte, (i >> 8).toByte, i.toByte)))
            -> word32(0)
        )
        LeiosEb
          .from(NonEmptyVector.fromVector(refs).getOrElse(fail("no references")))
          .fold(e => fail(e.toString), identity)
      def attempt(count: Int, build: ReferenceBuild) =
        val from = dir / s"$count-$build"
        IO.blocking {
          Using.resource(open(from / "leios.vol.db")) { c =>
            w49Schema(c)
            insertMarked(c, 1L, of(count), new Array[Byte](count), Array.emptyByteArray)
          }
          Using.resource(open(from / "leios.imm.db"))(w49Schema)
        } *> store(from / "result").use(attemptImport(from, _, build))
      for
        most <- attempt(65535, ReferenceBuild.Release12_0)
        over <- attempt(65536, ReferenceBuild.Release12_0)
        leios <- attempt(65536, ReferenceBuild.Leios)
      yield
        assertEquals(most, Right(LeiosReferenceDb.Counts(1, 1, 0)))
        assertEquals(leios, Right(LeiosReferenceDb.Counts(1, 1, 0)))
        over match
          case Left(
                error @ LeiosReferenceDb.Error.BadBody(
                  LeiosReferenceDb.Partition.Volatile,
                  hash,
                  LeiosEb.Error.Undecodable(cause)
                )
              ) =>
            assertEquals(cause, LedgerDecodeError.TransactionCount(65536, 65535))
            // the text of `guardMaxTxsPerBlock` (`Dijkstra/BlockBody/Internal.hs:221-230`,
            // cardano-ledger 89d02d31)
            assertEquals(
              error.message,
              s"leios.vol.db: the body of ${hash.bytes.hex} does not decode: " +
                "Undecodable(Number of transactions 65536 exceeded 65535)"
            )
          case other => fail(s"expected the count's refusal, got $other")
  }

  dirs.test("an import refuses a body of a chunked hash whatever its build, as the store does") {
    dir =>
      // the hash as an indefinite-length byte string of two chunks, which 11.1's and 11.2's byte
      // string decoder reads and the store's reader, the Leios build's, does not
      val tx = LeiosEb.hashTx(Bytes(Vector(1.toByte))).bytes.hex
      val chunked =
        Bytes.fromHex(s"a15f50${tx.take(32)}50${tx.drop(32)}ff01").getOrElse(fail("not hex"))
      val refused = LeiosEb.Error.Undecodable(
        LedgerDecodeError.IndefiniteLength(
          DecodeField.EndorserBlockReferences / DecodeSite.Qualifier.Key
        )
      )
      assertEquals(LeiosEb.decodeReferences(chunked, ReferenceBuild.Leios), Left(refused))
      ReferenceBuild.values.toVector.traverse_ { build =>
        val from = dir / s"chunked-$build"
        IO.blocking {
          Using.resource(open(from / "leios.vol.db")) { c =>
            w49Schema(c)
            insertBody(c, 1L, chunked, Array[Byte](0))
          }
          Using.resource(open(from / "leios.imm.db"))(w49Schema)
        } *> store(from / "result").use(attemptImport(from, _, build)).map {
          case Left(
                LeiosReferenceDb.Error.BadBody(LeiosReferenceDb.Partition.Volatile, _, cause)
              ) =>
            assertEquals(cause, refused, build.toString)
          case other => fail(s"$build: expected the hash's refusal, got $other")
        }
      }
  }

  dirs.test("a database without W49's written-transaction markers is refused when it is found") {
    dir =>
      import LeiosReferenceDb.{Error, Partition}
      // rc-2026w47's files in both partitions, and in either one beside a W49 file
      val cases = Vector(
        (false, false, Partition.Volatile),
        (true, false, Partition.Immutable),
        (false, true, Partition.Volatile)
      )
      cases.zipWithIndex.traverse_ { case ((volMarked, immMarked, refused), index) =>
        val from = dir / index.toString
        for
          _ <- IO.blocking {
            Using.resource(open(from / "leios.vol.db"))(c =>
              if volMarked then w49Schema(c) else w47Schema(c, volatile = true)
            )
            Using.resource(open(from / "leios.imm.db"))(c =>
              if immMarked then w49Schema(c) else w47Schema(c, volatile = false)
            )
          }
          result <- attemptRaise(LeiosReferenceDb.found[IO](from))
        yield assertEquals(result.map(_.isDefined), Left(Error.UnsupportedSchema(refused)))
      }
  }

  dirs.test("a database whose file changed to another schema after it was found is refused") {
    dir =>
      val from = dir / "ref"
      def written(volatile: Boolean)(c: Connection) =
        w49Schema(c)
        if volatile then insertMarked(c, 3L, body(1), Array[Byte](1), tx(0).toArray)
      for
        _ <- IO.blocking {
          Using.resource(open(from / "leios.vol.db"))(written(volatile = true))
          Using.resource(open(from / "leios.imm.db"))(written(volatile = false))
        }
        result <- store(dir / "result").use { s =>
          attemptRaise(source(from).flatMap { found =>
            IO.blocking {
              java.nio.file.Files.delete((from / "leios.imm.db").toNioPath)
              Using.resource(open(from / "leios.imm.db"))(w47Schema(_, volatile = false))
            } *> LeiosReferenceDb.importInto(found, s, ReferenceBuild.Leios)
          }).product(RocksLeiosStore.Partition.values.toVector.flatTraverse(pointsIn(s, _)))
        }
      yield
        assertEquals(
          result._1,
          Left(LeiosReferenceDb.Error.UnsupportedSchema(LeiosReferenceDb.Partition.Immutable))
        )
        // both files' schemas are checked before any row is read
        assertEquals(result._2, Vector.empty[EbPoint])
  }

  dirs.test("a database with one of its two files is refused, and one with neither is none") {
    dir =>
      val lone = dir / "lone"
      for
        _ <- IO.blocking(Using.resource(open(lone / "leios.vol.db"))(w49Schema))
        missing <- attemptRaise(LeiosReferenceDb.found[IO](lone))
        absent <- attemptRaise(LeiosReferenceDb.found[IO](dir / "nothing"))
      yield
        assertEquals(
          missing.map(_.isDefined),
          Left(LeiosReferenceDb.Error.PartitionMissing(LeiosReferenceDb.Partition.Immutable))
        )
        assertEquals(absent.map(_.isDefined), Right(false))
  }

  dirs.test("an import writes nothing beside the source, which may be read-only") { dir =>
    val reference = dir / "reference"
    def listing = IO.blocking(
      Using.resource(java.nio.file.Files.list(reference.toNioPath))(
        _.iterator.asScala.map(_.getFileName.toString).toVector.sorted
      )
    )
    val eb = body(1)
    for
      _ <- IO.blocking {
        Using.resource(open(reference / "leios.vol.db")) { c =>
          w49Schema(c)
          insertMarked(c, 1L, eb, Array[Byte](1), tx(0).toArray)
        }
        Using.resource(open(reference / "leios.imm.db"))(w49Schema)
      }
      before <- listing
      _ <- store(dir / "b").use(imported(reference, _))
      after <- listing
      _ <- IO.blocking(reference.toNioPath.toFile.setWritable(false))
      readOnly <- store(dir / "c")
        .use(s => attemptImport(reference, s))
        .guarantee(IO.blocking(reference.toNioPath.toFile.setWritable(true)).void)
      last <- listing
    yield
      assertEquals(before, Vector("leios.imm.db", "leios.vol.db"))
      assertEquals(after, before)
      assertEquals(readOnly.map(_.points), Right(1L))
      assertEquals(last, before)
  }

  dirs.test("commits still in the write-ahead log are read") { dir =>
    val reference = dir / "reference"
    val first = body(1)
    val second = body(2)
    val writer = Resource.make(IO.blocking {
      val c = open(reference / "leios.vol.db")
      Using.resource(c.createStatement())(_.execute("pragma wal_autocheckpoint = 0;"))
      c
    })(c => IO.blocking(c.close()))
    for
      _ <- IO.blocking {
        Using.resource(open(reference / "leios.vol.db")) { c =>
          w49Schema(c)
          insertMarked(c, 1L, first, Array[Byte](1), tx(0).toArray)
        }
        Using.resource(open(reference / "leios.imm.db"))(w49Schema)
      }
      read <- writer.use { c =>
        IO.blocking(
          insertMarked(c, 9L, second, Array[Byte](0, 0), new Array[Byte](tx(0).size + tx(1).size))
        ) *> IO
          .blocking(java.nio.file.Files.size((reference / "leios.vol.db-wal").toNioPath))
          .product(store(dir / "b").use(s => imported(reference, s) *> ok(s.scanEbPoints)))
      }
      (frames, points) = read
    yield
      assert(frames > 0, "the second commit is in the log")
      assertEquals(
        points,
        Vector(
          EbPoint(slot(1), LeiosEb.hashOf(first.transactions.toVector)),
          EbPoint(slot(9), LeiosEb.hashOf(second.transactions.toVector))
        )
      )
  }

  dirs.test("an import again replaces the store, never merging into what an earlier one left") {
    dir =>
      val first = dir / "first"
      val second = dir / "second"
      val leios = dir / "db" / "leios"
      def importing(from: Path) = LeiosStoreLocks
        .make[IO]
        .flatMap(locks =>
          attemptRaise(
            source(from).flatMap(found =>
              ok(
                RocksLeiosStore.replacing[IO, LeiosReferenceDb.Counts](leios, locks)(
                  LeiosReferenceDb.importInto(found, _, ReferenceBuild.Leios)
                )
              )
            )
          )
        )
      for
        // a first source with what the second has not: other points and hashes, a whole closure
        _ <- IO.blocking {
          Using.resource(open(first / "leios.vol.db")) { c =>
            w49Schema(c)
            insertMarked(c, 1L, body(2), Array[Byte](1, 1), tx(0).toArray ++ tx(1).toArray)
            insertMarked(c, 99L, body(2), Array[Byte](1, 1), tx(0).toArray ++ tx(1).toArray)
            insertMarked(c, 7L, body(1), Array[Byte](1), tx(0).toArray)
          }
          Using.resource(open(first / "leios.imm.db")) { c =>
            w49Schema(c)
            insertMarked(
              c,
              5L,
              body(3),
              Array[Byte](1, 1, 1),
              (0 to 2).flatMap(tx(_).toArray).toArray
            )
          }
          Using.resource(open(second / "leios.vol.db")) { c =>
            w49Schema(c)
            insertMarked(
              c,
              12L,
              body(3),
              Array[Byte](0, 1, 0),
              new Array[Byte](tx(0).size) ++ tx(1).toArray ++ new Array[Byte](tx(2).size)
            )
          }
          Using.resource(open(second / "leios.imm.db"))(w49Schema)
        }
        once <- importing(first)
        twice <- importing(second)
        points = Vector(1L -> 2, 99L -> 2, 7L -> 1, 5L -> 3, 12L -> 3).map((at, n) =>
          point(at, LeiosEb.hashOf(body(n).transactions.toVector))
        )
        after <- store(leios).use(contents(_, points))
        alone <- store(dir / "alone").use(s => imported(second, s) *> contents(s, points))
        staged <- IO.blocking(
          java.nio.file.Files.exists(RocksLeiosStore.importStage(leios.toNioPath))
        )
      yield
        assert(once.isRight && twice.isRight, s"$once $twice")
        assert(!staged, "the stage was published")
        assertEquals(after, alone)
        assertEquals(after._1, points.takeRight(1))
        // a point only the first source held, and one whose hash the second holds in part
        assertEquals(after._2.take(3), Vector.fill(3)(Read(None, None, SortedMap.empty)))
        assertEquals(after._2(4).txs, SortedMap(1 -> tx(1)))
  }

  dirs.test("a file's scans read one snapshot of it, whatever a writer commits meanwhile") { dir =>
    val path = dir / "reference" / "leios.vol.db"
    def rows(c: Connection) =
      Using.resource(c.createStatement())(s =>
        Using.resource(s.executeQuery("SELECT count(*) FROM ebs")) { r =>
          r.next()
          r.getLong(1)
        }
      )
    def written(c: Connection, slot: Long) =
      insertMarked(c, slot, body(1), Array[Byte](1), tx(0).toArray)
    val connections = Resource.make(IO.blocking {
      val writer = open(path)
      w49Schema(writer)
      written(writer, 1)
      writer -> new SQLiteConfig().createConnection("jdbc:sqlite:" + path.toString)
    })((w, r) => IO.blocking { r.close(); w.close() })
    connections.use { (writer, reader) =>
      for
        inside <- attemptRaise(
          LeiosReferenceDb.snapshot[IO, (Long, Long)](reader, LeiosReferenceDb.Partition.Volatile)(
            for
              before <- IO.blocking(rows(reader))
              // a row committed between two scans of a running node's file
              _ <- IO.blocking(written(writer, 2))
              after <- IO.blocking(rows(reader))
            yield (before, after)
          )
        )
        outside <- IO.blocking(rows(reader))
      yield
        assertEquals(inside, Right((1L, 1L)))
        assertEquals(outside, 2L)
    }
  }

object LeiosReferenceDbSuite:
  /** What a store reads at a point. */
  final case class Read(
      body: Option[Bytes],
      closure: Option[Vector[Bytes]],
      txs: SortedMap[Int, Bytes]
  ) derives CanEqual

  private def point(at: Long, hash: EbHash): EbPoint = EbPoint(slot(at), hash)

  def attemptRaise[A](
      body: Handle[IO, LeiosReferenceDb.Error] ?=> IO[A]
  ): IO[Either[LeiosReferenceDb.Error, A]] =
    Handle
      .allow[LeiosReferenceDb.Error](body.map(_.asRight[LeiosReferenceDb.Error]))
      .rescue(e => IO.pure(e.asLeft[A]))

  /** The database in `dir`, which must have both files. */
  def source(dir: Path)(using Handle[IO, LeiosReferenceDb.Error]): IO[LeiosReferenceDb.Source] =
    LeiosReferenceDb
      .found[IO](dir)
      .flatMap(_.fold(IO.raiseError(new AssertionError(s"no Leios database in $dir")))(IO.pure))

  def attemptImport(
      dir: Path,
      s: RocksLeiosStore[IO],
      build: ReferenceBuild = ReferenceBuild.Leios
  ): IO[Either[LeiosReferenceDb.Error, LeiosReferenceDb.Counts]] =
    attemptRaise(source(dir).flatMap(LeiosReferenceDb.importInto(_, s, build)))

  def imported(dir: Path, s: RocksLeiosStore[IO]): IO[LeiosReferenceDb.Counts] =
    attemptImport(dir, s).flatMap(
      _.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure)
    )

  def open(path: Path): Connection =
    java.nio.file.Files.createDirectories(path.toNioPath.getParent)
    new SQLiteConfig().createConnection("jdbc:sqlite:" + path.toString)

  /** d6856cd1 SQLite/Schema.hs:36-47, shared by both partitions, after the persistent pragmas
    * (`creationPragmas`, Connection.hs:116-130).
    */
  def w49Schema(c: Connection): Unit =
    Using.resource(c.createStatement()) { s =>
      s.execute("pragma page_size = 4096;")
      s.execute("pragma journal_mode = WAL;")
      s.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ebs (ebSlot INTEGER NOT NULL, ebHashBytes BLOB NOT NULL, txWritten BLOB NOT NULL, txBounds BLOB NOT NULL, body BLOB NOT NULL, txs BLOB NOT NULL, PRIMARY KEY (ebSlot, ebHashBytes))"
      )
    }

  /** The earlier, unsupported schema of rc-2026w47 (ouroboros-consensus d91b3557
    * `Impl/SQLite/Schema.hs:16-92`): `ebs` without written markers, a `status` in the volatile
    * file, and the bodies and closures in tables of their own.
    */
  def w47Schema(c: Connection, volatile: Boolean): Unit =
    val status = if volatile then "status INTEGER NOT NULL DEFAULT 0, " else ""
    Using.resource(c.createStatement()) { s =>
      s.execute("pragma journal_mode = WAL;")
      Vector(
        "CREATE TABLE ebs (ebSlot INTEGER NOT NULL, ebHashBytes BLOB NOT NULL, " +
          s"ebBytesSize INTEGER NOT NULL, ${status}PRIMARY KEY (ebSlot, ebHashBytes))",
        "CREATE TABLE ebBodies (ebHashBytes BLOB NOT NULL PRIMARY KEY, txBounds BLOB NOT NULL, " +
          "body BLOB NOT NULL)",
        "CREATE TABLE ebClosures (ebHashBytes BLOB NOT NULL PRIMARY KEY, txs BLOB NOT NULL)"
      ).foreach(s.executeUpdate)
    }

  def insertMarked(
      c: Connection,
      s: Long,
      eb: LeiosEb,
      markers: Array[Byte],
      closure: Array[Byte]
  ): Unit =
    update(
      c,
      "INSERT INTO ebs (ebSlot,ebHashBytes,txWritten,txBounds,body,txs) VALUES (?,?,?,?,?,?)"
    )(
      s,
      LeiosEb.hashOf(eb.transactions.toVector).bytes.toArray,
      markers,
      eb.txBounds.getOrElse(throw new AssertionError("test bounds exceed Word32")).toArray,
      eb.encoded.toArray,
      closure
    )

  /** A row of the body `raw`, whatever its bytes, of these markers and none of its transactions. */
  def insertBody(c: Connection, s: Long, raw: Bytes, markers: Array[Byte]): Unit =
    update(c, "INSERT INTO ebs VALUES (?, ?, ?, ?, ?, ?)")(
      s,
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(raw).toArray,
      markers,
      Array.emptyByteArray,
      raw.toArray,
      Array.emptyByteArray
    )

  def update(c: Connection, sql: String)(values: Any*): Unit =
    Using.resource(c.prepareStatement(sql)) { s =>
      values.zipWithIndex.foreach {
        case (v: Long, i)        => s.setLong(i + 1, v)
        case (v: Array[Byte], i) => s.setBytes(i + 1, v)
        case (v, _)              => throw new AssertionError(s"unexpected parameter $v")
      }
      s.executeUpdate()
    }
