// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.math.BigInteger
import java.util.SplittableRandom
import xyz.kd5ujc.scarab.uplc.builtin.core.Division

/** Development tool: the time of the division of [[Division]] on limbs against `BigInteger` 's, for
  * the sizes at which one gives way to the other (`docs/performance.md` section 79). Not a test: it
  * is read by hand, on a quiet host.
  *
  * `tools/runMain xyz.kd5ujc.scarab.uplc.DivisionTimeMain [rounds]`
  *
  * Each line is a dividend and a divisor of random 64-bit words, and for the quotient and for the
  * remainder the median time of a call on limbs and of `BigInteger` 's, in nanoseconds, and whether
  * [[Division]] divides that size on limbs, over `rounds` (default 15) rounds that alternate the
  * two, after ten rounds of every size in turn, so that the JIT has compiled for all of them. The
  * timed region reads `System.nanoTime` directly (FUN-2 (e)).
  *
  * `patterns [rounds]` times the four divisions as the evaluator calls them, beside `BigInteger` 's
  * as they were, at the corners of the bounds of [[Division]] and for operands of each [[Pattern]]:
  * the least time of the rounds, in nanoseconds, and the bytes a call allocates.
  */
object DivisionTimeMain extends IOApp:
  private final case class Size(dividend: Int, divisor: Int)

  /** Divisors and quotients on both sides of each bound of [[Division]]. For each divisor, also the
    * shortest quotient that is divided on limbs.
    */
  private val sizes: Vector[Size] =
    for
      divisor <- Vector(1, 2, 3, 4, 6, 8, 12, 16, 24, 32, 40, 64, 96, 128, 160, 192, 256, 512, 2048)
      least =
        if divisor == 1 then Division.SmallestByOneWord
        else
          math.max(
            Division.SmallestQuotient,
            ((Division.SmallestProduct + divisor - 1) / divisor).toInt
          )
      quotient <- (Vector(1, 4, 16, 32, 48, 64, 96, 128, 192, 256, 512, 1024, 2048, 4000) :+
        least).distinct.sorted
      if divisor * quotient <= 512 * 1024
    yield Size(divisor + quotient, divisor)

  /** A number of `n` words whose top five bits are zero, as most operands' are not all ones: both
    * divisions then shift them.
    */
  private def words(n: Int, random: SplittableRandom): BigInteger =
    val bytes = new Array[Byte](8 * n)
    random.nextBytes(bytes)
    new BigInteger(1, bytes).mod(BigInteger.ONE.shiftLeft(64 * n - 5)).setBit(64 * n - 6)

  /** The nanoseconds of a call, over enough calls to fill 200 microseconds or so. */
  private def timed(calls: Int, run: () => BigInt): IO[Long] = IO {
    val start = System.nanoTime
    val bits = (0 until calls).foldLeft(0)((sum, _) => sum + run().bitLength)
    val elapsed = System.nanoTime - start
    if bits < 0 then elapsed else elapsed / calls
  }

  private def median(xs: Vector[Long]): Long = xs.sorted.apply(xs.size / 2)

  /** The dividend and the divisor of a size: the pair that is timed, and whose method is printed.
    */
  private def operands(size: Size): (BigInteger, BigInteger) =
    val random = new SplittableRandom(1403L + size.dividend * 10007L + size.divisor)
    val x = words(size.dividend, random)
    (x, words(size.divisor, random))

  private def onLimbs(size: Size): Boolean =
    val (x, y) = operands(size)
    Division.method(x, y) match
      case Division.Method.Limbs(_) => true
      case Division.Method.Library  => false

  /** The four calls of a size: quotient on limbs and by the library, and the remainder the same. */
  private def calls(size: Size): Vector[() => BigInt] =
    val (x, y) = operands(size)
    def limbs(of: Division.Divided => BigInt): () => BigInt =
      () => Division.plan(x, y).fold(BigInt(0))(plan => of(plan.divided))
    Vector(
      limbs(_.quotient),
      () => BigInt(x.divide(y)),
      limbs(_.remainder),
      () => BigInt(x.remainder(y))
    )

  private def round(size: Size): IO[Vector[Long]] =
    val digits = (size.dividend - size.divisor + 1).toLong
    val count = (200000L / (200 + digits * size.divisor)).toInt.max(1)
    calls(size).traverse(timed(count, _))

  // ---- operands on which either way to divide does less, or more, than their sizes say ----

  private val Base = BigInteger.ONE.shiftLeft(64)
  private val One = BigInteger.ONE
  private val Two = BigInteger.TWO

  /** What a dividend and a divisor of a size are made of. A quotient whose first digit is one, as
    * in those with digits of zero, has a word more than the dividend's less the divisor's.
    */
  private enum Pattern:
    /** Random digits. */
    case Dense

    /** Random digits, and one bit in the top word of both. */
    case Narrow

    /** A common power of two that leaves one word of the divisor. */
    case SharedToOne

    /** A common power of two that leaves half the words of the divisor. */
    case SharedHalf

    /** A quotient whose digits are zero but for the first. */
    case Zeros

    /** A quotient whose digits are zero but for the first and the last. */
    case ZerosThenOne

    /** A quotient whose digits are zero but for every sixteenth. */
    case Sparse16

    /** A quotient whose digits are zero but for every fourth. */
    case Sparse4

    /** A quotient every digit of which the estimate misses, so that the divisor is added back. */
    case AddsBack

    /** A divisor that is a power of two. */
    case Power

    /** A divisor of ones. */
    case Ones

    /** A divisor of one bit at either end. */
    case PowerAndOne

    /** A quotient whose digits have their upper half zero. */
    case HalfDigits

    /** A quotient of ones. */
    case OnesQuotient

    /** A divisor whose top word has 32 bits, so half a word less than its size in words. */
    case HalfWord

  private def pattern(p: Pattern, divisor: Int, quotient: Int): Option[(BigInteger, BigInteger)] =
    val random = new SplittableRandom(1403L + quotient * 10007L + divisor)
    def bits(n: Int) =
      new BigInteger(1, bytes((n + 7) / 8, random)).mod(One.shiftLeft(n)).setBit(n - 1)
    val d = bits(64 * divisor - 5).setBit(0)
    def every(n: Int) = (0 until quotient by n).foldLeft(One.shiftLeft(64 * quotient))((acc, i) =>
      acc.add(BigInteger.valueOf(random.nextLong() >>> 1).shiftLeft(64 * i))
    )
    def shared(k: Int) =
      (
        bits(64 * (divisor + quotient - k) - 6).shiftLeft(64 * k),
        bits(64 * (divisor - k) - 5).shiftLeft(64 * k)
      )
    p match
      case Pattern.Dense => Some((bits(64 * (divisor + quotient) - 5), d))
      case Pattern.Narrow =>
        Some((bits(64 * (divisor + quotient) - 63), bits(64 * divisor - 62)))
      case Pattern.SharedToOne  => Option.when(divisor > 2)(shared(divisor - 1))
      case Pattern.SharedHalf   => Option.when(divisor > 1)(shared(divisor / 2))
      case Pattern.Zeros        => Some((d.shiftLeft(64 * quotient), d))
      case Pattern.ZerosThenOne => Some((d.shiftLeft(64 * quotient).add(d).add(One), d))
      case Pattern.Sparse16     => Some((every(16).multiply(d), d))
      case Pattern.Sparse4      => Some((every(4).multiply(d), d))
      case Pattern.AddsBack =>
        Option.when(divisor > 2) {
          // the limbs under the top two all ones, and what each digit leaves close under the divisor
          val low = One.shiftLeft(64 * (divisor - 2))
          val y = One.shiftLeft(64 * divisor - 1).add(low).subtract(One)
          val digits = One
            .shiftLeft(64 * quotient)
            .subtract(One)
            .divide(Base.subtract(One))
            .multiply(Base.subtract(Two))
          (y.multiply(digits).add(y.multiply(Base.subtract(Two)).divide(Base.subtract(One))), y)
        }
      case Pattern.PowerAndOne =>
        Some((bits(64 * (divisor + quotient) - 5), One.shiftLeft(64 * divisor - 5).add(One)))
      case Pattern.HalfDigits =>
        val halves = Base.pow(quotient).subtract(One).divide(Base.subtract(One))
        Some((halves.multiply(BigInteger.valueOf(0x9e3779b9L)).multiply(d), d))
      case Pattern.OnesQuotient => Some((One.shiftLeft(64 * quotient).subtract(One).multiply(d), d))
      case Pattern.Power =>
        Some((bits(64 * (divisor + quotient) - 5), One.shiftLeft(64 * divisor - 5)))
      case Pattern.Ones =>
        Some((bits(64 * (divisor + quotient) - 5), One.shiftLeft(64 * divisor).subtract(One)))
      case Pattern.HalfWord =>
        Some((bits(64 * (divisor + quotient) - 37), bits(64 * divisor - 32)))

  private def bytes(n: Int, random: SplittableRandom): Array[Byte] =
    val out = new Array[Byte](n)
    random.nextBytes(out)
    out

  /** The corners of the bounds, as a divisor's words and the dividend's less those: the least of
    * them on limbs, and the longest dividend.
    */
  private val corners: Vector[(Int, Int)] = Vector(
    (1, 1024),
    (1, 4095),
    (2, 1536),
    (2, 4094),
    (3, 1024),
    (4, 768),
    (4, 4092),
    (8, 384),
    (8, 4088),
    (16, 192),
    (32, 96),
    (32, 512),
    (32, 4064),
    (40, 4056),
    (48, 512),
    (64, 96),
    (64, 512),
    (64, 4032),
    (128, 96),
    (128, 512),
    (128, 3968)
  )

  /** The four divisions, each as the evaluator calls it and as it was with `BigInteger` alone. */
  private val operations: Vector[(String, (BigInt, BigInt) => BigInt, (BigInt, BigInt) => BigInt)] =
    Vector(
      (
        "div",
        Division.divide,
        (x, y) =>
          val (q, r) = x /% y
          if r.signum != 0 && r.signum != y.signum then q - 1 else q
      ),
      (
        "mod",
        Division.modulus,
        (x, y) =>
          val r = x % y
          if r.signum != 0 && r.signum != y.signum then r + y else r
      ),
      ("quot", Division.quotient, _ / _),
      ("rem", Division.remainder, _ % _)
    )

  private val threads = ManagementFactory.getThreadMXBean.asInstanceOf[ThreadMXBean]

  private def allocated(run: () => BigInt): IO[Long] = IO {
    val before = threads.getCurrentThreadAllocatedBytes
    val bits = run().bitLength
    val after = threads.getCurrentThreadAllocatedBytes
    if bits < 0 then after else after - before
  }

  private def patterns(rounds: Int): IO[Unit] =
    val cases = for
      (divisor, quotient) <- corners
      p <- Pattern.values.toVector
      (x, y) <- pattern(p, divisor, quotient)
    yield (divisor, quotient, p, BigInt(x), BigInt(y))
    def once(x: BigInt, y: BigInt, divisor: Int, quotient: Int): IO[Vector[(Long, Long)]] =
      val count = (100000L / (200 + quotient.toLong * (divisor + 8))).toInt.max(1)
      operations.traverse((_, now, before) =>
        (timed(count, () => now(x, y)), timed(count, () => before(x, y))).tupled
      )
    for
      _ <- cases.traverse_((d, q, _, x, y) => once(x, y, d, q)).replicateA_(10)
      _ <- IO.println(
        "divisor, dividend less divisor, pattern | now, before, ratio of div, mod, quot, rem | bytes"
      )
      runs <- cases.traverse((d, q, _, x, y) => once(x, y, d, q)).replicateA(rounds)
      _ <- cases.zipWithIndex.traverse_ { case ((d, q, p, x, y), i) =>
        val medians =
          runs.toVector.map(_(i)).transpose.map(v => (v.map(_._1).min, v.map(_._2).min))
        val method = Division.method(x, y) match
          case Division.Method.Limbs(_) => "limbs"
          case Division.Method.Library  => "library"
        operations
          .traverse((_, now, before) =>
            (allocated(() => now(x, y)), allocated(() => before(x, y))).tupled
          )
          .flatMap(bytes =>
            IO.println(
              f"$d%4d $q%5d $p%-13s $method%-7s |" + medians
                .map((a, b) => f" $a%8d $b%8d ${a.toDouble / b}%5.2f")
                .mkString(" |") + " |" + bytes.map((a, b) => f" $a%d/$b%d").mkString
            )
          )
      }
    yield ()

  def run(args: List[String]): IO[ExitCode] =
    def rounds(rest: List[String]): Option[Int] = rest match
      case Nil         => Some(15)
      case text :: Nil => text.toIntOption.filter(_ > 0)
      case _           => None
    val timed = args match
      case "patterns" :: rest => rounds(rest).map(patterns(_).as(ExitCode.Success))
      case _                  => rounds(args).map(grid)
    timed.getOrElse(IO.println("usage: DivisionTimeMain [patterns] [rounds]").as(ExitCode(2)))

  private def grid(rounds: Int): IO[ExitCode] =
    for
      _ <- (sizes.traverse_(round)).replicateA_(10)
      _ <- IO.println("dividend divisor | quotient: limbs, library | remainder: limbs, library")
      _ <- sizes.traverse_ { size =>
        round(size).replicateA(rounds).flatMap { runs =>
          val medians = runs.toVector.transpose.map(median)
          IO.println(
            f"${size.dividend}%5d by ${size.divisor}%5d | ${medians(0)}%9d ${medians(1)}%9d ${medians(0).toDouble / medians(1)}%5.2f" +
              f" | ${medians(2)}%9d ${medians(3)}%9d ${medians(2).toDouble / medians(3)}%5.2f" +
              (if onLimbs(size) then " | on limbs" else "")
          )
        }
      }
    yield ExitCode.Success
