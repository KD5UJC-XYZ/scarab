// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.core

import java.math.BigInteger

/** The exact product of two positive integers by a number-theoretic transform over one prime, for
  * [[Multiplication]] (#1475, an Optimisation: the reference multiplies with GMP's `mpz_mul`, the
  * JDK has no transform of its own, and its Toom-Cook 3 is the whole cost of a script that squares
  * a number of tens of thousands of words).
  *
  * Each operand is cut into 16-bit coefficients, little-endian. The product's coefficients are the
  * convolution of the operands' coefficients, computed modulo the prime `p = 29 * 2^57 + 1` by a
  * forward transform of each operand, a pointwise product and an inverse transform, and then
  * carried back into 16-bit digits. The convolution is exact, not only correct modulo `p`, for
  * every product a [[Plan]] admits:
  *
  *   - A plan's length `n` is a power of two with `cx + cy - 1 <= n <= 2^22`, where `cx` and `cy`
  *     are the operands' coefficient counts, so the cyclic convolution of length `n` is the linear
  *     one: nothing wraps around.
  *   - Coefficient `k` of the product is `sum x(i) y(k - i)`, a sum of at most `min(cx, cy)` terms.
  *     From `cx + cy <= n + 1 <= 2^22 + 1`, `min(cx, cy) <= 2^21`; each term is at most
  *     `(2^16 - 1)^2 < 2^32`; so every coefficient is below `2^21 * 2^32 = 2^53`, and
  *     `p = 4179340454199820289 > 2^61`. A coefficient is its own residue: the transform returns it
  *     exactly.
  *   - `p - 1 = 29 * 2^57`, so `p` has roots of unity of every power-of-two order up to `2^57`; 3
  *     is a quadratic non-residue modulo `p` (`3^((p - 1) / 2) = p - 1`), so `3^((p - 1) / n)` has
  *     order exactly `n`. `MultiplicationSuite` checks both, and that `p` is prime.
  *   - Every residue is below `p < 2^62`: a sum of two is below `2^63` and a difference above
  *     `-2^62`, both within a `Long`; the product of two goes through [[reduce]], whose comment
  *     proves it exact.
  *   - The carry: a digit's value is a coefficient below `2^53` plus the carry of the digit below
  *     it; a carry is that value shifted right by 16, so it stays below `2^53 / (2^16 - 1) < 2^38`
  *     and the value below `2^54`. After the last coefficient the carry is below `2^38`, which
  *     three more 16-bit digits hold; the result has four, so no carry is lost.
  *
  * The length bound `2^22` is where this proof is stated, not where 16-bit coefficients stop being
  * exact (that is at `min(cx, cy)` near `p / (2^16 - 1)^2`, about `9.7 * 10^8`). It holds the
  * products scripts can make under today's budgets: in semantics variant A (V1 and V2 before
  * protocol 9) `multiplyInteger` costs `intercept + slope * (sx + sy)` CPU for operands of `sx` and
  * `sy` 64-bit words, by default `69522 + 11687 * (sx + sy)`, so a transaction's `10^10` steps buy
  * at most `sx + sy <= 855,645` words, fewer than `3,422,580 < 2^22` coefficients; the later
  * variants' cost grows with `sx * sy` and stops far below. A larger product, under other costs or
  * budgets, has no plan, and [[Multiplication]] gives it to the JDK.
  *
  * The transform works in place on arrays that one call makes and never hands out: a kept
  * imperative site of FUN-2 (a) (`docs/design-rules.md`), measured in `docs/performance.md` section
  * 72, since a pure form of the same arithmetic would allocate a value per butterfly, the work it
  * exists to save. Every array index is a function of the length `n` and of loop counters it
  * bounds, never of the operands' contents.
  */
object NumberTheoreticTransform:

  /** The prime `29 * 2^57 + 1`. */
  private[core] val Modulus: Long = 4179340454199820289L

  /** The largest transform length a plan may have (`2^22`), the bound of the proof above. */
  private[scarab] val MaxLength: Int = 1 << 22

  private val ModulusBig: BigInteger = BigInteger.valueOf(Modulus)

  /** `p^-1 mod 2^64`, the constant of [[reduce]]. */
  private val Inverse: Long = ModulusBig.modInverse(BigInteger.ONE.shiftLeft(64)).longValue

  /** `2^128 mod p`: [[reduce]] of a residue and this is the residue in Montgomery form. */
  private val MontgomerySquare: Long = BigInteger.ONE.shiftLeft(128).mod(ModulusBig).longValue

  /** One in Montgomery form, `2^64 mod p`. */
  private val MontgomeryOne: Long = BigInteger.ONE.shiftLeft(64).mod(ModulusBig).longValue

  /** Two positive operands, larger first, whether they are one value, the number of coefficients of
    * their product (`cx + cy - 1`), and a transform length that covers it within the bound of the
    * proof above: made only by [[plan]].
    */
  final class Plan private[NumberTheoreticTransform] (
      val large: BigInteger,
      val small: BigInteger,
      val coefficients: Int,
      val length: Int,
      val square: Boolean
  )

  /** The number of 16-bit coefficients of a positive operand of `bits` bits. */
  private def coefficientCount(bits: Int): Int = (bits + 15) >>> 4

  /** The plan of `large * small` for two positive operands, or none when either is not positive or
    * the product needs a transform longer than [[MaxLength]]. Two equal operands are transformed
    * once.
    */
  private[scarab] def plan(large: BigInteger, small: BigInteger): Option[Plan] =
    // bitLength is below 2^31, so each count is below 2^27, their sum fits an Int, and so does the
    // power of two below twice `needed`. A length of at least `needed` holds every coefficient of
    // either operand, since the other has at least one.
    val needed = coefficientCount(large.bitLength) + coefficientCount(small.bitLength) - 1
    val length = if needed <= 1 then 1 else Integer.highestOneBit(needed - 1) << 1
    Option.when(large.signum > 0 && small.signum > 0 && length <= MaxLength)(
      Plan(large, small, needed, length, large.equals(small))
    )

  /** `a * b * 2^-64 mod p`, for residues `a` and `b` (below `p`); Montgomery's reduction in its
    * signed form. With `T = a * b < p^2 < 2^124` and `m = (T mod 2^64) * p^-1 mod 2^64`, `m * p`
    * and `T` agree in their low 64 bits, so `(T - m * p) / 2^64` is exactly the difference of their
    * high words. The high word of `T` is below `p^2 / 2^64 < p` (signed and unsigned agree: both
    * factors are below `2^62`), that of `m * p` is below `p` (as `m < 2^64`), so the difference
    * lies in `(-p, p)` and is congruent to `T * 2^-64`; adding `p` to a negative one gives the
    * residue.
    */
  private inline def reduce(a: Long, b: Long): Long =
    val high = Math.multiplyHigh(a, b) - Math.unsignedMultiplyHigh(a * b * Inverse, Modulus)
    if high < 0 then high + Modulus else high

  private inline def add(a: Long, b: Long): Long =
    val sum = a + b
    if sum >= Modulus then sum - Modulus else sum

  private inline def subtract(a: Long, b: Long): Long =
    val difference = a - b
    if difference < 0 then difference + Modulus else difference

  /** `base^exponent mod p`, plain residues. */
  private def power(base: Long, exponent: Long): Long =
    BigInteger.valueOf(base).modPow(BigInteger.valueOf(exponent), ModulusBig).longValue

  /** The twiddle factors of a transform of length `n`, in Montgomery form, forward and inverse: at
    * `half + j`, for each `half` of 1, 2, 4 ... `n / 2` and `j < half`, `w^j` and `w^-j` for the
    * root `w` of order `2 half`. Index 0 is not used. The top level's root is `3^((p - 1) / n)`, of
    * order `n` as the object's comment shows, and its powers are multiplied out one by one. The
    * rest follow without a multiplication: `w^-j = w^(n - j) = -w^(n/2 - j)` for `0 < j < n/2`, as
    * `w^(n/2) = -1`, and the negation of a nonzero residue in Montgomery form is `p` less it; and
    * the root of order `2 half` is the square of that of order `4 half`, so `w^j` of the level
    * `half` is `w^2j` of the level above, at `2 half + 2j < 4 half <= n`. Written in place: a kept
    * site of FUN-2 (a), measured in `docs/performance.md` section 72.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def twiddles(n: Int): (Array[Long], Array[Long]) =
    val forward = new Array[Long](n)
    val inverse = new Array[Long](n)
    val top = n >>> 1
    if top >= 1 then
      val step = reduce(power(3L, (Modulus - 1) / n), MontgomerySquare)
      var factor = MontgomeryOne
      var j = 0
      while j < top do
        forward(top + j) = factor
        factor = reduce(factor, step)
        j += 1
      inverse(top) = MontgomeryOne
      j = 1
      while j < top do
        inverse(top + j) = Modulus - forward(n - j)
        j += 1
      var half = top >>> 1
      while half >= 1 do
        j = 0
        while j < half do
          forward(half + j) = forward(2 * half + 2 * j)
          inverse(half + j) = inverse(2 * half + 2 * j)
          j += 1
        half >>>= 1
    (forward, inverse)

  /** The 16-bit coefficients of a positive `x`, little-endian, in an array of length `n`, which a
    * plan makes at least their count. `toByteArray` is big-endian with a sign bit, at least
    * `floor(bitLength / 8) + 1` bytes long: coefficient `k < ceil(bitLength / 16)` reads byte
    * `size - 1 - 2k`, which is at least 0, and the byte above it where there is one. Written in
    * place: a kept site of FUN-2 (a), measured in `docs/performance.md` section 72.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def coefficients(x: BigInteger, n: Int): Array[Long] =
    val bytes = x.toByteArray
    val count = coefficientCount(x.bitLength)
    val out = new Array[Long](n)
    var k = 0
    while k < count do
      val low = bytes.length - 1 - 2 * k
      val high = if low > 0 then (bytes(low - 1) & 0xffL) << 8 else 0L
      out(k) = (bytes(low) & 0xffL) | high
      k += 1
    out

  /** The forward transform of `a` in place (Gentleman-Sande: natural order in, bit-reversed order
    * out): a kept site of FUN-2 (a), measured in `docs/performance.md` section 72. Every index is
    * `start + j` or `start + j + half`, with `start` a multiple of `2 half` below `n` and
    * `j < half`, so below `n`; and `half + j < 2 half <= n`.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def forwardTransform(a: Array[Long], roots: Array[Long]): Unit =
    val n = a.length
    var half = n >>> 1
    while half >= 1 do
      var start = 0
      while start < n do
        var j = 0
        while j < half do
          val u = a(start + j)
          val v = a(start + j + half)
          a(start + j) = add(u, v)
          a(start + j + half) = reduce(subtract(u, v), roots(half + j))
          j += 1
        start += half << 1
      half >>>= 1

  /** The inverse transform of `a` in place, unscaled (Cooley-Tukey: bit-reversed order in, natural
    * order out), with the indices of [[forwardTransform]]: a kept site of FUN-2 (a), measured in
    * `docs/performance.md` section 72.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def inverseTransform(a: Array[Long], roots: Array[Long]): Unit =
    val n = a.length
    var half = 1
    while half < n do
      var start = 0
      while start < n do
        var j = 0
        while j < half do
          val u = a(start + j)
          val v = reduce(a(start + j + half), roots(half + j))
          a(start + j) = add(u, v)
          a(start + j + half) = subtract(u, v)
          j += 1
        start += half << 1
      half <<= 1

  /** `a(i) * b(i) * 2^-64` into `a`, for arrays of one length, in place: a kept site of FUN-2 (a),
    * measured in `docs/performance.md` section 72.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def pointwise(a: Array[Long], b: Array[Long]): Unit =
    var i = 0
    while i < a.length do
      a(i) = reduce(a(i), b(i))
      i += 1

  /** The integer whose 16-bit digits are the coefficients in `c`, carried. `c(k)` holds
    * `n c_k 2^-64` after the pointwise product and the unscaled inverse, and [[reduce]] by
    * `n^-1 2^128` gives `c_k` itself. The digits are written big-endian, two bytes each, `n + 4` of
    * them (the carry of the object's comment), in place: a kept site of FUN-2 (a), measured in
    * `docs/performance.md` section 72.
    */
  @SuppressWarnings(Array("org.wartremover.warts.Var", "org.wartremover.warts.While"))
  private def carried(c: Array[Long]): BigInteger =
    val n = c.length
    val scale = BigInteger
      .valueOf(n.toLong)
      .modInverse(ModulusBig)
      .multiply(BigInteger.ONE.shiftLeft(128))
      .mod(ModulusBig)
      .longValue
    val digits = n + 4
    val out = new Array[Byte](2 * digits)
    var carry = 0L
    var k = 0
    while k < digits do
      val value = (if k < n then reduce(c(k), scale) else 0L) + carry
      out(out.length - 1 - 2 * k) = value.toByte
      out(out.length - 2 - 2 * k) = (value >>> 8).toByte
      carry = value >>> 16
      k += 1
    new BigInteger(1, out)

  /** The product of the plan's operands: the transform of each (once for a square), the pointwise
    * product, the inverse and the carry, on arrays this call makes and drops.
    */
  private[scarab] def product(plan: Plan): BigInteger =
    val n = plan.length
    val (roots, inverseRoots) = twiddles(n)
    val a = coefficients(plan.large, n)
    forwardTransform(a, roots)
    if plan.square then pointwise(a, a)
    else
      val b = coefficients(plan.small, n)
      forwardTransform(b, roots)
      pointwise(a, b)
    inverseTransform(a, inverseRoots)
    carried(a)
