// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Ref}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.Files
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.{FetchConfig, TxOffsets}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, NetworkError}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosFetchRefusal, TxBitmaps}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word64}
import xyz.kd5ujc.scarab.storage.{
  ForwardingLeiosStore,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite,
  RocksLeiosStore,
  UnexpectedLeiosStore,
  writeEbBody
}

/** The LeiosFetch server's reads of transactions (#1968, an approved deviation): a request within
  * the bound is answered as one read of every offset answered it, also when the store changes
  * between its windows, and one beyond it is refused once the reads pass it, having read at most
  * the bound and one window more.
  */
class LeiosFetchStoreHandlerSuite extends FailsOnUncaught:
  import LeiosFetchStoreHandlerSuite.*

  private val bound = FetchConfig.MaxLeiosTxsRequestBytesSize.toLong

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  /** The handler's answer over `store`. */
  private def answered(
      store: LeiosStore[IO],
      bitmaps: TxBitmaps
  ): IO[Either[NetworkError, Vector[Bytes]]] =
    Handle
      .allow[NetworkError](
        LeiosFetchStoreHandler(store).blockTxs(point, bitmaps).map(_.asRight[NetworkError])
      )
      .rescue(e => IO.pure(e.asLeft[Vector[Bytes]]))

  /** The handler over a store holding `txs` at the point: its answer, and the offsets of each read.
    */
  private def served(
      txs: SortedMap[Int, Bytes],
      bitmaps: TxBitmaps
  ): IO[(Either[NetworkError, Vector[Bytes]], Vector[SortedSet[Int]])] =
    Ref[IO].of(Vector.empty[SortedSet[Int]]).flatMap { reads =>
      val store = new UnexpectedLeiosStore("only transactions are read"):
        override def foldTxBatches[S](at: EbPoint, batches: Vector[SortedSet[Int]], zero: S)(
            step: (S, SortedMap[Int, Bytes]) => IO[S]
        )(using Raise[IO, LeiosStoreError]): IO[S] =
          batches.foldM(zero)((s, offsets) =>
            reads.update(_ :+ offsets) *>
              step(s, if at == point then txs.filter(t => offsets(t._1)) else SortedMap.empty)
          )
      answered(store, bitmaps).product(reads.get)
    }

  /** What the handler answered before the bound: every offset read at once. */
  private def whole(
      txs: SortedMap[Int, Bytes],
      bitmaps: TxBitmaps
  ): Either[NetworkError, Vector[Bytes]] =
    val offsets = offsetsOf(bitmaps)
    val missing = offsets.diff(txs.keySet)
    if missing.isEmpty then Right(offsets.toVector.map(txs))
    else
      Left(
        NetworkError.LeiosFetchRefused(
          LeiosFetchRefusal.UnknownTxsRequested(point, missing.toVector)
        )
      )

  test("the sample asks within the bound and beyond it, for offsets held and not") {
    val asked = cases.map((txs, bitmaps) => (txs, offsetsOf(bitmaps)))
    val bytes =
      asked.map((txs, offsets) => offsets.toVector.flatMap(txs.get).map(_.size.toLong).sum)
    assert(bytes.exists(_ <= bound), s"none within the bound: $bytes")
    assert(bytes.exists(_ > bound), s"none beyond the bound: $bytes")
    assert(asked.exists((txs, o) => o.nonEmpty && o.subsetOf(txs.keySet)), "none held whole")
    assert(asked.exists((txs, o) => !o.subsetOf(txs.keySet)), "none names an offset not held")
  }

  test("a request within the bound is answered as one read of every offset answered it") {
    cases.traverse_ { (txs, bitmaps) =>
      val asked = offsetsOf(bitmaps)
      val heldBytes = asked.toVector.flatMap(txs.get).map(_.size.toLong).sum
      served(txs, bitmaps).map { (answer, reads) =>
        if heldBytes <= bound then
          assertEquals(answer, whole(txs, bitmaps), s"${asked.size} offsets, $heldBytes bytes")
          assertEquals(reads.flatten, asked.toVector, "each offset read once, ascending")
        else
          assertEquals(
            answer,
            Left(
              NetworkError.LeiosFetchRefused(LeiosFetchRefusal.TxsRequestTooLarge(point, bound))
            ),
            s"${asked.size} offsets, $heldBytes bytes"
          )
          val read = reads.map(_.toVector.flatMap(txs.get).map(_.size.toLong).sum)
          assert(read.init.sum <= bound, s"read past the bound before the last window: $read")
        assert(
          reads.forall(_.size <= LeiosFetchStoreHandler.ReadWindow),
          s"a window too wide: $reads"
        )
      }
    }
  }

  test("a request for half a megabyte of transactions and one byte more is refused") {
    // 25 of 20,000 bytes, and one of a byte, all held
    val txs = SortedMap.from((0 to 25).map(i => i -> tx(i, if i < 25 then 20000 else 1)))
    for
      within <- served(txs, bitmapsOf((0 to 24)*))
      beyond <- served(txs, bitmapsOf((0 to 25)*))
    yield
      assertEquals(within._1.map(_.map(_.size).sum), Right(500000))
      assertEquals(
        beyond._1,
        Left(NetworkError.LeiosFetchRefused(LeiosFetchRefusal.TxsRequestTooLarge(point, 500000L)))
      )
  }

  test("a request for a closure many times the bound stops reading within one window of it") {
    // 1,000 transactions of 16,000 bytes: 16 MB asked for
    val txs = SortedMap.from((0 until 1000).map(i => i -> tx(i, 16000)))
    served(txs, bitmapsOf((0 until 1000)*)).map { (answer, reads) =>
      assertEquals(
        answer,
        Left(NetworkError.LeiosFetchRefused(LeiosFetchRefusal.TxsRequestTooLarge(point, bound)))
      )
      // 32 transactions pass the bound: the first window is the only one read
      assertEquals(reads.map(_.size), Vector(64))
    }
  }

  dirs.test(
    "a promotion past the point and a collection between two windows leave the answer as it was"
  ) { dir =>
    // 65 transactions held at the point: two windows, the second of one offset
    val held = SortedMap.from((0 until 65).map(i => i -> LeiosStoreSuite.tx(i)))
    val asked = bitmapsOf((0 until 65)*)
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks =>
        LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir / "leios", locks))
      )
      .use { rocks =>
        Ref[IO].of(0).flatMap { windows =>
          // once the first window is read, a promotion past the point that leaves it out, then the
          // collection of its volatile rows: a read of the point from then on goes to the immutable
          // partition, which does not hold it, and the volatile one holds it no more
          val promoting = new ForwardingLeiosStore(rocks):
            override def foldTxBatches[S](at: EbPoint, batches: Vector[SortedSet[Int]], zero: S)(
                step: (S, SortedMap[Int, Bytes]) => IO[S]
            )(using Raise[IO, LeiosStoreError]): IO[S] =
              rocks.foldTxBatches(at, batches, zero)((s, read) =>
                step(s, read) <* windows
                  .getAndUpdate(_ + 1)
                  .flatMap(n =>
                    (rocks.promoteToImmutable(Word64.fromUnsigned(8L), Vector.empty) *>
                      rocks.garbageCollect).whenA(n == 0)
                  )
              )
          for
            _ <- LeiosStoreSuite.ok(
              rocks.writeEbBody(point, LeiosStoreSuite.body(65), Vector.empty, held)
            )
            before <- LeiosStoreSuite.ok(rocks.batchRetrieveTxs(point, offsetsOf(asked)))
            answer <- answered(promoting, asked)
            read <- windows.get
            after <- LeiosStoreSuite.ok(rocks.batchRetrieveTxs(point, offsetsOf(asked)))
            volatile <- LeiosStoreSuite.ok(rocks.scanEbPoints)
          yield
            assertEquals(before, held, "one read before the promotion")
            assertEquals(read, 2, "the windows read")
            assertEquals(answer, Right(before.values.toVector), "the answer of one read before")
            assertEquals(after, SortedMap.empty[Int, Bytes], "one read after the promotion")
            assertEquals(
              volatile,
              Vector.empty[EbPoint],
              "the volatile points after the collection"
            )
        }
      }
  }

object LeiosFetchStoreHandlerSuite:
  val point: EbPoint = EbPoint(Word64.fromUnsigned(7L), EbHash.fromBytes(Bytes(Vector.fill(32)(5))))

  /** A transaction of `size` bytes that is its offset's own. */
  def tx(offset: Int, size: Int): Bytes =
    Bytes.fromArray(Array.tabulate(size)(j => (offset * 31 + j).toByte))

  def offsetsOf(bitmaps: TxBitmaps): SortedSet[Int] =
    SortedSet.from(
      TxOffsets.bitmapOffsets(bitmaps.windows.map((w, m) => (w.toInt, m.toBigInt.longValue)))
    )

  def bitmapsOf(offsets: Int*): TxBitmaps =
    TxBitmaps(
      offsets
        .groupBy(_ / 64)
        .toVector
        .sortBy(_._1)
        .map((w, offs) =>
          (word16(w), Word64.fromUnsigned(offs.foldLeft(0L)((m, o) => m | (1L << (63 - o % 64)))))
        )
    )

  private def word16(n: Int): Word16 =
    Word16.from(BigInt(n)).fold(e => munit.Assertions.fail(e.toString), identity)

  /** Closures of up to 320 transactions, small and large, some offsets not held, asked for by
    * windows in any order and repeated: a fixed sample, so that a failure is replayed.
    */
  private val caseGen: Gen[(SortedMap[Int, Bytes], TxBitmaps)] =
    for
      n <- Gen.choose(1, 320)
      sizes <- Gen.listOfN(
        n,
        Gen.frequency(3 -> Gen.choose(50, 2000), 1 -> Gen.choose(8000, 16384))
      )
      // half the closures are held whole and asked for within them
      whole <- Gen.oneOf(true, false)
      gaps <-
        if whole then Gen.const(List.fill(n)(true))
        else Gen.listOfN(n, Gen.frequency(19 -> true, 1 -> false))
      windows <- Gen.listOf(
        Gen.zip(
          Gen.choose(0, if whole then (n - 1) / 64 else (n + 70) / 64),
          Gen.frequency(1 -> Gen.const(-1L), 3 -> Gen.long)
        )
      )
    yield (
      SortedMap.from(
        sizes.zip(gaps).zipWithIndex.collect { case ((size, true), i) => i -> tx(i, size) }
      ),
      TxBitmaps(
        windows.toVector.map((w, m) =>
          (word16(w), Word64.fromUnsigned(if whole then m & within(n - 64 * w) else m))
        )
      )
    )

  /** The bits of a window's first `k` offsets. */
  private def within(k: Int): Long =
    (0 until math.min(k, 64)).foldLeft(0L)((m, i) => m | (1L << (63 - i)))

  val cases: List[(SortedMap[Int, Bytes], TxBitmaps)] =
    (0L until 60L).toList.flatMap(seed => caseGen.apply(Gen.Parameters.default, Seed(seed)))
