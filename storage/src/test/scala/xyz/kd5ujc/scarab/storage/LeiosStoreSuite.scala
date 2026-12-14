// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.mtl.Handle
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import munit.CatsEffectSuite
import org.rocksdb.{ColumnFamilyDescriptor, ColumnFamilyHandle, DBOptions, Options, RocksDB}
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{DecodeField, LedgerDecodeError}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetch, LeiosTxHash, TxLocation}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}

/** The Leios store against the reference's LeiosDB behaviour (ouroboros-consensus 2416493b
  * `Storage/LeiosDB/Impl/SQLite/Insert.hs`, `Read.hs`, `Maintenance.hs`): completion, the
  * transactions a write drops, local fills, collection, promotion, reopening, and the format
  * record.
  */
class LeiosStoreSuite extends CatsEffectSuite:
  import LeiosStoreSuite.*

  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** The store as stored, without what an open resumes, as the import opens it. */
  private def verbatim(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.verbatim[IO](dir, locks)))

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  dirs.test("a body records its point, once, and points scan by slot") { dir =>
    store(dir / "leios").use { s =>
      ok(for
        first <- s.writeEbBody(point(20, 1), body(1), Vector.empty, SortedMap.empty)
        stored <- s.stored(hash(1))
        again <- s.writeEbBody(point(20, 1), body(1), Vector.empty, SortedMap.empty)
        same <- s.stored(hash(1))
        _ <- s.writeEbBody(point(10, 2), body(1), Vector.empty, SortedMap.empty)
        points <- s.scanEbPoints
      yield
        assertEquals(first, SortedSet.empty[Int])
        assertEquals(
          stored.volatile,
          Held(
            Vector((slot(20), body(1).encodedSize, EbStatus.Volatile)),
            Some(body(1).encoded),
            None
          )
        )
        assertEquals(again, SortedSet.empty[Int])
        assertEquals(same, stored)
        assertEquals(points, Vector(point(10, 2), point(20, 1))))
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
          _ <- s.announced(point(10, 1), indefinite.size.toLong)
          _ <- s.writeEbBody(point(10, 1), decoded, Vector.empty, SortedMap.empty)
          stored <- s.lookupEbBody(point(10, 1))
        yield assertEquals(stored, Some(indefinite)))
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
      attempt(s.writeEbBody(short, body(1), Vector.empty, SortedMap.empty))
        .map(r => assertEquals(r, Left(LeiosStoreError.HashLength(2))))
    }
  }

  dirs.test("a closure is whole once each of its transactions is written, over any writes") { dir =>
    val eb = body(3)
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(10, 1), eb, Vector.empty, SortedMap.empty)
        stored <- s.lookupEbBody(point(10, 1))
        before <- s.lookupEbClosure(point(10, 1))
        _ <- s.writeTxs(point(10, 1), SortedMap(0 -> tx(0), 2 -> tx(2)))
        middle <- s.batchRetrieveTxs(point(10, 1), SortedSet(2, 1, 7, -1))
        partly <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
        _ <- s.writeTxs(point(10, 1), SortedMap(1 -> tx(1)))
        after <- s.lookupEbClosure(point(10, 1))
        // written again: the same bytes
        _ <- s.writeTxs(point(10, 1), SortedMap(1 -> tx(1)))
        whole <- s.batchRetrieveTxs(point(10, 1), SortedSet(0, 1, 2))
        complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(10))
        later <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(11))
      yield
        assertEquals(stored, Some(eb.encoded))
        assertEquals(before, None)
        // an offset not written, beyond the body or negative is absent
        assertEquals(middle, SortedMap(2 -> tx(2)))
        assertEquals(partly, Vector.empty)
        assertEquals(after, Some(Vector(0, 1, 2).map(i => LeiosEb.hashTx(tx(i)) -> tx(i))))
        assertEquals(whole, SortedMap(0 -> tx(0), 1 -> tx(1), 2 -> tx(2)))
        assertEquals(complete, Vector(point(10, 1)))
        assertEquals(later, Vector.empty))
    }
  }

  dirs.test(
    "a write drops what is not in the body, of the wrong size, or at a point with no body"
  ) { dir =>
    val eb = body(2)
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.announced(point(1, 1), 1)
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
        none <- s.stored(hash(1))
        _ <- s.writeEbBody(point(1, 1), eb, Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(
          point(1, 1),
          SortedMap(-1 -> tx(0), 0 -> tx(0).take(3), 1 -> tx(1), 2 -> tx(2))
        )
        // the hash's body is held, but not at this point
        _ <- s.writeTxs(point(9, 1), SortedMap(0 -> tx(0)))
        held <- s.stored(hash(1))
      yield
        assertEquals(none.volatile.closure, None)
        assertEquals(held.volatile.closure, Some(SortedMap(1 -> tx(1)))))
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
          assertEquals(filled, SortedSet(0))
          assertEquals(complete, Vector(point(1, 1), point(2, 2))))
      }
  }

  dirs.test(
    "a body held at another point is written at its own too, and says what it holds there"
  ) { dir =>
    val eb = body(2)
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(1, 1), eb, Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
        unseen <- (
          s.lookupEbBody(point(9, 1)),
          s.batchRetrieveTxs(point(9, 1), SortedSet(0))
        ).tupled
        novel <- s.writeEbBody(point(9, 1), eb, Vector.empty, SortedMap.empty)
        seen <- (
          s.lookupEbBody(point(9, 1)),
          s.batchRetrieveTxs(point(9, 1), SortedSet(0, 1))
        ).tupled
        // the rest given with the body: what the point holds is what was held and what was given
        whole <- s.writeEbBody(point(9, 1), eb, Vector.empty, SortedMap(1 -> tx(1)))
        complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      yield
        // a peer is answered only at a point the volatile partition holds
        assertEquals(unseen, (None, SortedMap.empty[Int, Bytes]))
        assertEquals(novel, SortedSet(0))
        assertEquals(seen, (Some(eb.encoded), SortedMap(0 -> tx(0))))
        assertEquals(whole, SortedSet(0, 1))
        assertEquals(complete, Vector(point(1, 1), point(9, 1))))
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
          stored <- s.stored(hash(2))
        yield
          assertEquals(held, SortedSet(0, 2))
          assertEquals(stored.volatile.closure, Some(SortedMap(0 -> tx(0), 2 -> tx(2)))))
      }
  }

  dirs.test("local fills copy a transaction another endorser block holds, if its hash matches") {
    dir =>
      val source = body(2)
      // the target lists tx 1 of the source at its offset 0, then a transaction of its own
      val target = eb(NonEmptyVector.of(entry(tx(1)), entry(tx(7))))
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.announced(point(1, 1), 1)
          _ <- s.writeEbBody(point(1, 1), source, Vector.empty, SortedMap.empty)
          _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0), 1 -> tx(1)))
          _ <- s.announced(point(2, 2), 1)
          // tx 0 of the source is not the one listed at 1, and the body has no offset 5
          written <- s.writeEbBody(
            point(2, 2),
            target,
            Vector(
              LocalFill(1, TxLocation(point(1, 1), 0)),
              LocalFill(0, TxLocation(point(1, 1), 1)),
              LocalFill(5, TxLocation(point(1, 1), 1))
            ),
            SortedMap.empty
          )
          held <- s.batchRetrieveTxs(point(2, 2), SortedSet(0, 1))
          _ <- s.writeTxs(point(2, 2), SortedMap(1 -> tx(7)))
          completed <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(2))
        yield
          assertEquals(written, SortedSet(0))
          assertEquals(held, SortedMap(0 -> tx(1)))
          assertEquals(completed, Vector(point(2, 2))))
      }
  }

  dirs.test("a body that misstates a transaction's size fills nothing for it") { dir =>
    val (listed, size) = entry(tx(1))
    val target = eb(NonEmptyVector.of(entry(tx(0)), listed -> word32(size.toLong + 1)))
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(1, 1), body(2), Vector.empty, SortedMap(0 -> tx(0), 1 -> tx(1)))
        held <- s.writeEbBody(
          point(2, 2),
          target,
          Vector(0, 1).map(o => LocalFill(o, TxLocation(point(1, 1), o))),
          SortedMap.empty
        )
        stored <- s.stored(hash(2))
      yield
        assertEquals(held, SortedSet(0))
        assertEquals(stored.volatile.closure, Some(SortedMap(0 -> tx(0)))))
    }
  }

  dirs.test(
    "a fill from a point the store no longer holds copies nothing, though its hash is held"
  ) { dir =>
    store(dir / "leios").use { s =>
      val source = LocalFill(0, TxLocation(point(1, 1), 0))
      ok(for
        _ <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
        _ <- s.garbageCollect(slot(2))
        // the same endorser block, written again at a later point
        _ <- s.writeEbBody(point(3, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
        gone <- s.writeEbBody(point(4, 2), body(2), Vector(source), SortedMap.empty)
        there <- s.writeEbBody(
          point(5, 3),
          body(2),
          Vector(LocalFill(0, TxLocation(point(3, 1), 0))),
          SortedMap.empty
        )
      yield
        assertEquals(gone, SortedSet.empty[Int])
        assertEquals(there, SortedSet(0)))
    }
  }

  dirs.test("fills that fill the whole body complete it with the body") { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
        fill = Vector(LocalFill(0, TxLocation(point(1, 1), 0)))
        written <- s.writeEbBody(point(3, 2), body(1), fill, SortedMap.empty)
        complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(3))
      yield
        assertEquals(written, SortedSet(0))
        assertEquals(complete, Vector(point(3, 2))))
    }
  }

  dirs.test(
    "collection removes old volatile points, then what no point names; immutable ones are evicted"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        // hash 1: only an old point; hash 2: an old point and one at the frontier; hash 3: promoted
        _ <- Vector(point(1, 1), point(2, 2), point(100, 2), point(3, 3)).traverse_(p =>
          s.announced(p, 1)
        )
        _ <- Vector(point(1, 1), point(2, 2), point(3, 3)).traverse_(p =>
          s.writeEbBody(p, body(1), Vector.empty, SortedMap.empty) *> s.writeTxs(
            p,
            SortedMap(0 -> tx(0))
          )
        )
        _ <- s.promoteToImmutable(slot(0), Vector(point(3, 3)))
        _ <- s.garbageCollect(slot(100))
        points <- s.scanEbPoints
        bodies <- Vector(point(1, 1), point(100, 2), point(3, 3))
          .traverse(p => s.lookupEbBody(p).map(_.isDefined))
        txs <- s.batchRetrieveTxs(point(1, 1), SortedSet(0))
        complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(100))
        _ <- s.garbageCollect(slot(101))
        later <- s.scanEbPoints
      yield
        // hash 3's point is evicted: kept, with its body, but not in the reference's volatile file
        assertEquals(points, Vector(point(2, 2), point(100, 2)))
        assertEquals(bodies, Vector(false, true, true))
        assertEquals(txs, SortedMap.empty[Int, Bytes])
        assertEquals(complete, Vector(point(100, 2)))
        assertEquals(later, Vector.empty))
    }
  }

  dirs.test(
    "a pinned point without transactions survives collection and is copied with them"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.pinned(point(1, 1), 1)
        _ <- s.writeEbBody(point(1, 1), body(2), Vector.empty, SortedMap.empty)
        pinned <- s.stored(hash(1))
        _ <- s.garbageCollect(slot(50))
        kept <- s.scanEbPoints
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0), 1 -> tx(1)))
        copied <- s.stored(hash(1))
        // collected in the same session: the copied point goes from the volatile partition, its
        // body and transactions stay in the immutable one
        _ <- s.garbageCollect(slot(50))
        collected <- s.scanEbPoints
        stored <- s.lookupEbBody(point(1, 1))
        held <- s.batchRetrieveTxs(point(1, 1), SortedSet(0))
      yield
        assertEquals(pinned.volatile.points.map(_._3), Vector(EbStatus.Certified))
        assertEquals(pinned.immutable, Held(Vector.empty, None, None))
        assertEquals(kept, Vector(point(1, 1)))
        assertEquals(copied.volatile.points.map(_._3), Vector(EbStatus.Copied))
        // the copier copied the row, the body and the closure into the immutable partition
        assertEquals(
          copied.immutable,
          Held(
            Vector(slot(1) -> 1L),
            Some(body(2).encoded),
            Some(SortedMap(0 -> tx(0), 1 -> tx(1)))
          )
        )
        assertEquals(collected, Vector.empty)
        assertEquals(stored, Some(body(2).encoded))
        assertEquals(held, SortedMap(0 -> tx(0))))
    }
  }

  dirs.test("a write at a point promotion passed is dropped, whether or not it was collected yet") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.announced(point(8, 2), 1)
          _ <- s.writeEbBody(point(8, 2), body(2), Vector.empty, SortedMap(0 -> tx(0)))
          _ <- s.promoteToImmutable(slot(10), Vector.empty)
          // a promotion to an older slot takes nothing back
          _ <- s.promoteToImmutable(slot(5), Vector.empty)
          late <- s.writeEbBody(point(9, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
          none <- s.stored(hash(1))
          _ <- s.writeTxs(point(8, 2), SortedMap(1 -> tx(1)))
          partial <- s.lookupEbClosure(point(8, 2))
          atTip <- s.writeEbBody(point(10, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
          points <- s.scanEbPoints
        yield
          assertEquals(late, SortedSet.empty[Int])
          assertEquals(none.volatile, Held(Vector.empty, None, None))
          assertEquals(partial, None)
          assertEquals(atTip, SortedSet(0))
          assertEquals(points, Vector(point(8, 2), point(10, 1))))
      }
  }

  dirs.test("a pinned point that waits for its closure takes it in parts, and is copied whole") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.pinned(point(8, 1), 2)
          _ <- s.promoteToImmutable(slot(10), Vector.empty)
          _ <- s.writeEbBody(point(8, 1), body(2), Vector.empty, SortedMap(0 -> tx(0)))
          partial <- s.stored(hash(1))
          _ <- s.writeTxs(point(8, 1), SortedMap(1 -> tx(1)))
          whole <- s.stored(hash(1))
          _ <- s.garbageCollect(slot(10))
          closure <- s.lookupEbClosure(point(8, 1))
        yield
          assertEquals(partial.volatile.points.map(_._3), Vector(EbStatus.Certified))
          assertEquals(partial.immutable, Held(Vector.empty, None, None), "nothing copied in part")
          assertEquals(whole.volatile.points.map(_._3), Vector(EbStatus.Copied))
          assertEquals(whole.immutable.closure, Some(SortedMap(0 -> tx(0), 1 -> tx(1))))
          assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1)))))
      }
  }

  dirs.test("a volatile closure is read only at a point the store holds the body at") { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(10, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
        here <- (s.lookupEbClosure(point(10, 1)), s.lookupDownloadedEbClosure(point(10, 1))).tupled
        there <- (s.lookupEbClosure(point(20, 1)), s.lookupDownloadedEbClosure(point(20, 1))).tupled
      yield
        assert(here._1.nonEmpty && here._2.nonEmpty, here.toString)
        assertEquals(there, (None, None)))
    }
  }

  dirs.test("a pinned point that waits for its closure still takes it once promotion passed it") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.pinned(point(8, 1), 1)
          _ <- s.promoteToImmutable(slot(10), Vector.empty)
          held <- s.writeEbBody(point(8, 1), body(1), Vector.empty, SortedMap(0 -> tx(0)))
          _ <- s.garbageCollect(slot(10))
          closure <- s.lookupEbClosure(point(8, 1))
        yield
          assertEquals(held, SortedSet(0))
          assert(closure.nonEmpty))
      }
  }

  dirs.test("a pinned point copied by a local fill is collected in the same session") { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.announced(point(1, 1), 1)
        _ <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
        _ <- s.pinned(point(2, 2), 1)
        written <- s.writeEbBody(
          point(2, 2),
          body(1),
          Vector(LocalFill(0, TxLocation(point(1, 1), 0))),
          SortedMap.empty
        )
        _ <- s.garbageCollect(slot(10))
        collected <- s.scanEbPoints
        closure <- s.lookupEbClosure(point(2, 2))
      yield
        assertEquals(written, SortedSet(0))
        // hash 1's volatile point and hash 2's copied one both go from the volatile view
        assertEquals(collected, Vector.empty)
        assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0)))))
    }
  }

  dirs.test("a reopened store keeps its points, bodies and completion") { dir =>
    val eb = body(2)
    for
      _ <- store(dir / "leios").use(s =>
        ok(
          s.announced(point(1, 1), 1) *> s.announced(point(2, 1), 1) *>
            s.writeEbBody(point(1, 1), eb, Vector.empty, SortedMap.empty) *> s.writeTxs(
              point(1, 1),
              SortedMap(0 -> tx(0))
            )
        )
      )
      completed <- store(dir / "leios").use(s =>
        ok(
          s.writeTxs(point(2, 1), SortedMap(1 -> tx(1))) *>
            s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
        )
      )
    yield assertEquals(completed, Vector(point(1, 1), point(2, 1)))
  }

  dirs.test("a released store refuses calls") { dir =>
    store(dir / "leios").allocated.flatMap { (s, release) =>
      release *> attempt(s.scanEbPoints).map(r => assertEquals(r, Left(LeiosStoreError.Closed)))
    }
  }

  dirs.test("an imported endorser block is complete once every transaction of it is written") {
    dir =>
      val volatile = RocksLeiosStore.Partition.Volatile
      for
        _ <- verbatim(dir / "leios").use(s =>
          ok(
            s.importEb(volatile, point(12, 1), body(2), SortedMap(0 -> tx(0), 1 -> tx(1))) *>
              s.importEb(volatile, point(13, 2), body(2), SortedMap(0 -> tx(0)))
          )
        )
        (complete, closures, rows) <- store(dir / "leios").use(s =>
          ok(
            (
              s.scanCompleteEbClosuresNotOlderThanSlot(slot(0)),
              Vector(point(12, 1), point(13, 2)).traverse(s.lookupEbClosure(_)),
              Vector(hash(1), hash(2)).traverse(s.stored(_).map(_.volatile.points))
            ).tupled
          )
        )
      yield
        assertEquals(complete, Vector(point(12, 1)))
        assertEquals(closures.map(_.map(_.map(_._2))), Vector(Some(Vector(tx(0), tx(1))), None))
        // each row has the body's size in bytes, and neither is pinned
        assertEquals(
          rows,
          Vector(12L, 13L).map(n => Vector((slot(n), body(2).encodedSize, EbStatus.Volatile)))
        )
  }

  dirs.test("an import refuses a point whose hash the store holds with another content") { dir =>
    import RocksLeiosStore.Partition.{Immutable, Volatile}
    val first = SortedMap(0 -> tx(0))
    (Vector(Volatile, Immutable), Vector(Volatile, Immutable)).tupled.traverse_ { (held, next) =>
      store(dir / s"$held-$next").use { s =>
        for
          _ <- ok(s.importEb(held, point(12, 1), body(2), first))
          // first, while `next` holds nothing of the hash that could refuse them
          txs <- attempt(s.importEb(next, point(20, 1), body(2), SortedMap(1 -> tx(1))))
          other <- attempt(s.importEb(next, point(22, 1), body(3), first))
          same <- attempt(s.importEb(next, point(18, 1), body(2), first))
          // nothing of what was refused is stored
          kept <- ok(s.stored(hash(1)))
        yield
          assertEquals(same, Right(()))
          assertEquals(txs, Left(LeiosStoreError.PointStatesDiffer(point(20, 1))))
          assertEquals(other, Left(LeiosStoreError.PointStatesDiffer(point(22, 1))))
          val slots = kept.volatile.points.map(_._1) ++ kept.immutable.points.map(_._1)
          assertEquals(slots.map(_.toBigInt).toSet, Set(BigInt(12), BigInt(18)))
      }
    }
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

  dirs.test("a store of another version is not replaced, and nothing is staged for it") { dir =>
    val leios = dir / "leios"
    val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 2))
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

  dirs.test(
    "a store of another version is refused as such, whatever its families, and not changed"
  ) { dir =>
    val others = dir / "other families"
    val same = dir / "the same families"
    val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 2))
    def contents(of: Path) = IO.blocking(
      scala.util.Using.resource(java.nio.file.Files.list(of.toNioPath))(
        _.iterator.asScala
          .filterNot(_.getFileName.toString == "LOCK")
          .map(p => p.getFileName.toString -> Bytes.wrap(java.nio.file.Files.readAllBytes(p)))
          .toMap
      )
    )
    for
      _ <- IO.blocking(olderLayout(others)) *> IO.blocking(olderRecord(others, record))
      _ <- store(same).use_ *> IO.blocking(rewriteFormat(same, record))
      before <- Vector(others, same).traverse(contents)
      refused <- Vector(others, same).traverse(attemptOpen(_))
      after <- Vector(others, same).traverse(contents)
    yield
      assertEquals(refused, Vector.fill(2)(Left(LeiosStoreError.UnknownFormat(record))))
      assertEquals(after, before)
  }

  dirs.test("a store of another version, or a foreign database, is not opened") { dir =>
    val other = dir / "other"
    val foreign = dir / "foreign"
    for
      _ <- store(other).use_
      _ <- IO.blocking(
        rewriteFormat(other, Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 2)))
      )
      refused <- attemptOpen(other)
      _ <- IO.blocking(defaultFamilyOnly(foreign))
      alien <- attemptOpen(foreign)
    yield
      assertEquals(
        refused,
        Left(
          LeiosStoreError.UnknownFormat(Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 2)))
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

  dirs.test("a point whose body was refused takes the corrected body") { dir =>
    val short = LeiosTxHash.fromBytes(Bytes(Vector.fill(31)(1.toByte)))
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.announced(point(1, 1), 1)
        refused = LeiosEb.from(NonEmptyVector.of(short -> word32(11)))
        written <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
        completed <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      yield
        assertEquals(refused, Left(LeiosEb.Error.BadEntry(0)))
        assertEquals(written, SortedSet.empty[Int])
        assertEquals(completed, Vector(point(1, 1))))
    }
  }

  dirs.test(
    "a read sees the store at one moment: a write between two reads of a view is not seen"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.announced(point(1, 1), 1)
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

  dirs.test(
    "the scan from the immutable tip lists a promoted point the collection kept, as the reference"
  ) { dir =>
    for
      _ <- store(dir / "leios").use { s =>
        ok(for
          // hash 1 announced on both sides of the frontier, hash 2 only before it; both complete
          _ <- Vector(point(10, 1), point(30, 1), point(5, 2)).traverse_(p => s.announced(p, 1))
          _ <- Vector(point(10, 1), point(5, 2)).traverse_(p =>
            s.writeEbBody(p, body(1), Vector.empty, SortedMap.empty) *> s.writeTxs(
              p,
              SortedMap(0 -> tx(0))
            )
          )
          _ <- s.promoteToImmutable(slot(0), Vector(point(10, 1), point(5, 2)))
          _ <- s.garbageCollect(slot(20))
        yield ())
      }
      scanned <- store(dir / "leios").use(s =>
        ok(s.scanCompleteEbClosuresNotOlderThanSlot(slot(20)))
      )
    yield
      // the reference keeps both of hash 1's points in its volatile file (the one at 30 vetoes
      // their collection) and lists the one at 30
      assertEquals(scanned, Vector(point(30, 1)))
  }

  dirs.test(
    "a hash collected, announced again and reopened is not scanned until it is fetched again"
  ) { dir =>
    val h = 4
    for
      evictedReads <- store(dir / "leios").use { s =>
        ok(for
          _ <- s.announced(point(5, h), 1)
          _ <- s.writeEbBody(point(5, h), body(2), Vector.empty, SortedMap.empty)
          _ <- s.writeTxs(point(5, h), SortedMap(0 -> tx(0), 1 -> tx(1)))
          _ <- s.promoteToImmutable(slot(0), Vector(point(5, h)))
          _ <- s.garbageCollect(slot(10))
          points <- s.scanEbPoints
          closure <- s.lookupEbClosure(point(5, h))
          // announced again at the collection's slot: not complete, its body being elsewhere
          _ <- s.announced(point(10, h), 1)
        yield (points, closure.map(_.size)))
      }
      scanned <- store(dir / "leios").use(s =>
        ok(s.scanCompleteEbClosuresNotOlderThanSlot(slot(10)))
      )
      fetched <- store(dir / "leios").use { s =>
        ok(for
          // the reference drops transactions it has no volatile body for
          _ <- s.writeTxs(point(10, h), SortedMap(0 -> tx(0)))
          written <- s.writeEbBody(point(10, h), body(2), Vector.empty, SortedMap.empty)
          emptied <- s.batchRetrieveTxs(point(10, h), SortedSet(0, 1))
          closure <- s.lookupEbClosure(point(10, h))
          _ <- s.writeTxs(point(10, h), SortedMap(0 -> tx(0), 1 -> tx(1)))
          scanned <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(10))
          points <- s.scanEbPoints
        yield (written, emptied, closure, scanned, points))
      }
    yield
      val (points, closure) = evictedReads
      assertEquals(points, Vector.empty)
      assertEquals(closure, Some(2))
      assertEquals(scanned, Vector.empty)
      val (written, emptied, refetching, rescanned, repointed) = fetched
      assertEquals(written, SortedSet.empty[Int])
      assertEquals(emptied, SortedMap.empty[Int, Bytes])
      // the closure the immutable partition holds whole, while the volatile one has none of it
      assertEquals(refetching.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
      // the evicted point stays in the immutable partition only, so the point at 10 alone is
      // completed and listed, as the reference's volatile partition holds it alone
      assertEquals(rescanned, Vector(point(10, h)))
      assertEquals(repointed, Vector(point(10, h)))
  }

  dirs.test("an endorser block fetched again after its eviction survives a later collection") {
    dir =>
      val h = 4
      for
        _ <- store(dir / "leios").use { s =>
          ok(for
            _ <- s.announced(point(5, h), 1)
            _ <- s.writeEbBody(point(5, h), body(2), Vector.empty, SortedMap.empty)
            _ <- s.writeTxs(point(5, h), SortedMap(0 -> tx(0), 1 -> tx(1)))
            _ <- s.promoteToImmutable(slot(0), Vector(point(5, h)))
            _ <- s.garbageCollect(slot(8))
            // announced again at a new slot, fetched again whole, then collected with no promotion
            _ <- s.announced(point(10, h), 1)
            _ <- s.writeEbBody(point(10, h), body(2), Vector.empty, SortedMap.empty)
            _ <- s.writeTxs(point(10, h), SortedMap(0 -> tx(0), 1 -> tx(1)))
            _ <- s.garbageCollect(slot(20))
          yield ())
        }
        found <- store(dir / "leios").use(s =>
          ok((s.lookupEbBody(point(5, h)), s.lookupEbClosure(point(5, h)), s.scanEbPoints).tupled)
        )
      yield
        val (stored, closure, points) = found
        assertEquals(stored, Some(body(2).encoded))
        assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
        // the volatile point went; the immutable partition keeps the endorser block
        assertEquals(points, Vector.empty)
  }

  dirs.test("a first open into a pre-created empty directory makes the store there") { dir =>
    val leios = dir / "leios"
    for
      _ <- IO.blocking(java.nio.file.Files.createDirectories(leios.toNioPath))
      points <- store(leios).use(s => ok(s.announced(point(1, 1), 1) *> s.scanEbPoints))
    yield assertEquals(points, Vector(point(1, 1)))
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
      _ <- store(leios).use(s => ok(s.announced(point(1, 1), 1)))
      _ <- IO.blocking {
        java.nio.file.Files.createDirectories(root)
        root.toFile.setReadable(false)
      }
      points <- store(leios)
        .use(s => ok(s.scanEbPoints))
        .guarantee(IO.blocking(root.toFile.setReadable(true)).void)
    yield assertEquals(points, Vector(point(1, 1)))
  }

  dirs.test(
    "a scan from before the last collection lists what the reference's volatile file holds"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        // A: promoted at 3 (evicted by the collection); B: volatile at 5 (collected);
        // C: promoted at 15 and announced at 25 (kept, the point at 25 vetoes it)
        _ <- Vector(point(3, 1), point(5, 2), point(15, 3), point(25, 3)).traverse_(p =>
          s.announced(p, 1)
        )
        _ <- Vector(point(3, 1), point(5, 2), point(15, 3)).traverse_(p =>
          s.writeEbBody(p, body(1), Vector.empty, SortedMap.empty) *> s.writeTxs(
            p,
            SortedMap(0 -> tx(0))
          )
        )
        _ <- s.promoteToImmutable(slot(0), Vector(point(3, 1), point(15, 3)))
        _ <- s.garbageCollect(slot(20))
        scanned <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      yield assertEquals(scanned, Vector(point(15, 3), point(25, 3))))
    }
  }

  dirs.test("collection works through its volatile points in batches") { dir =>
    val many = RocksLeiosStore.GcBatch * 2 + 10
    store(dir / "leios").use { s =>
      ok(for
        _ <- (0 until many).toVector.traverse_(i => s.announced(point(i.toLong, 7), 1))
        _ <- s.announced(point(1, 8), 1)
        _ <- s.announced(point(5000, 8), 1)
        _ <- s.garbageCollect(slot(5000))
        left <- s.scanEbPoints
        _ <- s.garbageCollect(slot(5000))
        again <- s.scanEbPoints
      yield
        // hash 7's points all go; hash 8's old point stays, vetoed by its point at the frontier
        assertEquals(left, Vector(point(1, 8), point(5000, 8)))
        assertEquals(again, left))
    }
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
      points <- store(leios).use(s => ok(s.announced(point(1, 1), 1) *> s.scanEbPoints))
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
      _ <- store(beside).use(s => ok(s.announced(point(9, 9), 1)))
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
        points <- store(leios).use(s => ok(s.announced(point(1, 1), 1) *> s.scanEbPoints))
        staged <- IO.blocking(
          java.nio.file.Files.exists(RocksLeiosStore.stagingRoot(leios.toNioPath))
        )
      yield
        assertEquals(both, (Right(()), Right(())))
        assertEquals(points, Vector(point(1, 1)))
        assert(!staged, "no staging directory is left")
    }
  }

  dirs.test("collection takes a hash whole, and decides each hash in the write that takes it") {
    dir =>
      val frontier = slot(100000)
      val batch = RocksLeiosStore.GcBatch
      // fillers 0 to batch - 2 at slots 0 to batch - 2; hash H is the batch's last hash, at slot
      // batch - 1 and again past the batch's boundary; J and K come after the boundary
      val fillers = (0 until batch - 1).toVector.map(i => EbPoint(slot(i.toLong), wide(i)))
      val h = wide(100000)
      val j = wide(100001)
      val k = wide(100002)
      store(dir / "leios").use { s =>
        ok(for
          _ <- fillers.traverse_(p => s.announced(p, 1))
          _ <- Vector(
            EbPoint(slot(batch.toLong - 1), h),
            EbPoint(slot(batch.toLong + 100), h),
            EbPoint(slot(batch.toLong + 50), j),
            EbPoint(slot(batch.toLong + 60), k)
          ).traverse_(p => s.announced(p, 1))
          cursor <- s.collectBatch(frontier, None)
          afterFirst <- s.scanEbPoints
          // between the writes: J is announced at the frontier, K is pinned
          _ <- s.announced(EbPoint(frontier, j), 1)
          _ <- s.pinned(EbPoint(slot(batch.toLong + 60), k), 1)
          _ <- cursor.fold(IO.unit)(c => s.collectBatch(frontier, Some(c)).void)
          last <- s.scanEbPoints
        yield
          // H went whole in the first write, its point past the boundary with it
          assertEquals(afterFirst.filter(_.hash == h), Vector.empty)
          assertEquals(
            afterFirst.map(_.hash).toSet,
            Set(j, k)
          )
          assertEquals(
            last,
            Vector(
              EbPoint(slot(batch.toLong + 50), j),
              EbPoint(slot(batch.toLong + 60), k),
              EbPoint(frontier, j)
            )
          ))
      }
  }

  dirs.test("a listing of the store reads it at one moment, whatever a collection does meanwhile") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.announced(point(1, 1), 1)
          _ <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty)
          _ <- s.writeTxs(point(1, 1), SortedMap(0 -> tx(0)))
          read <- s.exporting { (hashes, stored) =>
            s.garbageCollect(slot(10)) *> hashes.traverse(stored)
          }
          now <- s.scanEbPoints
        yield
          assertEquals(read.map(_.volatile.points.map(_._1)), Vector(Vector(slot(1))))
          assertEquals(
            read.map(_.volatile.closure.map(_.values.toVector)),
            Vector(Some(Vector(tx(0))))
          )
          assertEquals(now, Vector.empty))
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

  dirs.test(
    "an endorser block copied, evicted and fetched again in part keeps its whole immutable closure"
  ) { dir =>
    val h = 4
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.announced(point(5, h), 1)
        _ <- s.writeEbBody(point(5, h), body(2), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(5, h), SortedMap(0 -> tx(0), 1 -> tx(1)))
        _ <- s.promoteToImmutable(slot(0), Vector(point(5, h)))
        _ <- s.garbageCollect(slot(8))
        // announced and fetched again, one transaction of two written again
        _ <- s.announced(point(10, h), 1)
        _ <- s.writeEbBody(point(10, h), body(2), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(10, h), SortedMap(0 -> tx(0)))
        partial <- s.lookupEbClosure(point(10, h))
        retrieved <- s.batchRetrieveTxs(point(10, h), SortedSet(0, 1))
        refetching <- s.stored(hash(h))
        // collected again before the rest is written again
        _ <- s.garbageCollect(slot(20))
        closure <- s.lookupEbClosure(point(5, h))
        collected <- s.stored(hash(h))
      yield
        // incomplete in the volatile partition, which holds the body: the immutable closure
        assertEquals(partial.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
        assertEquals(retrieved, SortedMap(0 -> tx(0)))
        assertEquals(refetching.volatile.closure, Some(SortedMap(0 -> tx(0))))
        assertEquals(refetching.immutable.closure, Some(SortedMap(0 -> tx(0), 1 -> tx(1))))
        assertEquals(refetching.immutable.points, Vector(slot(5) -> 1L))
        // then the immutable partition again, whose closure the refetch never touched
        assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
        assertEquals(collected.volatile, Held(Vector.empty, None, None))
        assertEquals(collected.immutable, refetching.immutable))
    }
  }

  dirs.test(
    "an endorser block copied, evicted and its body fetched again alone reads its immutable closure"
  ) { dir =>
    val h = 4
    val whole = Vector(0, 1).map(i => LeiosEb.hashTx(tx(i)) -> tx(i))
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.announced(point(5, h), 1)
        _ <- s.writeEbBody(point(5, h), body(2), Vector.empty, SortedMap.empty)
        _ <- s.writeTxs(point(5, h), SortedMap(0 -> tx(0), 1 -> tx(1)))
        // copied to the immutable partition, then swept from the volatile one
        _ <- s.promoteToImmutable(slot(0), Vector(point(5, h)))
        _ <- s.garbageCollect(slot(8))
        evicted <- s.lookupEbClosure(point(5, h))
        evictedDownloaded <- s.lookupDownloadedEbClosure(point(5, h))
        // announced again, and its body fetched again with none of its transactions
        _ <- s.announced(point(10, h), 1)
        _ <- s.writeEbBody(point(10, h), body(2), Vector.empty, SortedMap.empty)
        refetched <- s.lookupEbClosure(point(10, h))
        refetchedDownloaded <- s.lookupDownloadedEbClosure(point(10, h))
        stored <- s.stored(hash(h))
        complete <- s.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
      yield
        assertEquals(evicted, Some(whole))
        assertEquals(evictedDownloaded, Some(whole), "downloaded: the immutable partition's")
        assertEquals(refetched, Some(whole), "the immutable partition holds the closure whole")
        // the reference's reader: none while the volatile partition is still missing a transaction
        assertEquals(refetchedDownloaded, None)
        // what is written is unchanged: the volatile point is not complete
        assertEquals(
          stored.volatile,
          Held(Vector((slot(10), 1L, EbStatus.Volatile)), Some(body(2).encoded), None)
        )
        assertEquals(stored.immutable.closure, Some(SortedMap(0 -> tx(0), 1 -> tx(1))))
        assertEquals(complete, Vector.empty))
    }
  }

  dirs.test(
    "marked rows read from the reference stay marked until swept with their hash or pinned again"
  ) { dir =>
    val leios = dir / "leios"
    val volatile = RocksLeiosStore.Partition.Volatile
    for
      _ <- verbatim(leios).use { s =>
        ok(
          s.importEb(volatile, point(1, 1), body(1), SortedMap(0 -> tx(0))) *> s.importVolatile(
            Vector(
              (point(1, 1), 1L, EbStatus.Marked),
              (point(2, 1), 1L, EbStatus.Marked),
              (point(3, 2), 1L, EbStatus.Marked),
              (point(4, 2), 1L, EbStatus.Volatile),
              (point(5, 3), 1L, EbStatus.Marked)
            )
          )
        )
      }
      found <- verbatim(leios).use { s =>
        ok(for
          scanned <- s.scanEbPoints
          reopened <- s.stored(hash(2))
          // the row is pinned again (`sql_pin_eb` takes statuses 0 and 3)
          _ <- s.pinned(point(5, 3), 1)
          // hash 1, all of whose rows are marked, is swept at once; hash 2 has an unmarked row,
          // and a frontier of 0 marks nothing; hash 3 is pinned
          _ <- s.garbageCollect(slot(0))
          swept <- s.scanEbPoints
          gone <- s.stored(hash(1))
          pinned <- s.stored(hash(3))
        yield (scanned, reopened, swept, gone, pinned))
      }
    yield
      val (scanned, reopened, swept, gone, pinned) = found
      assertEquals(scanned, Vector(1, 2, 3, 4, 5).map(n => point(n.toLong, (n - 1) / 2 + 1)))
      assertEquals(reopened.volatile.points.map(_._3), Vector(EbStatus.Marked, EbStatus.Volatile))
      assertEquals(swept, Vector(point(3, 2), point(4, 2), point(5, 3)))
      assertEquals(gone.volatile, Held(Vector.empty, None, None))
      assertEquals(pinned.volatile.points.map(_._3), Vector(EbStatus.Certified))
  }

  dirs.test(
    "an open resumes a copy and a sweep the reference left pending, as the reference starts"
  ) { dir =>
    val leios = dir / "leios"
    val volatile = RocksLeiosStore.Partition.Volatile
    for
      // as an import leaves a reference stopped between a pin and its copy, and between a mark
      // and its sweep: hash 1 pinned with its closure, hash 2 all marked, hash 3 marked in part
      _ <- verbatim(leios).use { s =>
        ok(
          s.importEb(volatile, point(1, 1), body(2), SortedMap(0 -> tx(0), 1 -> tx(1))) *>
            s.importEb(volatile, point(2, 2), body(1), SortedMap(0 -> tx(0))) *> s.importVolatile(
              Vector(
                (point(1, 1), 1L, EbStatus.Certified),
                (point(2, 2), 1L, EbStatus.Marked),
                (point(3, 2), 1L, EbStatus.Marked),
                (point(4, 3), 1L, EbStatus.Marked),
                (point(5, 3), 1L, EbStatus.Volatile)
              )
            )
        )
      }
      // an open as the import's keeps them as they are
      kept <- verbatim(leios).use(s => ok((s.stored(hash(1)), s.scanEbPoints).tupled))
      // a live open resumes them, with no promotion, transaction write or collection
      resumed <- store(leios).use(s =>
        ok(
          (
            s.stored(hash(1)),
            s.stored(hash(2)),
            s.scanEbPoints,
            s.lookupEbClosure(point(1, 1))
          ).tupled
        )
      )
    yield
      val (pending, points) = kept
      assertEquals(pending.volatile.points.map(_._3), Vector(EbStatus.Certified))
      assertEquals(pending.immutable, Held(Vector.empty, None, None))
      assertEquals(points.size, 5)
      val (copied, swept, left, closure) = resumed
      assertEquals(copied.volatile.points.map(_._3), Vector(EbStatus.Copied))
      assertEquals(
        copied.immutable,
        Held(Vector(slot(1) -> 1L), Some(body(2).encoded), Some(SortedMap(0 -> tx(0), 1 -> tx(1))))
      )
      assertEquals(swept.volatile, Held(Vector.empty, None, None))
      assertEquals(left, Vector(point(1, 1), point(4, 3), point(5, 3)))
      assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
  }

  dirs.test("fills that fill nothing allocate the closure, and the pinned point waits for it") {
    dir =>
      store(dir / "leios").use { s =>
        ok(for
          _ <- s.announced(point(1, 1), 1)
          _ <- s.writeEbBody(point(1, 1), body(1), Vector.empty, SortedMap.empty)
          // pinned before their bodies: 2 with a fill its source cannot serve, 3 with none
          _ <- s.pinned(point(2, 2), 1)
          _ <- s.pinned(point(3, 3), 1)
          written <- s.writeEbBody(
            point(2, 2),
            body(1),
            Vector(LocalFill(0, TxLocation(point(1, 1), 0))),
            SortedMap.empty
          )
          _ <- s.writeEbBody(point(3, 3), body(1), Vector.empty, SortedMap.empty)
          allocated <- s.stored(hash(2))
          bare <- s.stored(hash(3))
        yield
          assertEquals(written, SortedSet.empty[Int])
          // an allocated closure with nothing in it, distinct from none; neither is copied
          assertEquals(allocated.volatile.closure, Some(SortedMap.empty[Int, Bytes]))
          assertEquals(allocated.volatile.points.map(_._3), Vector(EbStatus.Certified))
          assertEquals(allocated.immutable, Held(Vector.empty, None, None))
          assertEquals(bare.volatile.closure, None)
          assertEquals(bare.volatile.points.map(_._3), Vector(EbStatus.Certified))
          assertEquals(bare.immutable, Held(Vector.empty, None, None)))
      }
  }

  private val whole = SortedMap(0 -> tx(0), 1 -> tx(1))

  dirs.test(
    "a promotion copies a hash once: promoted again, also at a later point, it is as it was"
  ) { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- Vector(21L, 30L).traverse_(n => s.announced(point(n, 1), 1))
        _ <- s.writeEbBody(point(20, 1), body(2), Vector.empty, whole)
        _ <- s.promoteToImmutable(slot(0), Vector(point(20, 1)))
        once <- s.stored(hash(1))
        _ <- s.promoteToImmutable(slot(0), Vector(point(20, 1)))
        _ <- s.announced(point(31, 1), 1)
        _ <- s.promoteToImmutable(slot(0), Vector(point(31, 1)))
        again <- s.stored(hash(1))
      yield
        // the copy takes the newest row of its time
        assertEquals(once.immutable.points.map(_._1), Vector(slot(30)))
        assertEquals(once.immutable.closure, Some(whole))
        assertEquals(once.volatile.points.map(_._3), Vector.fill(3)(EbStatus.Copied))
        assertEquals(again.immutable, once.immutable))
    }
  }

  dirs.test(
    "a promotion with an incomplete endorser block names it and changes nothing, the slot included"
  ) { dir =>
    store(dir / "leios").use { s =>
      for
        // 1 whole, 2 half written, 3 its body alone, 4 its point alone, 5 unknown
        _ <- ok(
          s.writeEbBody(point(5, 1), body(2), Vector.empty, whole) *>
            s.writeEbBody(point(6, 2), body(2), Vector.empty, whole.take(1)) *>
            s.writeEbBody(point(7, 3), body(2), Vector.empty, SortedMap.empty) *>
            s.announced(point(8, 4), 1)
        )
        before <- ok(Vector(1, 2, 3, 4, 5).traverse(h => s.stored(hash(h))))
        refused <- attempt(
          s.promoteToImmutable(
            slot(100),
            Vector(point(5, 1), point(6, 2), point(7, 3), point(8, 4), point(9, 5))
          )
        )
        after <- ok(Vector(1, 2, 3, 4, 5).traverse(h => s.stored(hash(h))))
        // the promoted slot did not move: a write at an older point lands
        late <- ok(s.writeEbBody(point(6, 2), body(2), Vector.empty, whole))
        _ <- ok(s.promoteToImmutable(slot(100), Vector(point(5, 1), point(6, 2))))
        _ <- ok(s.garbageCollect(slot(100)))
        kept <- ok(Vector(point(5, 1), point(6, 2)).traverse(s.lookupEbClosure(_)))
      yield
        assertEquals(
          refused,
          Left(
            LeiosStoreError.IncompleteClosures(
              NonEmptyVector.of(point(6, 2), point(7, 3), point(8, 4), point(9, 5))
            )
          )
        )
        assertEquals(after, before)
        assertEquals(late, SortedSet(0, 1))
        assertEquals(
          kept.map(_.map(_.map(_._2))),
          Vector.fill(2)(Some(Vector(tx(0), tx(1))))
        )
    }
  }

  dirs.test(
    "a closure an earlier build copied in part is incomplete until the volatile one completes it"
  ) { dir =>
    store(dir / "leios").use { s =>
      for
        _ <- ok(
          RocksLeiosStore.Partition.values.toVector.traverse_(
            s.importEb(_, point(5, 3), body(2), whole.take(1))
          ) *> s.importVolatile(Vector((point(5, 3), 1L, EbStatus.Copied)))
        )
        partial <- ok(s.stored(hash(3)))
        refused <- attempt(s.promoteToImmutable(slot(0), Vector(point(5, 3))))
        _ <- ok(s.writeTxs(point(5, 3), whole.drop(1)))
        written <- ok(s.stored(hash(3)))
        _ <- ok(s.promoteToImmutable(slot(0), Vector(point(5, 3))))
        completed <- ok(s.stored(hash(3)))
        // the immutable partition holds it whole, so it needs the volatile one no more
        _ <- ok(s.garbageCollect(slot(10)))
        _ <- ok(s.promoteToImmutable(slot(0), Vector(point(5, 3))))
        kept <- ok(s.lookupEbClosure(point(5, 3)))
      yield
        assertEquals(partial.immutable.closure, Some(whole.take(1)))
        assertEquals(partial.volatile.points.map(_._3), Vector(EbStatus.Copied))
        assertEquals(
          refused,
          Left(LeiosStoreError.IncompleteClosures(NonEmptyVector.one(point(5, 3))))
        )
        assertEquals(written.immutable.closure, Some(whole.take(1)))
        assertEquals(completed.immutable.closure, Some(whole))
        assertEquals(kept.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
    }
  }

  dirs.test("a promotion copies a hash with a marked row, and no row of it stays marked") { dir =>
    store(dir / "leios").use { s =>
      ok(for
        _ <- s.writeEbBody(point(6, 3), body(2), Vector.empty, whole)
        _ <- s.importVolatile(Vector((point(5, 3), 1L, EbStatus.Marked)))
        _ <- s.promoteToImmutable(slot(0), Vector(point(5, 3)))
        promoted <- s.stored(hash(3))
        _ <- s.garbageCollect(slot(10))
        collected <- s.stored(hash(3))
      yield
        assertEquals(promoted.volatile.points.map(_._3), Vector.fill(2)(EbStatus.Copied))
        assertEquals(collected.volatile, Held(Vector.empty, None, None))
        assertEquals(collected.immutable.closure, Some(whole)))
    }
  }

  dirs.test("an incomplete endorser block kept is collected only once its closure is copied") {
    dir =>
      for
        // 1 and 2 hold half of their closures, and 2 is not kept; 3 is unknown
        _ <- store(dir / "leios").use(s =>
          ok(
            Vector(1, 2).traverse_(h =>
              s.writeEbBody(point(5, h), body(2), Vector.empty, whole.take(1))
            ) *> s.keepIncomplete(NonEmptyVector.of(point(5, 1), point(7, 3)))
          )
        )
        (left, points, closures) <- store(dir / "leios").use(s =>
          ok(for
            _ <- s.garbageCollect(slot(10))
            left <- s.scanEbPoints
            // both are announced again and fetched whole, then collected past their new slot
            _ <- Vector(1, 2).traverse_(h =>
              s.writeEbBody(point(20, h), body(2), Vector.empty, whole)
            )
            _ <- s.garbageCollect(slot(30))
            points <- s.scanEbPoints
            closures <- Vector(1, 2, 3).traverse(h => s.stored(hash(h)).map(_.immutable.closure))
          yield (left, points, closures))
        )
      yield
        assertEquals(left, Vector(point(5, 1)))
        assertEquals(points, Vector.empty, "the copy ended the pin, so no row stays")
        assertEquals(closures, Vector(Some(whole), None, None))
  }

  dirs.test("an incomplete promotion names every point of it, also two of one hash") { dir =>
    val (first, second, held) = (point(5, 3), point(7, 3), point(6, 1))
    store(dir / "leios").use { s =>
      for
        _ <- ok(
          s.writeEbBody(first, body(2), Vector.empty, whole.take(1)) *>
            s.writeEbBody(held, body(2), Vector.empty, whole)
        )
        refused <- attempt(s.promoteToImmutable(slot(8), Vector(first, held, second, first)))
      yield assertEquals(
        refused,
        Left(LeiosStoreError.IncompleteClosures(NonEmptyVector.of(first, second)))
      )
    }
  }

  dirs.test("promotes an EB again after a crash lost the volatile txs that completed it") { dir =>
    val at = point(5, 1)
    for
      _ <- store(dir / "leios").use(s =>
        ok(
          s.writeEbBody(at, body(2), Vector.empty, whole) *>
            s.promoteToImmutable(slot(6), Vector(at)) *> s.garbageCollect(slot(6))
        )
      )
      // what the crash leaves of the volatile partition: the body, but no transactions
      (left, closure) <- store(dir / "leios").use(s =>
        ok(for
          _ <- s.writeEbBody(at, body(2), Vector.empty, SortedMap.empty)
          left <- s.stored(hash(1))
          _ <- s.promoteToImmutable(slot(6), Vector(at))
          closure <- s.lookupEbClosure(at)
        yield (left, closure))
      )
    yield
      assertEquals(left.volatile.body, Some(body(2).encoded))
      assertEquals(left.volatile.closure.foldMap(_.size), 0)
      assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
  }

  dirs.test("a store of the layout before the immutable partition is refused") { dir =>
    val older = dir / "older"
    for
      _ <- IO.blocking(olderLayout(older))
      refused <- attemptOpen(older)
    yield assertEquals(
      refused.left.map {
        case LeiosStoreError.ForeignDatabase(found) =>
          found.map(f => new String(f.toArray, java.nio.charset.StandardCharsets.US_ASCII))
        case other => Vector(other.message)
      },
      Left(Vector("default", "meta", "points", "bodies", "txs", "complete"))
    )
  }

  private def attemptOpen(dir: Path): IO[Either[LeiosStoreError, Unit]] =
    LeiosStoreLocks
      .make[IO]
      .flatMap(locks => attempt(RocksLeiosStore.resource[IO](dir, locks).use_))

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

  extension (s: RocksLeiosStore[IO])
    /** A row with no body of its own, as an announcement wrote them until LeiosFetch fetched by
      * point: stores written then hold such rows.
      */
    def announced(at: EbPoint, size: Long)(using Handle[IO, LeiosStoreError]): IO[Unit] =
      s.importVolatile(Vector((at, size, EbStatus.Volatile)))

    /** A point pinned and waiting for its closure, as a store of the reference's earlier schema or
      * of an earlier build holds it; promotion pins nothing without its closure.
      */
    def pinned(at: EbPoint, size: Long)(using Handle[IO, LeiosStoreError]): IO[Unit] =
      s.importVolatile(Vector((at, size, EbStatus.Certified)))

  /** The points a partition of the store holds, by slot. */
  def pointsIn(s: RocksLeiosStore[IO], within: RocksLeiosStore.Partition): IO[Vector[EbPoint]] =
    ok(s.exporting { (hashes, stored) =>
      hashes.flatTraverse(h =>
        stored(h).map(held =>
          (within match
            case RocksLeiosStore.Partition.Volatile  => held.volatile.points.map(_._1)
            case RocksLeiosStore.Partition.Immutable => held.immutable.points.map(_._1)
          ).map(EbPoint(_, h))
        )
      )
    }).map(_.sortBy(_.slot.toBigInt))

  /** Promote the endorser block at `at`, the store's newest, and collect its volatile row, so that
    * the immutable partition alone holds it.
    */
  def promotedAlone(s: RocksLeiosStore[IO], at: EbPoint): IO[Unit] =
    val after = Word64.clamped(at.slot.toBigInt + 1)
    ok(s.promoteToImmutable(after, Vector(at)) *> s.garbageCollect(after))

  /** A body of transactions `0` to `n - 1`. */
  def body(n: Int): LeiosEb =
    eb(NonEmptyVector.fromVectorUnsafe(Vector.tabulate(n)(i => entry(tx(i)))))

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
      RocksLeiosStore.firstOpen[IO, Unit](dir, locks, sync, attemptLock, poll)(IO.unit)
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

  /** A store as the layout before the immutable partition made it: its column families and its
    * format record, version 1.
    */
  def olderLayout(dir: Path): Unit =
    olderRecord(dir, Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 1)))

  /** `record` as the format record of a store of [[olderLayout]]'s families, made if it is not
    * there.
    */
  def olderRecord(dir: Path, record: Bytes): Unit =
    val names = Vector("default", "meta", "points", "bodies", "txs", "complete")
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
