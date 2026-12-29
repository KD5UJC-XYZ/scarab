// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.fuzz

import java.math.BigInteger
import java.util.SplittableRandom
import xyz.kd5ujc.scarab.uplc.builtin.core.{Multiplication, NumberTheoreticTransform}

/** A differential target of the product of `multiplyInteger` (`Multiplication`, #1475): the
  * dispatch, its `BigInt` entry point, and each of its algorithms on its own (pieces, and the
  * number-theoretic transform), against `BigInteger.multiply`. The fuzzer's bytes are the operands:
  * byte 0 chooses the route, the signs, whether the operands are one value, and the shape of the
  * first operand; byte 1 the shape of the second and, for pieces, their width; bytes 2 and 3 where
  * the rest of the input is split into the two operands. The operands are as long as the input
  * gives them, so a long input buys large operands and a short one cannot: the seeds span every
  * method's sizes, from one byte to operands past the transform's threshold, and mutations of them
  * change a bit, a length or a split.
  */
object IntegerTargets:
  private val name = "integer-multiplication"

  private def hit(): Unit =
    Targets.accepted
      .computeIfAbsent(name, _ => new java.util.concurrent.atomic.LongAdder)
      .increment()

  private[fuzz] def unsigned(in: Array[Byte], at: Int): Int =
    if at < in.length then in(at) & 0xff else 0

  /** How an operand is made from its bytes. */
  private[fuzz] enum Shape:
    /** The bytes as a magnitude, big-endian. */
    case AsGiven

    /** The bytes with the top bit set, so that the operand is as long as they are. */
    case TopBit

    /** Every bit of that length set: every coefficient of a product of two is the largest it can
      * be.
      */
    case AllOnes

    /** The bytes complemented: carries through runs of ones where the bytes were zero. */
    case Complement

    /** The power of two of that length. */
    case PowerOfTwo

    /** The power of two of that length less one. */
    case BelowPowerOfTwo

    /** The power of two of that length plus one. */
    case AbovePowerOfTwo

    /** The bytes where they are not zero, and whole zero words in runs where every fourth byte is.
      */
    case ZeroWords

  /** The operand that `bytes` make in `shape`, of at most `8 * bytes.length` bits. */
  private[fuzz] def operand(bytes: Array[Byte], shape: Shape): BigInteger =
    val bits = 8 * bytes.length
    def top = BigInteger.ONE.shiftLeft(math.max(0, bits - 1))
    if bits == 0 then BigInteger.ZERO
    else
      shape match
        case Shape.AsGiven         => BigInteger(1, bytes)
        case Shape.TopBit          => BigInteger(1, bytes).setBit(bits - 1)
        case Shape.AllOnes         => BigInteger.ONE.shiftLeft(bits).subtract(BigInteger.ONE)
        case Shape.Complement      => BigInteger(1, bytes.map(b => (~b).toByte))
        case Shape.PowerOfTwo      => top
        case Shape.BelowPowerOfTwo => top.subtract(BigInteger.ONE).max(BigInteger.ONE)
        case Shape.AbovePowerOfTwo => top.add(BigInteger.ONE)
        case Shape.ZeroWords =>
          val zeroed =
            bytes.indices.map(i => if (bytes(i / 32 * 32) & 3) == 0 then 0.toByte else bytes(i))
          BigInteger(1, zeroed.toArray).setBit(bits - 1)

  /** What the input checks. */
  private enum Route:
    /** `Multiplication.product` and the `BigInt` entry point, in both orders. */
    case Dispatch

    /** The transform of the operands' magnitudes, larger first. */
    case Transform

    /** Pieces of the larger magnitude, of a width byte 1 chooses. */
    case Pieces

  /** The operands, the route and the pieces' width that an input reads as. */
  private final case class Case(x: BigInteger, y: BigInteger, route: Route, width: Int)

  /** The bytes of the two operands: the payload after byte 3, split at the 16-bit fraction of its
    * length that bytes 2 and 3 give, computed in a `Long` (a payload of 65,536 bytes split at
    * 0x8000 would overflow an `Int`), so the first part is at most the payload.
    */
  private[fuzz] def parts(in: Array[Byte]): (Array[Byte], Array[Byte]) =
    val payload = in.drop(4)
    val fraction = (unsigned(in, 2).toLong << 8) | unsigned(in, 3)
    val split = (fraction * payload.length / 65536).toInt
    (payload.take(split), payload.drop(split))

  /** The lengths in bytes of the two operands an input splits into. */
  def operandBytes(in: Array[Byte]): (Int, Int) =
    val (x, y) = parts(in)
    (x.length, y.length)

  private def read(in: Array[Byte]): Case =
    val flags = unsigned(in, 0)
    val second = unsigned(in, 1)
    val (xBytes, yBytes) = parts(in)
    val shapes = Shape.values
    val x0 = operand(xBytes, shapes((flags >>> 5) % shapes.length))
    val y0 = operand(yBytes, shapes(second % shapes.length))
    val y1 = if (flags & 4) != 0 then x0 else y0
    val x = if (flags & 8) != 0 then x0.negate else x0
    val y = if (flags & 16) != 0 then y1.negate else y1
    // Pieces of 1 to 16 bytes while the smaller operand is below SmallestBits, where the JDK
    // multiplies each piece by schoolbook; otherwise of the smaller operand's whole ints times 1 to
    // 4, as the dispatch cuts them (a piece much shorter than a large multiplier is a product of
    // unequal sizes, whose allocation by the JDK is what pieces exist to avoid). At most 256.
    val smaller = math.min(x.abs.bitLength, y.abs.bitLength)
    val larger = math.max(x.abs.bitLength, y.abs.bitLength)
    val factor = second >>> 3
    val chosen =
      if smaller < Multiplication.SmallestBits then factor % 16 + 1
      else (((smaller + 31) >>> 5) << 2) * (factor % 4 + 1)
    val width = math.max(chosen, (larger / 8 + 256) / 256)
    Case(x, y, Route.values(flags % 3 % Route.values.length), width)

  private def fail(what: String, c: Case): Nothing =
    throw new Violation(
      s"$name: $what, x ${c.x.toString(16)}, y ${c.y.toString(16)} " +
        s"(${c.x.bitLength} and ${c.y.bitLength} bits), " +
        s"route ${c.route}, width ${c.width}"
    )

  private def same(got: BigInteger, expected: BigInteger, what: => String, c: Case): Unit =
    if got != expected then
      fail(s"$what is ${got.toString(16)}, expected ${expected.toString(16)}", c)

  /** Runs the input's comparison, which throws on a disagreement, and says whether it ran: the
    * transform route has nothing to compare where no plan covers the product (a zero operand), and
    * the pieces route where the smaller operand is zero. Only a comparison that ran is counted.
    */
  private def run(in: Array[Byte]): Boolean =
    val c = read(in)
    val expected = c.x.multiply(c.y)
    val a = c.x.abs
    val b = c.y.abs
    val (large, small) = if a.bitLength >= b.bitLength then (a, b) else (b, a)
    c.route match
      case Route.Dispatch =>
        same(Multiplication.product(c.x, c.y), expected, "Multiplication.product(x, y)", c)
        same(Multiplication.product(c.y, c.x), expected, "Multiplication.product(y, x)", c)
        same(
          Multiplication(BigInt(c.x), BigInt(c.y)).bigInteger,
          expected,
          "Multiplication(BigInt x, BigInt y)",
          c
        )
        true
      case Route.Transform =>
        NumberTheoreticTransform
          .plan(large, small)
          .map(plan =>
            same(NumberTheoreticTransform.product(plan), large.multiply(small), "the transform", c)
          )
          .isDefined
      case Route.Pieces =>
        Multiplication
          .Width(c.width)
          .filter(_ => small.signum > 0)
          .map(width =>
            same(Multiplication.byPieces(large, small, width), large.multiply(small), "pieces", c)
          )
          .isDefined

  /** Whether the input's comparison runs (a disagreement throws), for the checks of `GuardSuite`.
    */
  def compares(in: Array[Byte]): Boolean = run(in)

  /** The method the dispatch chooses for an input, for the check that the seeds reach each one. */
  def method(in: Array[Byte]): Multiplication.Method =
    val c = read(in)
    Multiplication.method(c.x, c.y)

  /** An input of `route` (0 to 2), with the flags of byte 0 (4, 8 and 16), the shapes of both
    * operands, and operands of `xBytes` and `yBytes` bytes from a generator of a fixed seed.
    */
  private[fuzz] def seed(
      route: Int,
      flags: Int,
      xShape: Int,
      yShape: Int,
      xBytes: Int,
      yBytes: Int,
      random: SplittableRandom
  ): Array[Byte] =
    val payload = new Array[Byte](xBytes + yBytes)
    random.nextBytes(payload)
    // byte 0 modulo 3 is the route: the low two bits make it so, the flags and the shape above them
    val high = flags | (xShape << 5)
    val first = high + Math.floorMod(route - high, 3)
    // the split that gives x exactly `xBytes` of a payload shorter than 65,536 bytes
    val total = math.max(1, xBytes + yBytes)
    val split = math.min(65535, (xBytes.toLong * 65536 + total - 1) / total).toInt
    Array(first.toByte, yShape.toByte, (split >>> 8).toByte, split.toByte) ++ payload

  /** A transform input whose payload of 65,536 bytes is split at 0x8000: two operands of 32,768
    * bytes, where a split computed in an `Int` overflowed to an empty first operand.
    */
  val halfSplit: Array[Byte] = seed(1, 0, 1, 1, 32768, 32768, new SplittableRandom(65536))

  // Operand sizes in bytes: small ones, either side of where the dispatch leaves the library
  // (SmallestBits) and of the pieces' ratio, and products either side of the fewest coefficients
  // the transform of 2^15 takes (two bytes a coefficient), as a product of two values, a square and
  // an unequal product whose smaller operand reaches UnequalTransformBits.
  private val seeds: () => Vector[Array[Byte]] = () =>
    val random = new SplittableRandom(1475)
    val smallest = Multiplication.SmallestBits / 8
    val ratio = Multiplication.PiecesRatio
    val fewest = Multiplication.fewestCoefficients(1 << 15)
    val unequal = Multiplication.UnequalTransformBits / 8
    val sizes = Vector(
      1 -> 1,
      3 -> 9,
      8 -> 8,
      16 -> 200,
      64 -> 64,
      smallest - 8 -> 4 * smallest,
      smallest -> 4 * smallest,
      smallest + 8 -> 4 * smallest,
      2 * smallest -> (2 * ratio * smallest - 8),
      2 * smallest -> 2 * ratio * smallest,
      smallest -> 40 * smallest,
      300 -> 3000
    )
    val small = for
      (x, y) <- sizes
      route <- 0 until 3
      shape <- 0 until 8 by 3
    yield seed(route, 0, shape, (shape + 2) % 8, x, y, random)
    val large = Vector(
      seed(0, 0, 1, 1, fewest - 40, fewest + 40, random),
      seed(0, 0, 1, 1, fewest, fewest + 2, random),
      seed(0, 4, 1, 1, fewest + 2, fewest + 2, random),
      seed(0, 4 | 8, 2, 2, fewest + 2, fewest + 2, random),
      seed(0, 16, 1, 7, unequal, 3 * unequal, random),
      seed(1, 0, 2, 2, fewest, fewest, random),
      seed(2, 0, 1, 1, unequal / 2, 4 * unequal, random)
    )
    small ++ large :+ halfSplit

  // The first case of each route loads the classes it runs, more than an input's allocation bound
  // allows: each route runs once on a seed outside the probe, when the corpus is read or before the
  // first check's probe, as `CurveTargets` warms its operations.
  private lazy val warmed: Vector[Array[Byte]] =
    val all = seeds()
    (0 until 3)
      .flatMap(route => all.find(s => unsigned(s, 0) % 3 == route))
      .foreach(s => scala.util.Try(run(s)))
    all

  /** A case can cost as much as several products of operands of tens of thousands of bytes, a
    * hundred to a thousand times a decoder's case, so the target takes a tenth of a run's cases.
    * Its allocation is bounded as a decoder's is, by the input's length: the JDK's own
    * multiplication allocates several hundred times its operands, so the bound is 4,000 bytes an
    * input byte.
    */
  val all: Vector[Target] = Vector(
    Target(
      name,
      () => warmed,
      in =>
        val _ = warmed
        Probe.run(name, in, perByte = 4000)(if run(in.bytes) then hit())
      ,
      share = 10
    )
  )
