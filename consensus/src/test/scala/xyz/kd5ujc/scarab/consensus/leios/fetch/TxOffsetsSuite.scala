// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.collection.immutable.SortedSet

/** The offsets of a transactions request as the wire's bitmaps ([[TxOffsets]]). */
class TxOffsetsSuite extends ScalaCheckSuite:
  test("popLeftmostOffset as the reference's examples") {
    def all(w: Long) = Vector.unfold(w)(TxOffsets.popLeftmostOffset)
    assertEquals(all(0L), Vector.empty)
    assertEquals(all(1L), Vector(63))
    assertEquals(all(1L << 34), Vector(29))
    assertEquals(all(Long.MinValue | (1L << 62) | 8L), Vector(0, 1, 60))
  }

  property("bitmapOffsets inverts offsetsToBitmap") {
    Prop.forAll(Gen.containerOf[Set, Int](Gen.choose(0, 17141))) { offsets =>
      val sorted = SortedSet.from(offsets)
      val bitmaps = TxOffsets.offsetsToBitmap(sorted)
      TxOffsets.bitmapOffsets(bitmaps) == sorted.toVector &&
      bitmaps.map(_._1) == bitmaps.map(_._1).sorted.distinct &&
      bitmaps.forall(_._2 != 0L)
    }
  }
