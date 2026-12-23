// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenMp31.*
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenPoly.*
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenWords.*
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenZint31.{
  bezout,
  modSmallSigned,
  mulSmall,
  rebuildCrt
}
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenFxr as Fxr

/** The NTRU equation solved as go-fn-dsa v0.3.0 solves it (`fndsa/kgen_ntru.go`): for small f and g
  * of odd parity, small F and G with f G - g F = q modulo X^n + 1, by the field norm down to the
  * resultants, a Bezout relation there, and Babai's reduction on the way back up. The solution the
  * reference finds is one of several; this one is the same, offset for offset in its buffers
  * ([[FnDsaKeygenWords]]). `tmp` has 5n words and `tmpFxr` 2.5n values, as `KeyGen` allocates them
  * (`kgen.go:42-43`).
  */
private[jvm] object FnDsaKeygenNtru:
  private val Q = 12289

  /** Words a coefficient of (f, g) at each depth, and of the unreduced F (`max_bl_small`,
    * `max_bl_large`, `kgen_ntru.go:17-22`); the top words of f the reduction reads (`word_win`,
    * `:23-25`); the depth from which (f, g) are saved (`min_save_fg`, `:26-28`).
    */
  private val MaxBlSmall = IArray(1, 1, 2, 3, 4, 8, 14, 27, 53, 104, 207)
  private val MaxBlLarge = IArray(1, 2, 3, 6, 11, 21, 40, 78, 155, 308)
  private val WordWin = IArray(1, 1, 2, 2, 2, 3, 3, 4, 5, 7)
  private val MinSaveFg = IArray(0, 0, 1, 2, 2, 2, 2, 2, 3, 3, 4)

  /** From this degree the subtraction of k f is done in NTT (`min_logn_fgntt`, `:250`). */
  private val MinLognFgntt = 4

  /** f and g in RNS+NTT at the start of `tmp`, one word a coefficient (`make_fg_zero`, `:36-48`).
    */
  private def makeFgZero(logn: Int, f: Array[Byte], g: Array[Byte], tmp: Words): Unit =
    val n = 1 << logn
    val ft = tmp
    val gt = tmp.from(n)
    val gm = tmp.from(2 * n)
    val p = Primes(0).p
    val p0i = Primes(0).p0i
    mpSetSmall(logn, ft, f, p)
    mpSetSmall(logn, gt, g, p)
    mpMkgm(logn, gm, Primes(0).g, p, p0i)
    mpNtt(logn, ft, gm, p, p0i)
    mpNtt(logn, gt, gm, p, p0i)

  /** (f, g) of depth `depth` to those of the next, at the start of `tmp`, in RNS+NTT
    * (`make_fg_step`, `:59-135`).
    */
  private def makeFgStep(lognTop: Int, depth: Int, tmp: Words): Unit =
    val logn = lognTop - depth
    val n = 1 << logn
    val hn = n >> 1
    val slen = MaxBlSmall(depth)
    val tlen = MaxBlSmall(depth + 1)
    val fd = tmp
    val gd = tmp.from(hn * tlen)
    val offFgs = 2 * hn * tlen
    val fgs = tmp.from(offFgs)
    val fs = fgs
    val gs = fgs.from(n * slen)
    val offT1 = offFgs + 2 * n * slen
    val t1 = tmp.from(offT1)
    val t2 = tmp.from(offT1 + n)
    copyWords(fgs, tmp, 2 * n * slen)
    // the first slen words from the input directly; the sources back to RNS on the way
    each(0, slen) { i =>
      val prime = Primes(i)
      val p = prime.p
      val p0i = prime.p0i
      val r2 = prime.r2
      val ks = i * n
      val kd = i * hn
      each(0, hn) { j =>
        fd(kd + j) = mpMmul(mpMmul(fs(ks + 2 * j), fs(ks + 2 * j + 1), p, p0i), r2, p, p0i)
        gd(kd + j) = mpMmul(mpMmul(gs(ks + 2 * j), gs(ks + 2 * j + 1), p, p0i), r2, p, p0i)
      }
      mpMkigm(logn, t1, prime.ig, p, p0i)
      mpIntt(logn, fs.from(ks), t1, p, p0i)
      mpIntt(logn, gs.from(ks), t1, p, p0i)
    }
    rebuildCrt(fgs, slen, n, 2, true, tmp.from(offT1))
    // the remaining output words
    each(slen, tlen) { i =>
      val prime = Primes(i)
      val p = prime.p
      val p0i = prime.p0i
      val r2 = prime.r2
      val rx = mpRx31(slen, p, p0i, r2)
      mpMkgm(logn, t1, prime.g, p, p0i)
      val kd = i * hn
      each(0, n)(j => t2(j) = modSmallSigned(fs.from(j), slen, n, p, p0i, r2, rx))
      mpNtt(logn, t2, t1, p, p0i)
      each(0, hn)(j => fd(kd + j) = mpMmul(mpMmul(t2(2 * j), t2(2 * j + 1), p, p0i), r2, p, p0i))
      each(0, n)(j => t2(j) = modSmallSigned(gs.from(j), slen, n, p, p0i, r2, rx))
      mpNtt(logn, t2, t1, p, p0i)
      each(0, hn)(j => gd(kd + j) = mpMmul(mpMmul(t2(2 * j), t2(2 * j + 1), p, p0i), r2, p, p0i))
    }

  /** (f, g) at depth `depth` < logn, RNS+NTT (`make_fg_intermediate`, `:145-152`). */
  private def makeFgIntermediate(
      lognTop: Int,
      f: Array[Byte],
      g: Array[Byte],
      depth: Int,
      tmp: Words
  ): Unit =
    makeFgZero(lognTop, f, g, tmp)
    each(0, depth)(d => makeFgStep(lognTop, d, tmp))

  /** (f, g) at the deepest level, Res(f, X^n + 1) and Res(g, X^n + 1), the intermediate ones from
    * the save threshold on copied downwards from `savOff`; false where f is not invertible modulo
    * the first prime (`make_fg_deepest`, `:161-197`).
    */
  private def makeFgDeepest(
      lognTop: Int,
      f: Array[Byte],
      g: Array[Byte],
      tmp: Words,
      savOff: Int
  ): Boolean =
    makeFgZero(lognTop, f, g, tmp)
    val b = foldInts(0, 1 << lognTop, 0)((acc, i) => acc | (tmp(i) - 1))
    if (b >>> 31) != 0 then false
    else
      @tailrec def steps(d: Int, off: Int): Unit = if d < lognTop then
        makeFgStep(lognTop, d, tmp)
        val d2 = d + 1
        if d2 < lognTop && d2 >= MinSaveFg(lognTop) then
          val fglen = MaxBlSmall(d2) << (lognTop + 1 - d2)
          copyWords(tmp.from(off - fglen), tmp, fglen)
          steps(d + 1, off - fglen)
        else steps(d + 1, off)
      steps(0, savOff)
      true

  /** The integers F and G with Res(f) G - Res(g) F = q, into `tmp` (`solve_NTRU_deepest`,
    * `:206-245`).
    */
  private def solveDeepest(lognTop: Int, f: Array[Byte], g: Array[Byte], tmp: Words): Boolean =
    makeFgDeepest(lognTop, f, g, tmp, 5 << lognTop) && {
      val slen = MaxBlSmall(lognTop)
      val bigFp = tmp
      val bigGp = tmp.from(slen)
      val fgp = tmp.from(2 * slen)
      val fp = fgp
      val gp = fgp.from(slen)
      val t1 = tmp.from(4 * slen)
      copyWords(fgp, tmp, 2 * slen)
      rebuildCrt(fgp, slen, 1, 2, false, t1)
      // f G - g F = 1, then F times q (G is discarded)
      bezout(bigGp, bigFp, fp, gp, slen, t1) && mulSmall(bigFp, slen, Q) == 0
    }

  /** One level up: (F, G) of the deeper level, plain, at the start of `tmp`, replaced with those of
    * this one (`solve_NTRU_intermediate`, `:258-598`).
    */
  private def solveIntermediate(
      lognTop: Int,
      f: Array[Byte],
      g: Array[Byte],
      depth: Int,
      tmp: Words,
      tmpFxr: Fixed
  ): Boolean =
    val logn = lognTop - depth
    val n = 1 << logn
    val hn = n >> 1
    val slen = MaxBlSmall(depth)
    val llen = MaxBlLarge(depth)
    val dlen = MaxBlSmall(depth + 1)
    // (f, g) of this level, RNS+NTT, after the deeper level's F
    val fgt0 = tmp.from(dlen * hn)
    if depth < MinSaveFg(lognTop) then makeFgIntermediate(lognTop, f, g, depth, fgt0)
    else
      val savOff = foldInts(MinSaveFg(lognTop), depth + 1, 5 << lognTop)((off, d) =>
        off - (MaxBlSmall(d) << (lognTop + 1 - d))
      )
      copyWords(fgt0, tmp.from(savOff), 2 * slen * n)
    // layout: Ft (llen n), ft (slen n), gt (slen n), Fd (dlen hn)
    val bigFt = tmp
    val offFt = n * llen
    copyWords(tmp.from(offFt), fgt0, 2 * n * slen)
    val fgt = tmp.from(offFt)
    val ft = fgt
    val gt = fgt.from(n * slen)
    val offFd = offFt + 2 * n * slen
    val bigFd = tmp.from(offFd)
    copyWords(bigFd, tmp, hn * dlen)
    // Fd to RNS, in the last hn slots of each modulus's line of Ft
    each(0, llen) { i =>
      val prime = Primes(i)
      val rx = mpRx31(dlen, prime.p, prime.p0i, prime.r2)
      val kt = i * n + hn
      each(0, hn)(j =>
        bigFt(kt + j) = modSmallSigned(bigFd.from(j), dlen, hn, prime.p, prime.p0i, prime.r2, rx)
      )
    }
    // F (unreduced) modulo each prime; (f, g) back to RNS on the way, and to plain at slen primes
    val t1 = tmp.from(offFd)
    each(0, llen) { i =>
      if i == slen then rebuildCrt(fgt, slen, n, 2, true, t1)
      val prime = Primes(i)
      val p = prime.p
      val p0i = prime.p0i
      val r2 = prime.r2
      val gm = t1
      val igm = t1.from(n)
      val gx = t1.from(2 * n)
      mpMkgmigm(logn, gm, igm, prime.g, prime.ig, p, p0i)
      if i < slen then
        // Go's copy(gx, gt[i*n:]): the shorter of the two slices
        copyWords(gx, gt.from(i * n), math.min(gx.length, n * slen - i * n))
        mpIntt(logn, ft.from(i * n), igm, p, p0i)
        mpIntt(logn, gt.from(i * n), igm, p, p0i)
      else
        val rx = mpRx31(slen, p, p0i, r2)
        each(0, n)(j => gx(j) = modSmallSigned(gt.from(j), slen, n, p, p0i, r2, rx))
        mpNtt(logn, gx, gm, p, p0i)
      val fe = bigFt.from(i * n)
      mpNtt(logn - 1, fe.from(hn), gm, p, p0i)
      each(0, hn) { j =>
        val ga = gx((j << 1) + 0)
        val gb = gx((j << 1) + 1)
        val mFp = mpMmul(fe(j + hn), r2, p, p0i)
        fe((j << 1) + 0) = mpMmul(gb, mFp, p, p0i)
        fe((j << 1) + 1) = mpMmul(ga, mFp, p, p0i)
      }
      mpIntt(logn, fe, igm, p, p0i)
    }
    if slen == llen then rebuildCrt(fgt, slen, n, 1, true, t1)
    rebuildCrt(bigFt, llen, n, 1, true, t1)
    // Babai's reduction of F by k = round(F / f), in fixed point on the top words
    val useSubNtt = depth > 1 && logn >= MinLognFgntt
    val slenAdj = if useSubNtt then slen + 1 else slen
    val rt3 = tmpFxr
    val rlen = math.min(WordWin(depth), slen)
    val blen = slen - rlen
    val scaleFg = 31 * blen
    val scaleX = maxBitlength(logn, ft.from(blen * n), rlen)
    val scaleT0 = 15 - logn
    val scaleT = scaleT0 ^ ((scaleT0 ^ scaleX) & tbmask(scaleX - scaleT0))
    val scdiff = scaleX - scaleT
    bigToFixed(logn, rt3, ft.from(blen * n), rlen, scdiff)
    // rt3 <- adj(f) / (f adj(f))
    Fxr.fft(logn, rt3)
    Fxr.invMul2eFft(logn, rt3, scaleT)
    // layout: Ft, ft (slenAdj n), k (n), t2 (the rest)
    val k = tmp.from(offFt + n * slenAdj)
    val t2 = tmp.from(offFt + n * slenAdj + n)
    val rt1 = tmpFxr.from(n)
    if useSubNtt then
      val gm = t2
      val tn = t2.from(n)
      each(0, slen + 1) { i =>
        val prime = Primes(i)
        val p = prime.p
        val p0i = prime.p0i
        val r2 = prime.r2
        val rx = mpRx31(slen, p, p0i, r2)
        mpMkgm(logn, gm, prime.g, p, p0i)
        each(0, n)(j => tn((i << logn) + j) = modSmallSigned(ft.from(j), slen, n, p, p0i, r2, rx))
        mpNtt(logn, tn.from(i << logn), gm, p, p0i)
      }
      copyWords(ft, tn, slenAdj * n)
    val reduceBits = lognTop match
      case 9  => 9
      case 10 => 8
      case _  => 10
    // the words of F after the shrink, None where a removed word was not redundant
    @tailrec def shrunk(fglen: Int, scaleFG: Int): Option[Int] =
      if fglen > slen && 31 * (fglen - slen) > scaleFG - scaleFg + 30 then
        val xo = (fglen - 2) << logn
        if all(0, n)(i => bigFt(xo + n + i) == (-(bigFt(xo + i) >>> 30) >>> 1)) then
          shrunk(fglen - 1, scaleFG)
        else None
      else Some(fglen)
    @tailrec def reduce(scaleFG: Int, fglen: Int): Boolean =
      val tlen = div31(scaleFG)
      val toff = scaleFG - 31 * tlen
      bigToFixed(logn, rt1, bigFt.from(tlen * n), fglen - tlen, scaleX + toff)
      // rt1 <- (F adj(f)) / (f adj(f)), k <- round(rt1)
      Fxr.fft(logn, rt1)
      Fxr.mulFft(logn, rt1, rt3)
      Fxr.ifft(logn, rt1)
      each(0, n)(i => k(i) = Fxr.round(rt1(i)))
      val scaleK = scaleFG - scaleFg
      if depth == 1 then subKfScaledDepth1(lognTop, bigFt, fglen, k, scaleK, f, t2)
      else if useSubNtt then subScaledNtt(logn, bigFt, fglen, ft, slen, k, scaleK, t2)
      else subScaled(logn, bigFt, fglen, ft, slen, k, scaleK)
      if scaleFG <= scaleFg then true
      else
        val next = if scaleFG <= scaleFg + reduceBits then scaleFg else scaleFG - reduceBits
        shrunk(fglen, next) match
          case Some(len) => reduce(next, len)
          case None      => false
    reduce(31 * llen, llen)

  /** The top level, depth 0, with a single prime and the full expression of k (`solve_NTRU_depth0`,
    * `:605-807`).
    */
  private def solveDepth0(
      logn: Int,
      f: Array[Byte],
      g: Array[Byte],
      tmp: Words,
      tmpFxr: Fixed
  ): Boolean =
    val n = 1 << logn
    val hn = n >> 1
    val prime = Primes(0)
    val p = prime.p
    val p0i = prime.p0i
    val r2 = prime.r2
    val t1 = tmp
    val t2 = tmp.from(n)
    val t3 = tmp.from(2 * n)
    val t4 = tmp.from(3 * n)
    val t5 = tmp.from(4 * n)
    // Fd to RNS+NTT, into t3
    val gm = t4
    mpMkgm(logn, gm, prime.g, p, p0i)
    mpSetSigned(logn - 1, t1, p)
    mpNtt(logn - 1, t1, gm, p, p0i)
    copyWords(t3, t1, hn)
    // F (unreduced, RNS+NTT) into t1
    mpSetSmall(logn, t2, g, p)
    mpNtt(logn, t2, gm, p, p0i)
    each(0, hn) { i =>
      val ga = t2((i << 1) + 0)
      val gb = t2((i << 1) + 1)
      val mF = mpMmul(t3(i), r2, p, p0i)
      t1((i << 1) + 0) = mpMmul(gb, mF, p, p0i)
      t1((i << 1) + 1) = mpMmul(ga, mF, p, p0i)
    }
    // f (RNS+NTT) into t3, invertible modulo p
    mpSetSmall(logn, t3, f, p)
    mpNtt(logn, t3, gm, p, p0i)
    all(0, n)(i => t3(i) != 0) && {
      // numerator F adj(f) + G adj(g) into t2, denominator f adj(f) + g adj(g) into t3, with
      // G = (q + g F) / f modulo p
      each(0, hn) { i =>
        val tf0 = t3(i)
        val tf1 = t3(n - 1 - i)
        val tg0 = t2(i)
        val tg1 = t2(n - 1 - i)
        val tF0 = t1(i)
        val tF1 = t1(n - 1 - i)
        val mf0 = mpMmul(tf0, r2, p, p0i)
        val mf1 = mpMmul(tf1, r2, p, p0i)
        val mg0 = mpMmul(tg0, r2, p, p0i)
        val mg1 = mpMmul(tg1, r2, p, p0i)
        val tG0 = mpDiv(mpAdd(Q, mpMmul(mg0, tF0, p, p0i), p), tf0, p)
        val tG1 = mpDiv(mpAdd(Q, mpMmul(mg1, tF1, p, p0i), p), tf1, p)
        val kn0 = mpAdd(mpMmul(mf1, tF0, p, p0i), mpMmul(mg1, tG0, p, p0i), p)
        val kn1 = mpAdd(mpMmul(mf0, tF1, p, p0i), mpMmul(mg0, tG1, p, p0i), p)
        val kd = mpAdd(mpMmul(mf0, tf1, p, p0i), mpMmul(mg0, tg1, p, p0i), p)
        t2(i) = kn0
        t2(n - 1 - i) = kn1
        t3(i) = kd
        t3(n - 1 - i) = kd
      }
      // both back to plain integers
      mpMkigm(logn, t4, prime.ig, p, p0i)
      mpIntt(logn, t2, t4, p, p0i)
      mpIntt(logn, t3, t4, p, p0i)
      each(0, n) { i =>
        t2(i) = mpNorm(t2(i), p)
        t3(i) = mpNorm(t3(i), p)
      }
      // to FFT, scaled down by 2^10; the denominator is self-adjoint, so half its FFT is kept
      val downscale = 10
      val rt4 = tmpFxr
      each(0, n)(i => rt4(i) = t3(i).toLong << (32 - downscale))
      Fxr.fft(logn, rt4)
      val rt5 = tmpFxr
      val rt3 = tmpFxr.from(hn)
      each(0, n)(i => rt3(i) = t2(i).toLong << (32 - downscale))
      Fxr.fft(logn, rt3)
      // k = round(numerator / denominator), to RNS
      Fxr.divSelfadjFft(logn, rt3, rt5)
      Fxr.ifft(logn, rt3)
      each(0, n)(i => t2(i) = mpSet(Fxr.round(rt3(i)), p))
      // k, f and g to RNS+NTT; F - k f and G = (q + g F) / f
      val gm5 = t5
      mpMkgm(logn, gm5, prime.g, p, p0i)
      mpSetSmall(logn, t3, f, p)
      mpSetSmall(logn, t4, g, p)
      mpNtt(logn, t2, gm5, p, p0i)
      mpNtt(logn, t3, gm5, p, p0i)
      mpNtt(logn, t4, gm5, p, p0i)
      each(0, n) { i =>
        val tk = t2(i)
        val tf = t3(i)
        val tg = t4(i)
        val mf = mpMmul(tf, r2, p, p0i)
        val mg = mpMmul(tg, r2, p, p0i)
        val tF = mpSub(t1(i), mpMmul(mf, tk, p, p0i), p)
        val tG = mpDiv(mpAdd(Q, mpMmul(mg, tF, p, p0i), p), tf, p)
        t1(i) = tF
        t2(i) = tG
      }
      // F and G back to plain integers
      mpMkigm(logn, t3, prime.ig, p, p0i)
      mpIntt(logn, t1, t3, p, p0i)
      mpIntt(logn, t2, t3, p, p0i)
      mpNormed(logn, t1, p)
      mpNormed(logn, t2, p)
      true
    }

  /** F and G for (f, g), into `bigF` and `bigG`; false where none is found, or one coefficient is
    * outside [-127, 127] (`solve_NTRU`, `:815-843`).
    */
  def solve(
      logn: Int,
      f: Array[Byte],
      g: Array[Byte],
      bigF: Array[Byte],
      bigG: Array[Byte],
      tmp: Words,
      tmpFxr: Fixed
  ): Boolean =
    @tailrec def up(depth: Int): Boolean =
      if depth == 0 then true
      else if solveIntermediate(logn, f, g, depth, tmp, tmpFxr) then up(depth - 1)
      else false
    solveDeepest(logn, f, g, tmp) &&
    up(logn - 1) &&
    solveDepth0(logn, f, g, tmp, tmpFxr) &&
    bigToSmall(logn, bigF, tmp, 127) &&
    bigToSmall(logn, bigG, tmp.from(1 << logn), 127)

  /** Whether (f, g) has an acceptable orthogonalised norm, below (0.999 1.17 sqrt(q))^2
    * (`check_ortho_norm`, `:847-872`).
    */
  def orthoNormAcceptable(logn: Int, f: Array[Byte], g: Array[Byte], tmpFxr: Fixed): Boolean =
    val n = 1 << logn
    val rt1 = tmpFxr
    val rt2 = tmpFxr.from(n)
    val rt3 = tmpFxr.from(2 * n)
    Fxr.set(logn, rt1, f)
    Fxr.set(logn, rt2, g)
    Fxr.fft(logn, rt1)
    Fxr.fft(logn, rt2)
    Fxr.invnormFft(logn, rt3, rt1, rt2, 0)
    Fxr.adjFft(logn, rt1)
    Fxr.adjFft(logn, rt2)
    Fxr.mulRealConst(logn, rt1, Fxr.of(Q))
    Fxr.mulRealConst(logn, rt2, Fxr.of(Q))
    Fxr.mulSelfadjFft(logn, rt1, rt3)
    Fxr.mulSelfadjFft(logn, rt2, rt3)
    Fxr.ifft(logn, rt1)
    Fxr.ifft(logn, rt2)
    val sn = foldLongs(0, n, 0L)((s, i) => s + (Fxr.sqr(rt1(i)) + Fxr.sqr(rt2(i))))
    Fxr.lt(sn, 72107278641426L)
