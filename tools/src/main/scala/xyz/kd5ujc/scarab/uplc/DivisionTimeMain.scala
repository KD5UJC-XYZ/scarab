// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc

import cats.effect.{ExitCode, IO, IOApp}
import cats.syntax.all.*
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

  private def onLimbs(size: Size): Boolean =
    Division.method(
      BigInteger.ONE.shiftLeft(64 * size.dividend - 1),
      BigInteger.ONE.shiftLeft(64 * size.divisor - 1)
    ) match
      case Division.Method.Limbs(_) => true
      case Division.Method.Library  => false

  /** The four calls of a size: quotient on limbs and by the library, and the remainder the same. */
  private def calls(size: Size): Vector[() => BigInt] =
    val random = new SplittableRandom(1403L + size.dividend * 10007L + size.divisor)
    val x = words(size.dividend, random)
    val y = words(size.divisor, random)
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

  def run(args: List[String]): IO[ExitCode] =
    val rounds = args.headOption.flatMap(_.toIntOption).getOrElse(15)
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
