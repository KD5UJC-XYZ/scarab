// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** FN-DSA-512 verification as go-fn-dsa v0.3.0 computes it (`Verify` and `verify_inner`,
  * `fndsa/vrfy.go:30-121`), the scheme gouroboros 21e6ecb575 verifies cold keys, KES leaves and
  * witnesses with (`kes/leaf.go:126-128`: pure, empty context). go-fn-dsa follows a draft of FIPS
  * 206; Bouncy Castle's Falcon (round 3) verifies none of its signatures: it hashes the nonce and
  * the message where go-fn-dsa hashes the nonce and a message representative, reads the hash
  * samples in the other byte order, decodes the key's h as coefficients where go-fn-dsa's key holds
  * h in its NTT form, and packs the compressed signature in the other bit order.
  *
  * Written here so that a second implementation checks the first: integer arithmetic only, exact,
  * on public inputs. A prototype: variable time and not audited, not for production use.
  */
object FnDsa512:
  val KeySize: Int = 897
  val SignatureSize: Int = 666
  val NonceSize: Int = 40
  private val LogN = 9
  private val N = 1 << LogN
  private val Q = 12289
  private val KeyHeader = 0x00 + LogN
  private val SignatureHeader = 0x30 + LogN
  private val CompressedStart = 1 + NonceSize

  /** The greatest absolute value of a coefficient of s1 or s2 (`b_inf`, `fndsa/codec.go:9`). */
  private val Bound = 840

  /** The greatest squared norm of (s1, s2) for n = 512 (`sqbeta[9]`, `fndsa/mq.go:271-283`). */
  private val SquaredNormBound = 34034726L

  /** Why the compressed part of a signature does not decode (`comp_decode`, `codec.go:204-263`). */
  enum Compression derives CanEqual:
    /** The coefficients need more bytes than the signature has. */
    case RunsPastEnd

    /** A coefficient's high part has more zeros than a value within [[Bound]] can. */
    case OutOfRange

    /** The sign bit is set on a zero. */
    case MinusZero

  /** Why a key and signature are refused, in the order `verify_inner` finds out. */
  enum Refusal derives CanEqual:
    case KeySize(actual: Int)
    case KeyHeader(actual: Int)
    case SignatureSize(actual: Int)
    case SignatureHeader(actual: Int)

    /** The domain-separation context is longer than 255 bytes (`ComputeMu`, `util.go:79-81`). */
    case ContextTooLong(size: Int)

    /** A coefficient of the key is not below q (`modq_decode`, `codec.go:105-131`). */
    case KeyCoefficient(index: Int, value: Int)

    /** The compressed part of the signature does not decode at coefficient `index`. */
    case Compressed(index: Int, problem: Compression)

    /** Bits or bytes after the last coefficient are not zero (`codec.go:252-261`). */
    case NonZeroPadding

    /** A coefficient of s1 = c - s2 h is outside [-840, 840] (`mqpoly_sqnorm_binf`,
      * `mq.go:241-255`).
      */
    case S1OutOfRange(index: Int)

    /** s2 is zero: `norm1 < -norm2` is false in 32 bits when norm2 = 0 (`vrfy.go:120`). */
    case ZeroS2

    /** The squared norm of (s1, s2) exceeds [[SquaredNormBound]]. */
    case NormTooLarge(norm: Long)

  /** Whether `signature` is valid for `message` under `key`, pure and with an empty context, as
    * gouroboros verifies (`fndsa.Verify(vk, fndsa.DOMAIN_NONE, 0, msg, sig)`).
    */
  def verify(key: Bytes, message: Bytes, signature: Bytes): Boolean =
    verdict(key, Bytes.empty, message, signature).isRight

  /** The verification with a domain-separation context, and the reason for a "no". */
  def verdict(
      key: Bytes,
      context: Bytes,
      message: Bytes,
      signature: Bytes
  ): Either[Refusal, Unit] =
    for
      _ <- Either.cond(key.size == KeySize, (), Refusal.KeySize(key.size))
      _ <- Either.cond(first(key) == KeyHeader, (), Refusal.KeyHeader(first(key)))
      _ <- Either.cond(signature.size == SignatureSize, (), Refusal.SignatureSize(signature.size))
      _ <- Either.cond(
        first(signature) == SignatureHeader,
        (),
        Refusal.SignatureHeader(first(signature))
      )
      _ <- Either.cond(context.size <= 255, (), Refusal.ContextTooLong(context.size))
      h <- keyPolynomial(key)
      s2 <- compressed(signature.drop(CompressedStart))
      c = hashToPoint(signature.slice(1, CompressedStart) ++ mu(key, context, message))
      _ <- short(h, s2, c)
    yield ()

  /** Whether the compressed part of a signature of [[SignatureSize]] bytes needs more bytes than it
    * has, before any other fault of its encoding: such a signature is invalid, and a decoder must
    * say so rather than read past the end.
    */
  def compressedRunsPastEnd(signature: Bytes): Boolean =
    signature.size == SignatureSize &&
      compressed(signature.drop(CompressedStart)).swap.exists {
        case Refusal.Compressed(_, Compression.RunsPastEnd) => true
        case _                                              => false
      }

  private def first(bytes: Bytes): Int = bytes.byteOr(0)(-1)(_ & 0xff)

  /** The message representative: SHAKE256 of SHAKE256(key)'s first 64 bytes, 0x00 (no pre-hash),
    * the context's length and the context, the empty identifier of no pre-hash, and the message
    * (`ComputeMu`, `util.go:65-118`, and `HashedVrfyKeyFromVrfyKey`, `util.go:131-137`).
    */
  private def mu(key: Bytes, context: Bytes, message: Bytes): Bytes =
    Shake256(64)(
      Shake256(64)(key),
      Bytes.wrap(Array[Byte](0x00, context.size.toByte)),
      context,
      message
    )

  /** h, 14 bits a coefficient, little-endian, four coefficients in each 7 bytes, each below q
    * (`modq_decode`). The key holds h in go-fn-dsa's NTT representation, which is kept.
    */
  private def keyPolynomial(key: Bytes): Either[Refusal, IArray[Int]] =
    val h = IArray.tabulate(N)(i =>
      key.littleEndian(1 + 7 * (i / 4), 7).fold(-1)(x => ((x >>> (14 * (i % 4))) & 0x3fff).toInt)
    )
    h.indices
      .find(i => h(i) < 0 || h(i) >= Q)
      .fold(Right(h))(i => Left(Refusal.KeyCoefficient(i, h(i))))

  /** The decoder's state between two coefficients: the next byte `next`, the `pending` bits not yet
    * read (`acc`, the low `pendingBits` of them) and the coefficients so far.
    */
  final private case class Decoding(next: Int, pending: Int, pendingBits: Int, out: Vector[Int])

  /** s2 from the compressed part `src`: per coefficient a sign bit, the low 7 bits of its absolute
    * value and its high bits in unary, ended by a one, read from the least significant bit of each
    * byte; then only zeros. As `comp_decode` reads it, with the one difference that a coefficient
    * that needs a byte past the end is refused ([[Compression.RunsPastEnd]]).
    */
  private[jvm] def compressed(src: Bytes): Either[Refusal, IArray[Int]] =
    def byte(at: Int): Option[Int] = src.byteOr(at)(Option.empty[Int])(b => Some(b & 0xff))
    def coefficient(i: Int, d: Decoding): Either[Refusal, Decoding] =
      for
        first <- byte(d.next).toRight(Refusal.Compressed(i, Compression.RunsPastEnd))
        acc = d.pending | (first << d.pendingBits)
        sign = acc & 1
        low = (acc >>> 1) & 0x7f
        // the high bits' terminating one, within at most one more byte (`codec.go:221-233`)
        unary <-
          if (acc >>> 8) != 0 then Right((acc >>> 8, d.pendingBits, d.next + 1))
          else
            byte(d.next + 1)
              .toRight(Refusal.Compressed(i, Compression.RunsPastEnd))
              .map(b => (b << d.pendingBits, d.pendingBits + 8, d.next + 2))
              .filterOrElse(_._1 != 0, Refusal.Compressed(i, Compression.OutOfRange))
        (bits, bitCount, next) = unary
        zeros = Integer.numberOfTrailingZeros(bits)
        magnitude = low + (zeros << 7)
        _ <- Either.cond(magnitude <= Bound, (), Refusal.Compressed(i, Compression.OutOfRange))
        _ <- Either.cond(
          !(sign == 1 && magnitude == 0),
          (),
          Refusal.Compressed(i, Compression.MinusZero)
        )
      yield Decoding(
        next,
        bits >>> (zeros + 1),
        bitCount - (zeros + 1),
        d.out :+ (if sign == 1 then -magnitude else magnitude)
      )
    @tailrec def all(i: Int, d: Decoding): Either[Refusal, Decoding] =
      if i == N then Right(d)
      else
        coefficient(i, d) match
          case Right(next)    => all(i + 1, next)
          case left @ Left(_) => left
    all(0, Decoding(0, 0, 0, Vector.empty)).flatMap(d =>
      Either.cond(
        d.pending == 0 && (d.next until src.size).forall(at => byte(at).contains(0)),
        IArray.from(d.out),
        Refusal.NonZeroPadding
      )
    )

  /** c: SHAKE256 of the nonce and the message representative, read two bytes at a time,
    * little-endian; a value below 5q is kept, reduced modulo q (`hash_to_point`,
    * `util.go:183-201`). SHAKE's output of a longer length begins with that of a shorter one, so
    * where `length` bytes hold too few values the same stream is read again at twice the length.
    */
  @tailrec private def hashToPoint(seed: Bytes, length: Int = 3 * N): IArray[Int] =
    val stream = Shake256(length)(seed)
    def byte(at: Int): Int = stream.byteOr(at)(0)(_ & 0xff)
    val values = (0 until length / 2).iterator
      .map(k => byte(2 * k) | (byte(2 * k + 1) << 8))
      .filter(_ < 5 * Q)
      .map(_ % Q)
      .take(N)
      .toVector
    if values.sizeIs == N then IArray.from(values) else hashToPoint(seed, 2 * length)

  /** Whether s1 = c - s2 h (mod q, x^512 + 1) and s2 are short (`vrfy.go:89-120`): every
    * coefficient of s1, centred, within [-840, 840], s2 not zero, and the squared norm of the two
    * at most [[SquaredNormBound]]. go-fn-dsa's 32-bit sums cannot wrap within these bounds (at most
    * 512 * 840^2 each), so exact sums decide as they do.
    */
  private def short(h: IArray[Int], s2: IArray[Int], c: IArray[Int]): Either[Refusal, Unit] =
    val s2h = Ntt.inverse(Ntt.pointwise(Ntt.forward(s2.map(Math.floorMod(_, Q))), h))
    val s1 = IArray.tabulate(N)(i => centred(Math.floorMod(c(i) - s2h(i), Q)))
    def squared(p: IArray[Int]): Long = p.foldLeft(0L)((sum, x) => sum + x.toLong * x)
    for
      _ <- Either.cond(squared(s2) != 0L, (), Refusal.ZeroS2)
      _ <- s1.indices.find(i => math.abs(s1(i)) > Bound).map(Refusal.S1OutOfRange(_)).toLeft(())
      norm = squared(s1) + squared(s2)
      _ <- Either.cond(norm <= SquaredNormBound, (), Refusal.NormTooLarge(norm))
    yield ()

  /** x in [0, q) as the representative in [-(q-1)/2, (q-1)/2] (`mq.go:246-248`). */
  private def centred(x: Int): Int = if x > (Q - 1) / 2 then x - Q else x

  /** go-fn-dsa's number-theoretic transform modulo q for n = 512 (`mqpoly_int_to_ntt` and
    * `mqpoly_ntt_to_int`, `mq.go:140-191`), in plain rather than Montgomery representation: its
    * tables `mqgm` and `mqigm` (`mq.go:301-511`) hold g^rev10(k) * 2^32 and g^-rev10(k) * 2^31
    * modulo q with g = 7, a primitive 2048th root of unity (checked against both tables, all 1024
    * entries), and the inverse halves at every layer. Values are in [0, q); products are taken in
    * 64 bits, so every step is exact.
    */
  private[jvm] object Ntt:
    private val G = 7
    private val Half = (Q + 1) / 2
    private def power(base: Int, exponent: Int): Int = BigInt(base).modPow(exponent, Q).toInt
    private def reverse10(k: Int): Int = Integer.reverse(k) >>> 22
    private val Zeta: IArray[Int] = IArray.tabulate(1024)(k => power(G, reverse10(k)))
    private val InverseZeta: IArray[Int] =
      IArray.tabulate(1024)(k => power(BigInt(G).modInverse(Q).toInt, reverse10(k)))

    private def times(a: Int, b: Int): Int = Math.floorMod(a.toLong * b, Q.toLong).toInt
    private def plus(a: Int, b: Int): Int = Math.floorMod(a + b, Q)

    def forward(a: IArray[Int]): IArray[Int] =
      (0 until LogN).foldLeft(a)((x, layer) =>
        val blocks = 1 << layer
        val width = N >> layer
        val half = width >> 1
        IArray.tabulate(N)(k =>
          val zeta = Zeta(k / width + blocks)
          if k % width < half then plus(x(k), times(x(k + half), zeta))
          else plus(x(k - half), -times(x(k), zeta))
        )
      )

    def inverse(a: IArray[Int]): IArray[Int] =
      (0 until LogN).foldLeft(a)((x, layer) =>
        val half = 1 << layer
        val blocks = 1 << (LogN - 1 - layer)
        val width = half << 1
        IArray.tabulate(N)(k =>
          if k % width < half then times(plus(x(k), x(k + half)), Half)
          else times(times(plus(x(k - half), -x(k)), InverseZeta(k / width + blocks)), Half)
        )
      )

    def pointwise(a: IArray[Int], b: IArray[Int]): IArray[Int] =
      IArray.tabulate(N)(i => times(a(i), b(i)))
