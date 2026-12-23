// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenMp31.*
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenWords.*

/** The big integers of FN-DSA key generation, as go-fn-dsa v0.3.0 computes with them
  * (`fndsa/kgen_zint31.go`): 31-bit limbs in 32-bit words, low to high, a word `stride` apart,
  * two's complement for signed values (bit 30 of the top limb the sign); and the RNS form, the
  * residues modulo the primes of [[FnDsaKeygenMp31.Primes]].
  */
private[jvm] object FnDsaKeygenZint31:
  /** m times x < 2^31 in place, stride 1; the carry word (`zint_mul_small`, `:22-30`). */
  def mulSmall(m: Words, mlen: Int, x: Int): Int =
    @tailrec def go(i: Int, cc: Int): Int =
      if i == mlen then cc
      else
        val z = u64(m(i)) * u64(x) + u64(cc)
        m(i) = z.toInt & 0x7fffffff
        go(i + 1, (z >>> 31).toInt)
    go(0, 0)

  /** Unsigned d mod p, a word injected at a time from the top (`zint_mod_small_unsigned`,
    * `:40-59`).
    */
  def modSmallUnsigned(d: Words, dlen: Int, stride: Int, p: Int, p0i: Int, r2: Int): Int =
    if dlen == 0 then 0
    else
      val z = mpHalf(r2, p)
      @tailrec def go(i: Int, x: Int): Int =
        if i < 0 then x
        else
          val w = d(i) - p
          go(i - stride, mpAdd(mpMmul(x, z, p, p0i), w + (p & tbmask(w)), p))
      go((dlen - 1) * stride, 0)

  /** Signed d mod p, with rx = 2^(31 dlen) mod p (`zint_mod_small_signed`, `:63-72`). */
  def modSmallSigned(d: Words, dlen: Int, stride: Int, p: Int, p0i: Int, r2: Int, rx: Int): Int =
    if dlen == 0 then 0
    else
      mpSub(
        modSmallUnsigned(d, dlen, stride, p, p0i, r2),
        rx & -(d((dlen - 1) * stride) >>> 30),
        p
      )

  /** d + s a into d, which grows by one word; d of stride `dstride`, a of stride 1
    * (`zint_add_mul_small`, `:77-91`).
    */
  def addMulSmall(d: Words, dlen: Int, dstride: Int, a: Words, s: Int): Unit =
    @tailrec def go(i: Int, j: Int, cc: Int): Unit =
      if i == dlen then d(j) = cc
      else
        val z = u64(a(i)) * u64(s) + u64(d(j)) + u64(cc)
        d(j) = z.toInt & 0x7fffffff
        go(i + 1, j + dstride, (z >>> 31).toInt)
    go(0, 0, 0)

  /** x replaced with x - m where x > m/2, so normalised around 0; x of stride `xstride`, m of
    * stride 1 (`zint_norm_zero`, `:97-140`).
    */
  def normZero(x: Words, xlen: Int, xstride: Int, m: Words): Unit =
    if xlen != 0 then
      // r = -1, 0 or 1 as (m-1)/2 is below, equal to or above x
      @tailrec def compare(i: Int, j: Int, r: Int, bb: Int): Int =
        if i < 0 then r
        else
          val wx = x(j)
          val wp = (m(i) >>> 1) | (bb << 30)
          val c0 = wp - wx
          val cc = ((-c0) >>> 31) | -(c0 >>> 31)
          compare(i - 1, j - xstride, r | (cc & ((r & 1) - 1)), m(i) & 1)
      val s = tbmask(compare(xlen - 1, (xlen - 1) * xstride, 0, 0))
      @tailrec def subtract(i: Int, j: Int, cc: Int): Unit = if i < xlen then
        val xw = x(j)
        val w = xw - m(i) - cc
        x(j) = xw ^ (((w & 0x7fffffff) ^ xw) & s)
        subtract(i + 1, j + xstride, w >>> 31)
      subtract(0, 0, 0)

  /** Integers rebuilt from their RNS form in place: `numSets` sets of n integers of `xlen` words,
    * interleaved (stride n), the sets consecutive; normalised around 0 and signed if
    * `normalizeSigned`, else in [0, m) (`zint_rebuild_CRT`, `:155-203`). `tmp` has room for `xlen`
    * words.
    */
  def rebuildCrt(
      xx: Words,
      xlen: Int,
      n: Int,
      numSets: Int,
      normalizeSigned: Boolean,
      tmp: Words
  ): Unit =
    tmp(0) = Primes(0).p
    each(1, xlen) { i =>
      val prime = Primes(i)
      val p = prime.p
      val p0i = prime.p0i
      val r2 = prime.r2
      val s = prime.s
      val uu = i * n
      each(0, numSets) { k =>
        val kk = k * n * xlen
        each(0, n) { j =>
          val xp = xx(kk + j + uu)
          val xq = modSmallUnsigned(xx.from(kk + j), i, n, p, p0i, r2)
          val xr = mpMmul(s, mpSub(xp, xq, p), p, p0i)
          addMulSmall(xx.from(kk + j), i, n, tmp, xr)
        }
      }
      tmp(i) = mulSmall(tmp, i, p)
    }
    if normalizeSigned then
      each(0, numSets) { k =>
        val kk = k * n * xlen
        each(0, n)(j => normZero(xx.from(kk + j), xlen, n, tmp))
      }

  /** a replaced with -a where ctl = 0xFFFFFFFF, unchanged where it is 0; stride 1 (`zint_negate`,
    * `:208-220`).
    */
  def negate(a: Words, alen: Int, ctl: Int): Unit =
    val m = ctl >>> 1
    @tailrec def go(i: Int, cc: Int): Unit = if i < alen then
      val aw = (a(i) ^ m) + cc
      a(i) = aw & 0x7fffffff
      go(i + 1, aw >>> 31)
    go(0, -ctl)

  /** a <- (a xa + b xb) / 2^31 and b <- (a ya + b yb) / 2^31, each negated if negative; bit 0 of
    * the result says a was, bit 1 that b was (`zint_co_reduce`, `:236-261`).
    */
  def coReduce(a: Words, b: Words, vlen: Int, xa: Long, xb: Long, ya: Long, yb: Long): Int =
    @tailrec def go(i: Int, cca: Long, ccb: Long): (Long, Long) =
      if i == vlen then (cca, ccb)
      else
        val wa = u64(a(i))
        val wb = u64(b(i))
        val za = wa * xa + wb * xb + cca
        val zb = wa * ya + wb * yb + ccb
        if i > 0 then
          a(i - 1) = za.toInt & 0x7fffffff
          b(i - 1) = zb.toInt & 0x7fffffff
        go(i + 1, za >> 31, zb >> 31)
    val (cca, ccb) = go(0, 0L, 0L)
    a(vlen - 1) = cca.toInt & 0x7fffffff
    b(vlen - 1) = ccb.toInt & 0x7fffffff
    val nega = (cca >> 63).toInt
    val negb = (ccb >> 63).toInt
    negate(a, vlen, nega)
    negate(b, vlen, negb)
    -nega | (-negb << 1)

  /** The modular reduction finished: with neg = 1, -m <= a < 0; with neg = 0, 0 <= a < 2m, the top
    * word of a allowed 32 bits; m odd (`zint_finish_mod`, `:272-297`).
    */
  def finishMod(a: Words, m: Words, vlen: Int, neg: Int): Unit =
    val cc = foldInts(0, vlen, 0)((c, i) => (a(i) - m(i) - c) >>> 31)
    val xm = -neg >>> 1
    val ym = -(neg | (1 - cc))
    @tailrec def go(i: Int, c: Int): Unit = if i < vlen then
      val mw = (m(i) ^ xm) & ym
      val aw = a(i) - mw - c
      a(i) = aw & 0x7fffffff
      go(i + 1, aw >>> 31)
    go(0, neg)

  /** a <- (a xa + b xb) / 2^31 mod m and b <- (a ya + b yb) / 2^31 mod m, m odd, m0i = -1/m[0] mod
    * 2^31 (`zint_co_reduce_mod`, `:302-334`).
    */
  def coReduceMod(
      a: Words,
      b: Words,
      m: Words,
      vlen: Int,
      m0i: Int,
      xa: Long,
      xb: Long,
      ya: Long,
      yb: Long
  ): Unit =
    val fa = u64(((a(0) * xa.toInt + b(0) * xb.toInt) * m0i) & 0x7fffffff)
    val fb = u64(((a(0) * ya.toInt + b(0) * yb.toInt) * m0i) & 0x7fffffff)
    @tailrec def go(i: Int, cca: Long, ccb: Long): (Long, Long) =
      if i == vlen then (cca, ccb)
      else
        val wa = u64(a(i))
        val wb = u64(b(i))
        val wm = u64(m(i))
        val za = wa * xa + wb * xb + wm * fa + cca
        val zb = wa * ya + wb * yb + wm * fb + ccb
        if i > 0 then
          a(i - 1) = za.toInt & 0x7fffffff
          b(i - 1) = zb.toInt & 0x7fffffff
        go(i + 1, za >> 31, zb >> 31)
    val (cca, ccb) = go(0, 0L, 0L)
    a(vlen - 1) = cca.toInt
    b(vlen - 1) = ccb.toInt
    finishMod(a, m, vlen, (cca >>> 63).toInt)
    finishMod(b, m, vlen, (ccb >>> 63).toInt)

  /** -1/x mod 2^31 for an odd x (`mp_ninv31`, `:337-344`). */
  def ninv31(x: Int): Int =
    val y0 = 2 - x
    val y1 = y0 * (2 - x * y0)
    val y2 = y1 * (2 - x * y1)
    val y3 = y2 * (2 - x * y2)
    val y4 = y3 * (2 - x * y3)
    (-y4) & 0x7fffffff

  /** The top 32 bits of a and b, as `zint_bezout` extracts them (`:434-444`): the words a0, a1, b0
    * and b1 and the masks cp, c0 and c1.
    */
  final private case class Top(a0: Int, a1: Int, b0: Int, b1: Int, cp: Int, c0: Int, c1: Int)

  /** The binary GCD of odd x and y: true where it is 1, with u and v set to 0 <= u <= y and 0 <= v
    * <= x such that x u - y v = 1; x and y of `xlen` words, stride 1, unchanged; `tmp` has room for
    * 4 `xlen` words (`zint_bezout`, `:358-528`).
    */
  def bezout(u: Words, v: Words, x: Words, y: Words, xlen: Int, tmp: Words): Boolean =
    if xlen == 0 then false
    else
      val u0 = tmp
      val v0 = tmp.from(xlen)
      val u1 = u
      val v1 = v
      val a = tmp.from(2 * xlen)
      val b = tmp.from(3 * xlen)
      val x0i = ninv31(x(0))
      val y0i = ninv31(y(0))
      copyWords(a, x, xlen)
      copyWords(b, y, xlen)
      u0(0) = 1
      each(1, xlen)(i => u0(i) = 0)
      each(0, xlen)(i => v0(i) = 0)
      copyWords(u1, y, xlen)
      copyWords(v1, x, xlen)
      v1(0) = v1(0) - 1
      @tailrec def top(j: Int, t: Top): Top =
        if j < 0 then t
        else
          val aw = a(j)
          val bw = b(j)
          top(
            j - 1,
            Top(
              t.a0 ^ (t.c0 & (t.a0 ^ aw)),
              t.a1 ^ (t.c1 & (t.a1 ^ aw)),
              t.b0 ^ (t.c0 & (t.b0 ^ bw)),
              t.b1 ^ (t.c1 & (t.b1 ^ bw)),
              t.c0,
              t.c1,
              t.c1 & ((((aw | bw) + 0x7fffffff) >>> 31) - 1)
            )
          )
      // 31 inner steps on the 63-bit approximations: the update factors fg0 and fg1
      @tailrec def factors(i: Int, xa: Long, xb: Long, fg0: Long, fg1: Long): (Long, Long) =
        if i == 31 then (fg0, fg1)
        else
          val aOdd = -(xa & 1L)
          val dx = (xa - xb) >> 63
          val swap = aOdd & dx
          val t1 = swap & (xa ^ xb)
          val sa = xa ^ t1
          val sb = xb ^ t1
          val t2 = swap & (fg0 ^ fg1)
          val sf0 = fg0 ^ t2
          val sf1 = fg1 ^ t2
          factors(i + 1, (sa - (aOdd & sb)) >>> 1, sb, sf0 - (aOdd & sf1), sf1 << 1)
      @tailrec def rounds(num: Int): Unit = if num >= 31 then
        val t = top(xlen - 1, Top(0, 0, 0, 0, -1, -1, -1))
        val s = FnDsaKeygenPoly.lzcnt32(t.a1 | t.b1 | ((t.cp & t.c0) >>> 1))
        val ha0 = (t.a1 << s) | (t.a0 >>> (31 - s))
        val hb0 = (t.b1 << s) | (t.b0 >>> (31 - s))
        val ha = (ha0 ^ (t.cp & (ha0 ^ t.a1))) & ~t.c0
        val hb = (hb0 ^ (t.cp & (hb0 ^ t.b1))) & ~t.c0
        val xa = (u64(ha) << 31) | u64(a(0))
        val xb = (u64(hb) << 31) | u64(b(0))
        val (fg0, fg1) = factors(0, xa, xb, 1L, 1L << 32)
        val adjusted0 = fg0 + 0x7fffffff7fffffffL
        val adjusted1 = fg1 + 0x7fffffff7fffffffL
        val f0 = (adjusted0 & 0xffffffffL) - 0x7fffffffL
        val g0 = (adjusted0 >>> 32) - 0x7fffffffL
        val f1 = (adjusted1 & 0xffffffffL) - 0x7fffffffL
        val g1 = (adjusted1 >>> 32) - 0x7fffffffL
        val negab = coReduce(a, b, xlen, f0, g0, f1, g1)
        val nega = -u64(negab & 1)
        val negb = -u64(negab >>> 1)
        val sf0 = f0 - ((f0 + f0) & nega)
        val sg0 = g0 - ((g0 + g0) & nega)
        val sf1 = f1 - ((f1 + f1) & negb)
        val sg1 = g1 - ((g1 + g1) & negb)
        coReduceMod(u0, u1, y, xlen, y0i, sf0, sg0, sf1, sg1)
        coReduceMod(v0, v1, x, xlen, x0i, sf0, sg0, sf1, sg1)
        rounds(num - 31)
      rounds(62 * xlen + 31)
      val r = foldInts(1, xlen, b(0) ^ 1)((acc, j) => acc | b(j)) | ((x(0) & y(0) & 1) ^ 1)
      r == 0

  /** x + k 2^sc y into x, truncated to `xlen` words, sc = 31 sch + scl with scl in [0, 30]; xlen at
    * least ylen; both signed, of one stride (`zint_add_scaled_mul_small`, `:537-570`).
    */
  def addScaledMulSmall(
      x: Words,
      xlen: Int,
      y: Words,
      ylen: Int,
      stride: Int,
      k: Int,
      sch: Int,
      scl: Int
  ): Unit =
    if ylen != 0 then
      val ysign = -(y(stride * (ylen - 1)) >>> 30) >>> 1
      @tailrec def go(i: Int, b: Int, j: Int, left: Int, tw: Int, cc: Int): Unit = if i < xlen then
        val wy = if left > 0 then y(j) else ysign
        val wys = ((wy << scl) & 0x7fffffff) | tw
        val z = u64(wys) * k.toLong + u64(x(b)) + cc.toLong
        x(b) = z.toInt & 0x7fffffff
        go(
          i + 1,
          b + stride,
          if left > 0 then j + stride else j,
          if left > 0 then left - 1 else left,
          wy >>> (31 - scl),
          (z >>> 31).toInt
        )
      go(sch, sch * stride, 0, ylen, 0, 0)

  /** x - 2^sc y into x: [[addScaledMulSmall]] with k = -1 (`zint_sub_scaled`, `:574-604`). */
  def subScaled(x: Words, xlen: Int, y: Words, ylen: Int, stride: Int, sch: Int, scl: Int): Unit =
    if ylen != 0 then
      val ysign = -(y(stride * (ylen - 1)) >>> 30) >>> 1
      @tailrec def go(i: Int, b: Int, j: Int, left: Int, tw: Int, cc: Int): Unit = if i < xlen then
        val wy = if left > 0 then y(j) else ysign
        val wys = ((wy << scl) & 0x7fffffff) | tw
        val w = x(b) - wys - cc
        x(b) = w & 0x7fffffff
        go(
          i + 1,
          b + stride,
          if left > 0 then j + stride else j,
          if left > 0 then left - 1 else left,
          wy >>> (31 - scl),
          w >>> 31
        )
      go(sch, sch * stride, 0, ylen, 0, 0)
