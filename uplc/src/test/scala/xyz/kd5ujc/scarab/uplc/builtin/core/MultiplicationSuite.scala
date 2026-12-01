// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.core

import java.math.BigInteger
import java.util.SplittableRandom
import scala.concurrent.duration.*

import Multiplication.Method

/** `Multiplication` (#1475, an Optimisation) against the path it stands beside,
  * `BigInteger.multiply`, whose products the reference suites of `multiplyInteger` already hold to
  * the reference's. Three oracles stand outside the code under test: `BigInteger.multiply`, which
  * every case below the largest sizes compares the product with (both ways round, and through the
  * `BigInt` entry point too); the closed form of the product of all-ones operands; and, at the
  * largest sizes, where the JDK would take seconds, the product modulo four primes of a machine
  * word against the product of the residues. Commutativity and the method chosen are checked too,
  * but compare the implementation with itself. Each of pieces and the transform is also run
  * directly on operands of every size class, below the sizes the dispatch gives it, since each must
  * be exact for every size it takes.
  *
  * The cases are fixed: each test draws from a `SplittableRandom` of its own seed, which its
  * failure names. Sizes are in 64-bit words unless they are given in bits.
  */
final class MultiplicationSuite extends munit.FunSuite:
  override val munitTimeout: Duration = 5.minutes

  private val Smallest = Multiplication.SmallestBits
  private val Ratio = Multiplication.PiecesRatio
  private val Unequal = Multiplication.UnequalTransformBits

  /** The shapes an operand of a given size is drawn in. */
  private enum Shape:
    case Random, AllOnes, PowerOfTwo, BelowPowerOfTwo, AbovePowerOfTwo, ZeroRuns, Sparse,
      Alternating

  /** A positive operand of exactly `bits` bits (`bits >= 1`) in `shape`. */
  private def operand(bits: Int, shape: Shape, random: SplittableRandom): BigInteger =
    val top = BigInteger.ONE.shiftLeft(bits - 1)
    shape match
      case Shape.Random     => randomBits(bits, random).setBit(bits - 1)
      case Shape.AllOnes    => BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
      case Shape.PowerOfTwo => top
      case Shape.BelowPowerOfTwo =>
        if bits == 1 then BigInteger.ONE
        else BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE).clearBit(0)
      case Shape.AbovePowerOfTwo => if bits == 1 then BigInteger.ONE else top.add(BigInteger.ONE)
      case Shape.ZeroRuns        =>
        // random words with runs of whole zero words between them, from one word to a few hundred
        val words = (bits + 63) / 64
        val bytes = new Array[Byte](8 * words)
        random.nextBytes(bytes)
        @scala.annotation.tailrec
        def zero(from: Int): Unit =
          if from < words then
            val run = random.nextInt(1, math.max(2, math.min(300, words / 4 + 2)))
            val end = math.min(words, from + run)
            java.util.Arrays.fill(bytes, 8 * from, 8 * end, 0.toByte)
            zero(end + random.nextInt(1, math.max(2, math.min(300, words / 4 + 2))))
        zero(random.nextInt(0, words))
        BigInteger(1, bytes).mod(BigInteger.ONE.shiftLeft(bits)).setBit(bits - 1)
      case Shape.Sparse =>
        (0 until 1 + random.nextInt(8)).foldLeft(top)((acc, _) => acc.setBit(random.nextInt(bits)))
      case Shape.Alternating =>
        BigInteger(1, Array.fill((bits + 7) / 8)(0x55.toByte))
          .mod(BigInteger.ONE.shiftLeft(bits))
          .setBit(bits - 1)

  private def randomBits(bits: Int, random: SplittableRandom): BigInteger =
    val bytes = new Array[Byte]((bits + 7) / 8)
    random.nextBytes(bytes)
    BigInteger(1, bytes).mod(BigInteger.ONE.shiftLeft(bits))

  private def signed(x: BigInteger, negative: Boolean): BigInteger =
    if negative then x.negate else x

  private def describe(x: BigInteger): String =
    s"${x.signum * x.abs.bitLength} bits (${(x.abs.bitLength + 63) / 64} words)"

  /** Four primes of a machine word for the checks without an oracle. */
  private val Primes: Vector[BigInteger] = Vector(
    BigInteger.ONE.shiftLeft(61).subtract(BigInteger.ONE),
    BigInteger("18446744073709551557"),
    BigInteger.valueOf(1000000007L),
    BigInteger.valueOf(NumberTheoreticTransform.Modulus)
  )

  /** `x * y` against `BigInteger.multiply` (both orders, and through `BigInt`). */
  private def agrees(x: BigInteger, y: BigInteger, clue: => String): Unit =
    val expected = x.multiply(y)
    assertEquals(
      Multiplication.product(x, y),
      expected,
      s"$clue: x * y, ${describe(x)} by ${describe(y)}"
    )
    assertEquals(
      Multiplication.product(y, x),
      expected,
      s"$clue: y * x, ${describe(y)} by ${describe(x)}"
    )
    assertEquals(
      Multiplication(BigInt(x), BigInt(y)),
      BigInt(expected),
      s"$clue: BigInt x * y, ${describe(x)} by ${describe(y)}"
    )

  /** The product modulo each of [[Primes]] against the product of the residues.
    */
  private def residues(x: BigInteger, y: BigInteger, product: BigInteger, clue: => String): Unit =
    Primes.foreach { m =>
      assertEquals(
        product.mod(m),
        x.mod(m).multiply(y.mod(m)).mod(m),
        s"$clue: the product modulo $m against the product of the residues"
      )
    }

  /** The method chosen, without its operands. */
  private enum Kind:
    case Library, Pieces, Transform

  private def kindOf(x: BigInteger, y: BigInteger): Kind = Multiplication.method(x, y) match
    case Method.Library         => Kind.Library
    case Method.Pieces(_, _, _) => Kind.Pieces
    case Method.Transform(_)    => Kind.Transform

  private def chooses(x: BigInteger, y: BigInteger, expected: Kind, clue: => String): Unit =
    assertEquals(kindOf(x, y), expected, s"$clue: the method of ${describe(x)} by ${describe(y)}")
    assertEquals(kindOf(y, x), expected, s"$clue: the method of ${describe(y)} by ${describe(x)}")

  // --- the method chosen -------------------------------------------------------------------------

  test(
    "zero, one, minus one and every operand below SmallestBits take the library, whatever the other"
  ) {
    val random = new SplittableRandom(1)
    val big = operand(64 * 20000, Shape.Random, random)
    val small = Vector(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate, BigInteger.TWO) ++
      Vector(1, 64, Smallest - 1).map(bits => operand(bits, Shape.Random, random))
    for x <- small; y <- Vector(big, big.negate, x) do
      chooses(x, y, Kind.Library, "seed 1")
      agrees(x, y, "seed 1")
  }

  /** Two random operands whose product has exactly `coefficients` 16-bit coefficients, of
    * comparable sizes: `cx + cy - 1 = coefficients` with `cx` and `cy` within one of each other.
    */
  private def needing(coefficients: Int, random: SplittableRandom): (BigInteger, BigInteger) =
    val cx = (coefficients + 1) / 2
    val cy = coefficients + 1 - cx
    (
      operand(16 * cx - random.nextInt(16), Shape.Random, random),
      operand(16 * cy - random.nextInt(16), Shape.Random, random)
    )

  test("each threshold: the method one bit or one coefficient below, at and above it") {
    val random = new SplittableRandom(2)
    def pair(smallBits: Int, largeBits: Int): (BigInteger, BigInteger) =
      (operand(smallBits, Shape.Random, random), operand(largeBits, Shape.Random, random))
    def check(s: BigInteger, l: BigInteger, method: Kind, clue: String): Unit =
      chooses(s, l, method, s"seed 2, $clue")
      agrees(s, l, s"seed 2, $clue")
    // the smaller operand at SmallestBits, the larger past the ratio
    Vector(Smallest - 1 -> Kind.Library, Smallest -> Kind.Pieces, Smallest + 1 -> Kind.Pieces)
      .foreach { (bits, method) =>
        val (s, l) = pair(bits, Smallest * Ratio * 4)
        check(s, l, method, s"smaller of $bits bits")
      }
    // the ratio of the larger to the smaller, at a smaller operand of 2 SmallestBits
    val base = Smallest * 2
    Vector(
      base * Ratio - 1 -> Kind.Library,
      base * Ratio -> Kind.Pieces,
      base * Ratio + 1 -> Kind.Pieces
    ).foreach { (bits, method) =>
      val (s, l) = pair(base, bits)
      check(s, l, method, s"larger of $bits bits")
    }
    // an unequal product that fills its transform: the smaller operand at UnequalTransformBits
    Vector(Unequal - 1 -> Kind.Pieces, Unequal -> Kind.Transform, Unequal + 1 -> Kind.Transform)
      .foreach { (bits, method) =>
        // larger and smaller together 31 times the smaller's 16-bit coefficients: 2^k, filled
        val (s, l) = pair(bits, 16 * (31 * ((bits + 15) / 16)) - 16 * ((bits + 15) / 16) - 8)
        check(s, l, method, s"unequal product, smaller of $bits bits")
      }
    // an unequal product whose smaller operand reaches UnequalTransformBits: three quarters of
    // 2^18, one coefficient less, and just over half of it
    val unequalCoefficients = (Unequal + 15) / 16
    Vector(
      (3 << 16) -> Kind.Transform,
      ((3 << 16) + 1) -> Kind.Transform,
      ((3 << 16) - 1) -> Kind.Pieces,
      ((1 << 17) + 1) -> Kind.Pieces
    ).foreach { (coefficients, method) =>
      val (s, l) = pair(Unequal, 16 * (coefficients + 1 - unequalCoefficients) - random.nextInt(16))
      check(s, l, method, s"unequal product of $coefficients coefficients")
    }
    // the fill of each length: one coefficient below the fewest, the fewest, and one above
    (15 to 17).foreach { k =>
      val fewest = Multiplication.fewestCoefficients(1 << k)
      Vector(fewest - 1 -> Kind.Library, fewest -> Kind.Transform, fewest + 1 -> Kind.Transform)
        .foreach { (coefficients, method) =>
          val (x, y) = needing(coefficients, random)
          check(x, y, method, s"a product of $coefficients coefficients, length 2^$k")
        }
      // a square needs an odd count, 2 cx - 1
      Vector((fewest - 1) / 2 -> Kind.Library, fewest / 2 + 1 -> Kind.Transform).foreach {
        (cx, method) =>
          val x = operand(16 * cx - random.nextInt(16), Shape.Random, random)
          check(x, x, method, s"a square of ${2 * cx - 1} coefficients, length 2^$k")
          check(
            x,
            x.negate,
            method,
            s"a square of ${2 * cx - 1} coefficients with the other sign, length 2^$k"
          )
          check(
            x,
            BigInteger(1, x.toByteArray),
            method,
            s"a square of ${2 * cx - 1} coefficients, another object"
          )
      }
    }
    // 2^14 filled is not enough; 2^18 half filled is
    val (full14x, full14y) = needing(1 << 14, random)
    check(full14x, full14y, Kind.Library, "a product filling 2^14")
    val (half18x, half18y) = needing((1 << 17) + 1, random)
    check(half18x, half18y, Kind.Transform, "a product of 2^17 + 1 coefficients, half of 2^18")
  }

  test("the transform's prime: 29 * 2^57 + 1, prime, between 2^61 and 2^62, 3 a non-residue") {
    val p = BigInteger.valueOf(NumberTheoreticTransform.Modulus)
    val pMinusOne = p.subtract(BigInteger.ONE)
    assertEquals(pMinusOne, BigInteger.valueOf(29).shiftLeft(57), "p - 1 = 29 * 2^57")
    assert(p.isProbablePrime(128), "p is prime")
    assertEquals(p.bitLength, 62, "2^61 <= p < 2^62")
    // 3^((p - 1) / 2) = -1: 3 is a non-residue, so 3^((p - 1) / n) has order n for every power of two
    // n up to 2^57, the transform lengths among them
    assertEquals(
      BigInteger.valueOf(3).modPow(pMinusOne.shiftRight(1), p),
      pMinusOne,
      "3^((p - 1) / 2)"
    )
    (1 to 22).foreach { k =>
      val root = BigInteger.valueOf(3).modPow(pMinusOne.shiftRight(k), p)
      assertEquals(
        root.modPow(BigInteger.ONE.shiftLeft(k - 1), p),
        pMinusOne,
        s"the root of order 2^$k"
      )
    }
    // the largest coefficient a plan admits, 2^21 terms of (2^16 - 1)^2, is below p
    val largest = BigInteger.valueOf(65535L * 65535L).shiftLeft(21)
    assert(largest.compareTo(p) < 0, s"2^21 (2^16 - 1)^2 = $largest is below p")
  }

  test("the transform's plan: exactly the largest length is planned, one coefficient more is not") {
    val max = NumberTheoreticTransform.MaxLength
    def ones(coefficients: Int) =
      BigInteger.ONE.shiftLeft(16 * coefficients).subtract(BigInteger.ONE)
    // cx + cy - 1 coefficients: at the bound, and one past it
    val at = NumberTheoreticTransform.plan(ones(max / 2 + 1), ones(max / 2))
    val past = NumberTheoreticTransform.plan(ones(max / 2 + 1), ones(max / 2 + 1))
    assertEquals(at.map(_.length), Some(max), "the plan of a product of 2^22 coefficients")
    assertEquals(past.map(_.length), None, "the plan of a product of 2^22 + 1 coefficients")
    assertEquals(
      NumberTheoreticTransform.plan(BigInteger.ZERO, ones(4)).map(_.length),
      None,
      "a zero operand"
    )
    assertEquals(
      NumberTheoreticTransform.plan(ones(4), ones(4).negate).map(_.length),
      None,
      "a negative operand"
    )
    assertEquals(
      NumberTheoreticTransform.plan(ones(1), ones(1)).map(_.length),
      Some(1),
      "one coefficient each"
    )
    (1 to 22).foreach { k =>
      val length = 1 << k
      // needed = cx + cy - 1: one past the length below, and exactly the length
      Vector(length / 2 + 1, length).foreach { needed =>
        val cx = (needed + 1) / 2
        val cy = needed + 1 - cx
        assertEquals(
          NumberTheoreticTransform.plan(ones(cx), ones(cy)).map(_.length),
          Some(length),
          s"$needed coefficients"
        )
      }
    }
  }

  // --- each algorithm on its own, at every size class --------------------------------------------

  test(
    "the transform alone: every length from 1 to 2^16 coefficients, every shape, squares included"
  ) {
    val random = new SplittableRandom(3)
    for
      k <- 0 to 16
      needed <- Vector((1 << k) / 2 + 1, 1 << k).distinct
      shapes <- Vector(
        Shape.Random -> Shape.Random,
        Shape.AllOnes -> Shape.AllOnes,
        Shape.ZeroRuns -> Shape.Sparse,
        Shape.BelowPowerOfTwo -> Shape.AbovePowerOfTwo,
        Shape.Alternating -> Shape.Random
      )
    do
      val xBits = math.max(1, 16 * ((needed + 1) / 2) - random.nextInt(16))
      val yBits = math.max(1, 16 * (needed + 1 - (needed + 1) / 2) - random.nextInt(16))
      val x = operand(xBits, shapes._1, random)
      val y = operand(yBits, shapes._2, random)
      val clue = s"seed 3, transform of $needed coefficients, $shapes"
      Vector(x -> y, x -> x).foreach { (a, b) =>
        val (large, small) = if a.bitLength >= b.bitLength then (a, b) else (b, a)
        val plan = NumberTheoreticTransform.plan(large, small)
        assert(plan.isDefined, s"$clue: no plan for ${describe(large)} by ${describe(small)}")
        plan.foreach(p =>
          assertEquals(NumberTheoreticTransform.product(p), large.multiply(small), clue)
        )
      }
  }

  test("the transform alone at the largest lengths: all-ones operands against their closed form") {
    // (2^a - 1)(2^b - 1) = 2^(a+b) - 2^a - 2^b + 1: every coefficient of the product is the largest
    // its count allows, the case the overflow argument bounds
    def ones(bits: Int) = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
    def closed(a: Int, b: Int) =
      BigInteger.ONE
        .shiftLeft(a + b)
        .subtract(BigInteger.ONE.shiftLeft(a))
        .subtract(BigInteger.ONE.shiftLeft(b))
        .add(BigInteger.ONE)
    val max = NumberTheoreticTransform.MaxLength
    Vector(17, 20, 21, 22).foreach { k =>
      val coefficients = 1 << k
      val a = 16 * (coefficients / 2 + 1)
      val b = 16 * (coefficients / 2)
      val plan = NumberTheoreticTransform.plan(ones(a), ones(b))
      assertEquals(
        plan.map(_.length),
        Some(math.min(coefficients, max)),
        s"the plan of 2^$k coefficients"
      )
      plan.foreach { p =>
        assertEquals(
          NumberTheoreticTransform.product(p),
          closed(a, b),
          s"all-ones of $a by $b bits"
        )
      }
    }
    // the square of all-ones at the largest length: 2^22 - 1 coefficients needed
    val square = NumberTheoreticTransform.plan(ones(16 * (max / 2)), ones(16 * (max / 2)))
    assertEquals(
      square.map(p => (p.length, p.square)),
      Some((max, true)),
      "the plan of the largest square"
    )
    square.foreach(p =>
      assertEquals(
        NumberTheoreticTransform.product(p),
        closed(16 * (max / 2), 16 * (max / 2)),
        "the largest all-ones square"
      )
    )
  }

  test(
    "pieces alone: every width against every size, the larger operand from one piece to hundreds"
  ) {
    val random = new SplittableRandom(4)
    for
      smallWords <- Vector(1, 2, 7, 40, 41, 120, 200)
      ratio <- Vector(1, 2, 3, 17, 300)
      shapes <- Vector(
        Shape.Random -> Shape.Random,
        Shape.AllOnes -> Shape.AllOnes,
        Shape.ZeroRuns -> Shape.Random,
        Shape.AbovePowerOfTwo -> Shape.BelowPowerOfTwo
      )
    do
      val small = operand(64 * smallWords - random.nextInt(64), shapes._2, random)
      val large = operand(64 * smallWords * ratio - random.nextInt(64), shapes._1, random)
      val width = ((small.bitLength + 31) >>> 5) << 2
      // pieces of a few bytes only while they number a few thousand
      val tiny = if large.bitLength <= 8 * 4096 then Vector(1, 3, 4) else Vector.empty
      (Vector(width, width + 1, width * 2) ++ tiny).foreach { w =>
        assertEquals(
          Multiplication.byPieces(large, small, Multiplication.Width(w).get),
          large.multiply(small),
          s"seed 4, pieces of $w bytes, ${describe(large)} by ${describe(small)}, $shapes"
        )
      }
  }

  // --- the dispatch, against the library ---------------------------------------------------------

  test("random products across the size classes, both signs, every shape") {
    val random = new SplittableRandom(5)
    val words = Vector(1, 2, 3, 8, 39, 40, 41, 64, 119, 120, 121, 240, 500, 1000, 2000, 3000)
    for
      sw <- words
      lw <- words if lw >= sw
      shape <- Shape.values.toVector
    do
      val x = signed(operand(64 * sw - random.nextInt(64), shape, random), random.nextBoolean())
      val y = signed(
        operand(
          64 * lw - random.nextInt(64),
          Shape.values(random.nextInt(Shape.values.length)),
          random
        ),
        random.nextBoolean()
      )
      agrees(x, y, s"seed 5, $shape")
  }

  test("squares, and operands equal in size, across the size classes") {
    val random = new SplittableRandom(6)
    Vector(1, 40, 41, 300, 2000, 3500, 4096, 6000, 8000).foreach { w =>
      Shape.values.foreach { shape =>
        val x = signed(operand(64 * w, shape, random), random.nextBoolean())
        agrees(x, x, s"seed 6, square of $w words, $shape")
        agrees(x, x.negate, s"seed 6, square of $w words with the other sign, $shape")
        agrees(x, operand(64 * w, Shape.Random, random), s"seed 6, $w words by $w words, $shape")
      }
    }
  }

  test(
    "highly unequal products: the smaller operand from one word to past the transform's threshold"
  ) {
    val random = new SplittableRandom(7)
    for
      sw <- Vector(1, 39, 40, 80, 400, Unequal / 64 - 1, Unequal / 64 + 1)
      lw <- Vector(sw * 2, sw * 2 + 1, sw * 9, 60000).filter(_ > sw)
    do
      val shape = Shape.values(random.nextInt(Shape.values.length))
      val x = signed(operand(64 * sw, shape, random), random.nextBoolean())
      val y = signed(operand(64 * lw, Shape.Random, random), random.nextBoolean())
      agrees(x, y, s"seed 7, $shape")
  }

  test("the operand sizes of the uplc-turbo program that computes 7^1290701 by squaring") {
    // 21 squarings and 12 products of unequal sizes, in 64-bit words, as profiled (#1475); the
    // operands here are random numbers of those sizes
    val random = new SplittableRandom(9)
    val squares =
      Vector(1, 2, 3, 6, 12, 23, 45, 90, 180, 360, 719, 1438, 2875, 5750, 11499, 22998, 45996)
    val products = Vector(
      45996 -> 1,
      5750 -> 45996,
      2875 -> 51746,
      1438 -> 54620,
      360 -> 56058,
      180 -> 56417,
      12 -> 56597,
      6 -> 56608,
      3 -> 56614,
      1 -> 56616,
      1 -> 56617
    )
    def sized(words: Int) = operand(64 * words - random.nextInt(64), Shape.Random, random)
    squares.foreach { w =>
      val x = sized(w)
      agrees(x, x, s"seed 9, the square of $w words")
    }
    products.foreach((a, b) => agrees(sized(a), sized(b), s"seed 9, $a words by $b words"))
  }

  test("the largest planned product and square: residues modulo four primes; commutativity") {
    val random = new SplittableRandom(8)
    val max = NumberTheoreticTransform.MaxLength
    Vector(
      (16 * (max / 2 + 1), 16 * (max / 2), "the largest product"),
      (16 * (max / 2), 16 * (max / 2), "the largest square")
    )
      .foreach { (a, b, what) =>
        val x = operand(a, Shape.Random, random)
        val y = if a == b then x else operand(b, Shape.ZeroRuns, random)
        assertEquals(kindOf(x, y), Kind.Transform, s"seed 8, $what")
        val product = Multiplication.product(x, y)
        assertEquals(
          product.bitLength >= a + b - 1 && product.bitLength <= a + b,
          true,
          s"seed 8, $what: its length"
        )
        residues(x, y, product, s"seed 8, $what")
        // the implementation against itself, not an oracle
        assertEquals(Multiplication.product(y, x), product, s"seed 8, $what: commutativity")
      }
  }

  test("transform lengths 2^20 and 2^21: random squares and products against BigInteger.multiply") {
    val random = new SplittableRandom(10)
    for
      k <- Vector(20, 21)
      fill <- Vector(0.6, 0.95)
    do
      val needed = ((1 << k) * fill).toInt
      val (x, y) = needing(needed, random)
      assertEquals(kindOf(x, y), Kind.Transform, s"seed 10, product of $needed coefficients")
      assertEquals(
        Multiplication.product(x, y),
        x.multiply(y),
        s"seed 10, product of $needed coefficients, 2^$k"
      )
      val square = operand(16 * (needed / 2), Shape.Random, random)
      assertEquals(kindOf(square, square), Kind.Transform, s"seed 10, square, 2^$k")
      assertEquals(
        Multiplication.product(square, square),
        square.multiply(square),
        s"seed 10, square of ${needed / 2} coefficients, 2^$k"
      )
  }

  test(
    "past the largest plan: the square takes the library, an unequal product pieces, both exact"
  ) {
    val random = new SplittableRandom(11)
    val max = NumberTheoreticTransform.MaxLength
    val past = operand(16 * (max / 2 + 1), Shape.Random, random)
    assertEquals(kindOf(past, past), Kind.Library, "seed 11, past the largest square")
    // unequal products of 2^22 + 1 coefficients, the smaller at UnequalTransformBits: all-ones
    // against their closed form, and random operands against the residues
    val small = (Unequal + 15) / 16
    val large = max + 2 - small
    def ones(bits: Int) = BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
    val (a, b) = (16 * large, 16 * small)
    val closed = BigInteger.ONE
      .shiftLeft(a + b)
      .subtract(BigInteger.ONE.shiftLeft(a))
      .subtract(BigInteger.ONE.shiftLeft(b))
      .add(BigInteger.ONE)
    assertEquals(kindOf(ones(a), ones(b)), Kind.Pieces, "seed 11, all-ones past the plan")
    assertEquals(
      Multiplication.product(ones(a), ones(b)),
      closed,
      "seed 11, all-ones past the plan"
    )
    val x = operand(a, Shape.Random, random)
    val y = operand(b, Shape.Random, random).negate
    assertEquals(kindOf(x, y), Kind.Pieces, "seed 11, random past the plan")
    val product = Multiplication.product(x, y)
    assertEquals(product.signum, -1, "seed 11, random past the plan: the sign")
    residues(x, y, product, "seed 11, random past the plan")
  }

  test("past BigInteger's range the product throws ArithmeticException, as the library's does") {
    // a product of more than 2^31 bits, past the most a BigInteger holds; no budget reaches it. Two
    // distinct operands, which the JDK refuses at once (its square of one value computes for tens of
    // seconds before it refuses, on main as here)
    val x = BigInteger.ONE.shiftLeft(1 << 30)
    val y = BigInteger.ONE.shiftLeft((1 << 30) + 5)
    intercept[ArithmeticException](x.multiply(y))
    intercept[ArithmeticException](Multiplication.product(x, y))
    intercept[ArithmeticException](Multiplication(BigInt(x), BigInt(y)))
  }

  test("pieces of every width, 1 byte, the length, past it and Int.MaxValue, are exact") {
    val random = new SplittableRandom(12)
    val three = BigInteger.valueOf(3)
    val x100 = BigInteger.valueOf(0x100)
    val length = x100.toByteArray.length
    Vector(1, length, length + 1, Int.MaxValue).foreach { w =>
      assertEquals(
        Multiplication.byPieces(x100, three, Multiplication.Width(w).get),
        BigInteger.valueOf(0x300),
        s"0x100 * 3 in pieces of $w bytes"
      )
    }
    val large = operand(64 * 300, Shape.Random, random)
    val small = operand(64 * 41, Shape.Random, random)
    val bytes = large.toByteArray.length
    Vector(1, bytes - 1, bytes, bytes + 1, Int.MaxValue).foreach { w =>
      assertEquals(
        Multiplication.byPieces(large, small, Multiplication.Width(w).get),
        large.multiply(small),
        s"seed 12, 300 words by 41 in pieces of $w bytes"
      )
    }
    assertEquals(Multiplication.Width(0), None, "a width of 0")
    assertEquals(Multiplication.Width(-1), None, "a negative width")
  }
