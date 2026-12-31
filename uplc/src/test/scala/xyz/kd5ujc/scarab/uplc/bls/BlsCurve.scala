// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.bls

import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes

/** The curves of BLS12-381 in affine coordinates over plain integers, slow and by the textbook. The
  * corpus takes its encodings and the points it expects from here, so neither comes from a library
  * that the corpus judges.
  */
object BlsCurve:
  /** The absolute value of the curve's parameter, which is negative. */
  val X: BigInt = BigInt("d201000000010000", 16)

  /** The order of the groups, and the modulus of the field. */
  val R: BigInt = X.pow(4) - X.pow(2) + 1
  val P: BigInt = (X + 1).pow(2) * R / 3 - X

  private def modP(a: BigInt): BigInt = a.mod(P)

  private def isSquare(a: BigInt): Boolean = a == 0 || a.modPow((P - 1) / 2, P) == 1

  /** The square root in the prime field, `p` being 3 modulo 4. */
  private def root(a: BigInt): Option[BigInt] = Option.when(isSquare(a))(a.modPow((P + 1) / 4, P))

  /** `c0 + c1 i` with `i^2 = -1`; an element of the prime field has no `c1`. */
  final case class Element(c0: BigInt, c1: BigInt):
    def +(b: Element): Element = Element(modP(c0 + b.c0), modP(c1 + b.c1))
    def -(b: Element): Element = Element(modP(c0 - b.c0), modP(c1 - b.c1))
    def *(b: Element): Element =
      Element(modP(c0 * b.c0 - c1 * b.c1), modP(c0 * b.c1 + c1 * b.c0))
    def negated: Element = Element(modP(-c0), modP(-c1))
    def inverse: Element =
      val norm = modP(c0 * c0 + c1 * c1).modInverse(P)
      Element(modP(c0 * norm), modP(-c1 * norm))

  private def small(n: Int): Element = Element(BigInt(n), BigInt(0))

  /** An affine point, or none for the point at infinity. */
  type Point = Option[(Element, Element)]

  /** One of the two curves `y^2 = x^3 + b`, with the standard generator of its group of order
    * [[R]], whose `y` is the lesser in both.
    */
  final class Curve(val group: Group, b: Element, val cofactor: BigInt, generatorHex: String):
    /** The bytes of a compressed point. */
    val size: Int = group match
      case Group.G1 => 48
      case Group.G2 => 96

    private def extended: Boolean = group == Group.G2

    private def sqrt(a: Element): Option[Element] =
      val candidate =
        if !extended then root(a.c0).map(Element(_, 0))
        else if a.c1 == 0 then
          root(a.c0).map(Element(_, 0)).orElse(root(modP(-a.c0)).map(Element(0, _)))
        else
          val half = BigInt(2).modInverse(P)
          for
            norm <- root(modP(a.c0 * a.c0 + a.c1 * a.c1))
            c0 <- root(modP((a.c0 + norm) * half)).orElse(root(modP((a.c0 - norm) * half)))
          yield Element(c0, modP(a.c1 * (2 * c0).modInverse(P)))
      candidate.filter(s => s * s == a)

    private def greater(y: Element): Boolean =
      val decisive = if y.c1 != 0 then y.c1 else y.c0
      decisive > (P - 1) / 2

    /** The point with the coordinate `x` and the lesser or the greater `y`, if the curve has it. */
    def lift(x: Element, sign: Boolean): Point =
      sqrt(x * x * x + b).map(y => (x, if greater(y) == sign then y else y.negated))

    /** The bytes of `x` as given, reduced or not, under the three flag bits. */
    def raw(x: Element, flags: Int): Bytes =
      val halves = if extended then Vector(x.c1, x.c0) else Vector(x.c0)
      val body = halves.flatMap { half =>
        val digits = half.toByteArray.toVector.dropWhile(_ == 0)
        Vector.fill(48 - digits.size)(0.toByte) ++ digits
      }
      Bytes(body.updated(0, (body(0) | flags).toByte))

    def compress(point: Point): Bytes = point match
      case None         => raw(small(0), 0xc0)
      case Some((x, y)) => raw(x, if greater(y) then 0xa0 else 0x80)

    def neg(a: Point): Point = a.map((x, y) => (x, y.negated))

    def add(a: Point, c: Point): Point = (a, c) match
      case (None, _) => c
      case (_, None) => a
      case (Some((x1, y1)), Some((x2, y2))) =>
        def chord(slope: Element): Point =
          val x3 = slope * slope - x1 - x2
          Some((x3, slope * (x1 - x3) - y1))
        if x1 != x2 then chord((y2 - y1) * (x2 - x1).inverse)
        else if y1 == y2 && y1 != small(0) then chord(small(3) * x1 * x1 * (small(2) * y1).inverse)
        else None

    /** `k` times a point of the curve, inside the group or not; `k` is not negative. */
    def times(k: BigInt, a: Point): Point =
      @tailrec def go(bit: Int, sum: Point): Point =
        if bit < 0 then sum
        else
          val doubled = add(sum, sum)
          go(bit - 1, if k.testBit(bit) then add(doubled, a) else doubled)
      go(k.bitLength - 1, None)

    val generator: Point =
      val x = BigInt(generatorHex, 16)
      val low = BigInt(1) << 384
      lift(if extended then Element(x.mod(low), x / low) else Element(x, 0), sign = false)

    private lazy val powers: Vector[Point] =
      Vector.iterate(generator, R.bitLength)(a => add(a, a))

    /** `k` times the generator, for any integer `k`. */
    def multiple(k: BigInt): Point =
      val reduced = k.mod(R)
      powers.zipWithIndex.foldLeft(None: Point) { case (sum, (power, bit)) =>
        if reduced.testBit(bit) then add(sum, power) else sum
      }

    /** Points of the curve, almost surely outside the group: the first with a small `x`. */
    lazy val strays: Vector[Point] =
      LazyList
        .from(1)
        .map(n => lift(Element(n, if extended then 1 else 0), sign = n % 2 == 0))
        .filter(_.nonEmpty)
        .take(4)
        .toVector

    /** A point of the prime order `order`, which divides the cofactor. */
    def torsion(order: Int): Point =
      @tailrec def strip(n: BigInt): BigInt = if n % order == 0 then strip(n / order) else n
      @tailrec def descend(a: Point): Point =
        val next = times(order, a)
        if next.isEmpty then a else descend(next)
      val others = strip(cofactor) * R
      strays.map(times(others, _)).find(_.nonEmpty).flatMap(a => descend(a))

  /** The parameter with its sign. */
  private val z: BigInt = -X

  val G1: Curve = Curve(
    Group.G1,
    small(4),
    (z - 1).pow(2) / 3,
    "17f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac58" +
      "6c55e83ff97a1aeffb3af00adb22c6bb"
  )

  val G2: Curve = Curve(
    Group.G2,
    Element(4, 4),
    (z.pow(8) - 4 * z.pow(7) + 5 * z.pow(6) - 4 * z.pow(4) + 6 * z.pow(3) - 4 * z.pow(2) - 4 * z +
      13) / 9,
    "13e02b6052719f607dacd3a088274f65596bd0d09920b61ab5da61bbdc7f5049" +
      "334cf11213945d57e5ac7d055d042b7e024aa2b2f08f0a91260805272dc51051" +
      "c6e47ad4fa403b02b4510b647ae3d1770bac0326a805bbefd48056c8c121bdb8"
  )

  def apply(group: Group): Curve = group match
    case Group.G1 => G1
    case Group.G2 => G2

  /** The primes below a million that divide a cofactor. */
  def smallOrders(group: Group): Vector[Int] = group match
    case Group.G1 => Vector(3, 11, 10177, 859267)
    case Group.G2 => Vector(13, 23, 2713, 11953, 262069)
