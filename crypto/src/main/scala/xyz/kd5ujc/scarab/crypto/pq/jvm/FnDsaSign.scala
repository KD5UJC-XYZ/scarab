// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import java.security.SecureRandom
import cats.effect.kernel.Sync
import cats.syntax.either.*
import cats.syntax.monadError.*
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** FN-DSA-512 signing as go-fn-dsa v0.3.0 computes it (`Sign`, `sign_inner` and `sign_core`,
  * `fndsa/sign.go:34-174` and `fndsa/sign_core.go:44-188`), on its native binary64 path, the build
  * of amd64 and arm64. gouroboros 21e6ecb575's KES leaf signs with it pure, with the empty context
  * and the OS's random source (`fndsa.Sign(nil, sk, fndsa.DOMAIN_NONE, 0, msg)`, `kes/leaf.go:103`,
  * `:114` and `:125`); here the 40 bytes the reference reads from that source are given
  * ([[Entropy]]), so that a signature is a function of the key, the context, the message and them.
  * With the same four, the signature is go-fn-dsa's, byte for byte.
  *
  * The key and everything derived from it are secret, and this code's time depends on them
  * (branches on the samples, rejection loops, binary64 arithmetic): variable time, a prototype, not
  * audited, not for production use, and kept to this package (CRY-1).
  */
object FnDsaSign:
  private val LogN = 9
  private val N = 1 << LogN
  private val Q = 12289

  /** Bits of each coefficient of f and g in the key (`nbits_fg(9)`, `util.go:12-23`). */
  private val SmallBits = 6
  private val SmallSize = SmallBits * N / 8

  private val HashedKeySize = 64

  /** The key: a header, f, g, F (8 bits a coefficient) and SHAKE256 of the verifying key, 1,345
    * bytes (`SigningKeySize(9)`, `util.go:28-31`; `encode_keypair`, `kgen.go:97-127`).
    */
  val SigningKeySize: Int = 1 + 2 * SmallSize + N + HashedKeySize
  private val KeyHeader = 0x50 + LogN

  private val SignatureHeader = 0x30 + LogN
  private val NonceSize = FnDsa512.NonceSize

  /** Attempts before the reference gives up (`sign_core.go:54-59`). */
  private val Attempts = 27

  /** `sqbeta[9]` (`mq.go:271-283`) and `b_inf` (`codec.go:9`). */
  private val SquaredNormBound = 34034726
  private val Bound = 840

  /** The 40 bytes `sign_inner` reads from its random source (`sign.go:104`), the hedge mixed with
    * the key and the message representative into the signing seed. In production they come from a
    * `SecureRandom` ([[Entropy.draw]]), as the reference's come from the OS. It renders as nothing
    * of its bytes.
    */
  final class Entropy private (private[FnDsaSign] val bytes: Bytes):
    override def toString: String = "FnDsaSign.Entropy(<secret>)"

  object Entropy:
    val Size: Int = 40

    def fromBytes(bytes: Bytes): Option[Entropy] =
      Option.when(bytes.size == Size)(new Entropy(bytes))

    /** [[Size]] bytes of `random`. */
    def draw[F[_]: Sync](random: SecureRandom): F[Entropy] = Sync[F].delay(drawn(random)).rethrow

    /** [[Size]] bytes of `random`, drawn where it is called, or what `random` threw: for a signer
      * whose caller asks for its randomised signature outside an effect, as the KES leaf's does
      * ([[FnDsaLeafSigner]]).
      */
    private[jvm] def drawn(random: SecureRandom): Either[Throwable, Entropy] =
      Either.catchNonFatal {
        val out = new Array[Byte](Size)
        random.nextBytes(out)
        new Entropy(Bytes.wrap(out))
      }

  /** The secret polynomials a key holds, in the order it holds them. */
  enum Part derives CanEqual:
    case LowerF, LowerG, UpperF

  /** Why there is no signature, in the order `sign_inner` and `sign_core` find out. A refusal of
    * the key's content names no byte, value or position of it, which may be of the secret: as the
    * reference's `Invalid private key` names none (`sign.go:55-68`).
    */
  enum Refusal derives CanEqual:
    /** The key is empty, or its first byte is not 0x59, FN-DSA-512's (`sign.go:58-65`). */
    case KeyHeader

    /** The key is not of [[SigningKeySize]] bytes (`sign.go:66-68`). */
    case KeySize(actual: Int)

    /** The domain-separation context is longer than 255 bytes (`ComputeMu`, `util.go:79-81`). */
    case ContextTooLong(size: Int)

    /** A message representative given is not of 64 bytes (`sign.go:72-76`). */
    case RepresentativeSize(actual: Int)

    /** A coefficient of `part` decodes as -2^(bits - 1) (`trim_i8_decode`, `codec.go:45-75`). */
    case KeyCoefficient(part: Part)

    /** f is not invertible modulo q (`sign.go:145-148`). */
    case NotInvertible

    /** A coefficient of G = F g / f is outside [-127, 127] (`sign.go:154-157`). */
    case LargeG

    /** f G = g F: the basis [[g, -f], [G, -F]] is singular, as where g or F is zero, and no
      * signature can be sampled with it. Scarab refuses such a key before it samples; a key that
      * key generation makes has f G - g F = q.
      */
    case SingularBasis

    /** No attempt gave a signature short enough and encodable (`sign_core.go:187`). */
    case NoSignature

  /** The signature (666 bytes) of `message` under `signingKey`, pure (no pre-hash) with the
    * domain-separation `context`, as `fndsa.Sign(random, signingKey, context, 0, message)` makes it
    * where `random` gives the bytes of `entropy`. The KES leaf signs with the empty context.
    */
  def sign(
      signingKey: Bytes,
      context: Bytes,
      message: Bytes,
      entropy: Entropy
  ): Either[Refusal, Bytes] =
    for
      _ <- keyShape(signingKey)
      _ <- Either.cond(context.size <= 255, (), Refusal.ContextTooLong(context.size))
      signature <- signed(
        signingKey,
        representative(signingKey.drop(SigningKeySize - HashedKeySize), context, message),
        entropy
      )
    yield signature

  /** The signature of a message representative given, as `fndsa.Sign` makes it with the hash
    * identifier 0xFFFFFFFF (`sign.go:72-76`): for go-fn-dsa's vectors of pre-hashed messages.
    */
  private[jvm] def signRepresentative(
      signingKey: Bytes,
      mu: Bytes,
      entropy: Entropy
  ): Either[Refusal, Bytes] =
    for
      _ <- keyShape(signingKey)
      _ <- Either.cond(mu.size == 64, (), Refusal.RepresentativeSize(mu.size))
      signature <- signed(signingKey, mu, entropy)
    yield signature

  private def keyShape(key: Bytes): Either[Refusal, Unit] =
    val header = key.byteOr(0)(-1)(_ & 0xff)
    for
      _ <- Either.cond(header == KeyHeader, (), Refusal.KeyHeader)
      _ <- Either.cond(key.size == SigningKeySize, (), Refusal.KeySize(key.size))
    yield ()

  /** The message representative mu: SHAKE256 of the hashed verifying key, 0x00 (no pre-hash), the
    * context's length and the context, the empty identifier of no pre-hash, and the message
    * (`ComputeMu`, `util.go:65-118`); the hashed key is the signing key's last 64 bytes
    * (`HashedVrfyKeyFromSignKey`, `util.go:121-128`).
    */
  private def representative(hashedKey: Bytes, context: Bytes, message: Bytes): Bytes =
    Shake256(64)(hashedKey, Bytes.wrap(Array[Byte](0x00, context.size.toByte)), context, message)

  /** `sign_inner` from mu on (`sign.go:93-173`): the seed SHAKE256(SHAKE256(f, g) || mu ||
    * entropy), the key decoded and completed with G, and [[core]].
    */
  private def signed(key: Bytes, mu: Bytes, entropy: Entropy): Either[Refusal, Bytes] =
    val seed =
      Shake256(NonceSize)(Shake256(NonceSize)(key.slice(1, 1 + 2 * SmallSize)), mu, entropy.bytes)
    for
      f <- small(key, 1, SmallBits, Part.LowerF)
      g <- small(key, 1 + SmallSize, SmallBits, Part.LowerG)
      bigF <- small(key, 1 + 2 * SmallSize, 8, Part.UpperF)
      bigG <- completed(f, g, bigF)
      _ <- Either.cond(!singular(f, g, bigF, bigG), (), Refusal.SingularBasis)
      signature <- core(f, g, bigF, bigG, mu, seed)
    yield signature

  /** `trim_i8_decode` (`codec.go:45-75`): N coefficients of `bits` bits each, little-endian from
    * the least significant bit of the byte at `from`, in two's complement; -2^(bits - 1) is
    * refused.
    */
  private def small(key: Bytes, from: Int, bits: Int, part: Part): Either[Refusal, IArray[Int]] =
    def byte(at: Int): Int = key.byteOr(at)(0)(_ & 0xff)
    val values = IArray.tabulate(N) { i =>
      val bit = bits * i
      val at = from + (bit >>> 3)
      val raw = ((byte(at) | (byte(at + 1) << 8)) >>> (bit & 7)) & ((1 << bits) - 1)
      if raw >= (1 << (bits - 1)) then raw - (1 << bits) else raw
    }
    Either.cond(!values.contains(-(1 << (bits - 1))), values, Refusal.KeyCoefficient(part))

  /** x^-1 modulo q, for x not zero modulo q (x^(q - 2), as `mq_div`, `mq.go:56-83`). */
  private def inverse(x: Int): Int =
    @tailrec def power(base: Long, exponent: Int, acc: Long): Long =
      if exponent == 0 then acc
      else
        power(base * base % Q, exponent >>> 1, if (exponent & 1) == 1 then acc * base % Q else acc)
    power(x.toLong, Q - 2, 1L).toInt

  /** G = h F modulo q and X^512 + 1, h = g / f (`sign.go:132-157`), as small integers. The
    * reference computes it in Montgomery representation; [[FnDsa512.Ntt]] in plain, and G is the
    * same integers whichever: f is refused where its transform has a zero (`mqpoly_div_ntt`,
    * `mq.go:203-211`), G where a coefficient, centred, is outside [-127, 127]
    * (`mqpoly_int_to_small`, `mq.go:99-108`).
    */
  private def completed(
      f: IArray[Int],
      g: IArray[Int],
      bigF: IArray[Int]
  ): Either[Refusal, IArray[Int]] =
    def modQ(p: IArray[Int]): IArray[Int] = IArray.tabulate(N)(i => Math.floorMod(p(i), Q))
    val ntt = FnDsa512.Ntt
    val transformedF = ntt.forward(modQ(f))
    if transformedF.contains(0) then Left(Refusal.NotInvertible)
    else
      val h = ntt.pointwise(
        ntt.forward(modQ(g)),
        IArray.tabulate(N)(i => inverse(transformedF(i)))
      )
      val bigG = ntt.inverse(ntt.pointwise(ntt.forward(modQ(bigF)), h))
      val centred = IArray.tabulate(N)(i => if bigG(i) > (Q - 1) / 2 then bigG(i) - Q else bigG(i))
      Either.cond(centred.forall(c => c >= -127 && c <= 127), centred, Refusal.LargeG)

  /** Whether f G - g F is zero modulo X^512 + 1, over the integers: then the Gram matrix of the
    * basis has a zero determinant at every point of the FFT, and the sampler's variances at the
    * leaves of its tree are zero. The coefficients are those of the key (f and g within [-31, 31],
    * F and G within [-127, 127]), so every sum fits in 32 bits. The check ends at the first
    * coefficient that is not zero: for a key of key generation, where f G - g F = q, the first.
    */
  private def singular(
      f: IArray[Int],
      g: IArray[Int],
      bigF: IArray[Int],
      bigG: IArray[Int]
  ): Boolean =
    // coefficient k of f G - g F modulo X^512 + 1, from term i on
    @tailrec def coefficient(k: Int, i: Int, sum: Int): Int =
      if i == N then sum
      else
        val j = k - i
        val term =
          if j >= 0 then f(i) * bigG(j) - g(i) * bigF(j)
          else g(i) * bigF(j + N) - f(i) * bigG(j + N)
        coefficient(k, i + 1, sum + term)
    (0 until N).forall(k => coefficient(k, 0, 0) == 0)

  /** `basis_to_FFT` (`sign_core.go:10-28`): b00 = FFT(g), b01 = -FFT(f), b10 = FFT(G), b11 =
    * -FFT(F), each negated after its transform as the reference does.
    */
  private def basis(
      f: IArray[Int],
      g: IArray[Int],
      bigF: IArray[Int],
      bigG: IArray[Int]
  ): (FnDsaFft.Poly, FnDsaFft.Poly, FnDsaFft.Poly, FnDsaFft.Poly) =
    def transformed(p: IArray[Int]): FnDsaFft.Poly = FnDsaFft.fft(LogN, FnDsaFft.fromInts(p))
    (
      transformed(g),
      FnDsaFft.negated(transformed(f)),
      transformed(bigG),
      FnDsaFft.negated(transformed(bigF))
    )

  /** `sign_core` (`sign_core.go:44-188`): attempt `counter`, from 0 to 26, draws its nonce and
    * samples from SHAKE256(seed || counter); the first whose (s1, s2) is short and whose s2 encodes
    * is the signature. The basis and Gram matrix the reference recomputes in each attempt are the
    * same values in each, so they are computed once.
    */
  private def core(
      f: IArray[Int],
      g: IArray[Int],
      bigF: IArray[Int],
      bigG: IArray[Int],
      mu: Bytes,
      seed: Bytes
  ): Either[Refusal, Bytes] =
    val (b00, b01, b10, b11) = basis(f, g, bigF, bigG)
    val (g00, g01, g11) = FnDsaFft.gram(b00, b01, b10, b11)
    def attempt(counter: Int): Option[Bytes] =
      val (nonce, stream) =
        FnDsaSampler.Prng(seed ++ Bytes.wrap(Array(counter.toByte))).bytes(NonceSize)
      val hm = FnDsa512.hashToPoint(nonce ++ mu)
      val (t0, t1) = FnDsaFft.target(LogN, b01, b11, hm)
      val (z0, z1, _) = FnDsaSampler.ffSampling(LogN, t0, t1, g00, g01, g11, stream)
      val v0 = FnDsaFft.ifft(
        LogN,
        FnDsaFft.sum(FnDsaFft.product(z0, b00), FnDsaFft.product(z1, b10))
      )
      val v1 = FnDsaFft.ifft(
        LogN,
        FnDsaFft.sum(FnDsaFft.product(z1, b11), FnDsaFft.product(z0, b01))
      )
      short(hm, v0, v1)
        .flatMap(compressed)
        .map(Bytes.wrap(Array(SignatureHeader.toByte)) ++ nonce ++ _)
    @tailrec def from(counter: Int): Either[Refusal, Bytes] =
      if counter == Attempts then Left(Refusal.NoSignature)
      else
        attempt(counter) match
          case Some(signature) => Right(signature)
          case None            => from(counter + 1)
    from(0)

  /** s2, where (s1, s2) = (hm - rint(v0), -rint(v1)) is short (`sign_core.go:149-174`): in the
    * reference's 32-bit arithmetic, each coefficient a 16-bit difference, the squared norm summed
    * with wrap-around and saturated where the running sum or a coefficient of s1 outside [-840,
    * 840] set the top bit of the flags, and the result at most [[SquaredNormBound]].
    */
  private def short(hm: IArray[Int], v0: FnDsaFft.Poly, v1: FnDsaFft.Poly): Option[IArray[Int]] =
    val s1 = IArray.tabulate(N)(i => ((hm(i) - FnDsaSampler.rint(v0(i))) & 0xffff).toShort.toInt)
    val s2 = IArray.tabulate(N)(i => ((-FnDsaSampler.rint(v1(i))) & 0xffff).toShort.toInt)
    @tailrec def norm(i: Int, sqn: Int, flags: Int): (Int, Int) =
      if i == 2 * N then (sqn, flags)
      else if i < N then
        val z = s1(i)
        val sum = sqn + z * z
        norm(i + 1, sum, flags | sum | (Bound - z) | (Bound + z))
      else
        val z = s2(i - N)
        val sum = sqn + z * z
        norm(i + 1, sum, flags | sum)
    val (sqn, flags) = norm(0, 0, 0)
    Option.when(Integer.compareUnsigned(sqn | (flags >> 31), SquaredNormBound) <= 0)(s2)

  /** `comp_encode` (`codec.go:144-189`): per coefficient a sign bit, the low 7 bits of its absolute
    * value and its high bits in unary, ended by a one, from the least significant bit of each byte,
    * then zeros to [[FnDsa512.SignatureSize]] - 41 bytes; none where a coefficient is outside
    * [-840, 840] or the bits do not fit.
    */
  private def compressed(s2: IArray[Int]): Option[Bytes] =
    val size = FnDsa512.SignatureSize - 1 - NonceSize
    // coefficient `i` on, with `pending` bits not yet written (the low `pendingBits` of them) and
    // the bytes written so far, last first
    @tailrec def from(
        i: Int,
        pending: Int,
        pendingBits: Int,
        out: List[Byte],
        written: Int
    ): Option[(List[Byte], Int)] =
      if i == N then
        if pendingBits == 0 then Some((out, written))
        else Option.when(written < size)((pending.toByte :: out, written + 1))
      else
        val x = s2(i)
        val magnitude = math.abs(x)
        if magnitude > Bound then None
        else
          val low = pending |
            ((((if x < 0 then 1 else 0) | ((magnitude & 0x7f) << 1)) << pendingBits))
          val high = magnitude >>> 7
          val bits = low | (1 << (pendingBits + 8 + high))
          val total = pendingBits + 8 + high + 1
          val full = total / 8
          if written + full > size then None
          else
            val bytes = (0 until full).foldLeft(out)((o, k) => (bits >>> (8 * k)).toByte :: o)
            from(i + 1, bits >>> (8 * full), total - 8 * full, bytes, written + full)
    from(0, 0, 0, Nil, 0).map((out, written) =>
      Bytes.wrap(out.reverse.toArray ++ new Array[Byte](size - written))
    )
