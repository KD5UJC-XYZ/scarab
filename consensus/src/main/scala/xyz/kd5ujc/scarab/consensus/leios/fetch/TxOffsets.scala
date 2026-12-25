// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import scala.collection.immutable.{SortedMap, SortedSet}

/** A transactions request's offsets as the wire writes them, and back. */
object TxOffsets:
  /** `offsetsToBitmap` (`LeiosDemoLogic.hs` 702-712 at 2416493b): the offsets as the wire's
    * windows, ascending, each a 64-bit mask whose most significant bit is the window's first
    * offset. The window is `fromIntegral` into a `Word16`.
    */
  def offsetsToBitmap(offsets: SortedSet[Int]): Vector[(Int, Long)] =
    offsets
      .foldLeft(SortedMap.empty[Int, Long]) { (chunks, off) =>
        val q = Math.floorDiv(off, 64)
        val r = Math.floorMod(off, 64)
        chunks.updated(q, chunks.getOrElse(q, 0L) | (1L << (63 - r)))
      }
      .toVector
      .map((q, bm) => (q & 0xffff, bm))

  /** `popLeftmostOffset` (`LeiosDemoLogic.hs` 312-329 at 2416493b): the most significant set bit's
    * offset in the window, and the mask without it.
    */
  def popLeftmostOffset(w: Long): Option[(Int, Long)] =
    if w == 0L then None
    else
      val zs = java.lang.Long.numberOfLeadingZeros(w)
      Some((zs, w & ~(1L << (63 - zs))))

  /** `bitmapOffsets` (`LeiosDemoLogic.hs` 1339-1346 at 2416493b): the offsets of the wire's windows
    * in their order, the inverse of [[offsetsToBitmap]].
    */
  def bitmapOffsets(bitmaps: Vector[(Int, Long)]): Vector[Int] =
    bitmaps.flatMap { (idx, bitmap) =>
      Vector.unfold(bitmap)(popLeftmostOffset).map(i => 64 * idx + i)
    }
