// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.state.Word64

/** `boundRational` 's `Word64` check of a ratio's numerator and denominator
  * ([[BoundedRatio.bound]], `BaseTypes.hs:348-378`, cardano-ledger f649f975): `0 <= n <= maxBound`,
  * told from the sign and bit length (#85), the same as the comparison with `maxBound` on every
  * edge of the range.
  */
class BoundedRatioWordSuite extends FunSuite:
  private val max = Word64.max.toBigInt
  private val two64 = BigInt(2).pow(64)

  /** The comparison the check stands for. */
  private def compared(b: BoundedRatio, r: Rational): Option[Rational] =
    val inWord = (n: BigInt) => n >= 0 && n <= max
    Option.when(inWord(r.numerator) && inWord(r.denominator) && b.lower <= r && r <= b.upper)(r)

  private val edges: Vector[BigInt] =
    Vector(BigInt(0), BigInt(1), BigInt(2), BigInt(Long.MaxValue), BigInt(Long.MaxValue) + 1) ++
      Vector(max - 1, max, two64, two64 + 1, two64 * 2 - 1, two64 * 2, two64 * two64) ++
      Vector(BigInt(-1), -max, -two64)

  test(
    "every edge numerator and denominator is bounded as the comparison with maxBound bounds it"
  ) {
    for
      b <- BoundedRatio.values.toVector
      n <- edges
      d <- edges.filter(_ > 0)
    do
      val r = Rational(n, d)
      assertEquals(b.bound(r), compared(b, r), s"$b $n/$d")
  }

  test("the largest Word64 is in range and the next natural is not") {
    assertEquals(BoundedRatio.NonNegative.bound(Rational(max)), Some(Rational(max)))
    assertEquals(BoundedRatio.NonNegative.bound(Rational(two64)), None)
    assertEquals(BoundedRatio.Unit.bound(Rational(1, max)), Some(Rational(1, max)))
    assertEquals(BoundedRatio.Unit.bound(Rational(1, two64)), None)
  }
