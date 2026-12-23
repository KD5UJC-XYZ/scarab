// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.util.Arrays
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.jvm.FnDsaKeygenWords.*

/** FN-DSA key generation from a seed, as go-fn-dsa v0.3.0 computes it (`KeyGen`, `keygen_inner` and
  * `encode_keypair`, `fndsa/kgen.go:19-128`), for degree 512: the key pair of a KES leaf and of a
  * cold key on Dingo's post-quantum prototype. gouroboros 21e6ecb575 makes a leaf's key with
  * `fndsa.KeyGen(9, bytes.NewReader(seed))` from the leaf's 32-byte seed (`kes/leaf.go:84-89`, by
  * `ExpandKey`, `:118-121`, and `PublicKey`, `:91-95`), and `KeyGen` reads exactly those 32 bytes
  * as the seed of `keygen_inner` (`kgen.go:29-30`). The seed of each leaf is the KES seed expanded
  * down the tree, Blake2b-256 of 0x01 or 0x02 and the parent's seed (`expandSeed`,
  * `kes/sign.go:211-219`; `SumScheme.keyGen`, `kes/sum_leaf.go:254-296`).
  *
  * The algorithm is mirrored, not re-derived: of the many solutions of the NTRU equation the
  * reference finds one, and a pool's registered KES root commits to it, so the port keeps the
  * reference's computation step by step, in its integer and fixed-point arithmetic (no floating
  * point anywhere) and in its own buffer layout ([[FnDsaKeygenWords]]). Only the arithmetic modulo
  * q is not ported: it is [[FnDsa512.Ntt]]'s, exact, the same transform as the reference's
  * (`mqpoly_int_to_ntt`, `mq.go:140-164`) in plain rather than Montgomery representation, and with
  * the same values. The differential suite compares the keys with the library's, byte for byte.
  *
  * Variable time, the key material in ordinary arrays that are not erased: a prototype, not for
  * production use (CRY-1: contained in `crypto.pq.jvm`).
  */
object FnDsaKeygen:
  val SeedSize: Int = 32
  private val LogN = 9

  /** `SigningKeySize(9)` (`util.go:28-31`): the header, f and g of 6 bits a coefficient, F of 8,
    * and the 64-byte hash of the verifying key.
    */
  val SigningKeySize: Int = 1345

  /** `VerifyingKeySize(9)` (`util.go:36-38`). */
  val VerifyingKeySize: Int = FnDsa512.KeySize

  /** Why no key is made. */
  enum Refusal derives CanEqual:
    /** The seed is not of 32 bytes, which gouroboros's leaf refuses (`kes/leaf.go:85-87`). */
    case SeedSize(actual: Int)

  /** A key pair of [[fromSeed]]: the 897-byte verifying key, and the 1,345-byte signing key in an
    * array of the pair's own, which [[erase]] zeroes. It renders as its verifying key alone, so
    * that a pair written to a log shows nothing of the signing key.
    */
  final class KeyPair private[FnDsaKeygen] (
      private[jvm] val signing: Array[Byte],
      val verifyingKey: Bytes
  ):
    /** A copy of the signing key, the caller's, which [[erase]] does not reach. */
    def signingKey: Bytes = Bytes.fromArray(signing)

    /** Zeroes the pair's signing key. */
    def erase(): Unit = Arrays.fill(signing, 0.toByte)

    override def toString: String = s"FnDsaKeygen.KeyPair(<secret>, $verifyingKey)"

  /** The signing and verifying keys of `seed`, encoded as go-fn-dsa encodes them: 1345 and 897
    * bytes. `seed` is read and not kept. What key generation computes on the way (the basis f, g, F
    * and G, the SHAKE256 stream of the seed, the solver's buffers, the encoded parts the signing
    * key is assembled from) is in arrays nothing erases; only the pair's signing key is erased, by
    * [[KeyPair.erase]].
    */
  def fromSeed(seed: Bytes): Either[Refusal, KeyPair] =
    Either.cond(seed.size == SeedSize, encoded(keygen(LogN, seed)), Refusal.SeedSize(seed.size))

  /** The secret basis (f, g, F, G); G is not encoded but is recomputed by a signer. */
  final private[jvm] case class Basis(
      f: IArray[Byte],
      g: IArray[Byte],
      bigF: IArray[Byte],
      bigG: IArray[Byte]
  )

  /** `keygen_inner` (`kgen.go:52-93`) for a seed of any length, at degree 2^logn for logn in [2,
    * 10], with the buffers `KeyGen` allocates (`kgen.go:37-44`), reused from one attempt to the
    * next as it reuses them.
    */
  private[jvm] def keygen(logn: Int, seed: Bytes): Basis =
    val n = 1 << logn
    val f = new Array[Byte](n)
    val g = new Array[Byte](n)
    val bigF = new Array[Byte](n)
    val bigG = new Array[Byte](n)
    val tmp = Words(new Array[Int](5 * n), 0)
    val tmpFxr = Fixed(new Array[Long](5 * (n >> 1)), 0)
    @tailrec def attempt(stream: ShakeStream, at: Int): Unit =
      val (afterF, sF) = sample(logn, stream, at, f)
      if !invertible(logn, f) then attempt(sF, afterF)
      else
        val (afterG, sG) = sample(logn, sF, afterF, g)
        // ||(g, -f)||^2 < 1.17^2 q, then the orthogonalised norm, then the NTRU equation
        val sn = foldInts(0, n, 0)((s, i) => s + f(i) * f(i) + g(i) * g(i))
        if sn >= 16823 ||
          !FnDsaKeygenNtru.orthoNormAcceptable(logn, f, g, tmpFxr) ||
          !FnDsaKeygenNtru.solve(logn, f, g, bigF, bigG, tmp, tmpFxr)
        then attempt(sG, afterG)
    attempt(ShakeStream(seed, Shake256(StreamChunk)(seed)), 0)
    Basis(
      IArray.unsafeFromArray(f),
      IArray.unsafeFromArray(g),
      IArray.unsafeFromArray(bigF),
      IArray.unsafeFromArray(bigG)
    )

  private val StreamChunk = 8192

  /** SHAKE256 of the seed as `shake256prng` reads it, two bytes at a time, little-endian
    * (`util.go:226-264`): the output stream is the same however it is buffered. `bytes` is its
    * first part; a read past its end recomputes a longer one, which begins with it.
    */
  final private class ShakeStream(seed: Bytes, bytes: Bytes):
    def covering(size: Int): ShakeStream =
      if size <= bytes.size then this
      else ShakeStream(seed, Shake256(math.max(size, 2 * bytes.size))(seed))

    def u16(at: Int): Int = bytes.littleEndian(at, 2).fold(0)(_.toInt)

  /** The distribution of a coefficient of f or g for degree 512 and below, and for 1024
    * (`KGDist_512`, `KGDist_1024`, `kgen_gauss.go:6-15`).
    */
  private val Dist512 = IArray(29543, 23286, 17574, 12669, 8706, 5692, 3535, 2083, 1164, 615, 308,
    146, 65, 28, 11, 4, 1)
  private val Dist1024 = IArray(28207, 19623, 12472, 7198, 3753, 1761, 742, 280, 94, 28, 8, 2)

  /** f sampled from the stream at `at`, with odd parity, into `f`; where the stream then is
    * (`sample_f`, `kgen_gauss.go:19-73`).
    */
  private def sample(logn: Int, stream: ShakeStream, at: Int, f: Array[Byte]): (Int, ShakeStream) =
    val n = 1 << logn
    val table = if logn == 10 then Dist1024 else Dist512
    val zz = if logn == 10 then 1 else 1 << (9 - logn)
    // one value: zz draws of 16 bits, each 2^16 per table entry above its top 15 bits, signed by
    // its low bit; the sum in the top 16 bits
    @tailrec def value(t: Int, s: ShakeStream, pos: Int, aa: Int): (Int, Int, ShakeStream) =
      if t == zz then (aa >> 16, pos, s)
      else
        val covered = s.covering(pos + 2)
        val u = covered.u16(pos)
        val v = u >>> 1
        val a = foldInts(0, table.length, 0)((acc, j) => acc - ((v - table(j)) & 0xffff0000))
        value(t + 1, covered, pos + 2, aa + (a - ((a << 1) & -(u & 1))))
    @tailrec def coefficient(i: Int, parity: Int, s: ShakeStream, pos: Int): (Int, ShakeStream) =
      if i == n then (pos, s)
      else
        val (ai, next, after) = value(0, s, pos, 0)
        // out of [-127, 127] (at low degrees), or the last one of even parity: drawn again
        if ai < -127 || ai > 127 then coefficient(i, parity, after, next)
        else
          f(i) = ai.toByte
          if i == n - 1 then
            if ((parity ^ ai) & 1) != 1 then coefficient(i, parity, after, next)
            else coefficient(i + 1, parity, after, next)
          else coefficient(i + 1, parity ^ ai, after, next)
    coefficient(0, 0, stream, at)

  /** Whether f is invertible modulo X^n + 1 and q: no coefficient of its NTT is zero
    * (`mqpoly_is_invertible`, `mq.go:225-234`). At degree 512 by [[FnDsa512.Ntt]]. At the others,
    * which only the reference's tests ask for, the NTT's coefficients are f's values at the roots
    * of X^n + 1 modulo q, in some order, and are found by splitting: f modulo X^m - c, where c =
    * 7^e and 7 has order 2048, is (lo + s hi) modulo X^(m/2) - s and (lo - s hi) modulo X^(m/2) +
    * s, for s = 7^(e/2) and -s = 7^(e/2 + 1024), down to m = 1; it starts at X^n + 1, c = 7^1024.
    * The recursion is at most 10 deep.
    */
  private def invertible(logn: Int, f: Array[Byte]): Boolean =
    val n = 1 << logn
    def nonZero(p: IArray[Long], e: Int): Boolean =
      if p.length == 1 then p(0) != 0L
      else
        val h = p.length >> 1
        val s = powMod(7L, e >>> 1)
        def half(sign: Long): IArray[Long] =
          IArray.tabulate(h)(i => Math.floorMod(p(i) + sign * s * p(i + h), Q.toLong))
        nonZero(half(1L), e >>> 1) && nonZero(half(-1L), (e >>> 1) + 1024)
    if logn == LogN then
      val ntt = FnDsa512.Ntt.forward(IArray.tabulate(n)(i => Math.floorMod(f(i).toInt, Q)))
      all(0, n)(i => ntt(i) != 0)
    else nonZero(IArray.tabulate(n)(i => Math.floorMod(f(i).toLong, Q.toLong)), 1024)

  private val Q = 12289

  /** base^exponent mod q. */
  private def powMod(base: Long, exponent: Int): Long =
    @tailrec def power(b: Long, e: Int, acc: Long): Long =
      if e == 0 then acc else power(b * b % Q, e >>> 1, if (e & 1) == 1 then acc * b % Q else acc)
    power(base % Q, exponent, 1L)

  /** The keys of `basis`, degree 512 (`encode_keypair`, `kgen.go:97-128`): the signing key's header
    * 0x59, f and g of 6 bits a coefficient and F of 8, two's complement, packed from the low bit
    * (`trim_i8_encode`, `codec.go:15-32`), then SHAKE256 of the verifying key, 64 bytes
    * (`HashedVrfyKeyFromVrfyKey`, `util.go:131-137`); the verifying key's header 0x09 and h = g / f
    * in the NTT representation, 14 bits a coefficient (`modq_encode`, `codec.go:81-97`).
    */
  private[jvm] def encoded(basis: Basis): KeyPair =
    val n = 1 << LogN
    def ntt(p: IArray[Byte]): IArray[Int] =
      FnDsa512.Ntt.forward(IArray.tabulate(n)(i => Math.floorMod(p(i).toInt, Q)))
    val nf = ntt(basis.f)
    val ng = ntt(basis.g)
    val h = IArray.tabulate(n)(i => ((ng(i).toLong * inverse(nf(i))) % Q).toInt)
    val verifying = Bytes.wrap(Array((0x00 + LogN).toByte)) ++ modqEncoded(h)
    // FUN-2 (d): the signing key is written into the one array the pair owns
    val signing = new Array[Byte](SigningKeySize)
    signing(0) = (0x50 + LogN).toByte
    List(trimmed(basis.f, 6), trimmed(basis.g, 6), trimmed(basis.bigF, 8), Shake256(64)(verifying))
      .foldLeft(1) { (at, part) =>
        part.copyTo(signing, at)
        at + part.size
      }
    new KeyPair(signing, verifying)

  /** 1/x mod q for x in [1, q), as x^(q - 2) (the reference's `mq_div`, `mq.go:56-83`). */
  private def inverse(x: Int): Long = powMod(x.toLong, Q - 2)

  /** `trim_i8_encode` (`codec.go:15-32`): the low `bits` of each coefficient, from the low bit. */
  private def trimmed(p: IArray[Byte], bits: Int): Bytes =
    val out = new Array[Byte]((bits * p.length) >>> 3)
    val mask = (1 << bits) - 1
    // the encoding written into a fresh array and wrapped at once (FUN-2, as FnDsaKeygenWords)
    @tailrec def go(i: Int, acc: Int, accLen: Int, j: Int): Unit =
      if accLen >= 8 then
        out(j) = acc.toByte
        go(i, acc >>> 8, accLen - 8, j + 1)
      else if i < p.length then go(i + 1, acc | ((p(i) & mask) << accLen), accLen + bits, j)
    go(0, 0, 0, 0)
    Bytes.wrap(out)

  /** `modq_encode` (`codec.go:81-97`): four coefficients of 14 bits in each 7 bytes. */
  private def modqEncoded(h: IArray[Int]): Bytes =
    val out = new Array[Byte](7 * (h.length >>> 2))
    each(0, h.length >>> 2) { i =>
      val x = h(4 * i).toLong | (h(4 * i + 1).toLong << 14) | (h(4 * i + 2).toLong << 28) |
        (h(4 * i + 3).toLong << 42)
      each(0, 7)(k => out(7 * i + k) = (x >>> (8 * k)).toByte)
    }
    Bytes.wrap(out)
