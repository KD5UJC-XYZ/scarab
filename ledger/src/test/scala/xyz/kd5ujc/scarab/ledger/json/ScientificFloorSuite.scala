// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import munit.FunSuite

/** `floor` of `instance RealFrac Scientific` at `Word64` (`src/Data/Scientific.hs:594-600`, with
  * `whenFloating`, `toIntegral` and `dangerouslySmall` at `:644-665`, scientific v0.3.8.1): the
  * greatest whole number not above the value, for a value within `0 .. 2^64`. The reference takes
  * any other floor modulo 2^64; [[Scientific.floorWord64]] refuses it (REF-2 (c), #1552), and never
  * expands a power of ten beyond the coefficient's digits.
  */
class ScientificFloorSuite extends FunSuite:
  private val modulus = BigInt(1) << 64

  /** The floor by exact arithmetic, for numbers small enough to expand; `None` outside `Word64`. */
  private def expected(s: Scientific): Option[BigInt] =
    val (q, r) =
      if s.base10Exponent >= 0 then
        (s.coefficient * BigInt(10).pow(s.base10Exponent.toInt), BigInt(0))
      else s.coefficient /% BigInt(10).pow((-s.base10Exponent).toInt)
    val negative = s.coefficient < 0
    Option.when(!negative && q < modulus)(q).filter(_ => r >= 0)

  test(
    "the floor of every value within 0 .. 2^64, and None outside, at any exponent and coefficient"
  ) {
    val coefficients =
      Vector(0, 1, -1, 5, -5, 7, 123456789, -123456789).map(BigInt(_)) ++
        Vector(modulus - 1, modulus, modulus + 5, -modulus, BigInt(10).pow(30))
    val exponents =
      Vector(-400L, -325L, -324L, -30L, -2L, -1L, 0L, 1L, 2L, 19L, 20L, 63L, 64L, 100L)
    for c <- coefficients; e <- exponents do
      val s = Scientific(c, e)
      assertEquals(s.floorWord64.map(_.toBigInt), expected(s), s"$c e$e")
  }

  test("the stored exponent is the one floored, normalized or not") {
    assertEquals(Scientific(10, -1).floorWord64.map(_.toBigInt), Some(BigInt(1)))
    assertEquals(Scientific(15, -1).floorWord64.map(_.toBigInt), Some(BigInt(1)))
    assertEquals(Scientific(-15, -1).floorWord64, None)
    assertEquals(Scientific(-0, -1).floorWord64.map(_.toBigInt), Some(BigInt(0)))
  }

  test("dangerouslySmall: a positive value within 0.1 at a huge negative exponent is 0") {
    assertEquals(Scientific(1, -999999999).floorWord64.map(_.toBigInt), Some(BigInt(0)))
  }

  test("the bounds: 2^64 - 1 and its fractions are read, 2^64 and beyond are not, unexpanded") {
    assertEquals(Scientific(modulus - 1, 0).floorWord64.map(_.toBigInt), Some(modulus - 1))
    assertEquals(
      Scientific((modulus - 1) * 10 + 9, -1).floorWord64.map(_.toBigInt),
      Some(modulus - 1)
    )
    assertEquals(Scientific(modulus, 0).floorWord64, None)
    assertEquals(Scientific(7, 64).floorWord64, None)
    assertEquals(Scientific(7, 999999999).floorWord64, None)
  }

  test("an exponent at the machine word's ends is bounded as stored, never normalized first") {
    // normalizing `10e9223372036854775807` moves its zero into the exponent and wraps it
    assertEquals(Scientific(10, Long.MaxValue).floorWord64, None)
    assertEquals(Scientific(10, Long.MinValue).floorWord64.map(_.toBigInt), Some(BigInt(0)))
    assertEquals(Scientific(-10, Long.MaxValue).floorWord64, None)
    assertEquals(Scientific(1, Long.MinValue).floorWord64.map(_.toBigInt), Some(BigInt(0)))
  }
