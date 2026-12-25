// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.data.Chain
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.IngressQueue.{Frame, ShortChunkSize, ShortChunksMergeCount}

/** How an ingress queue holds its payloads: merged as network-mux 1.2.0.0 merges them
  * (`queueIngress`, `Network/Mux/Types.hs:302-371` at ouroboros-network f4bf3dd0), with the bytes
  * and their order unchanged.
  */
class IngressQueueSuite extends ScalaCheckSuite:

  private def payload(size: Int, seed: Int): Bytes =
    Bytes.wrap(Array.tabulate[Byte](size)(i => (i * 31 + i / 256 * 101 + seed * 7).toByte))

  private def queued(from: IngressQueue, sizes: List[Int], firstSeq: Int = 1): IngressQueue =
    sizes.zipWithIndex.foldLeft(from) { case (queue, (size, index)) =>
      val seq = firstSeq + index
      queue.enqueue(Frame.Whole(BigInt(seq), payload(size, seq)))
    }

  private def sent(sizes: List[Int], firstSeq: Int = 1): Vector[Byte] =
    sizes.zipWithIndex.flatMap((size, index) => payload(size, firstSeq + index).value).toVector

  private def bytesOf(frames: Chain[Frame]): Vector[Byte] =
    frames.toList.toVector.flatMap(_.bytes.value)

  private def sizesOf(frames: Chain[Frame]): List[Int] = frames.toList.map(_.bytes.size)

  private def neighbouringShorts(frames: Chain[Frame]): Boolean =
    val sizes = sizesOf(frames)
    sizes.zip(sizes.drop(1)).exists((a, b) => a < ShortChunkSize && b < ShortChunkSize)

  private val size: Gen[Int] = Gen.frequency(
    8 -> Gen.choose(1, 4),
    4 -> Gen.choose(1, 400),
    2 -> Gen.choose(ShortChunkSize - 2, ShortChunkSize + 2),
    1 -> Gen.const(12288)
  )
  private val sizes: Gen[List[Int]] =
    Gen.choose(0, 120).flatMap(Gen.listOfN(_, size))

  test("short chunks stay apart until there are 16 of them, then become one"):
    val fifteen = queued(IngressQueue.empty, List.fill(ShortChunksMergeCount - 1)(1))
    assertEquals(fifteen.chunks, 15L)
    val sixteen = queued(fifteen, List(1), firstSeq = 16)
    assertEquals((sixteen.shortCount, sixteen.shortBytes, sixteen.large.size), (1, 16, 0L))
    assertEquals(sixteen.short.map(_.seq), List(BigInt(16)))

  test("16 short chunks of 3,300 bytes or more join the large ones, merged"):
    val under = queued(IngressQueue.empty, 206 :: List.fill(15)(206))
    assertEquals((under.large.size, under.shortCount, under.shortBytes), (0L, 1, 3296))
    val over = queued(IngressQueue.empty, 210 :: List.fill(15)(206))
    assertEquals((sizesOf(over.large), over.shortCount, over.shortBytes), (List(3300), 0, 0))

  test("a large chunk moves the short ones before it, merged, and is held as it is"):
    val large = payload(ShortChunkSize, 9)
    val queue = queued(IngressQueue.empty, List(1, 2, 3)).enqueue(Frame.Whole(BigInt(4), large))
    assertEquals(sizesOf(queue.large), List(6, ShortChunkSize))
    assertEquals(queue.shortCount, 0)
    assert(queue.large.lastOption.exists(_.bytes eq large))

  test("a million one-byte payloads are held in a few hundred chunks"):
    val one = Bytes.wrap(Array[Byte](7))
    val queue =
      (1 to 1000000).foldLeft(IngressQueue.empty)((q, i) => q.enqueue(Frame.Whole(BigInt(i), one)))
    val held = queue.after(Chain.empty)
    assertEquals(sizesOf(held).sum, 1000000)
    assert(queue.chunks <= 1000000L / ShortChunkSize + ShortChunksMergeCount, s"${queue.chunks}")

  property("the bytes are read as they were queued, and the last chunk names the last SDU"):
    forAll(sizes) { arrived =>
      val held = queued(IngressQueue.empty, arrived).after(Chain.empty)
      assertEquals(bytesOf(held), sent(arrived))
      assertEquals(held.lastOption.map(_.seq), Option.when(arrived.nonEmpty)(BigInt(arrived.size)))
    }

  property("the chunks held are bounded by the bytes held"):
    forAll(sizes) { arrived =>
      val queue = queued(IngressQueue.empty, arrived)
      assert(!neighbouringShorts(queue.large), s"${sizesOf(queue.large)}")
      assert(queue.shortCount < ShortChunksMergeCount, s"${queue.shortCount} short chunks")
      assertEquals(queue.shortBytes, queue.short.map(_.bytes.size).sum)
      val bound = 2L * arrived.sum / ShortChunkSize + 1 + ShortChunksMergeCount
      assert(queue.chunks <= bound, s"${queue.chunks} chunks for ${arrived.sum} bytes")
    }

  property("bytes put back before later arrivals keep their order and the bound, run after run"):
    forAll(Gen.choose(1, 30).flatMap(Gen.listOfN(_, Gen.zip(sizes, Gen.choose(0, 5))))) { runs =>
      val (left, expected, _) =
        runs.foldLeft((Chain.empty[Frame], Vector.empty[Byte], 1)) {
          case ((unread, bytes, seq), (arrived, read)) =>
            // what the last run left is queued again, more arrives, and this run takes it all and
            // reads `read` bytes of the first chunk
            val taken = queued(IngressQueue.of(unread), arrived, seq).after(Chain.empty)
            val all = bytes ++ sent(arrived, seq)
            // the first chunk may have been read in part, so it may have a short neighbour
            assert(!neighbouringShorts(taken.uncons.fold(taken)(_._2)), s"${sizesOf(taken)}")
            val rest = taken.uncons.fold(Chain.empty[Frame]) { (head, tail) =>
              val remaining = head.bytes.drop(read)
              if remaining.isEmpty then tail
              else tail.prepend(Frame.Remainder(head.seq, remaining))
            }
            val consumed = taken.headOption.fold(0)(_.bytes.size.min(read))
            (rest, all.drop(consumed), seq + arrived.size)
        }
      assertEquals(bytesOf(left), expected)
    }

  test("one byte that arrives between each of many restarts does not add a chunk each time"):
    val left = (1 to 10000).foldLeft(Chain.empty[Frame]) { (unread, seq) =>
      queued(IngressQueue.of(unread), List(1), seq).after(Chain.empty)
    }
    assertEquals(sizesOf(left), List(3300, 3300, 3300, 100))
    assertEquals(bytesOf(left), sent(List.fill(10000)(1)))

  property("a batch taken after an unread one merges the short chunks where they meet"):
    forAll(sizes, sizes) { (earlier, later) =>
      val unread = queued(IngressQueue.empty, earlier).after(Chain.empty)
      val taken = queued(IngressQueue.empty, later, earlier.size + 1).after(unread)
      assertEquals(bytesOf(taken), sent(earlier) ++ sent(later, earlier.size + 1))
      assert(!neighbouringShorts(taken), s"${sizesOf(taken)}")
    }

  property("payloads kept apart are read one by one, as they arrived"):
    forAll(sizes) { arrived =>
      val frames = arrived.zipWithIndex.map((n, i) => Frame.Whole(BigInt(i), payload(n, i)))
      val queue = frames.foldLeft(IngressQueue.empty)(_.enqueueApart(_))
      assertEquals(List.unfold(queue)(_.uncons), frames)
    }
