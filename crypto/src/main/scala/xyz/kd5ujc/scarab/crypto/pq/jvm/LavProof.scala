// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.crypto.pq.jvm

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.jvm.LavRing.Ranked

/** A LaV-128-FS proof as `DecodeProof` reads it (gouroboros 21e6ecb575 `internal/lav/internal/
  * core/encoding.go:26-200`): the magic, the last round's seed, then an MSB-first bit stream of the
  * outer challenge `c`, the responses `z` and `f`, the commitment `t0`, `t`, and the LANES messages
  * `tn`, `h` and inner responses. A value exists only for bytes that function accepts: every field
  * in range, the stream read to its last byte and the padding zero. A prototype, not for production
  * use.
  */
final case class LavProof private (
    c: IArray[Long],
    z: Ranked[IArray[Long]],
    f: IArray[Long],
    t0: Vector[IArray[Long]],
    t: Vector[IArray[Long]],
    tn: Vector[IArray[Long]],
    h: IArray[Long],
    seed: Bytes,
    innerZ: Vector[IArray[Long]]
):
  /** The polynomials in the order the wire carries them. */
  private[jvm] def wire: Vector[IArray[Long]] =
    (c +: z.toVector) ++ (f +: t0) ++ t ++ tn ++ (h +: innerZ)

  /** `EncodeProof` (`encoding.go:15-22`): the bytes [[LavProof.decode]] reads this proof from. */
  def encoded: Bytes = LavProof.encode(seed, wire)

object LavProof:
  /** `fsMagic` (`encoding.go:10`). */
  private val Magic: Bytes =
    Bytes.wrap("LaVF\u0001".getBytes(java.nio.charset.StandardCharsets.US_ASCII))

  private val SeedSize = 32

  /** `phiEtaBound`, `phiEtaMBound` (`plus.go:27-30`). */
  val PhiEtaBound: Long = 1318888
  val PhiEtaMBound: Long = 6256029

  /** A position in the bit stream (`bitWire`, `encoding.go:41-71`), most significant bit first. A
    * read past the end has no value, which is `bad` there.
    */
  private final case class Cursor(data: Bytes, position: Int):
    def bits(width: Int): Option[(Long, Cursor)] =
      Option.when(position + width <= 8 * data.size) {
        @tailrec def go(i: Int, out: Long): Long =
          if i >= width then out
          else
            val at = position + i
            go(i + 1, (out << 1) | data.byteOr(at / 8)(0L)(b => ((b >> (7 - at % 8)) & 1).toLong))
        (go(0, 0L), copy(position = position + width))
      }

    /** `truncated` (`encoding.go:73-87`): a value below `short` in `width` bits, the rest in one
      * more.
      */
    def truncated(width: Int, short: Long): Option[(Long, Cursor)] =
      bits(width).flatMap { (prefix, next) =>
        if prefix < short then Some((prefix, next))
        else next.bits(1).map((bit, last) => (2 * prefix + bit - short, last))
      }

    /** `rice` (`encoding.go:89-106`): `k` low bits, then a unary count of 2^k, stopped at `bound`.
      */
    def rice(k: Int, bound: Long): Option[(Long, Cursor)] =
      @tailrec def unary(x: Long, at: Cursor): Option[(Long, Cursor)] =
        if x > bound then None
        else
          at.bits(1) match
            case None            => None
            case Some((1L, end)) => Some((x, end))
            case Some((_, next)) => unary(x + (1L << k), next)
      bits(k).flatMap(unary)

  /** The coefficient codes (`coefficientCode`, `encoding.go:108-160`). */
  private enum Code:
    case Challenge
    case Residue
    case OuterZ
    case OuterF
    case InnerZ

    def read(at: Cursor): Option[(Long, Cursor)] = this match
      case Challenge =>
        at.bits(5).map { (word, next) =>
          val magnitude = (word & 15) + 1
          (if (word & 16) != 0 then -magnitude else magnitude, next)
        }
      case Residue => at.truncated(26, (1L << 27) - LavRing.QHat)
      case OuterZ  => signed(at, 17, PhiEtaBound)
      case OuterF  => signed(at, 19, PhiEtaMBound)
      // the inner responses are int16 (`Short`), so 32768 does not fit (`encoding.go:171-174`)
      case InnerZ => signed(at, 7, 32768).filter((value, _) => value <= Short.MaxValue)

    /** The bits the encoder writes for `x` (`coefficient`, `encoding.go:118-160`, writing). */
    def write(x: Long): Vector[Boolean] =
      val sign = x >>> 63
      val magnitude = if x < 0 then -x else x
      this match
        case Challenge => bitsOf((sign << 4) | ((magnitude - 1) & 15), 5)
        case Residue =>
          val short = (1L << 27) - LavRing.QHat
          val value = x & 0xffffffffL
          if value < short then bitsOf(value, 26) else bitsOf(value + short, 27)
        case OuterZ => (sign == 1L) +: riceOf(magnitude & 0xffffffffL, 17)
        case OuterF => (sign == 1L) +: riceOf(magnitude & 0xffffffffL, 19)
        case InnerZ => (sign == 1L) +: riceOf(magnitude & 0xffffffffL, 7)

    /** A sign bit and a Rice-coded magnitude; minus zero is refused (`encoding.go:150-158`). */
    private def signed(at: Cursor, k: Int, bound: Long): Option[(Long, Cursor)] =
      for
        (sign, afterSign) <- at.bits(1)
        (magnitude, next) <- afterSign.rice(k, bound)
        if sign == 0 || magnitude != 0
      yield (if sign == 1 then -magnitude else magnitude, next)

  /** The low `width` bits of `value`, most significant first (`bits`, `encoding.go:48-71`). */
  private def bitsOf(value: Long, width: Int): Vector[Boolean] =
    Vector.tabulate(width)(i => ((value >>> (width - 1 - i)) & 1) == 1)

  /** `rice` writing (`encoding.go:101-105`): the low `k` bits, a zero per 2^k, a one. */
  private def riceOf(value: Long, k: Int): Vector[Boolean] =
    bitsOf(value, k) ++ Vector.fill((value >>> k).toInt)(false) :+ true

  /** The polynomials of the wire, in order (`proof`, `encoding.go:186-200`), each with its code and
    * size: `c`, the 40 of `z`, `f`, the 7 of `t0`, the 6 of `t`, the 3 of `tn`, `h` and the 22
    * inner responses.
    */
  private val Layout: Vector[(Code, Int)] =
    Vector((Code.Challenge, 32)) ++ Vector.fill(40)((Code.OuterZ, 32)) ++ Vector(
      (Code.OuterF, 32)
    ) ++
      Vector.fill(7 + 6 + 3 + 1)((Code.Residue, 128)) ++ Vector.fill(22)((Code.InnerZ, 128))

  /** `count` coefficients of `code` (`wireCoefficients`, `encoding.go:164-178`). */
  private def coefficients(code: Code, count: Int)(at: Cursor): Option[(IArray[Long], Cursor)] =
    @tailrec def loop(left: Int, out: Vector[Long], c: Cursor): Option[(IArray[Long], Cursor)] =
      if left == 0 then Some((IArray.from(out), c))
      else
        code.read(c) match
          case None            => None
          case Some((x, next)) => loop(left - 1, out :+ x, next)
    loop(count, Vector.empty, at)

  /** The polynomials of [[Layout]] from `at` on. */
  private def polys(at: Cursor): Option[(Vector[IArray[Long]], Cursor)] =
    @tailrec def loop(
        left: Vector[(Code, Int)],
        out: Vector[IArray[Long]],
        c: Cursor
    ): Option[(Vector[IArray[Long]], Cursor)] =
      left match
        case (code, size) +: rest =>
          coefficients(code, size)(c) match
            case None            => None
            case Some((p, next)) => loop(rest, out :+ p, next)
        case _ => Some((out, c))
    loop(Layout, Vector.empty, at)

  /** `DecodeProof` (`encoding.go:26-39`), the fields in the order of `proof`
    * (`encoding.go:186-200`).
    */
  def decode(data: Bytes): Option[LavProof] =
    for
      _ <- Option.when(data.size >= Magic.size + SeedSize && data.take(Magic.size) == Magic)(())
      seed = data.slice(Magic.size, Magic.size + SeedSize)
      (p, end) <- polys(Cursor(data.drop(Magic.size + SeedSize), 0))
      if (end.position + 7) / 8 == end.data.size
      (padding, _) <- end.bits((-end.position) & 7)
      if padding == 0
      z <- Ranked.from(p.slice(1, 41))
    yield LavProof(
      p(0),
      z,
      p(41),
      p.slice(42, 49),
      p.slice(49, 55),
      p.slice(55, 58),
      p(58),
      seed,
      p.slice(59, 81)
    )

  /** The proof [[LavProver]] built (`RoundProof`, `rounding.go:3-6`), which `EncodeProof` writes as
    * it is.
    */
  private[jvm] def built(
      c: IArray[Long],
      z: Ranked[IArray[Long]],
      f: IArray[Long],
      t0: Vector[IArray[Long]],
      t: Vector[IArray[Long]],
      tn: Vector[IArray[Long]],
      h: IArray[Long],
      seed: Bytes,
      innerZ: Vector[IArray[Long]]
  ): LavProof = LavProof(c, z, f, t0, t, tn, h, seed, innerZ)

  /** `EncodeProof` (`encoding.go:15-22`) of a seed and the polynomials of [[Layout]], in its order;
    * the bits padded with zeros to a whole byte. Values outside a code's range are written as the
    * encoder writes them, which the decoder refuses.
    */
  private[jvm] def encode(seed: Bytes, polys: Vector[IArray[Long]]): Bytes =
    val stream = Layout
      .lazyZip(polys)
      .toVector
      .flatMap { case ((code, _), p) => p.toVector.flatMap(code.write) }
    val bytes = stream
      .grouped(8)
      .map(_.padTo(8, false).foldLeft(0)((b, bit) => (b << 1) | (if bit then 1 else 0)).toByte)
    Magic ++ seed ++ Bytes.wrap(bytes.toArray)
