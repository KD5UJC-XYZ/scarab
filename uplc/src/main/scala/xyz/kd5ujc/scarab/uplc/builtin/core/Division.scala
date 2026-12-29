// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.core

import java.math.BigInteger
import java.nio.ByteBuffer

/** The four divisions of integers: `div`, `mod`, `quot` and `rem` on `Integer`, which
  * `divideInteger`, `modInteger`, `quotientInteger` and `remainderInteger` denote
  * (`toBuiltinMeaning`, `PlutusCore/Default/Builtins.hs:1144-1203`, plutus 1.70.0.0 `507cab8c`) and
  * which GHC computes with GMP: `mpn_tdiv_qr`, for the quotient or the remainder alone too, and
  * `mpn_divrem_1` or `mpn_mod_1` by a divisor of one word (`ghc-bignum`,
  * `GHC/Num/Backend/GMP.hs:243-306` and `cbits/gmp_wrappers.c:343-387`, GHC 9.10.3).
  *
  * There are two ways to divide. `BigInteger` 's, as before, is the one of every size but those at
  * which schoolbook division on 64-bit limbs measured clearly faster for random digits, a quarter
  * of the multiplications of `BigInteger` 's on 32-bit ones (#1403, an Optimisation,
  * `docs/performance.md` section 79). A quotient of zeros, of ones or of half digits, which no size
  * tells, `BigInteger` can compute in less time than the limbs take; that cost is part of what was
  * approved. [[method]] is the one place where the way is chosen, by the operands' sizes without
  * the power of two they have in common, so the choice changes the time of a division and the
  * memory it allocates, and no result, charged cost or failure (`DivisionSuite`, the fuzz target
  * `integer-division`). Both give the quotient rounded towards zero and the remainder that goes
  * with it, and [[divide]] and [[modulus]] round either the same.
  *
  * The schoolbook division is Knuth's algorithm D (The Art of Computer Programming 2, 4.3.1) in
  * GMP's form (`mpn_sbpi1_div_qr`): the divisor is shifted until its top bit is set
  * ([[Division.Plan]]), and each digit of the quotient is estimated from the three top limbs of
  * what is left and the two top limbs of the divisor ([[Division.digit]]). Such an estimate is the
  * digit or one more, and when it is one more the subtraction goes below zero and the divisor is
  * added back once ([[Division.Plan.byLimbs]]). A divisor of one limb needs no more than the
  * estimate of each digit, put right by itself ([[Division.Plan.byLimb]]).
  *
  * The cost is the costing's, of the operands' sizes, spent before the denotation runs, and the
  * divisor is tested for zero before it comes here, as before.
  */
object Division:

  /** How a division is computed. */
  enum Method:
    /** `BigInteger`'s own division of the operands as given. */
    case Library

    /** Schoolbook division on 64-bit limbs. */
    case Limbs(plan: Plan)

  // The bounds within which a division is on limbs, in 64-bit words, the quotient's length being the
  // dividend's less the divisor's. `DivisionTimeMain` times both ways on a grid of sizes around them.

  /** The fewest words of a quotient. A shorter one costs `BigInteger` less than its length says. */
  private[scarab] val SmallestQuotient: Int = 96

  /** The most words of a divisor. `BigInteger` divides by a longer one with Burnikel and Ziegler's
    * algorithm, whose time grows more slowly than the product of the lengths.
    */
  private[scarab] val LongestDivisor: Int = 128

  /** The fewest products of limbs for a divisor of two words or more, its words times the
    * quotient's: for fewer, the conversions to limbs and back take too much of the time.
    */
  private[scarab] val SmallestProduct: Long = 3072

  /** The fewest words of a quotient by a divisor of one, whose own algorithm costs less. */
  private[scarab] val SmallestByOneWord: Int = 1024

  /** The fewest bits of a divisor of one word. `BigInteger` divides by one of 32 bits or fewer, one
    * of its own digits, faster than by any other.
    */
  private[scarab] val SmallestOneWord: Int = 33

  /** The most bits of a dividend, so that no shift or length here overflows: far more than any
    * budget pays for.
    */
  private[scarab] val LargestBits: Int = 1 << 30

  /** `x div y`, rounded towards negative infinity, for `y` other than zero. */
  def divide(x: BigInt, y: BigInt): BigInt =
    val (q, r) =
      if short(x) then x /% y
      else onLimbs(x, y).fold(x /% y)(d => (d.quotient, d.remainder))
    if r.signum != 0 && r.signum != y.signum then q - 1 else q

  /** `x mod y`, zero or of the sign of `y`, for `y` other than zero. */
  def modulus(x: BigInt, y: BigInt): BigInt =
    val r = remainder(x, y)
    if r.signum != 0 && r.signum != y.signum then r + y else r

  /** `x quot y`, rounded towards zero, for `y` other than zero. */
  def quotient(x: BigInt, y: BigInt): BigInt =
    if short(x) then x / y else onLimbs(x, y).fold(x / y)(_.quotient)

  /** `x rem y`, zero or of the sign of `x`, for `y` other than zero. */
  def remainder(x: BigInt, y: BigInt): BigInt =
    if short(x) then x % y else onLimbs(x, y).fold(x % y)(_.remainder)

  /** Whether a dividend is too short for any division on limbs, as nearly all are: the test that
    * spares them everything else.
    */
  private def short(x: BigInt): Boolean = bits(x) <= 64 * SmallestQuotient

  /** The division on limbs, unless it is `BigInteger` 's. */
  private def onLimbs(x: BigInt, y: BigInt): Option[Divided] =
    method(x, y) match
      case Method.Library     => None
      case Method.Limbs(plan) => Some(plan.divided)

  /** The bits of the magnitude of `n`. `bitLength` is one less for the negative of a power of two,
    * whose lowest bit set is the magnitude's only one.
    */
  private def bits(n: BigInt): Int =
    val length = n.bitLength
    if n.signum < 0 && n.lowestSetBit == length then length + 1 else length

  private def words(bits: Int): Int = (bits + 63) >>> 6

  /** The power of two that both operands hold, for a dividend and a divisor other than zero. */
  private def common(x: BigInt, y: BigInt): Int = math.min(x.lowestSetBit, y.lowestSetBit)

  /** The method of `x` by `y`, by the sizes of their magnitudes once the power of two they have in
    * common is taken out, as the limbs take it out. `BigInteger` 's division by Knuth's algorithm
    * does too, for a dividend of six of its 32-bit digits or more and three or more of zeros in
    * common (`MutableBigInteger.java:1305-1317`, jdk-25.0.4.1+1).
    */
  private[scarab] def method(x: BigInt, y: BigInt): Method =
    val shared = common(x, y)
    val left = bits(y) - shared
    val divisor = words(left)
    val quotient = words(bits(x) - shared) - divisor
    val long =
      if divisor == 1 then left >= SmallestOneWord && quotient >= SmallestByOneWord
      else
        quotient >= SmallestQuotient && divisor <= LongestDivisor &&
        quotient.toLong * divisor >= SmallestProduct
    if long then plan(x, y).fold(Method.Library)(Method.Limbs(_))
    else Method.Library

  /** The division of `x` by `y` on limbs, unless `y` is zero or longer than `x`, or `x` is longer
    * than [[LargestBits]].
    */
  private[scarab] def plan(x: BigInt, y: BigInt): Option[Plan] =
    Option.when(y.signum != 0 && bits(x) >= bits(y) && fits(bits(x)))(
      new Plan(x.bigInteger, y.bigInteger, bits(y), common(x, y))
    )

  /** Whether a dividend of `bits` bits is within [[LargestBits]]. */
  private[scarab] def fits(bits: Int): Boolean = bits <= LargestBits

  /** The division of `x` by a `y` of `length` bits that is not zero, nor longer than `x`, so that
    * the dividend once shifted has as many limbs as the divisor at least.
    *
    * Both magnitudes are shifted left by [[shift]], which leaves the quotient as it is and shifts
    * the remainder: the divisor then fills [[width]] limbs and has its top bit set. The power of
    * two the operands have in common, `2^shared`, takes no limbs: where it is what the shift is
    * below zero by, both are shifted right, over zeros. Limbs are held as `BigInteger` holds its
    * ints, the most significant first.
    */
  final class Plan private[Division] (x: BigInteger, y: BigInteger, length: Int, shared: Int):
    private val magnitude = y.abs

    /** The divisor's limbs once shifted. */
    private[scarab] val width: Int = words(length - shared)

    private[scarab] val shift: Int = 64 * width - length

    private[scarab] def divided: Divided = if width == 1 then byLimb else byLimbs

    private def result(digits: Array[Long], rest: => BigInteger): Divided =
      new Divided(
        signed(integer(digits, 0), x.signum * y.signum),
        signed(rest.shiftRight(shift), x.signum)
      )

    /** The division by one limb `d`, a digit of the quotient at a time from the top: `rest` is what
      * the limbs so far leave, less than `d`, and each digit is that of `2^64 rest + next` by `d`,
      * by algorithm 4 of Möller and Granlund, who prove it. The estimate is first one too large,
      * right, or, rarely, one too small. Whether it is too large is as good as random, so that is
      * put right without a branch; the rare case where the divisor still fits is one. The digits
      * are written over the dividend's limbs, an array this call makes: a kept site of FUN-2 (a),
      * measured in `docs/performance.md` section 79.
      */
    @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
    private def byLimb: Divided =
      val d = magnitude.shiftLeft(shift).longValue
      val inverse = reciprocal(d)
      val dividend = x.abs.shiftLeft(shift)
      val digits = limbs(dividend, (dividend.bitLength + 63) >>> 6)
      var rest = 0L
      var at = 0
      while at < digits.length do
        val next = digits(at)
        if rest == 0 && java.lang.Long.compareUnsigned(next, d) < 0 then
          digits(at) = 0
          rest = next
        else
          val product = inverse * rest
          val fraction = product + next
          val estimate = Math.unsignedMultiplyHigh(inverse, rest) + rest +
            carry(product, next, fraction) + 1
          val under = next - estimate * d
          val tooLarge = borrow(fraction, under, fraction - under)
          val left = under + (d & -tooLarge)
          if java.lang.Long.compareUnsigned(left, d) >= 0 then
            digits(at) = estimate - tooLarge + 1
            rest = left - d
          else
            digits(at) = estimate - tooLarge
            rest = left
        at += 1
      val last = rest
      result(digits, integer(Array(last), 0))

    /** The division by two limbs or more, a digit of the quotient at a time from the top. The
      * dividend has one limb of zero on top, so its first `width` limbs are less than the divisor,
      * whose top limb is not zero: the invariant each step starts from and leaves. Before each the
      * `width` limbs of the rest from `at` are less than the divisor, so that with the next limb
      * they hold less than `2^64` times it, and the digit fits a limb. What is subtracted is the
      * estimate times the divisor, at most one divisor too much, which shows as a borrow past the
      * top limb. That limb is zero after the step and not read again, so it is not written. The
      * rest is written in place, on an array this call makes: a kept site of FUN-2 (a), measured in
      * `docs/performance.md` section 79.
      */
    @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
    private def byLimbs: Divided =
      val divisor = limbs(magnitude.shiftLeft(shift), width)
      val dividend = x.abs.shiftLeft(shift)
      val rest = limbs(dividend, ((dividend.bitLength + 63) >>> 6) + 1)
      val high = divisor(0)
      val low = divisor(1)
      val inverse = reciprocal(high, low)
      val digits = new Array[Long](rest.length - width)
      var at = 0
      while at < digits.length do
        val top = rest(at)
        // under the divisor by the top limb alone, the digit is zero: it takes nothing away, and is
        // what the array holds
        if top != 0 || java.lang.Long.compareUnsigned(rest(at + 1), high) >= 0 then
          val estimate = digit(top, rest(at + 1), rest(at + 2), high, low, inverse)
          val borrow = subtractProduct(rest, at + 1, divisor, estimate)
          if java.lang.Long.compareUnsigned(top, borrow) < 0 then
            addBack(rest, at + 1, divisor)
            digits(at) = estimate - 1
          else digits(at) = estimate
        at += 1
      result(digits, integer(rest, digits.length))

  /** The quotient and the remainder of a division, each made when it is asked for. */
  final class Divided private[Division] (q: => BigInteger, r: => BigInteger):
    def quotient: BigInt = BigInt(q)
    def remainder: BigInt = BigInt(r)

  private def signed(magnitude: BigInteger, sign: Int): BigInteger =
    if sign < 0 then magnitude.negate else magnitude

  /** The `count` limbs of a magnitude of at most `64 count` bits, the most significant first.
    * `toByteArray` gives a byte of zero on top of a magnitude that fills its limbs, which is
    * dropped.
    */
  private def limbs(magnitude: BigInteger, count: Int): Array[Long] =
    val bytes = magnitude.toByteArray
    val length = math.min(bytes.length, 8 * count)
    val aligned = new Array[Byte](8 * count)
    System.arraycopy(bytes, bytes.length - length, aligned, aligned.length - length, length)
    val out = new Array[Long](count)
    ByteBuffer.wrap(aligned).asLongBuffer.get(out)
    out

  /** The magnitude of the limbs from `from` on. */
  private def integer(limbs: Array[Long], from: Int): BigInteger =
    val bytes = new Array[Byte](8 * (limbs.length - from))
    ByteBuffer.wrap(bytes).asLongBuffer.put(limbs, from, limbs.length - from)
    new BigInteger(1, bytes)

  private val Two192: BigInteger = BigInteger.ONE.shiftLeft(192)
  private val Two128: BigInteger = BigInteger.ONE.shiftLeft(128)

  /** `floor((2^128 - 1) / d) - 2^64` for `d` with its top bit set: the reciprocal of a divisor of
    * one limb (the paper cited at the other [[reciprocal]], section 2).
    */
  private[scarab] def reciprocal(d: Long): Long =
    Two128.subtract(BigInteger.ONE).divide(integer(Array(d), 0)).longValue

  /** `floor((2^192 - 1) / d) - 2^64` for `d = 2^64 high + low` with its top bit set, which is below
    * `2^64`: the reciprocal [[digit]] multiplies by, once for a division (N. Möller and T.
    * Granlund, "Improved Division by Invariant Integers", IEEE Transactions on Computers 60(2),
    * 2011, section 2). `longValue` keeps the low 64 bits, which takes the `2^64` away.
    */
  private[scarab] def reciprocal(high: Long, low: Long): Long =
    Two192.subtract(BigInteger.ONE).divide(integer(Array(high, low), 0)).longValue

  /** `floor((2^128 a + 2^64 b + c) / d)` for `d = 2^64 high + low` with its top bit set, its
    * [[reciprocal]] `inverse`, and `2^64 a + b < d`: algorithm 5 of Möller and Granlund, who prove
    * it. The estimate is first one too large, right, or one too small; the two tests put it right.
    *
    * [[Plan.byLimbs]] asks for a digit where `2^64 a + b` may also equal `d`. The quotient is then
    * `2^64` or more and the digit `2^64 - 1`, the largest there is.
    */
  private[scarab] def digit(
      a: Long,
      b: Long,
      c: Long,
      high: Long,
      low: Long,
      inverse: Long
  ): Long =
    if a == high && b == low then -1L
    else
      val fraction = inverse * a + b
      val estimate = Math.unsignedMultiplyHigh(inverse, a) + a + carry(inverse * a, b, fraction) + 1
      // the rest under the estimate, modulo 2^128: 2^64 b + c - (estimate - 1) d - d
      val taken = estimate - 1
      val lowProduct = low * taken
      val rest0 = c - lowProduct
      val rest1 = b - high * taken - Math.unsignedMultiplyHigh(low, taken) -
        borrow(c, lowProduct, rest0)
      val under0 = rest0 - low
      val under1 = rest1 - high - borrow(rest0, low, under0)
      if java.lang.Long.compareUnsigned(under1, fraction) >= 0 then
        // one too large: the rest is `rest`, unless that too holds the divisor
        if atLeast(rest1, rest0, high, low) then estimate else taken
      else if atLeast(under1, under0, high, low) then estimate + 1
      else estimate

  /** Whether `2^64 a1 + a0` is at least `2^64 b1 + b0`, unsigned. */
  private def atLeast(a1: Long, a0: Long, b1: Long, b0: Long): Boolean =
    val top = java.lang.Long.compareUnsigned(a1, b1)
    top > 0 || (top == 0 && java.lang.Long.compareUnsigned(a0, b0) >= 0)

  /** The carry out of `sum = a + b`, from the top bits, with no branch: which way it falls is as
    * good as random, and a mispredicted branch costs more than the addition.
    */
  private inline def carry(a: Long, b: Long, sum: Long): Long =
    ((a & b) | ((a | b) & ~sum)) >>> 63

  /** The borrow of `difference = a - b`, as [[carry]]. */
  private inline def borrow(a: Long, b: Long, difference: Long): Long =
    ((~a & b) | ((~a | b) & difference)) >>> 63

  /** Takes `factor` times `divisor` from the limbs of `rest` from `from` on, as many as the
    * divisor's, and gives what is still to be taken from the limb above them. That is below `2^64`:
    * `factor * limb + 2^64 - 1` is at most `2^128 - 2^64`, and a top half of `2^64 - 1` leaves a
    * low half of 0, which borrows nothing. In place: a kept site of FUN-2 (a), measured in
    * `docs/performance.md` section 79.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def subtractProduct(
      rest: Array[Long],
      from: Int,
      divisor: Array[Long],
      factor: Long
  ): Long =
    var owed = 0L
    var i = divisor.length - 1
    while i >= 0 do
      val limb = divisor(i)
      val product = factor * limb
      val taken = product + owed
      val before = rest(from + i)
      val after = before - taken
      rest(from + i) = after
      owed = Math.unsignedMultiplyHigh(factor, limb) + carry(product, owed, taken) +
        borrow(before, taken, after)
      i -= 1
    owed

  /** Adds `divisor` to the limbs of `rest` from `from` on. The carry out of them only pays the
    * borrow back. In place: a kept site of FUN-2 (a), measured in `docs/performance.md` section 79.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def addBack(rest: Array[Long], from: Int, divisor: Array[Long]): Unit =
    var over = 0L
    var i = divisor.length - 1
    while i >= 0 do
      val limb = divisor(i)
      val before = rest(from + i)
      val partial = before + limb
      val after = partial + over
      rest(from + i) = after
      over = carry(before, limb, partial) + carry(partial, over, after)
      i -= 1
