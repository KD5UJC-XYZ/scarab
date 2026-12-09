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
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.storage.{
  EbStatus,
  LeiosEb,
  LeiosStoreError,
  LeiosStoreLocks,
  RocksLeiosStore,
  StoredEb
}
import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.*

/** The import and export of the reference's Leios database (`leios.vol.db`, `leios.imm.db`;
  * ouroboros-consensus 2416493b `Storage/LeiosDB/Impl/SQLite/Schema.hs`): a store exported and
  * imported again is the same store, a database written as the reference writes it reads as the
  * reference reads it, and what does not fit the schema's invariants is refused.
  */
class LeiosReferenceDbSuite extends CatsEffectSuite:
  import LeiosReferenceDbSuite.*

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  /** A store as the import and export open it: as stored, resuming nothing. */
  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.verbatim[IO](dir, locks)))

  /** Everything the store holds, hash by hash. */
  private def contents(s: RocksLeiosStore[IO]): IO[Vector[StoredEb]] =
    ok(s.exporting((hashes, stored) => hashes.traverse(stored)))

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
        read <- store(dir / "result").use(contents)
      yield
        assertEquals(counts, LeiosReferenceDb.Counts(3, 3, 5))
        val v = read.find(_.hash == vHash).getOrElse(fail("missing volatile body")).volatile
        val i = read.find(_.hash == iHash).getOrElse(fail("missing immutable body")).immutable
        assertEquals(
          v.points,
          Vector(slot(15), slot(21)).map((_, volEb.encodedSize, EbStatus.Volatile))
        )
        assertEquals(v.body, Some(volEb.encoded))
        assertEquals(v.closure.map(_.toMap), Some(Map(0 -> volTxs(0), 2 -> volTxs(2))))
        assertEquals(i.points, Vector(slot(4) -> immEb.encodedSize))
        assertEquals(i.body, Some(immEb.encoded))
        assertEquals(i.closure.map(_.toMap), Some(Map(0 -> immTxs(0))))
  }

  dirs.test("W49 refuses divergent point states sharing a hash, within and across partitions") {
    dir =>
      val txs = Vector(tx(0), tx(1))
      val eb = LeiosEb.of(NonEmptyVector.fromVectorUnsafe(txs))
      val hash = LeiosEb.hashOf(eb.transactions.toVector)
      Vector(true, false).traverse_ { samePartition =>
        val from = dir / samePartition.toString
        val full = txs.flatMap(_.toArray).toArray
        val partial = txs(0).toArray ++ new Array[Byte](txs(1).size)
        for
          _ <- IO.blocking {
            Using.resource(open(from / "leios.vol.db")) { c =>
              w49Schema(c)
              insertMarked(c, 12L, eb, Array[Byte](1, 0), partial)
              if samePartition then insertMarked(c, 18L, eb, Array[Byte](1, 1), full)
            }
            Using.resource(open(from / "leios.imm.db")) { c =>
              w49Schema(c)
              if !samePartition then insertMarked(c, 18L, eb, Array[Byte](1, 1), full)
            }
          }
          result <- store(from / "result").use(attemptImport(from, _))
        yield result match
          case Left(LeiosReferenceDb.Error.DistinctPointStates(a, b)) =>
            assertEquals(Set(a, b), Set(EbPoint(slot(12), hash), EbPoint(slot(18), hash)))
          case other => fail(s"expected different point states, got $other")
      }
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
          update(c, "INSERT INTO ebs VALUES (?, ?, ?, ?, ?, ?)")(
            1L,
            hash.bytes.toArray,
            Array[Byte](0, 0),
            Array.emptyByteArray,
            raw.toArray,
            Array.emptyByteArray
          )
        }
        Using.resource(open(from / "leios.imm.db"))(w49Schema)
      }
      result <- store(dir / "result").use(attemptImport(from, _))
    yield result match
      case Left(LeiosReferenceDb.Error.BadBody(LeiosReferenceDb.Partition.Volatile, found, _)) =>
        assertEquals(found, hash)
      case other => fail(s"expected invalid W49 body, got $other")
  }

  dirs.test("a W49 partition beside a legacy partition is refused") { dir =>
    val from = dir / "ref"
    for
      _ <- IO.blocking {
        Using.resource(open(from / "leios.vol.db"))(w49Schema)
        Using.resource(open(from / "leios.imm.db"))(referenceSchema(_, volatile = false))
      }
      result <- store(dir / "result").use(attemptImport(from, _))
    yield assertEquals(result, Left(LeiosReferenceDb.Error.MixedSchemas))
  }

  dirs.test("a store exported and imported again is the same store") { dir =>
    val reference = dir / "reference"
    for
      written <- store(dir / "a").use { s =>
        ok(for
          // 6: promoted, then collected: evicted
          _ <- s.writeEbPoint(point(1, 6), word32(1))
          _ <- s.writeEbBody(point(1, 6), body(1), Vector.empty)
          _ <- s.writeTxs(point(1, 6), Vector(0 -> tx(0)))
          _ <- s.promoteToImmutable(Vector(point(1, 6)))
          _ <- s.garbageCollect(slot(2))
          // 1: complete, at two slots; 2: one of two transactions; 3: a point without a body
          _ <- Vector(
            point(10, 1),
            point(11, 1),
            point(12, 2),
            point(13, 3),
            point(20, 4),
            point(21, 4)
          )
            .traverse_(p => s.writeEbPoint(p, word32(300)))
          _ <- s.writeEbBody(point(10, 1), body(2), Vector.empty)
          _ <- s.writeTxs(point(10, 1), Vector(0 -> tx(0), 1 -> tx(1)))
          _ <- s.writeEbBody(point(12, 2), body(2), Vector.empty)
          _ <- s.writeTxs(point(12, 2), Vector(1 -> tx(1)))
          // 4: promoted, then announced again
          _ <- s.writeEbBody(point(20, 4), body(3), Vector.empty)
          _ <- s.writeTxs(point(20, 4), Vector(0 -> tx(0), 1 -> tx(1), 2 -> tx(2)))
          _ <- s.promoteToImmutable(Vector(point(20, 4)))
          _ <- s.writeEbPoint(point(30, 4), word32(1))
          // 5: promoted, at one slot
          _ <- s.writeEbPoint(point(40, 5), word32(1))
          _ <- s.writeEbBody(point(40, 5), body(1), Vector.empty)
          _ <- s.writeTxs(point(40, 5), Vector(0 -> tx(0)))
          _ <- s.promoteToImmutable(Vector(point(40, 5)))
        yield ()) *> exported(s, reference).product(contents(s))
      }
      (counts, before) = written
      after <- store(dir / "b").use(s => imported(reference, s) *> contents(s))
      volStatuses <- IO.blocking(
        query(reference / "leios.vol.db", "SELECT status FROM ebs ORDER BY ebSlot")
      )
      immSlots <- IO.blocking(
        query(reference / "leios.imm.db", "SELECT ebSlot FROM ebs ORDER BY ebSlot")
      )
      journal <- IO.blocking(query(reference / "leios.vol.db", "PRAGMA journal_mode"))
      pageSize <- IO.blocking(query(reference / "leios.imm.db", "PRAGMA page_size"))
    yield
      assertEquals(after, before)
      // 6 is in the immutable partition only once collected
      assertEquals(
        before.filter(_.volatile.points.isEmpty).map(_.immutable.points),
        Vector(Vector(slot(1) -> 1L))
      )
      assertEquals(counts, LeiosReferenceDb.Counts(points = 11, bodies = 7, transactions = 12))
      // the volatile file has every volatile row, the promoted ones copied (2); the immutable file
      // has the row each promotion copied, the newest of its hash then: 6's, 4's and 5's
      assertEquals(volStatuses, Vector("0", "0", "0", "0", "2", "2", "0", "2"))
      assertEquals(immSlots, Vector("1", "21", "40"))
      assertEquals(journal, Vector("wal"))
      assertEquals(pageSize, Vector("4096"))
  }

  dirs.test("a database written as the reference writes it reads as the reference reads it") {
    dir =>
      val reference = dir / "reference"
      val partly = body(3)
      val whole = body(2)
      for
        _ <- IO.blocking(Using.resource(open(reference / "leios.vol.db")) { c =>
          referenceSchema(c, volatile = true)
          // points: volatile, pinned, copied, marked for collection
          Vector((5L, 1, 0), (6L, 2, 1), (7L, 3, 2), (8L, 4, 3)).foreach((slot, h, status) =>
            update(
              c,
              "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize, status) VALUES (?, ?, ?, ?)"
            )(
              slot,
              hash(h).bytes.toArray,
              100L,
              status.toLong
            )
          )
          // 1 misses its middle transaction, which the closure holds as zeroes
          insertBody(c, 1, partly, Some(Vector(Some(tx(0)), None, Some(tx(2)))))
          insertBody(c, 2, whole, None)
          insertBody(c, 3, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
        })
        _ <- IO.blocking(Using.resource(open(reference / "leios.imm.db")) { c =>
          referenceSchema(c, volatile = false)
          update(c, "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize) VALUES (?, ?, ?)")(
            7L,
            hash(3).bytes.toArray,
            100L
          )
          insertBody(c, 3, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
          // 5 is in the immutable file only: the reference's collection evicted it
          update(c, "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize) VALUES (?, ?, ?)")(
            6L,
            hash(5).bytes.toArray,
            100L
          )
          insertBody(c, 5, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
        })
        result <- store(dir / "store").use { s =>
          imported(reference, s).flatMap(counts =>
            ok(
              for
                body1 <- s.lookupEbBody(hash(1))
                closure1 <- s.lookupEbClosure(hash(1))
                some1 <- s.batchRetrieveTxs(hash(1), Vector(0, 1, 2))
                closure3 <- s.lookupEbClosure(hash(3))
                complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
                closure5 <- s.lookupEbClosure(hash(5))
                statuses <- Vector(1, 2, 3, 4, 5).traverse(i =>
                  s.stored(hash(i)).map(_.volatile.points.map(_._3))
                )
                withBody2 <- s.stored(hash(2))
              yield (
                counts,
                body1,
                closure1,
                some1,
                closure3,
                complete,
                statuses,
                withBody2,
                closure5
              )
            )
          )
        }
        (counts, body1, closure1, some1, closure3, complete, statuses, withBody2, closure5) = result
      yield
        // each file's rows, bodies and closures go into the same partition of the store
        assertEquals(counts, LeiosReferenceDb.Counts(points = 6, bodies = 5, transactions = 8))
        assertEquals(body1, Some(partly.encoded))
        assertEquals(closure1, None)
        assertEquals(some1, Vector(0 -> tx(0), 1 -> zeroes(tx(1).size), 2 -> tx(2)))
        assertEquals(closure3, Some(Vector(0, 1).map(i => LeiosEb.hashTx(tx(i)) -> tx(i))))
        // 3 is complete and copied, and still in the volatile file: the reference lists it
        assertEquals(complete, Vector(point(7, 3)))
        assertEquals(
          statuses,
          Vector(
            Vector(EbStatus.Volatile),
            Vector(EbStatus.Certified),
            Vector(EbStatus.Copied),
            Vector(EbStatus.Marked),
            Vector.empty
          )
        )
        // 5 is in the immutable file only: the reference's collection swept it
        assertEquals(closure5.map(_.size), Some(2))
        assertEquals(withBody2.volatile.closure, None)
  }

  dirs.test(
    "bounds that are not the body's, and a database with one of its two files, are refused"
  ) { dir =>
    val reference = dir / "reference"
    val lone = dir / "lone"
    for
      _ <- IO.blocking(Using.resource(open(reference / "leios.vol.db")) { c =>
        referenceSchema(c, volatile = true)
        update(c, "INSERT INTO ebBodies (ebHashBytes, txBounds, body) VALUES (?, ?, ?)")(
          hash(1).bytes.toArray,
          Array[Byte](0, 0, 0, 0, 0, 0, 0, 1),
          body(1).encoded.toArray
        )
      })
      _ <- IO.blocking(
        Using.resource(open(reference / "leios.imm.db"))(referenceSchema(_, volatile = false))
      )
      disagree <- store(dir / "s").use(s => attemptImport(reference, s))
      _ <- IO.blocking(
        Using.resource(open(lone / "leios.vol.db"))(referenceSchema(_, volatile = true))
      )
      missing <- attemptRaise(LeiosReferenceDb.present[IO](lone))
      absent <- attemptRaise(LeiosReferenceDb.present[IO](dir / "nothing"))
    yield
      assertEquals(
        disagree,
        Left(LeiosReferenceDb.Error.BoundsDisagree(LeiosReferenceDb.Partition.Volatile, hash(1)))
      )
      assertEquals(
        missing,
        Left(LeiosReferenceDb.Error.PartitionMissing(LeiosReferenceDb.Partition.Immutable))
      )
      assertEquals(absent, Right(false))
  }

  dirs.test("an import writes nothing beside the source, which may be read-only") { dir =>
    val reference = dir / "reference"
    def listing = IO.blocking(
      Using.resource(java.nio.file.Files.list(reference.toNioPath))(
        _.iterator.asScala.map(_.getFileName.toString).toVector.sorted
      )
    )
    for
      _ <- store(dir / "a").use { s =>
        ok(
          s.writeEbPoint(point(1, 1), word32(1)) *> s.writeEbBody(
            point(1, 1),
            body(1),
            Vector.empty
          )
        ) *>
          exported(s, reference)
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
    val writer = Resource.make(IO.blocking {
      val c = open(reference / "leios.vol.db")
      Using.resource(c.createStatement())(_.execute("pragma wal_autocheckpoint = 0;"))
      c
    })(c => IO.blocking(c.close()))
    for
      _ <- store(dir / "a").use(s =>
        ok(s.writeEbPoint(point(1, 1), word32(1))) *> exported(s, reference)
      )
      points <- writer.use { c =>
        IO.blocking(
          update(
            c,
            "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize, status) VALUES (?, ?, ?, ?)"
          )(
            9L,
            hash(9).bytes.toArray,
            5L,
            0L
          )
        ) *> store(dir / "b").use(s => imported(reference, s) *> ok(s.scanEbPoints))
      }
    yield assertEquals(points, Vector(point(1, 1), point(9, 9)))
  }

  dirs.test("the four states of a reference database round-trip, row for row") { dir =>
    val source = dir / "source"
    val again = dir / "again"
    for
      _ <- IO.blocking(fourStates(source))
      // imported, then exported from another open: the pending pin and marks stay as they are
      _ <- store(dir / "store").use(imported(source, _))
      _ <- store(dir / "store").use(exported(_, again))
    yield
      assertEquals(dump(source / "leios.vol.db", "ebs").size, 9)
      assertEquals(dump(source / "leios.imm.db", "ebs").size, 3)
      Vector("leios.vol.db", "leios.imm.db").foreach { file =>
        Vector("ebs", "ebBodies", "ebClosures").foreach(table =>
          assertEquals(dump(again / file, table), dump(source / file, table), s"$file $table")
        )
      }
      // the reference's own predicates select the same hashes in both
      ReferencePredicates.foreach { (what, sql) =>
        assertEquals(
          column(again / "leios.vol.db", sql),
          column(source / "leios.vol.db", sql),
          what
        )
      }
      assertEquals(
        column(again / "leios.vol.db", SweepPickMarked),
        Vector(hash(2).bytes.hex.toUpperCase)
      )
  }

  dirs.test("an import again replaces the store, never merging into what an earlier one left") {
    dir =>
      val first = dir / "first"
      val second = dir / "second"
      val again = dir / "again"
      val leios = dir / "db" / "leios"
      def importing(from: Path) = LeiosStoreLocks
        .make[IO]
        .flatMap(locks =>
          attemptRaise(
            ok(
              RocksLeiosStore.replacing[IO, LeiosReferenceDb.Counts](leios, locks)(
                LeiosReferenceDb.importInto(from, _)
              )
            )
          )
        )
      for
        // a first source with what the second has not: other rows and hashes, a whole closure
        _ <- store(dir / "a").use { s =>
          ok(for
            _ <- s.writeEbPoint(point(1, 1), word32(100))
            _ <- s.writeEbPoint(point(99, 1), word32(100))
            _ <- s.writeEbBody(point(1, 1), body(2), Vector.empty)
            _ <- s.writeTxs(point(1, 1), Vector(0 -> tx(0), 1 -> tx(1)))
            _ <- s.writeEbPoint(point(7, 7), word32(100))
            _ <- s.writeEbBody(point(7, 7), body(1), Vector.empty)
            _ <- s.writeTxs(point(7, 7), Vector(0 -> tx(0)))
          yield ()) *> exported(s, first)
        }
        _ <- IO.blocking(fourStates(second))
        once <- importing(first)
        twice <- importing(second)
        _ <- store(leios).use(exported(_, again))
        staged <- IO.blocking(
          java.nio.file.Files.exists(RocksLeiosStore.importStage(leios.toNioPath))
        )
      yield
        assert(once.isRight && twice.isRight, s"$once $twice")
        assert(!staged, "the stage was published")
        Vector("leios.vol.db", "leios.imm.db").foreach { file =>
          Vector("ebs", "ebBodies", "ebClosures").foreach(table =>
            assertEquals(dump(again / file, table), dump(second / file, table), s"$file $table")
          )
        }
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
      update(c, "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize, status) VALUES (?, ?, ?, ?)")(
        slot,
        hash(1).bytes.toArray,
        100L,
        0L
      )
    val connections = Resource.make(IO.blocking {
      val writer = open(path)
      referenceSchema(writer, volatile = true)
      written(writer, 1)
      writer -> new SQLiteConfig().createConnection("jdbc:sqlite:" + path.toString)
    })((w, r) => IO.blocking { r.close(); w.close() })
    connections.use { (writer, reader) =>
      for
        inside <- attemptRaise(
          LeiosReferenceDb.snapshot[IO, (Long, Long)](reader, LeiosReferenceDb.Partition.Volatile)(
            for
              before <- IO.blocking(rows(reader))
              // a row committed between the point scan and the body scan of a running node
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

  dirs.test("an export writes the immutable rows the reference's copier writes, cycle by cycle") {
    dir =>
      val reference = dir / "reference"
      def announced(s: RocksLeiosStore[IO], h: Int, slots: Vector[Long])(using
          Handle[IO, LeiosStoreError]
      ) = slots.traverse_(n => s.writeEbPoint(point(n, h), word32(1)))
      def fetched(s: RocksLeiosStore[IO], h: Int, at: Long)(using Handle[IO, LeiosStoreError]) =
        s.writeEbBody(point(at, h), body(2), Vector.empty) *>
          s.writeTxs(point(at, h), Vector(0 -> tx(0), 1 -> tx(1)))
      for
        _ <- store(dir / "a").use { s =>
          ok(for
            // one promotion after three announcements
            _ <- announced(s, 1, Vector(20, 21, 30))
            _ <- fetched(s, 1, 20)
            _ <- s.promoteToImmutable(Vector(point(20, 1)))
            // one after two announcements, another after a third
            _ <- announced(s, 2, Vector(20, 21))
            _ <- fetched(s, 2, 20)
            _ <- s.promoteToImmutable(Vector(point(20, 2)))
            _ <- announced(s, 2, Vector(30))
            _ <- s.promoteToImmutable(Vector(point(30, 2)))
          yield ()) *> exported(s, reference)
        }
        rows <- IO.blocking(
          column(reference / "leios.imm.db", "SELECT hex(ebHashBytes) || ':' || ebSlot FROM ebs")
        )
      yield assertEquals(
        rows.sorted,
        Vector(s"${hash(1).bytes.hex}:30", s"${hash(2).bytes.hex}:21", s"${hash(2).bytes.hex}:30")
          .map(_.toUpperCase)
          .sorted
      )
  }

  dirs.test("an export does not write over an existing database") { dir =>
    for
      _ <- Files.forAsync[IO].createDirectories(dir / "reference")
      _ <- Files.forAsync[IO].createFile(dir / "reference" / "leios.imm.db")
      refused <- store(dir / "s").use(s =>
        attemptRaise(LeiosReferenceDb.exportFrom(s, dir / "reference"))
      )
    yield assertEquals(
      refused,
      Left(LeiosReferenceDb.Error.TargetExists(LeiosReferenceDb.Partition.Immutable))
    )
  }

object LeiosReferenceDbSuite:
  /** A reference database of the four states the store records apart: (1) a closure per partition
    * after a partial refetch, (2) marked rows, (3) an allocated closure of zeroes, (4) two copy
    * cycles.
    */
  def fourStates(source: Path): Unit =
    val whole = body(2)
    Using.resource(open(source / "leios.vol.db")) { c =>
      referenceSchema(c, volatile = true)
      def row(slot: Long, h: Int, status: Long) =
        update(
          c,
          "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize, status) VALUES (?, ?, ?, ?)"
        )(
          slot,
          hash(h).bytes.toArray,
          100L,
          status
        )
      // (1) copied, evicted, then announced and fetched again in part
      row(10, 1, 0)
      insertBody(c, 1, whole, Some(Vector(Some(tx(0)), None)))
      // (2) a collection's mark committed, its sweep not run: one hash all marked, one in part
      row(3, 2, 3)
      row(4, 2, 3)
      row(5, 3, 3)
      row(12, 3, 0)
      insertBody(c, 2, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
      // (3) pinned, its closure allocated by a fill that filled nothing: zeroes
      row(6, 4, 1)
      insertBody(c, 4, whole, Some(Vector(None, None)))
      // (4) copied twice: the rows of 20 and 21 at the first promotion, 30 at the second
      row(20, 5, 2)
      row(21, 5, 2)
      row(30, 5, 2)
      insertBody(c, 5, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
    }
    Using.resource(open(source / "leios.imm.db")) { c =>
      referenceSchema(c, volatile = false)
      def row(slot: Long, h: Int) =
        update(c, "INSERT INTO ebs (ebSlot, ebHashBytes, ebBytesSize) VALUES (?, ?, ?)")(
          slot,
          hash(h).bytes.toArray,
          100L
        )
      row(5, 1)
      insertBody(c, 1, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
      row(21, 5)
      row(30, 5)
      insertBody(c, 5, whole, Some(Vector(Some(tx(0)), Some(tx(1)))))
    }

  def attemptRaise[A](
      body: Handle[IO, LeiosReferenceDb.Error] ?=> IO[A]
  ): IO[Either[LeiosReferenceDb.Error, A]] =
    Handle
      .allow[LeiosReferenceDb.Error](body.map(_.asRight[LeiosReferenceDb.Error]))
      .rescue(e => IO.pure(e.asLeft[A]))

  def attemptImport(
      dir: Path,
      s: RocksLeiosStore[IO]
  ): IO[Either[LeiosReferenceDb.Error, LeiosReferenceDb.Counts]] =
    attemptRaise(LeiosReferenceDb.importInto(dir, s))

  def imported(dir: Path, s: RocksLeiosStore[IO]): IO[LeiosReferenceDb.Counts] =
    attemptImport(dir, s).flatMap(
      _.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure)
    )

  def exported(s: RocksLeiosStore[IO], dir: Path): IO[LeiosReferenceDb.Counts] =
    attemptRaise(LeiosReferenceDb.exportFrom(s, dir))
      .flatMap(_.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure))

  def open(path: Path): Connection =
    java.nio.file.Files.createDirectories(path.toNioPath.getParent)
    new SQLiteConfig().createConnection("jdbc:sqlite:" + path.toString)

  /** The reference's schema, as `Schema.hs:16-91` at 2416493b spells it, written here independently
    * of the export's copy.
    */
  def referenceSchema(c: Connection, volatile: Boolean): Unit =
    val status = if volatile then Vector("  status INTEGER NOT NULL DEFAULT 0,") else Vector.empty
    val ddl = Vector(
      "CREATE TABLE IF NOT EXISTS ebs (",
      "  ebSlot INTEGER NOT NULL,",
      "  ebHashBytes BLOB NOT NULL,",
      "  ebBytesSize INTEGER NOT NULL,"
    ) ++ status ++ Vector(
      "  PRIMARY KEY (ebSlot, ebHashBytes)",
      ");",
      "CREATE INDEX IF NOT EXISTS idx_ebs_ebHashBytes ON ebs(ebHashBytes);",
      "CREATE TABLE IF NOT EXISTS ebBodies (",
      "  ebHashBytes BLOB NOT NULL PRIMARY KEY,",
      "  txBounds BLOB NOT NULL,",
      "  body BLOB NOT NULL",
      ");",
      "CREATE TABLE IF NOT EXISTS ebClosures (",
      "  ebHashBytes BLOB NOT NULL PRIMARY KEY,",
      "  txs BLOB NOT NULL",
      ");"
    )
    Using.resource(c.createStatement()) { s =>
      s.execute("pragma page_size = 4096;")
      s.execute("pragma journal_mode = WAL;")
      ddl.mkString("\n").split(';').map(_.trim).filter(_.nonEmpty).foreach(s.executeUpdate)
    }

  /** d6856cd1 SQLite/Schema.hs:36-47, shared by both partitions. */
  def w49Schema(c: Connection): Unit =
    Using.resource(c.createStatement())(
      _.executeUpdate(
        "CREATE TABLE IF NOT EXISTS ebs (ebSlot INTEGER NOT NULL, ebHashBytes BLOB NOT NULL, txWritten BLOB NOT NULL, txBounds BLOB NOT NULL, body BLOB NOT NULL, txs BLOB NOT NULL, PRIMARY KEY (ebSlot, ebHashBytes))"
      )
    )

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

  def update(c: Connection, sql: String)(values: Any*): Unit =
    Using.resource(c.prepareStatement(sql)) { s =>
      values.zipWithIndex.foreach {
        case (v: Long, i)        => s.setLong(i + 1, v)
        case (v: Array[Byte], i) => s.setBytes(i + 1, v)
        case (v, _)              => throw new AssertionError(s"unexpected parameter $v")
      }
      s.executeUpdate()
    }

  /** A body as `sqlInsertEbBody` writes it, and its closure as the reference's tx writes leave it:
    * allocated with zeroes (`zeroblob`), each written transaction in place.
    */
  def insertBody(c: Connection, h: Int, eb: LeiosEb, closure: Option[Vector[Option[Bytes]]]): Unit =
    val bounds = eb.bounds
    update(c, "INSERT OR IGNORE INTO ebBodies (ebHashBytes, txBounds, body) VALUES (?1, ?2, ?3)")(
      hash(h).bytes.toArray,
      bounds.toArray.flatMap(b => Array.tabulate(4)(i => (b >>> (8 * (3 - i))).toByte)),
      eb.encoded.toArray
    )
    closure.foreach { txs =>
      val blob = new Array[Byte](bounds.last.toInt)
      txs.zipWithIndex.foreach((tx, i) => tx.foreach(_.copyTo(blob, bounds(i).toInt)))
      update(c, "INSERT INTO ebClosures (ebHashBytes, txs) VALUES (?1, ?2)")(
        hash(h).bytes.toArray,
        blob
      )
    }

  /** The reference's own SQL (ouroboros-consensus 2416493b `Impl/SQLite/Queries.hs`), on the
    * volatile file alone: the sweeper's pick (`sql_sweep_pick_marked`, 217-226, its limit lifted),
    * the copier's work list (`sql_next_pinned_eb`, 177-179, without the attached file's `vol.`
    * prefix and limit), the hashes it would copy (`sql_copy_has_closure`, 131-133, over every
    * pinned hash) and the rows a mark at slot 25 takes (`sql_gc_markable`, 193-200).
    */
  val SweepPickMarked: String =
    "SELECT DISTINCT hex(cand.ebHashBytes) FROM ebs cand\n" +
      "WHERE cand.status = 3\n" +
      "  AND NOT EXISTS\n" +
      "    (SELECT 1 FROM ebs live\n" +
      "     WHERE live.ebHashBytes = cand.ebHashBytes AND live.status <> 3)\n" +
      "ORDER BY 1"

  val ReferencePredicates: Vector[(String, String)] = Vector(
    "sweep" -> SweepPickMarked,
    "pinned" -> "SELECT hex(ebHashBytes) FROM ebs WHERE status = 1 ORDER BY ebSlot",
    "copyable" -> ("SELECT DISTINCT hex(e.ebHashBytes) FROM ebs e WHERE e.status = 1 AND " +
      "EXISTS (SELECT 1 FROM ebClosures WHERE ebHashBytes = e.ebHashBytes) ORDER BY 1"),
    "markable" -> ("SELECT hex(c.ebHashBytes) || ':' || c.ebSlot FROM ebs AS c WHERE " +
      "c.status IN (0, 2) AND c.ebSlot < 25\n" +
      "  AND NOT EXISTS\n" +
      "    (SELECT 1 FROM ebs live\n" +
      "     WHERE live.ebHashBytes = c.ebHashBytes\n" +
      "       AND (live.status = 1 OR live.ebSlot >= 25)) ORDER BY 1")
  )

  /** Every row of `table`, each column as text (a blob in hex), in order. */
  def dump(path: Path, table: String): Vector[String] =
    Using.resource(new SQLiteConfig().createConnection("jdbc:sqlite:" + path.toString)) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(s.executeQuery(s"SELECT * FROM $table ORDER BY 1, 2")) { r =>
          val n = r.getMetaData.getColumnCount
          Iterator
            .continually(r.next())
            .takeWhile(identity)
            .map(_ =>
              (1 to n)
                .map(i =>
                  r.getObject(i) match
                    case bytes: Array[Byte] => Bytes.wrap(bytes).hex
                    case other              => String.valueOf(other)
                )
                .mkString("|")
            )
            .toVector
        }
      }
    }

  /** The first column of every row of `sql`. */
  def column(path: Path, sql: String): Vector[String] = query(path, sql)

  def query(path: Path, sql: String): Vector[String] =
    Using.resource(new SQLiteConfig().createConnection("jdbc:sqlite:" + path.toString)) { c =>
      Using.resource(c.createStatement()) { s =>
        Using.resource(s.executeQuery(sql)) { r =>
          Iterator.continually(r.next()).takeWhile(identity).map(_ => r.getString(1)).toVector
        }
      }
    }
