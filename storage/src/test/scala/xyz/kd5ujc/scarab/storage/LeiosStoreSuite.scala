// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{FiberIO, IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import org.rocksdb.{ColumnFamilyDescriptor, ColumnFamilyHandle, DBOptions, Options, RocksDB}
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{DecodeField, LedgerDecodeError}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetch, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** What the Leios store has of its own, beside the reference's cases ([[LeiosDbCasesSuite]]): the
  * bytes of a body, how the store is first opened, replaced and refused, its format, the reads made
  * at one moment, the import, and the mark that its chain was checked.
  */
class LeiosStoreSuite extends FailsOnUncaught:
  import LeiosStoreSuite.*
  import RocksLeiosStore.Partition.{Immutable, Volatile}

  private val whole = SortedMap(0 -> tx(0), 1 -> tx(1))

  /** The highest slot a `Word64` holds. */
  private val highest: Word64 = Word64.fromUnsigned(-1L)

  private def store(
      dir: Path,
      failed: Option[LeiosStoreError => IO[Unit]] = None
  ): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks, failed)))

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  dirs.test("a body records its point, once, and points scan by slot") { dir =>
    store(dir / "leios").use { s =>
      ok(for
        first <- s.writeEbBody(point(20, 1), body(1), Vector.empty, SortedMap.empty)
        again <- s.writeEbBody(point(20, 1), body(1), Vector.empty, SortedMap.empty)
        _ <- s.writeEbBody(point(10, 2), body(1), Vector.empty, SortedMap.empty)
        // slots sort as the unsigned numbers they are
        _ <- s.writeEbBody(EbPoint(highest, hash(1)), body(1), Vector.empty, SortedMap.empty)
        points <- s.scanEbPoints
        stored <- points.traverse(s.stored(Volatile, _))
      yield
        assertEquals((first, again), (present(), present()))
        assertEquals(points, Vector(point(10, 2), point(20, 1), EbPoint(highest, hash(1))))
        assertEquals(
          stored,
          Vector.fill(3)(Some(body(1).encoded -> SortedMap.empty[Int, Bytes]))
        ))
    }
  }

  test("a body's encoding and bounds are the reference's bytes") {
    // one transaction of 300 bytes whose hash is 32 bytes of 0x11: `{ h'11..11' => 300 }`
    val listed = LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(0x11.toByte)))
    val one = eb(NonEmptyVector.of(listed -> word32(300)))
    assertEquals(one.encoded.hex, "a15820" + "11" * 32 + "19012c")
    assertEquals(LeiosEb.decode(one.encoded), Right(one))
    assertEquals(one.txBounds.map(_.hex), Some("00000000" + "0000012c"))
  }

  test("the W49 EB constructor keeps the first position and declared size of a repeated hash") {
    def hash(byte: Int) = LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(byte.toByte)))
    val b = hash(0xbb) -> word32(24)
    val a = hash(0xaa) -> word32(256)
    val c = hash(0xcc) -> word32(0)
    val input = NonEmptyVector.of(b, a, b._1 -> word32(3), c, a._1 -> word32(17))
    val result = eb(input)
    // Original bytes returned by the W49 ledger's mkEbReferences @DijkstraEra over fromList.
    val reference = "a35820" + "bb" * 32 + "18185820" + "aa" * 32 + "1901005820" + "cc" * 32 + "00"
    assertEquals(result.transactions, NonEmptyVector.of(b, a, c))
    assertEquals(result.encoded.hex, reference)
    assertEquals(LeiosEb.decode(result.encoded), Right(result))
    assertEquals(
      LeiosEb.decode(LeiosEb.encode(input.toVector)),
      Left(
        LeiosEb.Error.Undecodable(
          LedgerDecodeError.DuplicateKey(DecodeField.EndorserBlockReferences)
        )
      )
    )
    val repeated = eb(NonEmptyVector.of(hash(0xff) -> word32(5), hash(0xff) -> word32(6)))
    assertEquals(repeated.encoded.hex, "a15820" + "ff" * 32 + "05")
  }

  test("building a W49 EB from transaction bytes keeps each transaction once") {
    val input = NonEmptyVector.of(tx(2), tx(1), tx(2), tx(0), tx(1))
    val result = LeiosEb.of(input)
    val expected = NonEmptyVector.of(tx(2), tx(1), tx(0)).map(entry)
    assertEquals(result.transactions, expected)
    assertEquals(result.encoded, eb(expected).encoded)
    assertEquals(LeiosEb.decode(result.encoded), Right(result))
  }

  test("hashes a producer chose with one hashCode, one of them twice, are refused by the decoder") {
    // `Bytes.hashCode` is the polynomial of base 31 over the signed bytes, so a pair of adjacent bytes
    // `(k, 124 - 31 k)` contributes the same for every `k` in `0..7`; sixteen pairs give `8^16`
    // hashes. The ledger's decoder finds a repeat by sorting (`Unique.repeats`), whatever the
    // hashes' codes, so such a body is refused as `decodeListLikeEnforceNoDuplicates` refuses it
    val n = 17142
    val distinct = Vector.tabulate(n) { i =>
      val digits = Vector.tabulate(16)(p => (i >> (3 * p)) & 7)
      LeiosTxHash.fromBytes(Bytes(digits.flatMap(k => Vector(k.toByte, (124 - 31 * k).toByte))))
    }
    assertEquals(distinct.map(_.bytes.hashCode).distinct.size, 1)
    val listed = (distinct :+ distinct(n / 2)).map(_ -> Word32.wrap(1L))
    val encoded = LeiosEb.encode(listed)
    assertEquals(LeiosEb.decode(encoded), Left(LeiosEb.Error.TooLarge(encoded.size)))
    assert(xyz.kd5ujc.scarab.ledger.era.dijkstra.EbReferences.decode(encoded).left.exists {
      case _: xyz.kd5ujc.scarab.ledger.LedgerDecodeError.DuplicateKey => true
      case _                                                          => false
    })
    assert(LeiosEb.decode(LeiosEb.encode(listed.dropRight(1))).isRight)
  }

  test("a body's encoding is the map MsgLeiosBlock carries inside tag 24, at every head width") {
    // 300 entries: a two-byte map head; sizes of every integer width
    val sizes = Vector(1L, 30L, 300L, 70000L)
    val wide = eb(
      NonEmptyVector.fromVectorUnsafe(
        Vector.tabulate(300)(i => LeiosEb.hashTx(tx(i)) -> word32(sizes(i % 4)))
      )
    )
    val small = eb(NonEmptyVector.fromVectorUnsafe(Vector.tabulate(30)(i => entry(tx(i)))))
    Vector(wide, small, body(1)).foreach { b =>
      assertEquals(b.encoded, LeiosEb.encode(b.transactions.toVector))
      val n = b.encoded.size
      val head = if n < 256 then Vector(0x58, n) else Vector(0x59, n >> 8, n & 0xff)
      assertEquals(
        LeiosFetch.encode(LeiosFetch.Message.Block(b.encoded)),
        Right(Bytes((Vector(0x82, 0x02, 0xd8, 0x18) ++ head).map(_.toByte)) ++ b.encoded)
      )
      assertEquals(LeiosEb.decode(b.encoded), Right(b))
    }
  }

  dirs.test("a body is the bytes it was read from, an indefinite map's too, stored as they are") {
    dir =>
      // `deserialiseEndorserBlock` keeps the bytes it decodes: "its hash and encoding are of the bytes
      // received" (ouroboros-consensus e22007791 `Leios/Types.hs:438-439`), and the LeiosDB stores
      // and serves them (`endorserBlockBytes`, `:420-421`)
      val canonical = body(3)
      val indefinite = Bytes(Vector(0xbf.toByte)) ++ canonical.encoded.drop(1) ++
        Bytes(Vector(0xff.toByte))
      val decoded = LeiosEb.decode(indefinite).fold(e => fail(e.toString), identity)
      assertEquals(decoded.encoded, indefinite)
      assertEquals(decoded.encodedSize, indefinite.size.toLong)
      assertEquals(decoded.transactions, canonical.transactions)
      assertNotEquals(decoded, canonical)
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.writeEbBody(point(10, 1), decoded, Vector.empty, SortedMap.empty)
          stored <- s.lookupEbBody(point(10, 1))
        yield assertEquals(stored, Some(indefinite)))
      }
  }

  dirs.test("a body keeps the bytes it was received in") { dir =>
    // `test_bodyKeepsReceivedBytes` (ouroboros-consensus ee9649b0
    // `ouroboros-consensus/test/leios-storage-test/Test/Ouroboros/Storage/LeiosDB.hs:513-531`): a
    // map of one reference, whose size takes five bytes where the ledger would write two; the
    // transaction is `testTxBytes 0 101`, 101 bytes of 1
    val listed = LeiosEb.hashTx(Bytes(Vector.fill(101)(1.toByte)))
    val received = Bytes(Vector(0xa1, 0x58, 0x20).map(_.toByte)) ++ listed.bytes ++
      Bytes(Vector(0x1a, 0, 0, 0, 101).map(_.toByte))
    val at = point(1, 0)
    val decoded = LeiosEb.decode(received).fold(e => fail(e.toString), identity)
    assertNotEquals(
      LeiosEb.encode(decoded.transactions.toVector),
      received,
      "the ledger encodes these references in other bytes"
    )
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(at, decoded, Vector.empty, SortedMap.empty)
        stored <- s.lookupEbBody(at)
      yield assertEquals(stored, Some(received)))
    }
  }

  test("the W49 EB decoder accepts exactly 600,000 bytes and refuses one more") {
    // ouroboros-consensus d6856cd1, Test/Consensus/Leios/LeiosFetch/Codec.hs:242-255:
    // three bytes for the map header, 35 for each reference, one more per size encoded as 100.
    def bodyOfSize(size: Int): Bytes =
      val bodyBytes = size - 3
      val wideSizes = bodyBytes % 35
      val refs = Vector.tabulate(bodyBytes / 35)(i =>
        LeiosTxHash.fromBytes(wide(i).bytes) -> word32(if i < wideSizes then 100L else 1L)
      )
      LeiosEb.encode(refs)

    val at = bodyOfSize(600000)
    val over = bodyOfSize(600001)
    assertEquals(at.size, 600000)
    assertEquals(over.size, 600001)
    assertEquals(LeiosEb.decode(at).map(_.encoded), Right(at))
    assertEquals(LeiosEb.decode(over), Left(LeiosEb.Error.TooLarge(600001)))
  }

  test("a body the ledger's decoder refuses is not one: a hash twice, none, a hash of 31 bytes") {
    val one = body(1).encoded
    val twice = Bytes(Vector(0xa2.toByte)) ++ one.drop(1) ++ one.drop(1)
    val short = Bytes(Vector(0xa1.toByte, 0x58.toByte, 0x1f.toByte)) ++
      Bytes(Vector.fill(31)(1.toByte)) ++ Bytes(Vector(0x05.toByte))
    Vector(twice, Bytes(Vector(0xa0.toByte)), short).foreach(bytes =>
      assert(
        LeiosEb.decode(bytes).left.exists {
          case LeiosEb.Error.Undecodable(_) => true
          case _                            => false
        },
        bytes.hex
      )
    )
  }

  dirs.test("a hash that is not 32 bytes is refused") { dir =>
    val short = EbPoint(slot(1), EbHash.fromBytes(Bytes(Vector[Byte](1, 2))))
    store(dir / "leios").use { s =>
      (
        attempt(s.writeEbBody(short, body(1), Vector.empty, SortedMap.empty)),
        attempt(s.lookupEbBody(short)),
        attempt(s.promoteToImmutable(slot(2), Vector(short))),
        // refused before it is a job of the writer, which goes on
        attempt(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty))
      ).mapN { (written, read, promoted, next) =>
        assertEquals(
          Vector(written.void, read.void, promoted),
          Vector.fill(3)(Left(LeiosStoreError.HashLength(2)))
        )
        assertEquals(next, Right(present()))
      }
    }
  }

  dirs.test("a transaction that starts with a zero byte is written, filled and read like any") {
    dir =>
      // ouroboros-consensus d6856cd1, Test/Ouroboros/Storage/LeiosDB.hs: "a tx whose bytes are
      // zeroes counts once written"
      val zero = Bytes(Vector.fill(12)(0.toByte))
      val led = Bytes(0.toByte +: tx(0).value.drop(1))
      val source = eb(NonEmptyVector.of(entry(zero), entry(led)))
      val target = eb(NonEmptyVector.of(entry(led)))
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.writeEbBody(point(1, 1), source, Vector.empty, SortedMap.empty)
          _ <- s.writeTxs(point(1, 1), SortedMap(0 -> zero, 1 -> led))
          read <- s.batchRetrieveTxs(point(1, 1), SortedSet(0, 1))
          closure <- s.lookupEbClosure(point(1, 1))
          fill = Vector(LocalFill(0, TxLocation(point(1, 1), 1)))
          filled <- s.writeEbBody(point(2, 2), target, fill, SortedMap.empty)
          complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
        yield
          assertEquals(read, SortedMap(0 -> zero, 1 -> led))
          assertEquals(closure.map(_.map(_._2)), Some(Vector(zero, led)))
          assertEquals(filled, present(0))
          assertEquals(complete, Vector(point(1, 1), point(2, 2))))
      }
  }

  dirs.test("a transaction given with the body is written at the size the body declares only") {
    dir =>
      val target = eb(NonEmptyVector.of(entry(tx(0)), entry(tx(1)), entry(tx(2))))
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.writeEbBody(
            point(1, 1),
            body(3),
            Vector.empty,
            SortedMap(0 -> tx(0), 1 -> tx(1), 2 -> tx(2))
          )
          // 0 is given and filled; 1 is given at another size, so neither given nor filled; 2 is
          // filled; 3 is not in the body
          held <- s.writeEbBody(
            point(2, 2),
            target,
            Vector(0, 1, 2).map(o => LocalFill(o, TxLocation(point(1, 1), o))),
            SortedMap(0 -> tx(0), 1 -> tx(1).take(3), 3 -> tx(3))
          )
          stored <- s.stored(Volatile, point(2, 2))
        yield
          assertEquals(held, present(0, 2))
          assertEquals(stored.map(_._2), Some(SortedMap(0 -> tx(0), 2 -> tx(2)))))
      }
  }

  dirs.test(
    "a fill is of the volatile partition's bytes at its source's point, and of no other's"
  ) { dir =>
    def from(p: EbPoint) = Vector(LocalFill(0, TxLocation(p, 0)))
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
        _ <- s.promoteToImmutable(slot(2), Vector(point(1, 1)))
        _ <- s.garbageCollect
        // the same endorser block, written again at a later point
        _ <- s.writeEbBody(point(3, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
        promoted <- s.writeEbBody(point(4, 2), body(2), from(point(1, 1)), SortedMap.empty)
        there <- s.writeEbBody(point(5, 3), body(2), from(point(3, 1)), SortedMap.empty)
      yield
        assertEquals(promoted, present(), "the immutable partition holds it")
        assertEquals(there, present(0)))
    }
  }

  dirs.test(
    "a reopened store reads what it holds, its promoted slot the one after the newest promoted point"
  ) { dir =>
    val older = point(4, 5)
    for
      _ <- store(dir / "leios").use(s =>
        ok(
          Vector(older, point(5, 1), point(9, 2)).traverse_(
            s.writeEbBody(_, body(2), Vector.empty, whole)
          ) *> s.writeEbBody(point(5, 3), body(2), Vector.empty, whole.take(1)) *>
            // the slot of the latest promotion is not stored, only what it promoted
            s.promoteToImmutable(slot(8), Vector(point(5, 1)))
        )
      )
      (complete, read, late, points) <- store(dir / "leios").use(s =>
        ok(
          (
            s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)),
            Vector(older, point(5, 1), point(9, 2)).traverse(s.lookupEbClosure(_).map(_.isDefined)),
            // at the newest promoted point's slot nothing is written any more, and after it is
            Vector(point(5, 3), point(6, 4))
              .traverse(s.writeEbBody(_, body(2), Vector.empty, whole)),
            s.garbageCollect *> s.scanEbPoints
          ).tupled
        )
      )
    yield
      assertEquals(complete, Vector(point(5, 1), point(9, 2)))
      assertEquals(read, Vector(false, true, true))
      assertEquals(late, Vector(BodyWriteReceipt.BodyUnavailable, present(0, 1)))
      assertEquals(points, Vector(point(6, 4), point(9, 2)))
  }

  dirs.test("a point at the highest slot is written, read, promoted and kept at an open") { dir =>
    val at = EbPoint(highest, hash(1))
    for
      _ <- store(dir / "leios").use(s =>
        ok(
          s.writeEbBody(at, body(2), Vector.empty, whole) *>
            s.promoteToImmutable(highest, Vector(at))
        )
      )
      (read, left) <- store(dir / "leios").use(s =>
        ok(
          (
            s.lookupEbClosure(at).map(_.isDefined),
            s.truncateImmutable(highest) *> s.points(Immutable)
          ).tupled
        )
      )
    yield assertEquals((read, left), (true, Vector.empty))
  }

  dirs.test("a released store refuses calls") { dir =>
    store(dir / "leios").allocated.flatMap { (s, release) =>
      release *> attempt(s.scanEbPoints).map(r => assertEquals(r, Left(LeiosStoreError.Closed)))
    }
  }

  dirs.test("an imported endorser block is read at its point, in the partition it was read from") {
    dir =>
      val one = SortedMap(0 -> tx(0))
      for
        // one endorser block at four points: promoted, held whole, in part and by its body alone
        _ <- store(dir / "leios").use(s =>
          ok(
            s.importEb(Immutable, point(12, 1), body(2), whole) *>
              s.importEb(Volatile, point(13, 1), body(2), whole) *>
              s.importEb(Volatile, point(14, 1), body(2), one) *>
              s.importEb(Volatile, point(15, 1), body(2), SortedMap.empty)
          )
        )
        (complete, closures, txs, partitions) <- store(dir / "leios").use(s =>
          ok(
            (
              s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)),
              Vector(12L, 13L, 14L, 15L).traverse(n =>
                s.lookupEbClosure(point(n, 1)).map(_.isDefined)
              ),
              Vector(12L, 13L, 14L, 15L).traverse(n =>
                s.batchRetrieveTxs(point(n, 1), SortedSet(0, 1))
              ),
              (s.points(Immutable), s.points(Volatile)).tupled
            ).tupled
          )
        )
      yield
        assertEquals(complete, Vector(point(12, 1), point(13, 1)))
        assertEquals(closures, Vector(true, true, false, false))
        assertEquals(txs, Vector(whole, whole, one, SortedMap.empty[Int, Bytes]))
        assertEquals(partitions, (Vector(point(12, 1)), Vector(13L, 14L, 15L).map(point(_, 1))))
  }

  dirs.test("a store that replaces another is forced to disk before it takes its place") { dir =>
    val leios = dir / "leios"
    def writeOf(n: Int)(s: RocksLeiosStore[IO]): IO[Unit] =
      ok(s.writeEbBody(point(n.toLong, n), body(1), Vector.empty, SortedMap(0 -> tx(0)))).void
    val there = IO.blocking(java.nio.file.Files.exists((leios / "CURRENT").toNioPath))
    LeiosStoreLocks.make[IO].flatMap { locks =>
      for
        // at each force: whether the store is in its place, and what the staged one holds
        seen <- Ref.of[IO, Vector[(Boolean, Vector[EbPoint])]](Vector.empty)
        _ <- ok(
          RocksLeiosStore
            .stagingWith[IO, Unit](
              leios,
              locks,
              s =>
                (there, s.scanEbPoints)
                  .flatMapN((placed, held) => seen.update(_ :+ (placed, held))) *> s.forced
            )(writeOf(1))
            .use(_.publish)
        )
        // a force that fails leaves the store there as it was
        failed <- attempt(
          RocksLeiosStore
            .stagingWith[IO, Unit](
              leios,
              locks,
              _ => LeiosStoreError.Closed.raise[IO, Unit]
            )(writeOf(2))
            .use(_.publish)
        )
        events <- seen.get
        held <- store(leios).use(s => ok(s.scanEbPoints))
      yield
        assertEquals(events, Vector((false, Vector(point(1, 1)))))
        assertEquals(failed, Left(LeiosStoreError.Closed))
        assertEquals(held, Vector(point(1, 1)))
    }
  }

  dirs.test("a store without its CURRENT file is not replaced, and nothing is staged for it") {
    dir =>
      val leios = dir / "leios"
      for
        _ <- store(leios).use_
        _ <- IO.blocking(java.nio.file.Files.delete((leios / "CURRENT").toNioPath))
        locks <- LeiosStoreLocks.make[IO]
        filled <- Ref.of[IO, Boolean](false)
        refused <- attempt(
          RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => filled.set(true))
        )
        staged <- filled.get
      yield
        assertEquals(refused, Left(LeiosStoreError.ForeignDatabase(Vector.empty)))
        assert(!staged, "refused before the stage is filled")
  }

  dirs.test("an import refuses a store moved to where it works, whatever the store carries") {
    dir =>
      val leios = dir / "leios"
      val root = RocksLeiosStore.importRoot(leios.toNioPath)
      val at = point(1, 1)
      for
        _ <- store(leios).use(s => ok(s.writeEbBody(at, body(1), Vector.empty, txsOf(1))))
        _ <- IO.blocking {
          // a first open cut short after its rename leaves its marker in the store
          java.nio.file.Files
            .createFile((leios / RocksLeiosStore.StagingMarker).toNioPath)
          java.nio.file.Files.move(leios.toNioPath, root)
        }
        locks <- LeiosStoreLocks.make[IO]
        refused <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => IO.unit))
        kept <- store(Path.fromNioPath(root)).use(s => ok(s.scanEbPoints))
      yield
        assertEquals(refused, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(root))))
        assertEquals(kept, Vector(at))
  }

  // under a name that is not an import's, and under the one the replaced store gets, with the new
  // store begun and before it was
  Vector("leios" -> true, "previous" -> true, "previous" -> false).foreach { (name, begun) =>
    val when = if begun then "" else ", before it began the new store"
    dirs.test(s"an import refuses a store moved into what one cut short left, as $name$when") {
      dir =>
        val leios = dir / "leios"
        val root = RocksLeiosStore.importRoot(leios.toNioPath)
        val saved = root.resolve(name)
        for
          _ <- store(leios).use(s =>
            ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, txsOf(1)))
          )
          _ <- IO.blocking {
            java.nio.file.Files.createDirectories(
              if begun then RocksLeiosStore.importStage(leios.toNioPath) else root
            )
            java.nio.file.Files.createFile(root.resolve(RocksLeiosStore.ImportMarker))
            java.nio.file.Files.move(leios.toNioPath, saved)
          }
          locks <- LeiosStoreLocks.make[IO]
          refused <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => IO.unit))
          kept <- store(Path.fromNioPath(saved)).use(s => ok(s.scanEbPoints))
        yield
          assertEquals(refused, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(root))))
          assertEquals(kept, Vector(point(1, 1)))
    }
  }

  dirs.test("an import refuses a store kept beside a marker that is a link") { dir =>
    val leios = dir / "leios"
    val root = RocksLeiosStore.importRoot(leios.toNioPath)
    val stage = RocksLeiosStore.importStage(leios.toNioPath)
    for
      _ <- store(Path.fromNioPath(stage)).use(s =>
        ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, txsOf(1)))
      )
      _ <- IO.blocking {
        val target = java.nio.file.Files.createFile(dir.toNioPath.resolve("regular"))
        java.nio.file.Files.createSymbolicLink(root.resolve(RocksLeiosStore.ImportMarker), target)
      }
      locks <- LeiosStoreLocks.make[IO]
      refused <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => IO.unit))
      kept <- store(Path.fromNioPath(stage)).use(s => ok(s.scanEbPoints))
    yield
      assertEquals(refused, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(root))))
      assertEquals(kept, Vector(point(1, 1)))
  }

  dirs.test("an import removes what one cut short left, and leaves nothing of its own") { dir =>
    val leios = dir / "leios"
    val root = RocksLeiosStore.importRoot(leios.toNioPath)
    def names(of: java.nio.file.Path) = IO.blocking(
      scala.util.Using.resource(java.nio.file.Files.list(of))(
        _.iterator.asScala.map(_.getFileName.toString).toSet
      )
    )
    for
      _ <- store(leios).use(s => ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, txsOf(1))))
      // cut short once filled, and cut short before it was marked
      _ <- store(Path.fromNioPath(RocksLeiosStore.importStage(leios.toNioPath))).use_
      _ <- IO.blocking(
        java.nio.file.Files.createFile(root.resolve(RocksLeiosStore.ImportMarker))
      )
      locks <- LeiosStoreLocks.make[IO]
      during <- Ref.of[IO, Set[String]](Set.empty)
      filled = (s: RocksLeiosStore[IO]) =>
        names(root).flatMap(during.set) *>
          ok(s.writeEbBody(point(2, 2), body(1), Vector.empty, txsOf(1))).void
      first <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(filled))
      one <- store(leios).use(s => ok(s.scanEbPoints))
      _ <- IO.blocking(java.nio.file.Files.createDirectory(root))
      second <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => IO.unit))
      two <- store(leios).use(s => ok(s.scanEbPoints))
      marked <- during.get.map(_.contains(RocksLeiosStore.ImportMarker))
      inStore <- names(leios.toNioPath)
      left <- IO.blocking(java.nio.file.Files.exists(root))
    yield
      assertEquals((first, one), (Right(()), Vector(point(2, 2))))
      assertEquals((second, two), (Right(()), Vector.empty))
      assert(marked, "the directory is marked while the store is built")
      assert(!inStore.contains(RocksLeiosStore.ImportMarker))
      assert(!left, "the import's directory is gone")
  }

  dirs.test(
    "a publication that fails keeps both stores, and the next import does not remove them"
  ) { dir =>
    val leios = dir / "leios"
    val root = RocksLeiosStore.importRoot(leios.toNioPath)
    val stage = RocksLeiosStore.importStage(leios.toNioPath)
    val aside = (dir / "aside").toNioPath
    for
      _ <- store(leios).use(s => ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, txsOf(1))))
      locks <- LeiosStoreLocks.make[IO]
      // the new store is gone when it is to take the old one's place
      failed <- attempt(
        RocksLeiosStore
          .staging[IO, Unit](leios, locks)(_ => IO.unit)
          .use(staged => IO.blocking(java.nio.file.Files.move(stage, aside)) *> staged.publish)
      )
      refused <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => IO.unit))
      kept <- store(Path.fromNioPath(root.resolve("previous"))).use(s => ok(s.scanEbPoints))
    yield
      assert(
        failed.left.exists { case LeiosStoreError.Io(_) => true; case _ => false },
        s"$failed"
      )
      assertEquals(refused, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(root))))
      assertEquals(kept, Vector(point(1, 1)))
  }

  dirs.test("a store of another version is not replaced, and nothing is staged for it") { dir =>
    val leios = dir / "leios"
    val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1))
    for
      _ <- store(leios).use_
      _ <- IO.blocking(rewriteFormat(leios, record))
      locks <- LeiosStoreLocks.make[IO]
      filled <- Ref.of[IO, Boolean](false)
      refused <- attempt(
        RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => filled.set(true))
      )
      staged <- filled.get
      reopened <- attemptOpen(leios)
    yield
      assertEquals(refused, Left(LeiosStoreError.UnknownFormat(record)))
      assert(!staged, "refused before the stage is filled")
      assertEquals(reopened, Left(LeiosStoreError.UnknownFormat(record)))
  }

  Vector(
    "version 1, whose bodies and transactions were by hash" -> LeiosStoreSuite.version1,
    "version 1 as it was before the immutable partition" -> LeiosStoreSuite.firstVersion1
  ).foreach { (which, families) =>
    dirs.test(s"a store of $which is refused by an open and by an import, and not changed") { dir =>
      val leios = dir / "leios"
      val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1))
      def contents = IO.blocking(
        scala.util.Using.resource(java.nio.file.Files.list(leios.toNioPath))(
          _.iterator.asScala
            .filterNot(_.getFileName.toString == "LOCK")
            .map(p => p.getFileName.toString -> Bytes.wrap(java.nio.file.Files.readAllBytes(p)))
            .toMap
        )
      )
      for
        _ <- IO.blocking(storeOf(leios, families, record))
        before <- contents
        opened <- attemptOpen(leios)
        locks <- LeiosStoreLocks.make[IO]
        filled <- Ref.of[IO, Boolean](false)
        replaced <- attempt(
          RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => filled.set(true))
        )
        staged <- filled.get
        after <- contents
      yield
        assertEquals(opened, Left(LeiosStoreError.UnknownFormat(record)))
        assertEquals(replaced, opened)
        assert(!staged, "refused before the stage is filled")
        assertEquals(after, before)
    }
  }

  dirs.test("a store of another version, or a foreign database, is not opened") { dir =>
    val other = dir / "other"
    val foreign = dir / "foreign"
    for
      _ <- store(other).use_
      _ <- IO.blocking(
        rewriteFormat(other, Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1)))
      )
      refused <- attemptOpen(other)
      _ <- IO.blocking(defaultFamilyOnly(foreign))
      alien <- attemptOpen(foreign)
    yield
      assertEquals(
        refused,
        Left(
          LeiosStoreError.UnknownFormat(Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1)))
        )
      )
      assert(alien.left.exists {
        case LeiosStoreError.ForeignDatabase(_) => true
        case _                                  => false
      })
  }

  test("a body whose hash is not 32 bytes is refused before it reaches a store") {
    val short = LeiosTxHash.fromBytes(Bytes(Vector.fill(31)(1.toByte)))
    assertEquals(
      LeiosEb.from(NonEmptyVector.of(entry(tx(0)), short -> word32(5))),
      Left(LeiosEb.Error.BadEntry(1))
    )
  }

  dirs.test(
    "a read sees the store at one moment: a write between two reads of a view is not seen"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(1, 1), body(3), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
        seen <- s.viewing { v =>
          for
            before <- s.batchRetrieveTxsIn(v, point(1, 1), SortedSet(0, 1, 2))
            // a write of two offsets, which completes the closure, commits between the reads
            _ <- s.writeTxs(point(1, 1), SortedMap(1 -> tx(1), 2 -> tx(2)))
            after <- s.batchRetrieveTxsIn(v, point(1, 1), SortedSet(0, 1, 2))
            closure <- s.lookupEbClosureIn(v, point(1, 1))
            complete <- s.scanCompleteIn(v, slot(0))
          yield (before, after, closure, complete)
        }
        now <- s.batchRetrieveTxs(point(1, 1), SortedSet(0, 1, 2))
        closure <- s.lookupEbClosure(point(1, 1))
      yield
        val (before, after, inView, complete) = seen
        val unwritten = SortedMap(0 -> tx(0))
        assertEquals(before, unwritten)
        assertEquals(after, unwritten)
        assertEquals(inView, None)
        assertEquals(complete, Vector.empty)
        assertEquals(now, SortedMap.from(Vector(0, 1, 2).map(i => i -> tx(i))))
        assertEquals(closure.map(_.size), Some(3)))
    }
  }

  dirs.test("a first open into a pre-created empty directory makes the store there") { dir =>
    val leios = dir / "leios"
    for
      _ <- IO.blocking(java.nio.file.Files.createDirectories(leios.toNioPath))
      points <- store(leios).use(s =>
        ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty) *> s.scanEbPoints)
      )
    yield assertEquals(points, Vector(point(1, 1)))
  }

  /** An empty `disk/leios`, which `db/leios` links to: the link, and the directory. */
  private def linkedLeios(dir: Path): IO[(Path, Path)] = IO.blocking {
    val (leios, disk) = (dir / "db" / "leios", dir / "disk" / "leios")
    java.nio.file.Files.createDirectories((dir / "db").toNioPath)
    java.nio.file.Files.createDirectories(disk.toNioPath)
    java.nio.file.Files.createSymbolicLink(leios.toNioPath, disk.toNioPath)
    (leios, disk)
  }

  dirs.test("a store linked to an empty directory is made there, and the link stays") { dir =>
    for
      (leios, disk) <- linkedLeios(dir)
      _ <- store(leios).use(s =>
        ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty))
      )
      first <- store(disk).use(s => ok(s.scanEbPoints))
      locks <- LeiosStoreLocks.make[IO]
      // an import puts its store there too
      _ <- ok(
        RocksLeiosStore.replacing[IO, Unit](leios, locks)(s =>
          ok(s.writeEbBody(point(2, 2), body(1), Vector.empty, txsOf(1))).void
        )
      )
      second <- store(disk).use(s => ok(s.scanEbPoints))
      linked <- IO.blocking(java.nio.file.Files.isSymbolicLink(leios.toNioPath))
      left <- IO.blocking(listing((dir / "db").toNioPath))
    yield
      assertEquals((first, second), (Vector(point(1, 1)), Vector(point(2, 2))))
      assert(linked, "the link was replaced")
      assertEquals(left, Vector("leios", "leios.lock"))
  }

  dirs.test("a store linked to another disk opens though nothing can be made beside it there") {
    dir =>
      def writable(at: Path, yes: Boolean) = IO.blocking(at.toNioPath.toFile.setWritable(yes)).void
      for
        (leios, disk) <- linkedLeios(dir)
        _ <- store(disk).use(s =>
          ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty))
        )
        _ <- IO.blocking(
          java.nio.file.Files.delete(RocksLeiosStore.lockFile(disk.toNioPath))
        )
        points <- (writable(dir / "disk", false) *> store(leios).use(s => ok(s.scanEbPoints)))
          .guarantee(writable(dir / "disk", true))
      yield assertEquals(points, Vector(point(1, 1)))
  }

  dirs.test("a store linked to nothing is refused, and nothing is made where the link leads") {
    dir =>
      for
        (leios, disk) <- linkedLeios(dir)
        _ <- IO.blocking(java.nio.file.Files.delete(disk.toNioPath))
        refused <- attemptOpen(leios)
        locks <- LeiosStoreLocks.make[IO]
        replaced <- attempt(RocksLeiosStore.replacing[IO, Unit](leios, locks)(_ => IO.unit))
        left <- IO.blocking(listing((dir / "disk").toNioPath))
      yield
        Vector(refused, replaced).foreach {
          case Left(LeiosStoreError.Io(_: java.nio.file.NoSuchFileException)) => ()
          case other => fail(s"expected the missing directory to be refused, got $other")
        }
        assertEquals(left, Vector.empty)
  }

  dirs.test("a linked store's import cut short as it published is refused by the next open") {
    dir =>
      val leios = dir / "leios"
      val disk = dir / "disk"
      val root = RocksLeiosStore.importRoot(disk.toNioPath)
      for
        _ <- store(disk).use(s =>
          ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty))
        )
        _ <- IO.blocking {
          java.nio.file.Files.createSymbolicLink(leios.toNioPath, disk.toNioPath)
          java.nio.file.Files.createDirectory(root)
          java.nio.file.Files.move(disk.toNioPath, root.resolve("previous"))
        }
        refused <- attemptOpen(leios)
        // and a store that someone moved to where an import of the link's name works
        beside = RocksLeiosStore.importRoot(leios.toNioPath)
        _ <- IO.blocking {
          java.nio.file.Files.move(root, beside)
          java.nio.file.Files.createDirectory(disk.toNioPath)
        }
        moved <- attemptOpen(leios)
      yield
        assertEquals(refused, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(root))))
        assertEquals(moved, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(beside))))
  }

  dirs.test("a first open whose rename cannot be made durable fails; the next syncs it first") {
    dir =>
      val leios = dir / "leios"
      val injected = new java.io.IOException("injected sync failure")
      for
        locks <- LeiosStoreLocks.make[IO]
        failed <- attempt(firstOpen(leios, locks, _ => IO.raiseError(injected)))
        published <- IO.blocking(java.nio.file.Files.exists(leios.toNioPath.resolve("CURRENT")))
        synced <- IO.ref(Vector.empty[java.nio.file.Path])
        again <- attempt(firstOpen(leios, locks, target => synced.update(_ :+ target)))
        syncs <- synced.get
      yield
        assertEquals(failed, Left(LeiosStoreError.Io(injected)))
        assert(published, "the rename was done; only its sync failed")
        assertEquals(again, Right(()))
        // the store found published is made durable before it is taken
        assertEquals(syncs, Vector(leios.toNioPath))
  }

  dirs.test("a first open makes missing ancestors durable, outermost first, then the store") {
    dir =>
      val leios = dir / "a" / "b" / "leios"
      for
        locks <- LeiosStoreLocks.make[IO]
        synced <- IO.ref(Vector.empty[java.nio.file.Path])
        opened <- attempt(firstOpen(leios, locks, target => synced.update(_ :+ target)))
        syncs <- synced.get
      yield
        assertEquals(opened, Right(()))
        // each made directory's entry in its parent, then the store's in its own
        assertEquals(
          syncs.map(_.toAbsolutePath),
          Vector(dir / "a", dir / "a" / "b", leios).map(_.toNioPath.toAbsolutePath)
        )
  }

  dirs.test("cancelling a first open that waits for the lock gives its permit back") { dir =>
    val leios = dir / "leios"
    for
      locks <- LeiosStoreLocks.make[IO]
      tried <- IO.deferred[java.nio.channels.FileChannel]
      // a holder in another process: every attempt finds the lock held
      fiber <- attempt(
        RocksLeiosStore
          .resourceWith[IO](leios, locks, channel => tried.complete(channel).as(None))
          .use_
      ).start
      channel <- tried.get
      _ <- fiber.cancel
      outcome <- fiber.join
      closed <- IO(!channel.isOpen)
      later <- attempt(RocksLeiosStore.resource[IO](leios, locks).use_)
    yield
      assert(outcome.isCanceled, outcome.toString)
      assert(closed, "the cancelled open closed its lock file")
      // the permit was given back: an open with the same instance takes it and the lock
      assertEquals(later, Right(()))
  }

  dirs.test("a store opens though its staging directory cannot be read") { dir =>
    val leios = dir / "leios"
    val root = RocksLeiosStore.stagingRoot(leios.toNioPath)
    for
      _ <- store(leios).use(s =>
        ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty))
      )
      _ <- IO.blocking {
        java.nio.file.Files.createDirectories(root)
        root.toFile.setReadable(false)
      }
      points <- store(leios)
        .use(s => ok(s.scanEbPoints))
        .guarantee(IO.blocking(root.toFile.setReadable(true)).void)
    yield assertEquals(points, Vector(point(1, 1)))
  }

  dirs.test("a first open interrupted before its store was published starts again") { dir =>
    val leios = dir / "leios"
    val root = RocksLeiosStore.stagingRoot(leios.toNioPath)
    for
      // what an interrupted first open leaves: its marked staging directory, nothing at `leios`;
      // and a directory there that is not one, which stays
      _ <- IO.blocking {
        val stage = root.resolve("0b5e3c1a-0000-4000-8000-000000000001")
        java.nio.file.Files.createDirectories(stage)
        java.nio.file.Files
          .write(stage.resolve(RocksLeiosStore.StagingMarker), Array.emptyByteArray)
        java.nio.file.Files.write(stage.resolve("CURRENT"), "MANIFEST-000001\n".getBytes)
        java.nio.file.Files.createDirectories(root.resolve("kept"))
      }
      points <- store(leios).use(s =>
        ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty) *> s.scanEbPoints)
      )
      left <- IO.blocking(listing(root))
      reopened <- store(leios).use(s => ok(s.scanEbPoints))
    yield
      assertEquals(points, Vector(point(1, 1)))
      assertEquals(left, Vector("kept"))
      assertEquals(reopened, points)
  }

  dirs.test("a first open leaves a database beside it alone") { dir =>
    val leios = dir / "leios"
    val beside = dir / "leios.init"
    for
      _ <- store(beside).use(s =>
        ok(s.writeEbBody(point(9, 9), body(1), Vector.empty, SortedMap.empty))
      )
      before <- IO.blocking(listing(beside.toNioPath))
      _ <- store(leios).use_
      after <- IO.blocking(listing(beside.toNioPath))
      kept <- store(beside).use(s => ok(s.scanEbPoints))
    yield
      assertEquals(after, before)
      assertEquals(kept, Vector(point(9, 9)))
  }

  dirs.test("two concurrent first opens both find one store, every time") { dir =>
    (0 until 25).toVector.traverse_ { i =>
      val leios = dir / s"leios-$i"
      for
        // the two opens share the process's one instance, as the node's opens do
        locks <- LeiosStoreLocks.make[IO]
        both <- (
          attempt(firstOpen(leios, locks, _ => IO.unit)),
          attempt(firstOpen(leios, locks, _ => IO.unit))
        ).parTupled
        points <- store(leios).use(s =>
          ok(s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty) *> s.scanEbPoints)
        )
        staged <- IO.blocking(
          java.nio.file.Files.exists(RocksLeiosStore.stagingRoot(leios.toNioPath))
        )
      yield
        assertEquals(both, (Right(()), Right(())))
        assertEquals(points, Vector(point(1, 1)))
        assert(!staged, "no staging directory is left")
    }
  }

  dirs.test(
    "a collection stops at the promoted slot, and an earlier view still reads what it took"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- Vector(point(1, 1), point(2, 2)).traverse_(
          s.writeEbBody(_, body(2), Vector.empty, whole)
        )
        seen <- s.viewing(v =>
          s.promoteToImmutable(slot(2), Vector.empty) *> s.garbageCollect *>
            (s.lookupEbClosureIn(v, point(1, 1)), s.scanCompleteIn(v, slot(0))).tupled
        )
        points <- s.scanEbPoints
        now <- s.lookupEbClosure(point(1, 1))
      yield
        assertEquals(seen._1.map(_.size), Some(2))
        assertEquals(seen._2, Vector(point(1, 1), point(2, 2)))
        assertEquals(points, Vector(point(2, 2)))
        assertEquals(now, None))
    }
  }

  dirs.test("a collection works in batches, between which a write is made") { dir =>
    val batch = RocksLeiosStore.GcBatch
    store(dir / "leios").use { s =>
      ok(for
        _ <- (0 until batch + 3).toVector.traverse_(i =>
          s.writeEbBody(EbPoint(slot(7), wide(i)), body(1), Vector.empty, SortedMap(0 -> tx(0)))
        )
        _ <- s.promoteToImmutable(slot(8), Vector.empty)
        first <- s.collectBatch
        _ <- s.writeEbBody(point(8, 1), body(1), Vector.empty, SortedMap.empty)
        between <- s.scanEbPoints
        second <- s.collectBatch
        third <- s.collectBatch
        last <- s.scanEbPoints
      yield
        assertEquals((first, second, third), (batch, 3, 0))
        assertEquals(between.size, 4)
        assertEquals(last, Vector(point(8, 1))))
    }
  }

  test("a body has no product mirror, whose fromProduct would skip the check of its hashes") {
    assert(compileErrors("summon[scala.deriving.Mirror.ProductOf[LeiosEb]]").nonEmpty)
  }

  dirs.test(
    "a directory that holds anything but a store, and a store with no format record, are refused"
  ) { dir =>
    val stray = dir / "stray"
    val unstamped = dir / "unstamped"
    for
      _ <- IO.blocking {
        java.nio.file.Files.createDirectories(stray.toNioPath)
        java.nio.file.Files.write(stray.toNioPath.resolve("notes"), "x".getBytes)
      }
      strayed <- attemptOpen(stray)
      _ <- store(unstamped).use_
      _ <- IO.blocking(deleteFormat(unstamped))
      missing <- attemptOpen(unstamped)
    yield
      assertEquals(strayed, Left(LeiosStoreError.ForeignDatabase(Vector.empty)))
      assertEquals(missing, Left(LeiosStoreError.FormatMissing))
  }

  private def txsOf(n: Int): SortedMap[Int, Bytes] =
    SortedMap.from((0 until n).map(o => o -> tx(o)))

  dirs.test("the immutable partition holds an endorser block whole at its point, and no other") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.writeEbBody(point(1, 1), body(2), Vector.empty, txsOf(2))
          before <- s.isImmutable(point(1, 1))
          _ <- s.promoteToImmutable(slot(2), Vector(point(1, 1)))
          after <- s.isImmutable(point(1, 1))
          elsewhere <- Vector(point(1, 2), point(3, 1)).traverse(s.isImmutable)
          // a body whose transactions the partition does not all hold, as only an import writes
          _ <- s.importEb(Immutable, point(0, 3), body(2), txsOf(1))
          partly <- s.isImmutable(point(0, 3))
          // as many transactions as the body lists, one of them at an offset it does not list
          _ <- s.importEb(Immutable, point(0, 4), body(2), SortedMap(0 -> tx(0), 2 -> tx(2)))
          astray <- s.isImmutable(point(0, 4))
          _ <- s.truncateImmutable(slot(1))
          cut <- s.isImmutable(point(1, 1))
        yield
          assertEquals((before, after), (false, true))
          assertEquals(elsewhere, Vector(false, false))
          assertEquals(partly, false)
          assertEquals(astray, false)
          assertEquals(cut, false))
      }
  }

  dirs.test("the mark that the chain was checked is kept across opens until it is removed") { dir =>
    val leios = dir / "leios"
    ok(
      for
        fresh <- store(leios).use(_.chainMark)
        _ <- store(leios).use(_.markChain(LeiosStore.ChainMark.Checked))
        kept <- store(leios).use(_.chainMark)
        _ <- store(leios).use(_.markChain(LeiosStore.ChainMark.Unchecked))
        removed <- store(leios).use(_.chainMark)
      yield assertEquals(
        Vector(fresh, kept, removed),
        Vector(
          LeiosStore.ChainMark.Unchecked,
          LeiosStore.ChainMark.Checked,
          LeiosStore.ChainMark.Unchecked
        )
      )
    )
  }

  dirs.test("an open refuses an import's directory that an import left without its marker") { dir =>
    val leios = dir / "leios"
    val root = RocksLeiosStore.importRoot(leios.toNioPath)
    val previous = root.resolve("previous")
    for
      _ <- store(leios).use(s => ok(s.writeEbBody(point(1, 1), body(2), Vector.empty, txsOf(2))))
      // an import interrupted while it put its store in place: the old one moved away, no marker
      _ <- IO.blocking {
        java.nio.file.Files.createDirectories(root)
        java.nio.file.Files.move(leios.toNioPath, previous)
      }
      refused <- attemptOpen(leios)
      made <- IO.blocking(java.nio.file.Files.exists(leios.toNioPath))
      // moved back, and the import's directory left empty or with its marker, the store opens
      _ <- IO.blocking(java.nio.file.Files.move(previous, leios.toNioPath))
      empty <- attemptOpen(leios)
      _ <- IO.blocking(
        java.nio.file.Files.write(root.resolve(RocksLeiosStore.ImportMarker), Array.emptyByteArray)
      )
      marked <- attemptOpen(leios)
      body <- store(leios).use(s => ok(s.lookupEbClosure(point(1, 1))))
    yield
      assertEquals(refused, Left(LeiosStoreError.StageOccupied(Path.fromNioPath(root))))
      assert(!made, "no store is made in place of the one moved away")
      assertEquals((empty, marked), (Right(()), Right(())))
      assertEquals(body.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
  }

  dirs.test("a read that began before the last transaction and a promotion overtook is whole") {
    dir =>
      val at = point(5, 1)
      store(dir / "leios")
        .use(s =>
          ok(
            s.writeEbBody(at, body(2), Vector.empty, txsOf(1)) *>
              s.viewingFrom(slot(0))(v =>
                s.writeTxs(at, txsOf(2)) *> s.promoteToImmutable(slot(6), Vector(at)) *>
                  s.garbageCollect *> s.lookupEbClosureIn(v, at)
              )
          )
        )
        .map(closure => assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1)))))
  }

  dirs.test("a write made during a promotion does not wait for it") { dir =>
    val (promoted, other) = (point(5, 1), point(5, 2))
    store(dir / "leios").use(s =>
      ok(
        for
          _ <- s.writeEbBody(promoted, body(2), Vector.empty, txsOf(2))
          held <- IO.deferred[BodyWriteReceipt]
          _ <- s.promoteToImmutableThen(slot(6), Vector(promoted))(
            s.writeEbBody(other, body(3), Vector.empty, txsOf(1)).flatMap(held.complete(_).void)
          )
          during <- held.get
          after <- s.writeEbBody(other, body(3), Vector.empty, txsOf(3))
          _ <- s.garbageCollect
          left <- (s.points(Volatile), s.points(Immutable)).tupled
        yield
          assertEquals((during, after), (present(0), BodyWriteReceipt.BodyUnavailable))
          assertEquals(left, (Vector.empty, Vector(promoted)))
      )
    )
  }

  dirs.test("the offsets of a body's write are its own, whatever a promotion does after it") {
    dir =>
      val (passed, open) = (point(5, 1), point(15, 2))
      def write(s: RocksLeiosStore[IO], at: EbPoint, txs: SortedMap[Int, Bytes])(
          between: IO[Unit]
      )(using Handle[IO, LeiosStoreError]) =
        s.writeThen(LeiosWrite.EbBodyOffsets(at, body(2), Vector.empty, txs))(between)
      store(dir / "leios").use(s =>
        ok(
          for
            before <- write(s, passed, txsOf(2))(s.promoteToImmutable(slot(6), Vector.empty))
            after <- write(s, passed, txsOf(2))(IO.unit)
            partial <- write(s, open, txsOf(1))(IO.unit)
            rest <- write(s, open, txsOf(2) - 0)(IO.unit)
            again <- write(s, open, SortedMap.empty)(IO.unit)
            stored <- s.stored(Volatile, open)
          yield
            assertEquals(before, SortedSet(0, 1), "the promotion came after the write")
            assertEquals(after, SortedSet.empty[Int], "the promotion came before it")
            assertEquals(partial, SortedSet(0))
            assertEquals((rest, again), (SortedSet(0, 1), SortedSet(0, 1)), "held already or given")
            assertEquals(stored, Some(body(2).encoded -> txsOf(2)))
        )
      )
  }

  dirs.test("a receipt is of the partition the point's reads go to once its write committed") {
    dir =>
      val (left, taken, cut) = (point(5, 1), point(5, 2), point(15, 3))
      def write(s: RocksLeiosStore[IO], at: EbPoint)(between: IO[Unit])(using
          Handle[IO, LeiosStoreError]
      ) = s.writeThen(LeiosWrite.EbBody(at, body(2), Vector.empty, txsOf(2)))(between)
      store(dir / "leios").use(s =>
        ok(
          for
            // a promotion passes the point between its write and its receipt, leaving it out, then
            // one that takes it along
            omitted <- write(s, left)(s.promoteToImmutable(slot(6), Vector.empty))
            volatile <- s.stored(Volatile, left)
            _ <- s.truncateImmutable(slot(0))
            promoted <- write(s, taken)(s.promoteToImmutable(slot(6), Vector(taken)))
            // and the same of transactions, whose point a promotion passed as it left it out
            _ <- s.writeEbBody(cut, body(2), Vector.empty, SortedMap.empty)
            txs <- s.writeThen(LeiosWrite.Txs(cut, txsOf(2)))(
              s.promoteToImmutable(slot(16), Vector.empty)
            )
            // a truncation takes the promoted copy away between the two
            _ <- s.garbageCollect
            truncated <- s.writeThen(LeiosWrite.Txs(taken, txsOf(2)))(s.truncateImmutable(slot(5)))
          yield
            assertEquals(omitted, BodyWriteReceipt.BodyUnavailable)
            assertEquals(volatile, Some(body(2).encoded -> txsOf(2)), "the write had landed")
            assertEquals(promoted, present(0, 1))
            assertEquals(txs, TxWriteReceipt.BodyUnavailable)
            assertEquals(truncated, TxWriteReceipt.BodyUnavailable)
        )
      )
  }

  dirs.test("no receipt is read between a truncation's deletion and the slot it goes back to") {
    dir =>
      // the volatile partition keeps the endorser block: it is held before the truncation in the
      // one partition and after it in the other, and in neither's reads in between
      val at = point(5, 1)
      // the store is opened under the control too: its writer runs where it was opened
      TestControl.executeEmbed(
        store(dir / "leios").use(s =>
          for
            _ <- ok(s.writeEbBody(at, body(2), Vector.empty, whole))
            _ <- ok(s.promoteToImmutable(slot(6), Vector(at)))
            writing <- IO.deferred[FiberIO[TxWriteReceipt]]
            // the clock moves only once nothing else can run: a receipt that can be read here is
            between = ok(s.writeTxs(at, whole)).start
              .flatTap(writing.complete)
              .flatMap(_.join.void.timeoutTo(1.second, IO.unit))
            _ <- ok(s.truncateImmutableThen(slot(5))(between, IO.unit))
            read <- writing.get.flatMap(_.joinWithNever)
          yield assertEquals(read, confirmed(0, 1)())
        )
      )
  }

  dirs.test("transactions whose write reads no receipt land while receipts are held back") { dir =>
    // the write of cardano-node 12.0.0 (`WriteTxs`, ouroboros-consensus ea09ca5b
    // `Storage/LeiosDB/Impl/SQLite.hs:276-279`)
    val (at, passed) = (point(15, 1), point(5, 2))
    store(dir / "leios").use(s =>
      ok(
        for
          _ <- s.writeEbBody(at, body(2), Vector.empty, SortedMap.empty)
          _ <- s.writeEbBody(passed, body(2), Vector.empty, SortedMap.empty)
          _ <- s.promoteToImmutable(slot(6), Vector.empty)
          landed <- IO.ref(false)
          // between a truncation's deletion and its end no receipt can be read
          _ <- s.truncateImmutableThen(slot(6))(
            ok(s.write(LeiosWrite.TxsLanded(at, txsOf(2)))).timeout(10.seconds) *> landed.set(true),
            IO.unit
          )
          // at a point promotion passed the write is done at once, and writes nothing
          _ <- s.write(LeiosWrite.TxsLanded(passed, txsOf(2)))
          during <- landed.get
          stored <- (s.stored(Volatile, at), s.stored(Volatile, passed)).tupled
        yield
          assert(during)
          // the rows are those of the write that reads a receipt
          assertEquals(
            stored,
            (
              Some(body(2).encoded -> txsOf(2)),
              Some(body(2).encoded -> SortedMap.empty[Int, Bytes])
            )
          )
      )
    )
  }

  dirs.test("a truncation canceled once its rows are deleted still moves the promoted slot") {
    dir =>
      // after the commit, cancellation must not leave the matching boundary update undone
      // (`sqlTruncateImmutable`, ouroboros-consensus ee9649b0
      // `Storage/LeiosDB/Impl/SQLite/Maintenance.hs:198-208`): the truncating fiber cancels itself
      // where the rows are deleted and the slot not yet moved
      val at = point(5, 1)
      store(dir / "leios").use(s =>
        for
          _ <- ok(s.writeEbBody(at, body(2), Vector.empty, whole))
          _ <- ok(s.promoteToImmutable(slot(6), Vector(at)))
          truncating <- ok(s.truncateImmutableThen(slot(5))(IO.canceled, IO.unit)).start
          outcome <- truncating.join
          // the immutable copy is gone, so the volatile partition answers only if the slot moved
          receipt <- ok(s.writeTxs(at, whole))
        yield
          assert(outcome.isCanceled, outcome.toString)
          assertEquals(receipt, confirmed(0, 1)())
      )
  }

  dirs.test("a dropped write confirms nothing at a point that a truncation then brings back") {
    dir =>
      val at = point(5, 1)
      store(dir / "leios").use(s =>
        for
          _ <- ok(s.writeEbBody(at, body(2), Vector.empty, SortedMap(0 -> tx(0))))
          // passed and left out: the volatile partition still has the body and one transaction
          _ <- ok(s.promoteToImmutable(slot(6), Vector.empty))
          receipt <- ok(s.writeThen(LeiosWrite.Txs(at, whole))(ok(s.truncateImmutable(slot(5)))))
        yield assertEquals(receipt, confirmed(0)())
      )
  }

  dirs.test("the copies of a promotion cut short are dropped at the next open, and made again") {
    dir =>
      val points = Vector(point(5, 1), point(6, 2))
      // at the copied slot, in the volatile partition only: which partition its receipt is read
      // from tells where the promoted slot is
      val aside = point(6, 3)
      object Cut extends RuntimeException with scala.util.control.NoStackTrace
      for
        (cut, copied, held, live) <- store(dir / "leios").use(s =>
          ok(
            for
              _ <- points.traverse_(s.writeEbBody(_, body(2), Vector.empty, txsOf(2)))
              _ <- s.writeEbBody(aside, body(2), Vector.empty, SortedMap.empty)
              cut <- s.promoteToImmutableThen(slot(7), points)(IO.raiseError(Cut)).attempt
              copied <- s.points(Immutable)
              // the promoted slot has not moved: a write there is still taken
              held <- s.writeEbBody(points(0), body(2), Vector.empty, SortedMap.empty)
              live <- s.writeTxs(aside, txsOf(2))
            yield (cut, copied, held, live)
          )
        )
        (reopened, left, closures) <- store(dir / "leios").use(s =>
          ok(
            (
              // the open takes the slot after the newest copy
              s.writeTxs(aside, txsOf(2)),
              s.truncateImmutable(slot(5)) *> s.points(Immutable),
              s.promoteToImmutable(slot(7), points) *> s.garbageCollect *>
                points.traverse(s.lookupEbClosure(_).map(_.isDefined))
            ).tupled
          )
        )
      yield
        assertEquals((cut, copied, held), (Left(Cut), points, present(0, 1)))
        assertEquals(live, confirmed(0, 1)(), "the volatile partition is still read at slot 6")
        assertEquals(reopened, TxWriteReceipt.BodyUnavailable, "the immutable one, once reopened")
        assertEquals((left, closures), (Vector.empty, Vector(true, true)))
  }

  dirs.test("a promotion copies each point named, once, and leaves one already there as it is") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- Vector(20L, 21L, 30L).traverse_(n =>
            s.writeEbBody(point(n, 1), body(2), Vector.empty, whole)
          )
          _ <- s.promoteToImmutable(slot(21), Vector(point(20, 1), point(20, 1)))
          once <- s.points(Immutable)
          _ <- s.garbageCollect
          // the volatile partition holds nothing of the one named again
          _ <- s.promoteToImmutable(slot(31), Vector(point(20, 1), point(30, 1)))
          again <- s.points(Immutable)
          held <- again.traverse(s.stored(Immutable, _))
        yield
          assertEquals(once, Vector(point(20, 1)))
          assertEquals(again, Vector(point(20, 1), point(30, 1)))
          assertEquals(held, Vector.fill(2)(Some(body(2).encoded -> whole))))
      }
  }

  dirs.test(
    "a promotion with incomplete endorser blocks names each and changes nothing, the slot included"
  ) { dir =>
    store(dir / "leios").use { s =>
      for
        // 1 whole, 2 half written, 3 its body alone, 4 unknown; 5 whole at another point only
        _ <- ok(
          Vector(point(5, 1), point(9, 5)).traverse_(
            s.writeEbBody(_, body(2), Vector.empty, whole)
          ) *> s.writeEbBody(point(6, 2), body(2), Vector.empty, whole.take(1)) *>
            s.writeEbBody(point(7, 3), body(2), Vector.empty, SortedMap.empty)
        )
        lacking = NonEmptyVector.of(point(6, 2), point(7, 3), point(8, 4), point(8, 5))
        refused <- attempt(
          s.promoteToImmutable(slot(100), (point(5, 1) +: lacking.toVector) :+ point(6, 2))
        )
        immutable <- ok(s.points(Immutable))
        // the promoted slot did not move: a write at an older point lands
        late <- ok(s.writeEbBody(point(6, 2), body(2), Vector.empty, whole))
        _ <- ok(s.promoteToImmutable(slot(100), Vector(point(5, 1), point(6, 2))))
        _ <- ok(s.garbageCollect)
        kept <- ok(Vector(point(5, 1), point(6, 2)).traverse(s.stored(Immutable, _)))
      yield
        assertEquals(refused, Left(LeiosStoreError.IncompleteClosures(lacking)))
        assertEquals(immutable, Vector.empty)
        assertEquals(late, present(0, 1))
        assertEquals(kept, Vector.fill(2)(Some(body(2).encoded -> whole)))
    }
  }

  dirs.test("a store of this version's record and other families is refused as another database") {
    dir =>
      val other = dir / "other"
      for
        _ <- IO.blocking(storeOf(other, LeiosStoreSuite.version1, LeiosStoreLayout.FormatRecord))
        refused <- attemptOpen(other)
      yield assertEquals(
        refused.left.map {
          case LeiosStoreError.ForeignDatabase(found) =>
            found.map(f => new String(f.toArray, java.nio.charset.StandardCharsets.US_ASCII))
          case other => Vector(other.message)
        },
        Left("default" +: LeiosStoreSuite.version1)
      )
  }

  private def attemptOpen(dir: Path): IO[Either[LeiosStoreError, Unit]] =
    LeiosStoreLocks
      .make[IO]
      .flatMap(locks => attempt(RocksLeiosStore.resource[IO](dir, locks).use_))

  /** `s` with its writer busy until the `IO` given back is run: it holds a write of a body at `at`,
    * committed and not yet confirmed.
    */
  private def busy(s: RocksLeiosStore[IO], at: EbPoint): IO[IO[Unit]] =
    for
      (taken, open) <- (IO.deferred[Unit], IO.deferred[Unit]).tupled
      _ <- IO.uncancelable(poll =>
        ok(
          s.submitThen(LeiosWrite.EbBody(at, body(1), Vector.empty, SortedMap.empty), poll)(
            taken.complete(()) *> open.get
          )
        )
      )
      _ <- taken.get
    yield open.complete(()).void

  private def submitted[R](s: LeiosStore[IO], write: LeiosWrite[R]): IO[LeiosPromise[IO, R]] =
    IO.uncancelable(poll => ok(s.submit(write, poll)))

  dirs.test("a receipt waits for the blob commit") { dir =>
    // `testReceiptCommitBarrier`, ouroboros-consensus ee9649b0
    // `ouroboros-consensus/test/leios-storage-test/Test/Ouroboros/Storage/LeiosDB.hs`: the writer
    // has taken the write whose receipt is waited for, and cannot end it. There a second SQLite
    // connection's lock keeps its transaction from committing; here it is held once it has
    // committed, before the receipt is read
    val at = point(5, 1)
    TestControl.executeEmbed(
      store(dir / "leios").use(s =>
        for
          _ <- ok(s.writeEbBody(at, body(1), Vector.empty, SortedMap.empty))
          (taken, open) <- (IO.deferred[Unit], IO.deferred[Unit]).tupled
          promise <- IO.uncancelable(poll =>
            ok(
              s.submitThen(LeiosWrite.Txs(at, txsOf(1)), poll)(taken.complete(()) *> open.get)
            )
          )
          _ <- taken.get
          pending <- ok(promise.await).map(_.some).timeoutTo(1.second, IO.none)
          _ <- open.complete(())
          receipt <- ok(promise.await)
          held <- ok(s.stored(Volatile, at))
        yield
          assertEquals(pending, None)
          assertEquals(receipt, confirmed(0)())
          assertEquals(held, Some(body(1).encoded -> txsOf(1)))
      )
    )
  }

  dirs.test("a store released raises the failure of a write it had accepted, and is closed") {
    dir =>
      object Broken extends RuntimeException with scala.util.control.NoStackTrace
      val at = point(5, 1)
      TestControl.executeEmbed(
        LeiosStoreLocks
          .resource[IO]
          .use(locks =>
            for
              released <- attempt(
                RocksLeiosStore
                  .resource[IO](dir / "leios", locks)
                  .allocated
                  .flatMap((s, release) =>
                    for
                      open <- IO.deferred[Unit]
                      _ <- IO.uncancelable(poll =>
                        s.submitThen(
                          LeiosWrite.EbBody(at, body(1), Vector.empty, txsOf(1)),
                          poll
                        )(open.get *> IO.raiseError(Broken))
                      )
                      releasing <- release.start
                      // it waits for the write once nothing else can run
                      pending <- releasing.join.map(_.some).timeoutTo(1.second, IO.none)
                      _ = assertEquals(pending, None)
                      _ <- open.complete(())
                      _ <- releasing.joinWithNever
                    yield ()
                  )
              )
              // its lock is given back, and what was committed is there
              held <- attempt(
                RocksLeiosStore.resource[IO](dir / "leios", locks).use(_.stored(Volatile, at))
              )
            yield
              assertEquals(released, Left(LeiosStoreError.Io(Broken)))
              assertEquals(held, Right(Some(body(1).encoded -> txsOf(1))))
          )
      )
  }

  dirs.test("the chain's mark is made once every write accepted before it has landed") { dir =>
    val at = point(5, 1)
    TestControl.executeEmbed(
      store(dir / "leios").use(s =>
        for
          open <- busy(s, point(5, 2))
          _ <- submitted(s, LeiosWrite.EbBody(at, body(1), Vector.empty, txsOf(1)))
          marking <- ok(s.markChain(LeiosStore.ChainMark.Checked)).start
          pending <- marking.join.map(_.some).timeoutTo(1.second, IO.none)
          before <- ok(s.chainMark)
          _ <- open *> marking.joinWithNever
          after <- ok((s.chainMark, s.stored(Volatile, at)).tupled)
        yield
          assertEquals(pending, None)
          assertEquals(before, LeiosStore.ChainMark.Unchecked)
          assertEquals(after, (LeiosStore.ChainMark.Checked, Some(body(1).encoded -> txsOf(1))))
      )
    )
  }

  dirs.test("a store released with writes in its queue has them all, made in their order") { dir =>
    // bodies and then their transactions, which a write made before its body would drop: as many as
    // the queue holds, none of them waited for, behind a write that lasts into the release
    val points = Vector.tabulate(LeiosWriter.Depth / 2)(i => point(10L + i, i))
    val writes: Vector[LeiosWrite[?]] =
      points.map(LeiosWrite.EbBody(_, body(2), Vector.empty, SortedMap.empty)) ++
        points.map(LeiosWrite.Txs(_, txsOf(2)))
    for
      (s, release) <- store(dir / "leios").allocated
      open <- busy(s, point(5, 2))
      promises <- writes.traverse(w => submitted(s, w).map(p => attempt(p.await).map(_.isRight)))
      _ <- release.both(open)
      landed <- promises.sequence
      after <- attempt(s.writeEbBody(point(90, 1), body(1), Vector.empty, SortedMap.empty))
      held <- store(dir / "leios").use(again =>
        ok(points.traverse(again.stored(Volatile, _)).product(again.scanEbPoints))
      )
    yield
      assertEquals(landed, writes.map(_ => true))
      assertEquals(after, Left(LeiosStoreError.Closed))
      assertEquals(held._1, points.map(_ => Some(body(2).encoded -> txsOf(2))))
      assertEquals(held._2, point(5, 2) +: points)
  }

  dirs.test("the writes queued behind a job of a collection run before its next one") { dir =>
    // three jobs' worth of rows to collect; the first is queued before a write, the others after
    val old = Vector.tabulate(2 * RocksLeiosStore.GcBatch + 1)(i => point(1L + i, i))
    val late = point(100, 1)
    TestControl.executeEmbed(
      store(dir / "leios").use(s =>
        for
          _ <- ok(old.traverse_(s.writeEbBody(_, body(1), Vector.empty, txsOf(1))))
          open <- busy(s, point(200, 2))
          collecting <- ok(s.garbageCollect).start
          // its first job is in the queue once nothing else can run
          pending <- collecting.join.map(_.some).timeoutTo(1.second, IO.none)
          left <- IO.deferred[Int]
          write <- IO.uncancelable(poll =>
            ok(
              s.submitThen(LeiosWrite.EbBody(late, body(1), Vector.empty, txsOf(1)), poll)(
                ok(s.points(Volatile)).flatMap(p => left.complete(p.count(old.contains))).void
              )
            )
          )
          // the slot a job deletes below is the one of its turn, and a promotion does not wait for
          // the writer
          _ <- ok(s.promoteToImmutable(slot(100), Vector.empty))
          before <- ok(s.points(Volatile))
          _ <- open
          receipt <- ok(write.await)
          during <- left.get
          _ <- collecting.joinWithNever
          after <- ok(s.points(Volatile))
        yield
          assertEquals(pending, None)
          assertEquals(before, old :+ point(200, 2))
          assertEquals(receipt, present(0))
          assertEquals(during, old.size - RocksLeiosStore.GcBatch)
          assertEquals(after, Vector(late, point(200, 2)))
      )
    )
  }

  dirs.test("a flush ends once every write accepted before it has landed") { dir =>
    val at = point(5, 1)
    TestControl.executeEmbed(
      store(dir / "leios").use(s =>
        for
          open <- busy(s, point(5, 2))
          _ <- submitted(s, LeiosWrite.EbBody(at, body(1), Vector.empty, txsOf(1)))
          flushing <- ok(s.flush).start
          pending <- flushing.join.map(_.some).timeoutTo(1.second, IO.none)
          _ <- open *> flushing.joinWithNever
          held <- ok(s.stored(Volatile, at))
        yield
          assertEquals(pending, None)
          assertEquals(held, Some(body(1).encoded -> txsOf(1)))
      )
    )
  }

  dirs.test("the release gives the writer's failure, however the use ended, or raises it") { dir =>
    object Broken extends RuntimeException with scala.util.control.NoStackTrace
    object Ended extends RuntimeException with scala.util.control.NoStackTrace
    val cause = LeiosStoreError.Io(Broken)
    val at = point(5, 1)
    // what the release gave or raised, or nothing where the use was canceled. The error is caught in the
    // fiber, after the release: one that ended the fiber could be reported as nobody's
    def released(
        name: String,
        failed: Option[LeiosStoreError => IO[Unit]],
        end: IO[Unit]
    ): IO[Option[Either[Throwable, Either[LeiosStoreError, Unit]]]] =
      LeiosStoreLocks
        .resource[IO]
        .use(locks =>
          attempt(
            RocksLeiosStore
              .resource[IO](dir / name, locks, failed)
              .use(s =>
                attempt(
                  s.writeThen(LeiosWrite.EbBody(at, body(1), Vector.empty, txsOf(1)))(
                    IO.raiseError(Broken)
                  )
                ) *> s.writerFailure *> end
              )
          )
        )
        .attempt
        .start
        .flatMap(_.join)
        .flatMap(_.fold(IO.none, IO.raiseError, _.map(Some(_))))
    val ends = Vector(IO.unit, IO.raiseError(Ended), IO.canceled)
    for
      told <- Ref.of[IO, Vector[LeiosStoreError]](Vector.empty)
      outcomes <- ends.zipWithIndex.traverse((end, i) =>
        released(s"given-$i", Some(e => told.update(_ :+ e)), end)
      )
      failures <- told.get
      raised <- released("raised", None, IO.unit)
    yield
      assertEquals(outcomes, Vector(Some(Right(Right(()))), Some(Left(Ended)), None))
      assertEquals(failures, Vector.fill(3)(cause))
      assertEquals(raised, Some(Right(Left(cause))))
  }

  dirs.test("a write that fails stops the store's writes and not its reads") { dir =>
    object Broken extends RuntimeException with scala.util.control.NoStackTrace
    val at = point(5, 1)
    val stopped = Left(LeiosStoreError.WriterStopped(LeiosStoreError.Io(Broken)))
    store(dir / "leios", Some(_ => IO.unit)).use(s =>
      for
        failed <- attempt(
          s.writeThen(LeiosWrite.EbBody(at, body(1), Vector.empty, txsOf(1)))(IO.raiseError(Broken))
        )
        failure <- s.writerFailure
        later <- (
          attempt(s.writeTxs(at, txsOf(1))).map(_.void),
          attempt(s.trySubmit(LeiosWrite.Txs(at, txsOf(1)))).map(_.void),
          attempt(s.garbageCollect),
          attempt(s.flush)
        ).mapN(Vector(_, _, _, _))
        held <- ok(s.lookupEbBody(at))
        // the node takes the mark away as it stops, a failed writer or not
        mark <- ok(s.markChain(LeiosStore.ChainMark.Checked) *> s.chainMark)
      yield
        assertEquals(mark, LeiosStore.ChainMark.Checked)
        assertEquals(failed, Left(LeiosStoreError.Io(Broken)))
        assertEquals(failure, LeiosStoreError.Io(Broken))
        assertEquals(later, Vector.fill(4)(stopped))
        assertEquals(held, Some(body(1).encoded))
    )
  }

object LeiosStoreSuite:
  def slot(n: Long): Word64 =
    Word64.from(BigInt(n)).fold(e => throw new AssertionError(e.toString), identity)
  def word32(n: Long): Word32 =
    Word32.from(BigInt(n)).fold(e => throw new AssertionError(e.toString), identity)

  def hash(i: Int): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)((i + 1).toByte)))
  def point(s: Long, h: Int): EbPoint = EbPoint(slot(s), hash(h))

  /** Transaction `i`: CBOR-like bytes, of a size that varies. */
  def tx(i: Int): Bytes = Bytes(0x84.toByte +: Vector.tabulate(10 + i)(j => (i * 7 + j + 1).toByte))

  def entry(t: Bytes): (LeiosTxHash, Word32) = LeiosEb.hashTx(t) -> word32(t.size.toLong)

  /** The points a partition of the store holds, by slot. */
  def pointsIn(s: RocksLeiosStore[IO], within: RocksLeiosStore.Partition): IO[Vector[EbPoint]] =
    ok(s.points(within))

  /** Promote the endorser block at `at`, the store's newest, and collect its volatile row, so that
    * the immutable partition alone holds it.
    */
  def promotedAlone(s: RocksLeiosStore[IO], at: EbPoint): IO[Unit] =
    ok(s.promoteToImmutable(Word64.clamped(at.slot.toBigInt + 1), Vector(at)) *> s.garbageCollect)

  /** A body of transactions `0` to `n - 1`. */
  def body(n: Int): LeiosEb =
    eb(NonEmptyVector.fromVectorUnsafe(Vector.tabulate(n)(i => entry(tx(i)))))

  /** The receipt of a body's write at a point that then holds the transactions at `held`. */
  def present(held: Int*): BodyWriteReceipt = BodyWriteReceipt.BodyPresent(SortedSet(held*))

  /** The receipt of a write of transactions at a point whose body is there. */
  def confirmed(held: Int*)(wrongSize: Int*): TxWriteReceipt =
    TxWriteReceipt.BodyPresent(SortedSet(held*), SortedSet(wrongSize*))

  def eb(transactions: NonEmptyVector[(LeiosTxHash, Word32)]): LeiosEb =
    LeiosEb.from(transactions).fold(e => throw new AssertionError(e.toString), identity)

  def attempt[A](body: Handle[IO, LeiosStoreError] ?=> IO[A]): IO[Either[LeiosStoreError, A]] =
    Handle
      .allow[LeiosStoreError](body.map(_.asRight[LeiosStoreError]))
      .rescue(e => IO.pure(e.asLeft[A]))

  def ok[A](body: Handle[IO, LeiosStoreError] ?=> IO[A]): IO[A] =
    attempt(body).flatMap(_.fold(e => IO.raiseError(new AssertionError(e.toString)), IO.pure))

  def allowing[A](body: Handle[IO, LeiosStoreError] ?=> Resource[IO, A]): Resource[IO, A] =
    Resource.make(ok(body.allocated))(_._2).map(_._1)

  /** Replace the store's format record, as a store of another version would hold it. */
  def rewriteFormat(dir: Path, record: Bytes): Unit =
    val names =
      scala.util.Using.resource(new Options())(o => RocksDB.listColumnFamilies(o, dir.toString))
    scala.util.Using.resource(new DBOptions()) { options =>
      val handles = new java.util.ArrayList[ColumnFamilyHandle]()
      val db = RocksDB.open(
        options,
        dir.toString,
        names.asScala.map(n => new ColumnFamilyDescriptor(n)).asJava,
        handles
      )
      val meta = handles.asScala
        .find(h => new String(h.getName) == "meta")
        .getOrElse(throw new AssertionError("meta"))
      db.put(meta, "format".getBytes, record.toArray)
      handles.asScala.foreach(_.close())
      db.close()
    }

  /** A first open of `dir` that opens nothing, its parent directory synced with `sync`. */
  def firstOpen(dir: Path, locks: LeiosStoreLocks[IO], sync: java.nio.file.Path => IO[Unit])(using
      Handle[IO, LeiosStoreError]
  ): IO[Unit] =
    firstOpenWith(dir, locks, sync, channel => IO.blocking(Option(channel.tryLock())))

  /** [[firstOpen]], attempting the lock with `attemptLock`. */
  def firstOpenWith(
      dir: Path,
      locks: LeiosStoreLocks[IO],
      sync: java.nio.file.Path => IO[Unit],
      attemptLock: java.nio.channels.FileChannel => IO[Option[java.nio.channels.FileLock]]
  )(using Handle[IO, LeiosStoreError]): IO[Unit] =
    IO.uncancelable(poll =>
      RocksLeiosStore.firstOpen[IO, Unit](dir, locks, sync, attemptLock, poll)(_ => IO.unit)
    )

  /** Hash `i` of many: distinct for every `i` below 2^31. */
  def wide(i: Int): EbHash =
    EbHash.fromBytes(
      Bytes(Vector.fill(28)(7.toByte) ++ Vector.tabulate(4)(b => (i >>> (8 * (3 - b))).toByte))
    )

  /** The names in `dir`, sorted. */
  def listing(dir: java.nio.file.Path): Vector[String] =
    scala.util.Using.resource(java.nio.file.Files.list(dir))(
      _.iterator.asScala.map(_.getFileName.toString).toVector.sorted
    )

  /** Remove the store's format record, as a store stamped by nothing would lack it. */
  def deleteFormat(dir: Path): Unit =
    val names =
      scala.util.Using.resource(new Options())(o => RocksDB.listColumnFamilies(o, dir.toString))
    scala.util.Using.resource(new DBOptions()) { options =>
      val handles = new java.util.ArrayList[ColumnFamilyHandle]()
      val db = RocksDB.open(
        options,
        dir.toString,
        names.asScala.map(n => new ColumnFamilyDescriptor(n)).asJava,
        handles
      )
      val meta = handles.asScala
        .find(h => new String(h.getName) == "meta")
        .getOrElse(throw new AssertionError("meta"))
      db.delete(meta, "format".getBytes)
      handles.asScala.foreach(_.close())
      db.close()
    }

  /** The column families of version 1 of the store's layout, after the default one. */
  val version1: Vector[String] = Vector(
    "meta",
    "vol.ebs",
    "vol.ebBodies",
    "vol.ebClosures",
    "vol.txs",
    "vol.complete",
    "imm.ebs",
    "imm.ebBodies",
    "imm.ebClosures",
    "imm.txs"
  )

  /** Those of version 1 before it had an immutable partition. */
  val firstVersion1: Vector[String] = Vector("meta", "points", "bodies", "txs", "complete")

  /** A database of these column families, `meta` the first of them, with this format record. */
  def storeOf(dir: Path, families: Vector[String], record: Bytes): Unit =
    java.nio.file.Files.createDirectories(dir.toNioPath)
    val names = "default" +: families
    scala.util.Using.resource(
      new DBOptions().setCreateIfMissing(true).setCreateMissingColumnFamilies(true)
    ) { options =>
      val handles = new java.util.ArrayList[ColumnFamilyHandle]()
      val db = RocksDB.open(
        options,
        dir.toString,
        names.map(n => new ColumnFamilyDescriptor(n.getBytes)).asJava,
        handles
      )
      db.put(handles.get(1), "format".getBytes, record.toArray)
      handles.asScala.foreach(_.close())
      db.close()
    }

  /** A RocksDB database of the default column family only. */
  def defaultFamilyOnly(dir: Path): Unit =
    scala.util.Using.resource(new Options().setCreateIfMissing(true)) { o =>
      val db = RocksDB.open(o, dir.toString)
      db.put("k".getBytes, "v".getBytes)
      db.close()
    }
