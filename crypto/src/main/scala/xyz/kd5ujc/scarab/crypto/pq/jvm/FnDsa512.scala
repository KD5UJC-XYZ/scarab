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

  /** `n` values, `f` of each index: the array is filled by the JDK's `Arrays.setAll` and frozen at
    * once, so no value is boxed (`IArray.tabulate` boxes each). FUN-2 (a): the hot path of
    * FN-DSA-512 verification, which every KES signature of a post-quantum header asks, more than
    * twice the library's time before (measurement 79 in `performance/pq-prototype.md`); the array
    * is local to the call and never seen before it is frozen.
    */
  private inline def ints(n: Int)(inline f: Int => Int): IArray[Int] =
    val out = new Array[Int](n)
    java.util.Arrays.setAll(out, i => f(i))
    IArray.unsafeFromArray(out)

  /** The first index from `from` below `until` where `p` holds, if any, with no boxing. */
  @tailrec private def firstWhere(from: Int, until: Int)(p: Int => Boolean): Option[Int] =
    if from >= until then None else if p(from) then Some(from) else firstWhere(from + 1, until)(p)

  /** h, 14 bits a coefficient, little-endian, four coefficients in each 7 bytes, each below q
    * (`modq_decode`). The key holds h in go-fn-dsa's NTT representation, which is kept. The 14 bits
    * of coefficient i are bits 14i to 14i + 13 of the bytes after the header, so they lie in the
    * three bytes from the one that holds bit 14i. `key` has [[KeySize]] bytes ([[verdict]] checks
    * it first): the byte past its end, read as zero, holds none of the last coefficient's bits.
    */
  private def keyPolynomial(key: Bytes): Either[Refusal, IArray[Int]] =
    def byte(at: Int): Int = key.byteOr(at)(0)(_ & 0xff)
    val h = ints(N) { i =>
      val bit = 14 * i
      val at = 1 + (bit >>> 3)
      ((byte(at) | (byte(at + 1) << 8) | (byte(at + 2) << 16)) >>> (bit & 7)) & 0x3fff
    }
    firstWhere(0, N)(i => h(i) >= Q).fold(Right(h))(i => Left(Refusal.KeyCoefficient(i, h(i))))

  /** s2 from the compressed part `src`: per coefficient a sign bit, the low 7 bits of its absolute
    * value and its high bits in unary, ended by a one, read from the least significant bit of each
    * byte; then only zeros. As `comp_decode` reads it, with the one difference that a coefficient
    * that needs a byte past the end is refused ([[Compression.RunsPastEnd]]).
    */
  private[jvm] def compressed(src: Bytes): Either[Refusal, IArray[Int]] =
    def byte(at: Int): Int = src.byteOr(at)(-1)(_ & 0xff)
    val out = new Array[Int](N)
    // coefficient `i` and on, from the byte `next`, with the `pending` bits not yet read (`acc`,
    // the low `pendingBits` of them): where the last one ends, the next byte and the bits left,
    // each coefficient written into `out` (FUN-2 (a), as [[ints]])
    @tailrec def from(
        i: Int,
        next: Int,
        pending: Int,
        pendingBits: Int
    ): Either[Refusal, (Int, Int)] =
      val first = byte(next)
      if i == N then Right((next, pending))
      else if first < 0 then Left(Refusal.Compressed(i, Compression.RunsPastEnd))
      else
        val acc = pending | (first << pendingBits)
        val sign = acc & 1
        val low = (acc >>> 1) & 0x7f
        // the high bits' terminating one, within at most one more byte (`codec.go:221-233`)
        val inAcc = (acc >>> 8) != 0
        val second = if inAcc then 0 else byte(next + 1)
        val bits = if inAcc then acc >>> 8 else second << pendingBits
        if second < 0 then Left(Refusal.Compressed(i, Compression.RunsPastEnd))
        else if bits == 0 then Left(Refusal.Compressed(i, Compression.OutOfRange))
        else
          val zeros = Integer.numberOfTrailingZeros(bits)
          val magnitude = low + (zeros << 7)
          if magnitude > Bound then Left(Refusal.Compressed(i, Compression.OutOfRange))
          else if sign == 1 && magnitude == 0 then
            Left(Refusal.Compressed(i, Compression.MinusZero))
          else
            out(i) = if sign == 1 then -magnitude else magnitude
            from(
              i + 1,
              if inAcc then next + 1 else next + 2,
              bits >>> (zeros + 1),
              (if inAcc then pendingBits else pendingBits + 8) - (zeros + 1)
            )
    from(0, 0, 0, 0).flatMap((next, pending) =>
      Either.cond(
        pending == 0 && firstWhere(next, src.size)(at => byte(at) != 0).isEmpty,
        IArray.unsafeFromArray(out),
        Refusal.NonZeroPadding
      )
    )

  /** c: SHAKE256 of the nonce and the message representative, read two bytes at a time,
    * little-endian; a value below 5q is kept, reduced modulo q (`hash_to_point`,
    * `util.go:183-201`). SHAKE's output of a longer length begins with that of a shorter one, so
    * where `length` bytes hold too few values the same stream is read again at twice the length.
    */
  @tailrec private[jvm] def hashToPoint(seed: Bytes, length: Int = 3 * N): IArray[Int] =
    val stream = Shake256(length)(seed)
    def byte(at: Int): Int = stream.byteOr(at)(0)(_ & 0xff)
    val out = new Array[Int](N)
    // the values from the pair `k` on, `count` kept so far, written into `out` (FUN-2 (a), as
    // [[ints]]): how many were kept
    @tailrec def kept(k: Int, count: Int): Int =
      if count == N || k >= length / 2 then count
      else
        val value = byte(2 * k) | (byte(2 * k + 1) << 8)
        if value < 5 * Q then
          out(count) = value % Q
          kept(k + 1, count + 1)
        else kept(k + 1, count)
    if kept(0, 0) == N then IArray.unsafeFromArray(out) else hashToPoint(seed, 2 * length)

  /** Whether s1 = c - s2 h (mod q, x^512 + 1) and s2 are short (`vrfy.go:89-120`): every
    * coefficient of s1, centred, within [-840, 840], s2 not zero, and the squared norm of the two
    * at most [[SquaredNormBound]]. go-fn-dsa's 32-bit sums cannot wrap within these bounds (at most
    * 512 * 840^2 each), so exact sums decide as they do.
    */
  private def short(h: IArray[Int], s2: IArray[Int], c: IArray[Int]): Either[Refusal, Unit] =
    val s2h = Ntt.inverse(Ntt.pointwise(Ntt.forward(ints(N)(i => Math.floorMod(s2(i), Q))), h))
    val s1 = ints(N)(i => centred(Math.floorMod(c(i) - s2h(i), Q)))
    def squared(p: IArray[Int]): Long =
      @tailrec def sum(i: Int, total: Long): Long =
        if i == N then total else sum(i + 1, total + p(i).toLong * p(i))
      sum(0, 0L)
    for
      _ <- Either.cond(squared(s2) != 0L, (), Refusal.ZeroS2)
      _ <- firstWhere(0, N)(i => math.abs(s1(i)) > Bound).map(Refusal.S1OutOfRange(_)).toLeft(())
      norm = squared(s1) + squared(s2)
      _ <- Either.cond(norm <= SquaredNormBound, (), Refusal.NormTooLarge(norm))
    yield ()

  /** x in [0, q) as the representative in [-(q-1)/2, (q-1)/2] (`mq.go:246-248`). */
  private def centred(x: Int): Int = if x > (Q - 1) / 2 then x - Q else x

  /** go-fn-dsa's number-theoretic transform modulo q for n = 512 (`mqpoly_int_to_ntt` and
    * `mqpoly_ntt_to_int`, `mq.go:140-191`), in plain rather than Montgomery representation: its
    * tables `mqgm` and `mqigm` (`mq.go:301-511`) hold g^rev10(k) * 2^32 and g^-rev10(k) * 2^31
    * modulo q with g = 7, a primitive 2048th root of unity (checked against both tables, all 1024
    * entries), and the inverse halves at every layer. Values are in [0, q), so a product is below
    * 2^31 and every step is exact in 32 bits. A layer's blocks are of a width that is a power of
    * two, so an index's block and its place in it are a shift and a mask.
    */
  private[jvm] object Ntt:
    private val G = 7
    private val Half = (Q + 1) / 2
    private def power(base: Int, exponent: Int): Int = BigInt(base).modPow(exponent, Q).toInt
    private def reverse10(k: Int): Int = Integer.reverse(k) >>> 22
    private val Zeta: IArray[Int] = IArray.tabulate(1024)(k => power(G, reverse10(k)))
    private val InverseZeta: IArray[Int] =
      IArray.tabulate(1024)(k => power(BigInt(G).modInverse(Q).toInt, reverse10(k)))

    private def times(a: Int, b: Int): Int = (a * b) % Q
    private def plus(a: Int, b: Int): Int =
      val sum = a + b
      if sum >= Q then sum - Q else sum
    private def minus(a: Int, b: Int): Int =
      val difference = a - b
      if difference < 0 then difference + Q else difference

    def forward(a: IArray[Int]): IArray[Int] =
      (0 until LogN).foldLeft(a)((x, layer) =>
        val blocks = 1 << layer
        val widthBits = LogN - layer
        val half = 1 << (widthBits - 1)
        ints(N)(k =>
          val zeta = Zeta((k >>> widthBits) + blocks)
          if (k & half) == 0 then plus(x(k), times(x(k + half), zeta))
          else minus(x(k - half), times(x(k), zeta))
        )
      )

    def inverse(a: IArray[Int]): IArray[Int] =
      (0 until LogN).foldLeft(a)((x, layer) =>
        val half = 1 << layer
        val blocks = 1 << (LogN - 1 - layer)
        val widthBits = layer + 1
        ints(N)(k =>
          if (k & half) == 0 then times(plus(x(k), x(k + half)), Half)
          else times(times(minus(x(k - half), x(k)), InverseZeta((k >>> widthBits) + blocks)), Half)
        )
      )

    def pointwise(a: IArray[Int], b: IArray[Int]): IArray[Int] =
      ints(N)(i => times(a(i), b(i)))
