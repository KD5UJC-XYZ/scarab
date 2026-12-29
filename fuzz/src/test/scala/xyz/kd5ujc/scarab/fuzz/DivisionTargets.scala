// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.fuzz

import java.math.BigInteger
import java.util.SplittableRandom
import xyz.kd5ujc.scarab.uplc.builtin.core.Division

/** A differential target of `divideInteger`, `modInteger`, `quotientInteger` and `remainderInteger`
  * (`Division`, #1403): the four through the dispatch, and the division on limbs on its own,
  * against `BigInteger`. The fuzzer's bytes are the operands, read as [[IntegerTargets]] reads
  * them; the route of byte 0 is one of [[Route]], and the bits above the shape in byte 1 choose the
  * neighbour of an exact multiple.
  */
object DivisionTargets:
  private val name = "integer-division"

  private def hit(): Unit =
    Targets.accepted
      .computeIfAbsent(name, _ => new java.util.concurrent.atomic.LongAdder)
      .increment()

  /** What the input checks. */
  private enum Route:
    /** The four divisions of the first operand by the second. */
    case Dispatch

    /** The division on limbs of the longer magnitude by the other, at any size. */
    case Limbs

    /** The four divisions of the product of the operands, or of a neighbour of it, by the second.
      */
    case Multiple

  private final case class Case(x: BigInteger, y: BigInteger, route: Route)

  /** The most bytes of an input that are read: 4,096 words of operands, past every bound of
    * `Division`. Longer ones would only cost time and allocation, `BigInteger` 's for the most
    * part, which grow faster than the operands do.
    */
  private val LongestInput = 4 + 8 * 4096

  private def read(input: Array[Byte]): Case =
    val in = input.take(LongestInput)
    val flags = IntegerTargets.unsigned(in, 0)
    val second = IntegerTargets.unsigned(in, 1)
    val (xBytes, yBytes) = IntegerTargets.parts(in)
    val shapes = IntegerTargets.Shape.values
    val x0 = IntegerTargets.operand(xBytes, shapes((flags >>> 5) % shapes.length))
    val y0 = IntegerTargets.operand(yBytes, shapes(second % shapes.length))
    val x1 = if (flags & 4) != 0 then y0 else x0
    val route = Route.values(flags % 3)
    val (x2, y2) = route match
      case Route.Dispatch => (x1, y0)
      case Route.Limbs    => (x1.max(y0), x1.min(y0))
      case Route.Multiple =>
        (x1.multiply(y0).add(BigInteger.valueOf((second >>> 3) % 3L - 1)), y0)
    val x = if (flags & 8) != 0 then x2.negate else x2
    val y = if (flags & 16) != 0 then y2.negate else y2
    Case(x, y, route)

  private def same(got: BigInt, expected: BigInteger, what: String, c: Case): Unit =
    if got != BigInt(expected) then
      throw new Violation(
        s"$name: $what is ${got.toString(16)}, expected ${expected.toString(16)}, " +
          s"x ${c.x.toString(16)}, y ${c.y.toString(16)} " +
          s"(${c.x.bitLength} and ${c.y.bitLength} bits), route ${c.route}"
      )

  /** Runs the input's comparison, which throws on a disagreement, and says whether it ran: a zero
    * divisor is refused before a division, and has none.
    */
  private def run(in: Array[Byte]): Boolean =
    val c = read(in)
    if c.y.signum == 0 then false
    else
      c.route match
        case Route.Dispatch | Route.Multiple =>
          val (x, y) = (BigInt(c.x), BigInt(c.y))
          // `mod` has the sign of the divisor, and `div` is what goes with it
          val least = c.x.mod(c.y.abs)
          val modulus = if c.y.signum < 0 && least.signum != 0 then least.add(c.y) else least
          same(Division.quotient(x, y), c.x.divide(c.y), "quot", c)
          same(Division.remainder(x, y), c.x.remainder(c.y), "rem", c)
          same(Division.modulus(x, y), modulus, "mod", c)
          same(Division.divide(x, y), c.x.subtract(modulus).divide(c.y), "div", c)
          true
        case Route.Limbs =>
          Division
            .plan(c.x, c.y)
            .map { plan =>
              val divided = plan.divided
              same(divided.quotient, c.x.divide(c.y), "the quotient on limbs", c)
              same(divided.remainder, c.x.remainder(c.y), "the remainder on limbs", c)
            }
            .isDefined

  /** The method the dispatch chooses for an input whose route goes through it, for the check that
    * the seeds reach each one. The route on limbs passes the dispatch by, so it has none.
    */
  def dispatched(in: Array[Byte]): Option[Division.Method] =
    val c = read(in)
    c.route match
      case Route.Dispatch | Route.Multiple => Some(Division.method(c.x, c.y))
      case Route.Limbs                     => None

  // Operand sizes in bytes: small ones, and either side of each bound of `Division`.
  private val seeds: () => Vector[Array[Byte]] = () =>
    val random = new SplittableRandom(1403)
    val quotient = 8 * Division.SmallestQuotient
    val longest = 8 * Division.LongestDivisor
    val product = 8 * Division.SmallestProduct.toInt
    val one = 8 * Division.SmallestByOneWord
    val sizes = Vector(
      1 -> 1,
      9 -> 3,
      8 -> 8,
      40 -> 16,
      200 -> 24,
      one -> 8,
      one + 8 -> 8,
      product / 2 + 8 -> 16,
      product / 2 + 16 -> 16,
      longest + quotient - 8 -> longest,
      longest + quotient -> longest,
      longest + quotient + 8 -> (longest + 8)
    )
    for
      (x, y) <- sizes
      route <- 0 until 3
      shape <- 0 until 8 by 3
      sign <- Vector(0, 8, 16, 24)
    yield
      val first = if route == 2 then math.max(1, x - y) else x
      IntegerTargets.seed(route, sign, shape, (shape + 2) % 8, first, y, random)

  // Each route runs once before the first probe, as in `IntegerTargets`, for the classes it loads.
  private lazy val warmed: Vector[Array[Byte]] =
    val all = seeds()
    (0 until 3)
      .flatMap(route => all.find(s => IntegerTargets.unsigned(s, 0) % 3 == route))
      .foreach(s => scala.util.Try(run(s)))
    all

  /** The share is that of the multiplication's target. A case takes up to eight divisions by
    * `BigInteger`, the expected ones among them, each of which allocates up to about 600 bytes for
    * a byte of long operands, so the bound is 8,000 bytes an input byte.
    */
  val all: Vector[Target] = Vector(
    Target(
      name,
      () => warmed,
      in =>
        val _ = warmed
        Probe.run(name, in, perByte = 8000)(if run(in.bytes) then hit())
      ,
      share = 10
    )
  )
