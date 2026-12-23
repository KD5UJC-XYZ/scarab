// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenMp31.*
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenWords.*

/** The polynomials of FN-DSA key generation, as go-fn-dsa v0.3.0 computes with them
  * (`fndsa/kgen_poly.go`): small polynomials (bytes), polynomials of big coefficients (a
  * coefficient's words n apart, [[FnDsaKeygenZint31]]) and their fixed-point approximations
  * ([[FnDsaKeygenFxr]]).
  */
private[jvm] object FnDsaKeygenPoly:
  /** d = f mod p, f small (`poly_mp_set_small`, `:4-9`). */
  def mpSetSmall(logn: Int, d: Words, f: Array[Byte], p: Int): Unit =
    each(0, 1 << logn)(i => d(i) = mpSet(f(i).toInt, p))

  /** f from one signed word a coefficient to its residue mod p, in place (`poly_mp_set`, `:13-20`).
    */
  def mpSetSigned(logn: Int, f: Words, p: Int): Unit =
    each(0, 1 << logn) { i =>
      val x = f(i)
      f(i) = mpSet(x | ((x & 0x40000000) << 1), p)
    }

  /** f mod p to one signed 31-bit word a coefficient, in place (`poly_mp_norm`, `:24-29`). */
  def mpNormed(logn: Int, f: Words, p: Int): Unit =
    each(0, 1 << logn)(i => f(i) = mpNorm(f(i), p) & 0x7fffffff)

  /** d = s, one signed word a coefficient, as small integers; false at the first coefficient beyond
    * `lim` (`poly_big_to_small`, `:39-51`).
    */
  def bigToSmall(logn: Int, d: Array[Byte], s: Words, lim: Int): Boolean =
    all(0, 1 << logn) { i =>
      val x = s(i)
      val z = x | ((x & 0x40000000) << 1)
      if z < -lim || z > lim then false
      else
        d(i) = z.toByte
        true
    }

  /** The leading zeros of a 32-bit word, 32 for zero (`lzcnt32`, `:54-78`). */
  def lzcnt32(x: Int): Int =
    val y4 = x >>> 16
    val m4 = (y4 - 1) >>> 16
    val r4 = m4 & 0x10
    val x3 = y4 | (m4 & x)
    val y3 = x3 >>> 8
    val m3 = (y3 - 1) >>> 8
    val r3 = r4 | (m3 & 0x08)
    val x2 = y3 | (m3 & x3)
    val y2 = x2 >>> 4
    val m2 = (y2 - 1) >>> 4
    val r2 = r3 | (m2 & 0x04)
    val x1 = y2 | (m2 & x2)
    val y1 = x1 >>> 2
    val m1 = (y1 - 1) >>> 2
    val r1 = r2 | (m1 & 0x02)
    val x0 = y1 | (m1 & x1)
    r1 + 2 + ((x0 + 1) >>> 2) - x0

  /** The greatest bit length of the coefficients of f, of `flen` words each, the sign bit not
    * counted (`poly_max_bitlength`, `:91-124`).
    */
  def maxBitlength(logn: Int, f: Words, flen: Int): Int =
    if flen == 0 then 0
    else
      val n = 1 << logn
      @tailrec def go(i: Int, t: Int, tk: Int): Int =
        if i == n then 31 * tk + 32 - lzcnt32(t)
        else
          val m = -(f(i + ((flen - 1) << logn)) >>> 30) & 0x7fffffff
          // the top non-zero sign-adjusted word and its index
          val c = foldInts(0, flen, 0) { (acc, j) =>
            val w = f(i + (j << logn)) ^ m
            val nz = ((w - 1) >>> 31) - 1
            acc ^ (nz & (acc ^ w))
          }
          val ck = foldInts(0, flen, 0) { (acc, j) =>
            val w = f(i + (j << logn)) ^ m
            val nz = ((w - 1) >>> 31) - 1
            acc ^ (nz & (acc ^ j))
          }
          val rr = tbmask((tk - ck) | (((tk ^ ck) - 1) & (t - c)))
          go(i + 1, t ^ (rr & (t ^ c)), tk ^ (rr & (tk ^ ck)))
      go(0, 0, 0)

  /** x / 31 for x up to 63487 (`divrem31`, `:128-132`); the remainder is x - 31 q. */
  inline def div31(x: Int): Int = (x * 67651) >>> 21

  /** d = f / 2^sc as fixed-point values, |f| < 2^(30 + sc) (`poly_big_to_fixed`, `:141-205`). */
  def bigToFixed(logn: Int, d: Fixed, f: Words, flen: Int, sc: Int): Unit =
    val n = 1 << logn
    if flen == 0 then each(0, n)(i => d(i) = 0L)
    else
      // sc = 31 sch + scl with scl in 1..31; sch may wrap to -1, harmlessly
      val q = div31(sc)
      val r = sc - 31 * q
      val z = (r - 1) >>> 31
      val sch = q - z
      val scl = r | (31 & -z)
      val t0 = (sch - 1) & 0xffffff
      val t1 = sch & 0xffffff
      val t2 = (sch + 1) & 0xffffff
      each(0, n) { i =>
        def word(target: Int): Int =
          foldInts(0, flen, 0)((w, j) =>
            w | (f(i + (j << logn)) & -((((j & 0xffffff) ^ target) - 1) >>> 31))
          )
        // copies of the sign where there are not enough words for the scaling
        val ws = -(f(i + ((flen - 1) << logn)) >>> 30) >>> 1
        val w0 = word(t0) | (ws & -((flen - sch) >>> 31))
        val w1 = word(t1) | (ws & -((flen - sch - 1) >>> 31))
        val w2 = word(t2) | (ws & -((flen - sch - 2) >>> 31))
        val signed2 = w2 | ((w2 & 0x40000000) << 1)
        val xl = (w0 >>> (scl - 1)) | (w1 << (32 - scl))
        val xh = (w1 >>> scl) | (signed2 << (31 - scl))
        d(i) = u64(xl) | (u64(xh) << 32)
      }

  /** F - 2^sc k f into F, modulo X^n + 1, k small and signed, by the quadratic product
    * (`poly_sub_scaled`, `:214-240`).
    */
  def subScaled(
      logn: Int,
      bigF: Words,
      bigFlen: Int,
      f: Words,
      flen: Int,
      k: Words,
      sc: Int
  ): Unit =
    val sch = div31(sc)
    val scl = sc - 31 * sch
    if flen != 0 && sch < bigFlen then
      val b = sch << logn
      val n = 1 << logn
      each(0, n) { i =>
        @tailrec def go(j: Int, c: Int, kf: Int): Unit = if j < n then
          FnDsaKeygenZint31.addScaledMulSmall(
            bigF.from(c),
            bigFlen - sch,
            f.from(j),
            flen,
            n,
            kf,
            0,
            scl
          )
          if i + j == n - 1 then go(j + 1, b, -kf) else go(j + 1, c + 1, kf)
        go(0, b + i, -k(i))
      }

  /** F - 2^sc k f into F, f in RNS+NTT over flen + 1 words and F plain (`poly_sub_scaled_ntt`,
    * `:247-285`).
    */
  def subScaledNtt(
      logn: Int,
      bigF: Words,
      bigFlen: Int,
      f: Words,
      flen: Int,
      k: Words,
      sc: Int,
      tmp: Words
  ): Unit =
    val n = 1 << logn
    val tlen = flen + 1
    val gm = tmp
    val igm = tmp.from(n)
    val fk = tmp.from(2 * n)
    val t1 = tmp.from(2 * n + (tlen << logn))
    val sch = div31(sc)
    val scl = sc - 31 * sch
    each(0, tlen) { i =>
      val prime = Primes(i)
      val p = prime.p
      val p0i = prime.p0i
      val r2 = prime.r2
      mpMkgmigm(logn, gm, igm, prime.g, prime.ig, p, p0i)
      each(0, n)(j => t1(j) = mpSet(k(j), p))
      mpNtt(logn, t1, gm, p, p0i)
      val fs = f.from(i << logn)
      val ff = fk.from(i << logn)
      each(0, n)(j => ff(j) = mpMmul(mpMmul(t1(j), fs(j), p, p0i), r2, p, p0i))
      mpIntt(logn, ff, igm, p, p0i)
    }
    FnDsaKeygenZint31.rebuildCrt(fk, tlen, n, 1, true, t1)
    each(0, n)(i =>
      FnDsaKeygenZint31.subScaled(bigF.from(i), bigFlen, fk.from(i), tlen, n, sch, scl)
    )

  /** F - 2^sc k ft into F at depth 1, ft the f of that depth computed from the top-level f, F of
    * one or two words a coefficient; k is consumed (`poly_sub_kf_scaled_depth1`, `:308-456`).
    */
  def subKfScaledDepth1(
      lognTop: Int,
      bigF: Words,
      fglen: Int,
      k: Words,
      sc: Int,
      f: Array[Byte],
      tmp: Words
  ): Unit =
    val logn = lognTop - 1
    val n = 1 << logn
    val hn = n >> 1
    val gm = tmp
    val t1 = tmp.from(n)
    val t2 = tmp.from(2 * n)
    // F to RNS, with one or two primes
    if fglen == 1 then
      val p = Primes(0).p
      each(0, n) { i =>
        val xf = bigF(i)
        bigF(i) = mpSet(xf | ((xf & 0x40000000) << 1), p)
      }
    else
      val p0 = Primes(0).p
      val p00i = Primes(0).p0i
      val z0 = mpHalf(Primes(0).r2, p0)
      val p1 = Primes(1).p
      val p10i = Primes(1).p0i
      val z1 = mpHalf(Primes(1).r2, p1)
      each(0, n) { i =>
        val xl = bigF(i)
        val xh = bigF(i + n) | ((bigF(i + n) & 0x40000000) << 1)
        val yl0 = xl - (p0 & ~tbmask(xl - p0))
        val yh0 = mpSet(xh, p0)
        val r0 = mpAdd(yl0, mpMmul(yh0, z0, p0, p00i), p0)
        val yl1 = xl - (p1 & ~tbmask(xl - p1))
        val yh1 = mpSet(xh, p1)
        val r1 = mpAdd(yl1, mpMmul(yh1, z1, p1, p10i), p1)
        bigF(i) = r0
        bigF(i + n) = r1
      }
    // for each prime: F to RNS+NTT, minus (2^sc) k ft with ft computed in RNS+NTT
    each(0, fglen) { i =>
      val prime = Primes(i)
      val p = prime.p
      val p0i = prime.p0i
      val r2 = prime.r2
      val r3 = mpMmul(r2, r2, p, p0i)
      mpMkgm(logn, gm, prime.g, p, p0i)
      // k <- (2^sc) k, into NTT
      val scv =
        foldInts(0, sc >>> 5, mpMmul(1 << (sc & 31), r2, p, p0i))((v, _) => mpMmul(v, r2, p, p0i))
      each(0, n) { j =>
        val x = mpSet(k(j), p)
        k(j) = mpMmul(scv, x, p, p0i)
      }
      mpNtt(logn, k, gm, p, p0i)
      val fu = bigF.from(i << logn)
      mpNtt(logn, fu, gm, p, p0i)
      // ft = N(f) = f_e^2 - X f_o^2, with f = f_e(X^2) + X f_o(X^2); NTT(X) from gm
      each(0, n) { j =>
        t1(j) = mpSet(f((j << 1) + 0).toInt, p)
        t2(j) = mpSet(f((j << 1) + 1).toInt, p)
      }
      mpNtt(logn, t1, gm, p, p0i)
      mpNtt(logn, t2, gm, p, p0i)
      each(0, hn) { j =>
        val xe0 = mpMmul(t1((j << 1) + 0), t1((j << 1) + 0), p, p0i)
        val xe1 = mpMmul(t1((j << 1) + 1), t1((j << 1) + 1), p, p0i)
        val xo0 = mpMmul(t2((j << 1) + 0), t2((j << 1) + 0), p, p0i)
        val xo1 = mpMmul(t2((j << 1) + 1), t2((j << 1) + 1), p, p0i)
        val xv0 = gm(hn + j)
        val xv1 = p - xv0
        val xf0 = mpSub(xe0, mpMmul(xo0, xv0, p, p0i), p)
        val xf1 = mpSub(xe1, mpMmul(xo1, xv1, p, p0i), p)
        val xkf0 = mpMmul(mpMmul(xf0, k((j << 1) + 0), p, p0i), r3, p, p0i)
        val xkf1 = mpMmul(mpMmul(xf1, k((j << 1) + 1), p, p0i), r3, p, p0i)
        fu((j << 1) + 0) = mpSub(fu((j << 1) + 0), xkf0, p)
        fu((j << 1) + 1) = mpSub(fu((j << 1) + 1), xkf1, p)
      }
      // F back to RNS
      mpMkigm(logn, t1, prime.ig, p, p0i)
      mpIntt(logn, fu, t1, p, p0i)
      // k back to its plain value, for the next prime
      if (i + 1) < fglen then
        mpIntt(logn, k, t1, p, p0i)
        val back = foldInts(0, sc >>> 5, 1 << (-sc & 31))((v, _) => mpMmul(v, 1, p, p0i))
        each(0, n)(j => k(j) = mpNorm(mpMmul(back, k(j), p, p0i), p))
    }
    // F from RNS to plain integers
    if fglen == 1 then
      val p = Primes(0).p
      each(0, n)(i => bigF(i) = mpNorm(bigF(i), p) & 0x7fffffff)
    else
      val p0 = Primes(0).p
      val p1 = Primes(1).p
      val p10i = Primes(1).p0i
      val s = Primes(1).s
      val pp = u64(p0) * u64(p1)
      val hpp = pp >>> 1
      each(0, n) { i =>
        val x0 = bigF(i)
        val x1 = bigF(i + n)
        val x0m1 = x0 - (p1 & ~tbmask(x0 - p1))
        val y = mpMmul(mpSub(x1, x0m1, p1), s, p1, p10i)
        val z0 = u64(x0) + u64(p0) * u64(y)
        val z = z0 - (pp & -((hpp - z0) >>> 63))
        bigF(i) = z.toInt & 0x7fffffff
        bigF(i + n) = (z >>> 31).toInt & 0x7fffffff
      }
