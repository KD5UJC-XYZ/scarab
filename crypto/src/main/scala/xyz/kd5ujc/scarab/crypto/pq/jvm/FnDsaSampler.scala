// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** go-fn-dsa v0.3.0's sampler for FN-DSA-512 signing (`fndsa/sign_sampler.go`), on its native
  * binary64 path (`sign_flr_native.go` with the amd64 instructions of `sign_flr_amd64.s`): the base
  * half-Gaussian of a cumulative table, the Bernoulli rejection of FACCT's polynomial for exp(-x),
  * and the fast Fourier sampling over the LDL tree of the Gram matrix. Its randomness is the
  * SHAKE256 output of a seed, read in order ([[Prng]]). The binary64 steps are the reference's, one
  * IEEE 754 operation at a time, so the samples are the same integers for the same stream.
  *
  * The samples and the values they are drawn around are secret; this code branches on them and its
  * time depends on them. A prototype, not for production use; kept to this package (CRY-1).
  */
private[jvm] object FnDsaSampler:
  import FnDsaFft.{Poly, productIm, productRe}

  /** go-fn-dsa's `shake256prng` (`util.go:229-282`): SHAKE256 of `seed`, its output read a byte,
    * two bytes or eight bytes (little-endian) at a time from `position`. The reference buffers 136
    * bytes at a time and reads across a buffer's end byte by byte, so what it reads is the output
    * stream in order; here `output` is a prefix of that stream, read again at twice the length when
    * a read would pass its end (SHAKE's longer output begins with its shorter one).
    */
  final case class Prng private (seed: Bytes, output: Bytes, position: Int):
    /** The position alone: the seed and the stream are secret. */
    override def toString: String = s"FnDsaSampler.Prng(<secret>, $position)"

    @tailrec private def holding(count: Int): Prng =
      if position + count <= output.size then this
      else new Prng(seed, Shake256(2 * output.size)(seed), position).holding(count)

    private def at(i: Int): Int = output.byteOr(i)(0)(_ & 0xff)

    /** `count` bytes, and the stream after them (`read_bytes`, `sign_sampler.go:95-100`). */
    def bytes(count: Int): (Bytes, Prng) =
      val held = holding(count)
      (held.output.slice(position, position + count), held.copy(position = position + count))

    /** `next_u8` (`util.go:245-253`). */
    def u8: (Int, Prng) =
      val held = holding(1)
      (held.at(position), held.copy(position = position + 1))

    /** `next_u16` (`util.go:256-264`). */
    def u16: (Int, Prng) =
      val held = holding(2)
      (held.at(position) | (held.at(position + 1) << 8), held.copy(position = position + 2))

    /** `next_u64` (`util.go:267-282`). */
    def u64: (Long, Prng) =
      val held = holding(8)
      (
        (0 until 8).foldLeft(0L)((x, i) => x | (held.at(position + i).toLong << (8 * i))),
        held.copy(position = position + 8)
      )

  object Prng:
    /** Room for a signing attempt's draws in most cases: its 1,024 samples take about 16 KiB. */
    private val Initial = 32768

    /** `newSHAKE256prng` (`util.go:236-242`). */
    def apply(seed: Bytes): Prng = new Prng(seed, Shake256(Initial)(seed), 0)

  /** `f64mk(i, e)`, i 2^e (`sign_flr_native.go:13-15`). */
  private def mk(i: Long, e: Int): Double = Math.scalb(i.toDouble, e)

  /** 1/(2 1.8205^2) (`inv_2sqrsigma0`, `sign_sampler.go:8`). */
  private val InverseTwiceSquaredSigma0 = mk(5435486223186882L, -55)

  /** 1/sigma and sigma_min for n = 512 (`inv_sigma[9]` and `sigma_min[9]`,
    * `sign_sampler.go:22-47`).
    */
  private val InverseSigma = mk(6956347512113097L, -60)
  private val SigmaMin = mk(5754851361258101L, -52)

  /** log(2) and 1/log(2) (`log2`, `inv_log2`, `sign_sampler.go:74-77`). */
  private val Log2 = mk(6243314768165359L, -53)
  private val InverseLog2 = mk(6497320848556798L, -52)

  /** `gaussian0_rcdt` (`sign_sampler.go:52-71`): each threshold as 24-bit limbs, high to low. */
  private val Rcdt: IArray[Int] = IArray(
    1375468055, 6936092, 9176346, 711562636, 1023934, 15582455, 289335016, 4826132, 14746371,
    90749601, 12313548, 10843417, 21676598, 5732767, 9419414, 3908963, 11171514, 6206010, 529006,
    11146683, 11891888, 53503, 15610582, 11661180, 4032, 7095613, 11671091, 225, 16701698, 407118,
    9, 6787688, 1638204, 0, 4870085, 8687822, 0, 111406, 13946073, 0, 1887, 12017202, 0, 23,
    11452285, 0, 0, 3689579, 0, 0, 25354, 0, 0, 129
  )

  /** `expm_coeffs` (`sign_sampler.go:134-148`), FACCT's polynomial for exp(-x) scaled by 2^63. */
  private val ExpmCoefficients: IArray[Long] = IArray(
    0x00000004741183a3L, 0x00000036548cfc06L, 0x0000024fdcbf140aL, 0x0000171d939de045L,
    0x0000d00cf58f6f84L, 0x000680681cf796e3L, 0x002d82d8305b0feaL, 0x011111110e066fd0L,
    0x0555555555070f00L, 0x155555555581ff00L, 0x400000000002b400L, 0x7fffffffffff4800L,
    0x8000000000000000L
  )

  /** amd64's CVTSD2SL as `f64_rint` uses it (`sign_flr_amd64.s:5-9`): rounded to the nearest, ties
    * to even, and 0x80000000 where that is outside the 32-bit range or `x` is not a number.
    */
  private[jvm] def rint(x: Double): Int =
    val r = Math.rint(x)
    if r >= 2147483648.0 || r < -2147483648.0 || r.isNaN then Int.MinValue else r.toInt

  /** `f64_floor` (`sign_flr_amd64.s:11-18`): [[rint]], less one where `x` compares below it as a
    * binary64 (COMISD's carry, set also where `x` is not a number), in 32-bit arithmetic.
    */
  private[jvm] def floor(x: Double): Int =
    val r = rint(x)
    if x < r.toDouble || x.isNaN then r - 1 else r

  /** `f64_trunc` (`sign_flr_native.go:62-64`), Go's `int32(x)`: amd64's CVTTSD2SL, rounded toward
    * zero, and 0x80000000 outside the 32-bit range or where `x` is not a number.
    */
  private[jvm] def trunc(x: Double): Int =
    if x >= 2147483648.0 || x <= -2147483649.0 || x.isNaN then Int.MinValue else x.toInt

  /** `f64_mtwop63` (`sign_flr_mtwop63_native.go:9-11`), Go's `uint64(int64(x 2^63))` for x in [0,
    * 1): amd64's CVTTSD2SQ, which gives 0x8000000000000000 for a product of 2^63 or more.
    */
  private[jvm] def mtwop63(x: Double): Long =
    val p = x * 9223372036854775808.0
    if p >= 9223372036854775808.0 || p <= -9223372036854775809.0 || p.isNaN then Long.MinValue
    else p.toLong

  /** `gaussian0` (`sign_sampler.go:104-124`): from 80 bits, how many of the table's thresholds they
    * are below, and the sign bit.
    */
  private[jvm] def gaussian0(prng: Prng): (Int, Int, Prng) =
    val (lo, afterLo) = prng.u64
    val (hi, next) = afterLo.u16
    val v0 = (lo.toInt >>> 1) & 0xffffff
    val v1 = (lo >>> 25).toInt & 0xffffff
    val v2 = (lo >>> 49).toInt | (hi << 15)
    val z = (0 until Rcdt.length / 3).foldLeft(0) { (z, k) =>
      val c0 = (v0 - Rcdt(3 * k + 2)) >>> 31
      val c1 = (v1 - Rcdt(3 * k + 1) - c0) >>> 31
      z + ((v2 - Rcdt(3 * k) - c1) >>> 31)
    }
    (z, lo.toInt & 1, next)

  /** `expm_p63` (`sign_sampler.go:158-171`): ccs exp(-x) 2^63, for 0 <= x < log(2), 0 <= ccs <= 1.
    */
  private[jvm] def expmP63(x: Double, ccs: Double): Long =
    val z = mtwop63(x) << 1
    val w = mtwop63(ccs) << 1
    val y = ExpmCoefficients.tail.foldLeft(ExpmCoefficients.head)((y, c) =>
      c - Math.unsignedMultiplyHigh(y, z)
    )
    Math.unsignedMultiplyHigh(y, w)

  /** `ber_exp` (`sign_sampler.go:174-204`): true with probability ccs exp(-x), x >= 0, from a lazy
    * byte-by-byte comparison of ccs exp(-x) 2^64 with a uniform 64-bit value.
    */
  private[jvm] def berExp(x: Double, ccs: Double, prng: Prng): (Boolean, Prng) =
    val ti = trunc(x * InverseLog2)
    val r = x - ti.toDouble * Log2
    val t = (ti | ((63 - ti) >>> 26)) & 63
    val z = ((expmP63(r, ccs) << 1) - 1) >>> t
    @tailrec def compare(shift: Int, stream: Prng): (Boolean, Prng) =
      if shift < 0 then (false, stream)
      else
        val (w, next) = stream.u8
        val bz = ((z >>> shift) & 0xff).toInt
        if w != bz then (w < bz, next) else compare(shift - 8, next)
    compare(56, prng)

  /** `next` (`sign_sampler.go:209-240`): an integer of the discrete Gaussian of centre `mu` and
    * inverse standard deviation `isigma`, by rejection from [[gaussian0]].
    */
  def next(mu: Double, isigma: Double, prng: Prng): (Int, Prng) =
    val t = floor(mu)
    val r = mu - t.toDouble
    val dss = (isigma * isigma) * 0.5
    val ccs = isigma * SigmaMin
    @tailrec def attempt(stream: Prng): (Int, Prng) =
      val (z0, b, drawn) = gaussian0(stream)
      val z = b + ((b << 1) - 1) * z0
      val d = z.toDouble - r
      val x = (d * d) * dss - (z0 * z0).toDouble * InverseTwiceSquaredSigma0
      val (accepted, next) = berExp(x, ccs, drawn)
      if accepted then (t + z, next) else attempt(next)
    attempt(prng)

  /** `ffsamp_fft_inner` (`sign_sampler.go:258-373`): (t0, t1) sampled over the LDL tree of the Gram
    * matrix [[g00, g01], [adj(g01), g11]], all of 2^logn values in FFT form. The tree's depth is
    * logn, at most 9.
    */
  def ffSampling(
      logn: Int,
      t0: Poly,
      t1: Poly,
      g00: Poly,
      g01: Poly,
      g11: Poly,
      prng: Prng
  ): (Poly, Poly, Prng) =
    if logn == 1 then leaf(t0, t1, g00, g01, g11, prng)
    else
      val (l10, d11) = FnDsaFft.ldl(g00, g01, g11)
      val (left00, left01) = FnDsaFft.splitSelfAdjoint(logn, g00)
      val (right00, right01) = FnDsaFft.splitSelfAdjoint(logn, d11)
      val (w0, w1) = FnDsaFft.split(logn, t1)
      val (y0, y1, afterRight) =
        ffSampling(logn - 1, w0, w1, right00, right01, right00, prng)
      val z1 = FnDsaFft.merge(logn, y0, y1)
      val tb0 = FnDsaFft.sum(t0, FnDsaFft.product(l10, FnDsaFft.difference(t1, z1)))
      val (x0, x1) = FnDsaFft.split(logn, tb0)
      val (v0, v1, afterLeft) = ffSampling(logn - 1, x0, x1, left00, left01, left00, afterRight)
      (FnDsaFft.merge(logn, v0, v1), z1, afterLeft)

  /** The tree's leaves, degree 2, as the reference unrolls them (`sign_sampler.go:263-302`). */
  private def leaf(
      t0: Poly,
      t1: Poly,
      g00: Poly,
      g01: Poly,
      g11: Poly,
      prng: Prng
  ): (Poly, Poly, Prng) =
    val inverse = 1.0 / g00(0)
    val (muRe, muIm) = (g01(0) * inverse, g01(1) * inverse)
    val d11 = g11(0) - (muRe * g01(0) + muIm * g01(1))
    val (l01Re, l01Im) = (muRe, -muIm)
    val right = Math.sqrt(d11) * InverseSigma
    val (y0, first) = next(t1(0), right, prng)
    val (y1, second) = next(t1(1), right, first)
    val (aRe, aIm) = (t1(0) - y0.toDouble, t1(1) - y1.toDouble)
    val x0 = t0(0) + productRe(aRe, aIm, l01Re, l01Im)
    val x1 = t0(1) + productIm(aRe, aIm, l01Re, l01Im)
    val left = Math.sqrt(g00(0)) * InverseSigma
    val (v0, third) = next(x0, left, second)
    val (v1, fourth) = next(x1, left, third)
    (IArray(v0.toDouble, v1.toDouble), IArray(y0.toDouble, y1.toDouble), fourth)
