// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec

/** The discrete Gaussian samplers and rejection coins of LaV-128-FS proving as gouroboros
  * 21e6ecb575 computes them (`internal/lav/internal/core/sampler_gaussian.go`, the scalar form of
  * the reference's `prg/gaussian_avx.c`): a cumulative table for the base sample, a uniform shift,
  * and a Bernoulli acceptance from a binary64 polynomial for 2^x. The binary64 steps are the
  * reference's, one IEEE 754 operation at a time (the JVM rounds each and fuses only where
  * `Math.fma` says, as Go does where `math.FMA` says), so the samples are the same bits.
  *
  * The samples are secret (the proof's masks); this code branches and indexes on them. Variable
  * time; a prototype, not for production use.
  */
private[jvm] object LavGaussian:
  import LavSampling.Prg

  /** A distribution of `gaussianSamples` (`gaussianDistribution`, `sampler_gaussian.go:71-76`): the
    * shift `k`, the width and count of the uniform words of a batch, the batch's size, the words'
    * acceptance limit and their reduction modulo `k`; `narrow` is the conversion to the samples' Go
    * type.
    */
  final case class Distribution(
      k: Long,
      width: Int,
      words: Int,
      batchSize: Int,
      limit: Long,
      reduce: Long => Long,
      narrow: Long => Long
  )

  private val Int16: Long => Long = _.toShort.toLong
  private val Int64: Long => Long = identity

  /** `gaussianMod40` (`sampler_gaussian.go:78-84`). */
  private def mod40(x: Long, k: Long)(reciprocal: Long): Long =
    val r = x - ((x * reciprocal) >>> 40) * k
    val borrow = if java.lang.Long.compareUnsigned(r, k) < 0 then 1L else 0L
    (r - k) + (-borrow & k)

  /** `s1`, `s2`, `phiEta`, `phiEtaM` (`sampler_gaussian.go:86-91`); s1 and s2 sample `int16`. */
  val S1: Distribution = Distribution(7, 1, 34, 256, 252, x => (x & 0xffffffffL) % 7, Int16)
  val S2: Distribution =
    Distribution(308, 3, 17, 256, 16777068L, x => (x & 0xffffffffL) % 308, Int16)
  val PhiEta: Distribution =
    Distribution(
      258812,
      5,
      15,
      320,
      1099511537224L,
      x => mod40(x, 258812)((1L << 40) / 258812),
      Int64
    )
  val PhiEtaM: Distribution = Distribution(
    1227652,
    5,
    15,
    320,
    1099510911892L,
    x => mod40(x, 1227652)((1L << 40) / 1227652),
    Int64
  )

  /** `gaussianCDT` (`sampler_gaussian.go:11-21`): 126-bit thresholds as (low, high) 63-bit limbs.
    */
  private val Cdt: IArray[(Long, Long)] = IArray(
    (2200310400551559144L, 3327841033070651387L),
    (7912151619254726620L, 380075531178589176L),
    (5167367257772081627L, 11604843442081400L),
    (5081592746475748971L, 90134450315532L),
    (6522074513864805092L, 175786317361L),
    (2579734681240182346L, 85801740L),
    (8175784047440310133L, 10472L),
    (2947787991558061753L, 0L),
    (22489665999543L, 0L)
  )

  /** `exp2Coeffs` (`sampler_gaussian.go:24-30`), highest degree first. */
  private val Exp2: IArray[Double] = IArray(
    0x3e833b70ffa2c5d4L, 0x3eb4a480fda7e6e1L, 0x3ef01b254493363fL, 0x3f242e0e0aa273ccL,
    0x3f55d8a2334ed31bL, 0x3f83b2aa56db0f1aL, 0x3fac6b08e11fc57eL, 0x3fcebfbdff556072L,
    0x3fe62e42fefa7fe6L, 0x3ff0000000000000L
  ).map(java.lang.Double.longBitsToDouble)

  private val MantissaMask = (1L << 52) - 1
  private val DrawMask = (1L << 53) - 1
  private val OneBits = 1023L << 52

  /** `mu` of `rejBernoulli` (`sampler_gaussian.go:155`), (1 + 1/288) / ln 2 in binary64: Go folds
    * the constant expression one rounded binary64 operation at a time, as here.
    */
  private[jvm] val Mu: Double =
    (1.0 + 1.0 / 288.0) / java.lang.Double.longBitsToDouble(0x3fe62e42fefa39efL)

  private def lessUnsigned(a: Long, b: Long): Long =
    if java.lang.Long.compareUnsigned(a, b) < 0 then 1L else 0L

  /** Go's `uint64(1) << n`: zero for a count of 64 or more, where the JVM would take it modulo 64.
    */
  private def bit(n: Long): Long =
    if java.lang.Long.compareUnsigned(n, 64) >= 0 then 0L else 1L << n

  /** `cdtSample` (`sampler_gaussian.go:32-42`): how many thresholds the 126-bit draw is below. */
  private def cdt(low: Long, high: Long): Long =
    val (l, h) = (low & Long.MaxValue, high & Long.MaxValue)
    Cdt.count((t0, t1) => h < t1 || (h == t1 && l < t0)).toLong

  /** 2^`v` as `gaussianAcceptBit` and `rejBernoulli` build it: the integer part in the exponent
    * field, the fraction through the polynomial, by `step` (fused or not).
    */
  private def power(v: Double)(step: (Double, Double, Double) => Double): Long =
    val whole = Math.floor(v)
    val fraction = v - whole
    val sum = Exp2.tail.foldLeft(Exp2.head)((s, c) => step(s, fraction, c))
    (whole.toLong << 52) + java.lang.Double.doubleToRawLongBits(sum)

  /** `gaussianAcceptBit` (`sampler_gaussian.go:50-69`). `x` is below 2^53 (the products of its
    * callers), so its conversion is exact.
    */
  private def acceptBit(x: Long, draw: Long, extra: Long, negInvK2: Double): Long =
    val res = power(x.toDouble * negInvK2)(Math.fma)
    val mantissa = (res & MantissaMask) | (1L << 52)
    val exponent = bit((res >>> 52) + 20 - 1023)
    val randomExp = (draw >>> 53) | (extra << 11)
    val diff = res ^ OneBits
    val equalOne = 1L ^ ((diff | -diff) >>> 63)
    equalOne | (lessUnsigned(draw & DrawMask, mantissa) & lessUnsigned(randomExp, exponent))

  private def le(bytes: IArray[Byte], at: Int, width: Int): Long =
    (0 until width).foldLeft(0L)((v, i) => v | ((bytes(at + i) & 0xffL) << (8 * i)))

  /** `uniform` (`sampler_gaussian.go:93-111`) of the batch's tail from byte 200: eight shifts, or
    * none where the reserved words run out.
    */
  private def uniform(d: Distribution, batch: IArray[Byte]): Option[Vector[Long]] =
    val signOffset = d.words * d.width
    @tailrec def go(offset: Int, out: Vector[Long]): Option[Vector[Long]] =
      if out.lengthIs == 8 then Some(out)
      else if offset >= signOffset then None
      else
        val x = le(batch, 200 + offset, d.width)
        go(offset + d.width, if x < d.limit then out :+ d.reduce(x) else out)
    go(0, Vector.empty)

  /** `gaussianSamples` (`sampler_gaussian.go:113-150`): `count` samples, a batch of the stream at a
    * time; a batch whose words run out is discarded, and so is the rest of the last batch.
    */
  def samples(d: Distribution, count: Int, prg: Prg): (IArray[Long], Prg) =
    val negInvK2 = -1.0 / (d.k * d.k).toDouble
    def accepted(batch: IArray[Byte], shifts: Vector[Long], out: Vector[Long]): Vector[Long] =
      val signs = (batch(200 + d.words * d.width) & 0xffL)
      shifts.indices.foldLeft(out) { (written, i) =>
        if written.lengthIs == count then written
        else
          val half = 100 * (i / 4)
          val lane = i % 4
          val low = le(batch, half + 8 * lane, 8)
          val high = le(batch, half + 32 + 8 * lane, 8)
          val draw = le(batch, half + 64 + 8 * lane, 8)
          val y = shifts(i)
          val x = cdt(low, high) * d.k
          val z = x + y
          val sign = (signs >>> i) & 1
          val bit = acceptBit((z + x) * y, draw, batch(half + 96 + lane) & 0xffL, negInvK2)
          val magnitudeOrSign = z | sign
          if (bit & ((magnitudeOrSign | -magnitudeOrSign) >>> 63)) != 0 then
            written :+ d.narrow((z ^ -sign) + sign)
          else written
      }
    @tailrec def go(out: Vector[Long], stream: Prg): (Vector[Long], Prg) =
      if out.lengthIs >= count then (out, stream)
      else
        val (batch, next) = stream.take(d.batchSize)
        uniform(d, batch) match
          case None         => go(out, next)
          case Some(shifts) => go(accepted(batch, shifts, out), next)
    val (out, last) = go(Vector.empty, prg)
    (IArray.from(out), last)

  /** `rejBernoulli` (`sampler_gaussian.go:152-169`): the coin in bit 63, the products rounded one
    * at a time as the reference rounds them.
    */
  private def rejBernoulli(x: Long, draw: Long, k: Long): Long =
    val invK2 = 1.0 / (k * k).toDouble
    val res = power(x.toDouble * invK2 - Mu)((s, f, c) => s * f + c)
    val mantissa = (res & MantissaMask) | (1L << 52)
    val exponent = 1L << (((res >>> 52) + 12 - 1023) & 63)
    ((res - OneBits) | (OneBits - res)) &
      (Long.MinValue ^ (((draw & DrawMask) - mantissa) & ((draw >>> 53) - exponent)))

  /** `gaussianRejection` (`sampler_gaussian.go:171-178`) for the shift of `d`: one 64-byte block of
    * the stream, its first word the draw.
    */
  def rejection(d: Distribution, x: Long, prg: Prg): (Long, Prg) =
    val (block, next) = prg.take(64)
    (rejBernoulli(x, le(block, 0, 8), d.k), next)
