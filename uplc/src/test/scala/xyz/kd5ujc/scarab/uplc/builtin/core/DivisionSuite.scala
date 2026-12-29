// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.core

import java.math.BigInteger
import java.util.SplittableRandom
import scala.concurrent.duration.*

import Division.Method

/** `Division` (#1403, an Optimisation) against the path it stands beside, `BigInteger` 's division,
  * whose results the reference suites of the four division builtins already hold to the
  * reference's. Every case is compared with `BigInteger`, with every combination of signs, and
  * against the identity `x = q y + r` with `0 <= |r| < |y|`, which no division takes part in.
  *
  * The rare branches of the limb division happen once in about `2^64` random digits. Each has a
  * test of its own whose operands are built to reach it, and which shows that they do: [[Model]]
  * states the condition of the branch in `BigInteger` arithmetic, from the algorithm's definition
  * and not from its code.
  *
  * The cases are fixed: each test draws from a `SplittableRandom` of its own seed, which its
  * failure names. Sizes are in 64-bit words unless they are given in bits.
  */
final class DivisionSuite extends munit.FunSuite:
  override val munitTimeout: Duration = 5.minutes

  private val Base = BigInteger.ONE.shiftLeft(64)
  private val Ones = Base.subtract(BigInteger.ONE)
  private val Half = BigInteger.ONE.shiftLeft(63)

  /** The magnitude of 64-bit words, the most significant first. */
  private def of(words: BigInteger*): BigInteger =
    words.foldLeft(BigInteger.ZERO)((acc, w) => acc.shiftLeft(64).add(w))

  private def word(n: Long): BigInteger = BigInteger.valueOf(n)

  private def random(bits: Int, from: SplittableRandom): BigInteger =
    val bytes = new Array[Byte]((bits + 7) / 8)
    from.nextBytes(bytes)
    BigInteger(1, bytes).mod(BigInteger.ONE.shiftLeft(bits)).setBit(bits - 1)

  /** The shapes an operand of a given size is drawn in. */
  private enum Shape:
    case Random, AllOnes, PowerOfTwo, AbovePowerOfTwo, OnesOverZeros, Sparse

  /** A positive operand of exactly `bits` bits in `shape`. */
  private def operand(bits: Int, shape: Shape, from: SplittableRandom): BigInteger =
    val top = BigInteger.ONE.shiftLeft(bits - 1)
    shape match
      case Shape.Random          => random(bits, from)
      case Shape.AllOnes         => BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
      case Shape.PowerOfTwo      => top
      case Shape.AbovePowerOfTwo => top.setBit(0)
      case Shape.OnesOverZeros =>
        val low = bits / 2
        BigInteger.ONE.shiftLeft(bits - low).subtract(BigInteger.ONE).shiftLeft(low)
      case Shape.Sparse =>
        (0 until 1 + from.nextInt(6)).foldLeft(top)((acc, _) => acc.setBit(from.nextInt(bits)))

  private def describe(x: BigInteger): String =
    if x.bitLength <= 512 then x.toString(16) else s"${x.signum * x.abs.bitLength} bits"

  private def checked(q: BigInt, r: BigInt, x: BigInteger, y: BigInteger, clue: String): Unit =
    assertEquals(q, BigInt(x.divide(y)), s"$clue: the quotient")
    assertEquals(r, BigInt(x.remainder(y)), s"$clue: the remainder")
    assertEquals(q * BigInt(y) + r, BigInt(x), s"$clue: x = q y + r")
    assert(r.abs < BigInt(y).abs, s"$clue: |r| < |y|")
    assert(r.signum == 0 || r.signum == x.signum, s"$clue: the remainder has the sign of x")

  private def signs(x: BigInteger, y: BigInteger): Vector[(BigInteger, BigInteger)] =
    for a <- Vector(x, x.negate); b <- Vector(y, y.negate) yield (a, b)

  /** The four divisions, whichever method the dispatch chooses. */
  private def agrees(x: BigInteger, y: BigInteger, clue: => String): Unit =
    signs(x, y).foreach { (a, b) =>
      val what = s"$clue: ${describe(a)} by ${describe(b)}"
      checked(Division.quotient(a, b), Division.remainder(a, b), a, b, what)
      // Euclid's division, with a remainder that is never negative, as the outside definition
      val least = BigInt(a.mod(b.abs))
      val modulus = if least.signum != 0 && b.signum < 0 then least + BigInt(b) else least
      assertEquals(Division.modulus(a, b), modulus, s"$what: mod")
      assertEquals(Division.divide(a, b), (BigInt(a) - modulus) / BigInt(b), s"$what: div")
    }

  /** The limb division alone, below and above the sizes the dispatch gives it. */
  private def limbs(x: BigInteger, y: BigInteger, clue: => String): Unit =
    signs(x, y).foreach { (a, b) =>
      val what = s"$clue: ${describe(a)} by ${describe(b)} on limbs"
      Division.plan(a, b) match
        case None => assert(a.abs.bitLength < b.abs.bitLength, s"$what: no plan")
        case Some(plan) =>
          val divided = plan.divided
          checked(divided.quotient, divided.remainder, a, b, what)
    }

  /** What the algorithm meets on the way, from its definition. */
  private object Model:
    /** Which way the first estimate of a digit misses it, and what the two tests then do. */
    final case class Estimate(oneTooLarge: Boolean, stillHoldsDivisor: Boolean)

    /** The estimate of `(a, b, c)` over `(high, low)`: with `q1 2^64 + q0 = v a + 2^64 a + b`, it
      * is `q1 + 1`. The first test compares the top half of the rest under it, modulo `2^128`, with
      * `q0`; the second, whether the rest that leaves holds the divisor.
      */
    def estimate(
        a: BigInteger,
        b: BigInteger,
        c: BigInteger,
        high: BigInteger,
        low: BigInteger
    ): Estimate =
      val d = of(high, low)
      val v = Base.pow(3).subtract(BigInteger.ONE).divide(d).subtract(Base)
      val sum = v.multiply(a).add(of(a, b))
      val q1 = sum.shiftRight(64)
      val q0 = sum.mod(Base)
      val square = Base.pow(2)
      val rest = of(a, b, c).subtract(q1.add(BigInteger.ONE).multiply(d)).mod(square)
      val large = rest.shiftRight(64).compareTo(q0) >= 0
      val after = if large then rest.add(d).mod(square) else rest
      Estimate(large, after.compareTo(d) >= 0)

    /** The same of `(rest, next)` over the one word `d`: with `q1 2^64 + q0 = v rest + 2^64 rest +
      * next`, it is `q1 + 1`, and the first test is whether the rest under it, modulo `2^64`, is
      * more than `q0`.
      */
    def limbEstimate(x: BigInteger, d: BigInteger): Estimate =
      val v = Base.pow(2).subtract(BigInteger.ONE).divide(d).subtract(Base)
      val sum = v.multiply(x.shiftRight(64)).add(x)
      val q1 = sum.shiftRight(64)
      val rest = x.subtract(q1.add(BigInteger.ONE).multiply(d)).mod(Base)
      val large = rest.compareTo(sum.mod(Base)) > 0
      val after = if large then rest.add(d).mod(Base) else rest
      Estimate(large, after.compareTo(d) >= 0)

    /** A step of the division: whether the top limbs of the rest are the divisor's own, and whether
      * the digit of the top limbs alone is one more than the digit.
      */
    final case class Step(topsEqual: Boolean, addsBack: Boolean)

    /** The steps of `x` by `y`, for a divisor that fills its limbs. */
    def steps(x: BigInteger, y: BigInteger): Vector[Step] =
      val width = y.bitLength / 64
      require(y.bitLength % 64 == 0 && width >= 2, "a divisor of whole limbs")
      val tops = y.shiftRight(64 * (width - 2))
      val count = (x.bitLength + 63) / 64
      (count - 1 to 0 by -1)
        .foldLeft((BigInteger.ZERO, Vector.empty[Step])) { case ((rest, done), i) =>
          val whole = rest.shiftLeft(64).add(x.shiftRight(64 * i).mod(Base))
          val equal = rest.shiftRight(64 * (width - 2)) == tops
          val fromTops = whole.shiftRight(64 * (width - 2)).divide(tops).min(Ones)
          val digit = whole.divide(y)
          assert(
            fromTops == digit || fromTops == digit.add(BigInteger.ONE),
            "an estimate from the top limbs is the digit or one more"
          )
          (whole.subtract(digit.multiply(y)), done :+ Step(equal, fromTops != digit))
        }
        ._2

  // --- the method chosen -------------------------------------------------------------------------

  private def onLimbs(x: BigInteger, y: BigInteger): Boolean = Division.method(x, y) match
    case Method.Library  => false
    case Method.Limbs(_) => true

  test("the method on both sides of each bound, and the results the same") {
    val from = new SplittableRandom(1)
    val product = Division.SmallestProduct.toInt
    val quotient = Division.SmallestQuotient
    val longest = Division.LongestDivisor
    // the divisor at which the bound of the quotient and that of the product meet
    val corner = product / quotient
    // the divisor's words, the quotient's, and whether they are divided on limbs
    val sizes = Vector(
      (1, Division.SmallestByOneWord - 1, false),
      (1, Division.SmallestByOneWord, true),
      (1, Division.SmallestByOneWord + 1, true),
      (2, product / 2 - 1, false),
      (2, product / 2, true),
      (3, product / 3 - 1, false),
      (3, product / 3, true),
      (corner - 1, quotient, false),
      (corner, quotient - 1, false),
      (corner, quotient, true),
      (corner, quotient + 1, true),
      (longest - 1, quotient, true),
      (longest, quotient - 1, false),
      (longest, quotient, true),
      (longest + 1, quotient, false),
      (longest, 4096, true),
      (longest + 1, 4096, false)
    )
    for
      (divisor, more, expected) <- sizes
      // about the fewest and the most bits of those words; minus one is of none
      bits <- Vector[Int => Int](64 * _ - 61, 64 * _)
      shape <- Vector(Shape.Random, Shape.AllOnes, Shape.AbovePowerOfTwo)
    do
      val x = operand(bits(divisor + more), shape, from)
      val y = operand(bits(divisor), Shape.Random, from)
      val clue = s"seed 1, $divisor words into a quotient of $more"
      // the fewest bits of a divisor of one word are too few for limbs
      val enough = expected && y.bitLength > 32
      signs(x, y).foreach((a, b) => assertEquals(onLimbs(a, b), enough, s"$clue: on limbs"))
      agrees(x, y, clue)
  }

  test("a divisor of one digit of BigInteger's, 32 bits, is left to it, and one of 33 is not") {
    val from = new SplittableRandom(15)
    val x = random(64 * (Division.SmallestByOneWord + 1), from).setBit(0)
    for
      (bits, expected) <- Vector((1, false), (31, false), (32, false), (33, true), (64, true))
      shared <- Vector(0, 5, 64)
    do
      val (a, b) = (x.shiftLeft(shared), random(bits, from).setBit(0).shiftLeft(shared))
      assertEquals(onLimbs(a, b), expected, s"seed 15, $bits bits over a power of $shared")
      agrees(a, b, s"seed 15, $bits bits")
  }

  /** `2^(64 k)` and its neighbours: of `k` words below it, and of `k + 1` from it on. */
  private def around(k: Int): Vector[(BigInteger, Int)] =
    val power = BigInteger.ONE.shiftLeft(64 * k)
    Vector(
      power.subtract(BigInteger.ONE) -> k,
      power -> (k + 1),
      power.add(BigInteger.ONE) -> (k + 1)
    )

  test("the method is by magnitudes: powers of the base and their neighbours, of either sign") {
    val one = Division.SmallestByOneWord
    val longest = Division.LongestDivisor
    val sizes = Vector((1, one), (2, 1536), (32, 96), (longest, 96), (longest, 512))
    for
      (divisor, quotient) <- sizes
      (y, yWords) <- around(divisor) ++ around(divisor - 1)
      (x, xWords) <- around(divisor + quotient) ++ around(divisor + quotient - 1)
      if y.signum > 0
    do
      val shared = math.min(x.getLowestSetBit, y.getLowestSetBit)
      val yReduced = (y.bitLength - shared + 63) / 64
      val more = (x.bitLength - shared + 63) / 64 - yReduced
      if shared == 0 then assertEquals((yReduced, yReduced + more), (yWords, xWords))
      val expected =
        if yReduced == 1 then y.bitLength - shared > 32 && more >= one
        else more >= 96 && yReduced <= longest && more * yReduced >= 3072
      val clue = s"about $divisor words into a quotient of $quotient"
      signs(x, y).foreach((a, b) =>
        assertEquals(onLimbs(a, b), expected, s"$clue, signs ${a.signum} and ${b.signum}")
      )
      agrees(x, y, clue)
  }

  test("the common power of two is taken out of both sizes, not of one") {
    def odd(words: Int): BigInteger = BigInteger.ONE.shiftLeft(64 * words - 1).setBit(0)
    val divisor = 32
    val quotient = Division.SmallestQuotient
    // each a word to one side of the bounds: taken from one size only, the word crosses them
    val pairs = Vector(
      (odd(divisor + quotient - 1), odd(divisor), false),
      (odd(divisor + quotient), odd(divisor), true),
      (odd(Division.LongestDivisor + quotient), odd(Division.LongestDivisor), true),
      (odd(1 + Division.SmallestByOneWord), odd(1), true),
      (odd(Division.SmallestByOneWord), odd(1), false)
    )
    for (x, y, expected) <- pairs; shared <- Vector(0, 64, 640) do
      val clue = s"${x.bitLength} by ${y.bitLength} bits, over a power of $shared"
      signs(x.shiftLeft(shared), y.shiftLeft(shared)).foreach((a, b) =>
        assertEquals(onLimbs(a, b), expected, s"$clue, signs ${a.signum} and ${b.signum}")
      )
      agrees(x.shiftLeft(shared), y.shiftLeft(shared), clue)
  }

  test("the longest dividend that is divided on limbs") {
    val most = 1 << 30
    assertEquals(Vector(most - 1, most, most + 1).map(Division.fits), Vector(true, true, false))
  }

  test("exact divisions and their neighbours, on both sides of the bounds, by the dispatch") {
    val from = new SplittableRandom(11)
    val corner = Division.SmallestProduct.toInt / Division.SmallestQuotient
    for
      divisor <- Vector(corner - 1, corner, Division.LongestDivisor, Division.LongestDivisor + 1)
      quotient <- Vector(Division.SmallestQuotient - 1, Division.SmallestQuotient)
    do
      val y = random(64 * divisor - 7, from)
      val exact = random(64 * quotient, from).multiply(y)
      Vector(exact.subtract(BigInteger.ONE), exact, exact.add(BigInteger.ONE))
        .foreach(agrees(_, y, s"seed 11, $divisor words into a quotient of $quotient"))
      agrees(y, y, "seed 11, equal operands")
      agrees(y.subtract(BigInteger.ONE), y, "seed 11, one less than the divisor")
  }

  test("zero, one, minus one and small operands, and a zero divisor has no plan") {
    val from = new SplittableRandom(2)
    val big = random(64 * 100, from)
    for
      x <- Vector(BigInteger.ZERO, BigInteger.ONE, BigInteger.TWO, word(Long.MaxValue), Half, big)
      y <- Vector(BigInteger.ONE, BigInteger.TWO, word(Long.MaxValue), Half, big)
    do agrees(x, y, "seed 2")
    assertEquals(Division.plan(big, BigInteger.ZERO).isDefined, false, "a zero divisor")
    assertEquals(onLimbs(big, BigInteger.ZERO), false, "a zero divisor is left to the library")
  }

  // --- the limb division, at every size class ----------------------------------------------------

  test("the limb division alone: sizes from one word to hundreds, in every pair of shapes") {
    val from = new SplittableRandom(3)
    for
      yWords <- Vector(1, 2, 3, 4, 7, 40, 130)
      extra <- Vector(0, 1, 2, 9, 60)
      xShape <- Shape.values.toVector
      yShape <- Shape.values.toVector
    do
      val yBits = 64 * yWords - from.nextInt(64)
      val xBits = 64 * (yWords + extra) - from.nextInt(64)
      val x = operand(math.max(xBits, yBits), xShape, from)
      limbs(x, operand(yBits, yShape, from), s"seed 3, $xShape by $yShape")
  }

  test("the limb division alone: exact divisions, and one less and one more than exact") {
    val from = new SplittableRandom(4)
    for yWords <- Vector(1, 2, 3, 40); qWords <- Vector(1, 2, 3, 40) do
      val y = random(64 * yWords - from.nextInt(64), from)
      val product = random(64 * qWords, from).multiply(y)
      Vector(product.subtract(BigInteger.ONE), product, product.add(BigInteger.ONE))
        .foreach(limbs(_, y, "seed 4"))
  }

  test("normalisation: every shift of a divisor of one, two and three words") {
    val from = new SplittableRandom(5)
    for words <- 1 to 3; bits <- 64 * words - 63 to 64 * words do
      // odd, so that no power of two is taken out of both
      val y = random(bits, from).setBit(0)
      val x = random(64 * 6 + from.nextInt(64), from)
      val expected = 64 * words - bits
      assertEquals(Division.plan(x, y).map(_.shift), Some(expected), s"the shift of $bits bits")
      assertEquals(Division.plan(x, y).map(_.width), Some(words), s"$bits bits")
      limbs(x, y, "seed 5")
      limbs(x, BigInteger.ONE.shiftLeft(bits - 1), "seed 5, a power of two")
  }

  // --- the rare branches -------------------------------------------------------------------------

  private def digit(
      a: BigInteger,
      b: BigInteger,
      c: BigInteger,
      high: BigInteger,
      low: BigInteger
  ): BigInteger =
    val inverse = Division.reciprocal(high.longValue, low.longValue)
    val d = Division
      .digit(a.longValue, b.longValue, c.longValue, high.longValue, low.longValue, inverse)
    word(d).mod(Base)

  /** Words at the ends of their range, where the estimate of a digit misses it. */
  private val Extremes: Vector[BigInteger] = Vector(
    BigInteger.ZERO,
    BigInteger.ONE,
    BigInteger.TWO,
    Half.subtract(BigInteger.ONE),
    Half,
    Half.add(BigInteger.ONE),
    Ones.subtract(BigInteger.ONE),
    Ones
  )

  /** The digits of extreme and of random words, by what the estimate of each meets. */
  private lazy val digits: Map[Model.Estimate, Vector[Vector[BigInteger]]] =
    val from = new SplittableRandom(6)
    val extreme = for
      high <- Extremes.filter(_.testBit(63))
      low <- Extremes
      a <- Extremes
      b <- Extremes
      c <- Extremes
      if of(a, b).compareTo(of(high, low)) < 0
    yield Vector(a, b, c, high, low)
    val drawn = Vector.fill(20000) {
      val d = random(128, from)
      val top = random(128, from).mod(d)
      Vector(
        top.shiftRight(64),
        top.mod(Base),
        random(64, from),
        d.shiftRight(64),
        d.mod(Base)
      )
    }
    (extreme ++ drawn).groupBy {
      case Vector(a, b, c, high, low) => Model.estimate(a, b, c, high, low)
      case other                      => fail(s"$other")
    }

  private def digitsOf(oneTooLarge: Boolean, stillHoldsDivisor: Boolean): Unit =
    val cases = digits.getOrElse(Model.Estimate(oneTooLarge, stillHoldsDivisor), Vector.empty)
    assert(cases.nonEmpty, "no case reaches the branch")
    cases.foreach {
      case Vector(a, b, c, high, low) =>
        assertEquals(
          digit(a, b, c, high, low),
          of(a, b, c).divide(of(high, low)),
          s"seed 6, the digit of ${of(a, b, c).toString(16)} by ${of(high, low).toString(16)}"
        )
      case other => fail(s"$other")
    }

  test("a digit whose estimate is right") {
    digitsOf(oneTooLarge = false, stillHoldsDivisor = false)
  }

  test("a digit whose estimate is one too large") {
    digitsOf(oneTooLarge = true, stillHoldsDivisor = false)
  }

  test("a digit whose estimate is one too small") {
    digitsOf(oneTooLarge = false, stillHoldsDivisor = true)
  }

  test("a digit whose estimate is right but tests as one too large, and is put back") {
    digitsOf(oneTooLarge = true, stillHoldsDivisor = true)
  }

  /** Two-word dividends of a divisor of one word whose last digit has an estimate of each kind. */
  private lazy val limbDigits: Map[Model.Estimate, Vector[(BigInteger, BigInteger)]] =
    val from = new SplittableRandom(12)
    val extreme = for
      d <- Extremes.filter(_.testBit(63))
      rest <- Extremes ++ Vector(d.subtract(BigInteger.ONE), d.subtract(BigInteger.TWO))
      next <- Extremes :+ d
      if rest.compareTo(d) < 0
    yield (of(rest, next), d)
    val drawn = Vector.fill(20000) {
      val d = random(64, from)
      (of(random(64, from).mod(d), random(64, from)), d)
    }
    (extreme ++ drawn).groupBy(Model.limbEstimate)

  private def limbDigitsOf(oneTooLarge: Boolean, stillHoldsDivisor: Boolean): Unit =
    val cases = limbDigits.getOrElse(Model.Estimate(oneTooLarge, stillHoldsDivisor), Vector.empty)
    assert(cases.nonEmpty, "no case reaches the branch")
    cases.foreach((x, d) => limbs(x, d, "seed 12, a divisor of one word"))

  test("a divisor of one word: a digit whose estimate is right") {
    limbDigitsOf(oneTooLarge = false, stillHoldsDivisor = false)
  }

  test("a divisor of one word: a digit whose estimate is one too large") {
    limbDigitsOf(oneTooLarge = true, stillHoldsDivisor = false)
  }

  test("a divisor of one word: a digit whose estimate is one too small") {
    limbDigitsOf(oneTooLarge = false, stillHoldsDivisor = true)
  }

  test("a divisor of one word: a digit that is right but tests as too large, and is put back") {
    limbDigitsOf(oneTooLarge = true, stillHoldsDivisor = true)
  }

  test("the divisor is added back: at the first digit, at the last, at each, with a long carry") {
    val from = new SplittableRandom(7)
    val tops = Vector(of(Half, BigInteger.ZERO), of(Half, Ones), of(Ones, Ones), random(128, from))
    for top <- tops; words <- 1 to 5 do
      // the limbs below the top two all ones: the rest falls as far short as it can
      val y =
        top.shiftLeft(64 * words).add(BigInteger.ONE.shiftLeft(64 * words).subtract(BigInteger.ONE))
      // the top three limbs hold `factor` times the divisor's top two, and nothing is below them
      def short(factor: BigInteger): BigInteger = factor.multiply(top).shiftLeft(64 * words)
      Vector(BigInteger.ONE, BigInteger.TWO, Half, Ones).foreach { factor =>
        val clue = s"seed 7, ${factor.toString(16)} times the top limbs of ${describe(y)}"
        val last = short(factor)
        assertEquals(Model.steps(last, y).lastOption.map(_.addsBack), Some(true), clue)
        limbs(last, y, clue)
        val first = last.shiftLeft(64 * 3).add(random(64 * 3, from))
        val steps = Model.steps(first, y)
        assert(steps.dropRight(3).lastOption.exists(_.addsBack), s"$clue: not at the first digit")
        limbs(first, y, s"$clue, then three digits more")
      }
  }

  test("the divisor is added back at two digits in a row, and at every digit") {
    val y = of(Half, BigInteger.ZERO, Ones)
    val twice = of(Half.add(BigInteger.ONE), Ones).multiply(y).subtract(BigInteger.ONE)
    assertEquals(Model.steps(twice, y).takeRight(2).map(_.addsBack), Vector(true, true))
    limbs(twice, y, "just below a multiple")
    // every digit two short of the base, over what leaves the same again
    val two = Base.subtract(BigInteger.TWO)
    val rest = y.multiply(two).divide(Ones)
    val each = of(Vector.fill(40)(two)*).multiply(y).add(rest)
    assertEquals(Model.steps(each, y).takeRight(40).map(_.addsBack), Vector.fill(40)(true))
    limbs(each, y, "forty digits two short of the base")
  }

  // --- what takes less than the operands' sizes say ------------------------------------------------

  test("a quotient with digits of zero: all but the first, runs of them, and the last") {
    val from = new SplittableRandom(13)
    for words <- Vector(1, 2, 3, 32); zeros <- Vector(1, 2, 7, 96) do
      val y = random(64 * words, from).setBit(0)
      val multiple = y.shiftLeft(64 * zeros)
      Vector(
        multiple,
        multiple.add(y),
        multiple.add(y).subtract(BigInteger.ONE),
        multiple.shiftLeft(64 * zeros).add(multiple).add(random(64 * words - 1, from))
      ).foreach(limbs(_, y, s"seed 13, $zeros digits of zero"))
  }

  test("a power of two in both operands is taken out of the sizes, and put back in the remainder") {
    val from = new SplittableRandom(14)
    for
      words <- Vector(1, 2, 3, 32)
      shared <- Vector(1, 63, 64, 65, 95, 96, 97, 640)
      apart <- Vector(-1, 0, 1)
    do
      val y = random(64 * words, from).setBit(0)
      val x = random(64 * (words + 9), from).setBit(0)
      val clue = s"seed 14, a power of $shared bits"
      val (a, b) = (x.shiftLeft(shared), y.shiftLeft(math.max(0, shared + apart)))
      assertEquals(
        Division.plan(x.shiftLeft(shared), y.shiftLeft(shared)).map(_.width),
        Some(words)
      )
      limbs(a, b, clue)
  }

  test("the top limbs of the rest equal to the divisor's: the digit is all ones") {
    val from = new SplittableRandom(8)
    val tops = Vector(of(Half, BigInteger.ZERO), of(Ones, Ones), random(128, from))
    for top <- tops; words <- 1 to 4 do
      val y = top.shiftLeft(64 * words).add(random(64 * words, from))
      // the largest rest a step can start from, and a limb of zero or of ones under it
      val rest = y.subtract(BigInteger.ONE)
      Vector(BigInteger.ZERO, Ones).foreach { next =>
        val x = rest.shiftLeft(64).add(next)
        val clue = s"seed 8, ${next.toString(16)} under the divisor ${describe(y)} less one"
        assertEquals(Model.steps(x, y).lastOption.map(_.topsEqual), Some(true), clue)
        assertEquals(x.divide(y), Ones, s"$clue: the digit")
        limbs(x, y, clue)
      }
  }

  test("a divisor of ones, of a top limb of ones, and the least top limb") {
    val from = new SplittableRandom(9)
    for words <- 2 to 6; extra <- 0 to 5 do
      val low = 64 * (words - 1)
      val ones = BigInteger.ONE.shiftLeft(64 * words).subtract(BigInteger.ONE)
      val divisors = Vector(
        ones,
        Ones.shiftLeft(low),
        Ones.shiftLeft(low).setBit(0),
        Ones.shiftLeft(low).add(random(low, from)),
        Half.shiftLeft(low),
        Half.shiftLeft(low).add(BigInteger.ONE.shiftLeft(low).subtract(BigInteger.ONE))
      )
      val dividends = Vector(
        BigInteger.ONE.shiftLeft(64 * (words + extra)).subtract(BigInteger.ONE),
        BigInteger.ONE.shiftLeft(64 * (words + extra)),
        random(64 * (words + extra), from)
      )
      for y <- divisors; x <- dividends do limbs(x, y, "seed 9")
  }

  // --- the largest sizes ---------------------------------------------------------------------------

  test("the dispatch at the sizes a budget pays for, and past them") {
    val from = new SplittableRandom(10)
    val sizes = Vector(
      (8, 1),
      (2048, 1),
      (2048, 8),
      (4096, 40),
      (4096, 399),
      (4096, 401),
      (4096, 2048),
      (4096, 4000),
      (4096, 4096),
      (60000, 3),
      (60000, 300)
    )
    for (xWords, yWords) <- sizes; shape <- Vector(Shape.Random, Shape.AllOnes, Shape.Sparse) do
      val x = operand(64 * xWords, shape, from)
      val y = operand(64 * yWords - from.nextInt(64), shape, from)
      agrees(x, y, s"seed 10, $xWords by $yWords words, $shape")
  }
