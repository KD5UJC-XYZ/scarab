// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.builtin.core

import java.math.BigInteger
import scala.annotation.tailrec

/** The product of `multiplyInteger`: `x * y` on `Integer` (`toBuiltinMeaning`,
  * `PlutusCore/Default/Builtins.hs:1129-1143`, plutus 1.70.0.0 `507cab8c`), which GHC computes with
  * GMP's `mpz_mul`. Small operands go to `BigInteger.multiply`, as they always have; large ones may
  * go to one of two algorithms that give the same product in less time and allocation (#1475, an
  * Optimisation, `docs/performance.md` section 72):
  *
  *   - [[Method.Pieces]]: when the smaller operand is large enough for the JDK to leave its
  *     schoolbook multiplication but the larger one is much larger, the larger is cut into pieces
  *     of about the smaller's size and each piece multiplied by it. The JDK's Toom-Cook 3 slices
  *     both operands by thirds of the larger one, which makes such a product nearly as slow as the
  *     square of the larger; pieces of the smaller's size are balanced products, which it
  *     multiplies well.
  *   - [[Method.Transform]]: when the product is large, the number-theoretic transform of
  *     [[NumberTheoreticTransform]], whose time grows as `n log n` where Toom-Cook 3's grows as
  *     `n^1.465`, within the lengths its proof covers.
  *
  * [[method]] is the one place an algorithm is chosen, by the operands' sizes alone, so the choice
  * changes the time and the allocation of a product and nothing else; every method gives the exact
  * product (`MultiplicationSuite`, the fuzz target `integer-multiplication`). The cost of
  * `multiplyInteger` is the costing's, of the operands' sizes, spent before the denotation runs, as
  * before.
  */
object Multiplication:

  /** How a product is computed. The pieces and the transform take the operands' magnitudes, larger
    * first, and the sign is applied once to what they return.
    */
  enum Method:
    /** `BigInteger.multiply` of the operands as given. */
    case Library

    /** The magnitude `large` read as pieces of `width` bytes from its low end, each multiplied by
      * `small` with `BigInteger.multiply`.
      */
    case Pieces(large: BigInteger, small: BigInteger, width: Width)

    /** The number-theoretic transform of a plan. */
    case Transform(plan: NumberTheoreticTransform.Plan)

  /** The width in bytes of the pieces of [[byPieces]], positive by its constructors. */
  opaque type Width = Int

  object Width:
    /** `bytes` as a width, when it is positive. */
    def apply(bytes: Int): Option[Width] = Option.when(bytes > 0)(bytes)

    /** The width of the pieces for a smaller operand `small`: its own length in whole 32-bit ints,
      * so that every piece and every shift falls on the ints `BigInteger` holds, and at least one
      * int. In a `Long`, as `bitLength + 31` passes `Int.MaxValue` for the longest `BigInteger`;
      * the result is at most `2^28`.
      */
    def of(small: BigInteger): Width =
      math.max(4L, ((small.bitLength.toLong + 31) >>> 5) << 2).toInt

  /** The fewest bits the smaller operand has before any method but [[Method.Library]] is chosen: 40
    * 64-bit words, the JDK's `KARATSUBA_THRESHOLD` of 80 ints. Below it the JDK multiplies by
    * schoolbook, in time proportional to the product of the sizes, which pieces would not lower.
    */
  private[scarab] val SmallestBits: Int = 80 * 32

  /** The least ratio of the larger operand's bits to the smaller's at which a product is unequal,
    * and cut into pieces unless the transform is chosen. At twice the smaller operand's length
    * pieces are no faster than the JDK, and at three times they are (`docs/performance.md` section
    * 72).
    */
  private[scarab] val PiecesRatio: Int = 3

  /** The fewest bits of the smaller operand of an unequal product before the transform may be
    * chosen over pieces: the transform's time follows the product's length, the pieces' time per
    * word of the larger operand grows with the smaller one, and below this the pieces are faster
    * (`docs/performance.md` section 72).
    */
  private[scarab] val UnequalTransformBits: Int = 2000 * 64

  /** The fewest coefficients a product (a square among them) must have before the transform of
    * `length` is chosen. A transform's time is that of its length, a power of two, whatever part of
    * it the product fills, while the JDK's grows with the operands: the transform wins only once
    * the product fills enough of its length, more of it for a shorter length (`docs/performance.md`
    * section 72). Below `2^15` it does not win at all, and from `2^18` on it wins at every length a
    * product can have, which it fills at least half of.
    */
  private[scarab] def fewestCoefficients(length: Int): Int =
    Integer.numberOfTrailingZeros(length) match
      case 15                  => 28000
      case 16                  => 47000
      case 17                  => 79000
      case power if power < 15 => Int.MaxValue
      case _                   => 0

  /** `x * y`, by the method [[method]] chooses. A product with an operand below [[SmallestBits]] is
    * the multiplication of `BigInt` itself, as before: this test is all a small product pays.
    */
  def apply(x: BigInt, y: BigInt): BigInt =
    if x.bitLength < SmallestBits || y.bitLength < SmallestBits then x * y
    else BigInt(product(x.bigInteger, y.bigInteger))

  /** `x * y`, by the method [[method]] chooses. Past the range of a `BigInteger` (a product of more
    * than `2^31` bits, beyond any budget) the library throws `ArithmeticException`, as `x * y` did,
    * and so does the sum of pieces; the evaluator reports it as no verdict
    * (`Unavailability.Thrown`).
    */
  def product(x: BigInteger, y: BigInteger): BigInteger =
    method(x, y) match
      case Method.Library                     => x.multiply(y)
      case Method.Pieces(large, small, width) => signed(x, y, byPieces(large, small, width))
      case Method.Transform(plan) => signed(x, y, NumberTheoreticTransform.product(plan))

  /** The method of `x * y`, by the operands' sizes alone: the library while either operand is below
    * [[SmallestBits]]; the transform when a plan covers the product and the product fills enough of
    * the plan's length ([[fewestCoefficients]]), and for an unequal product ([[PiecesRatio]]) only
    * when its smaller operand reaches [[UnequalTransformBits]] and it fills three quarters of the
    * length too, as the pieces' time does not grow with the length's power of two; otherwise pieces
    * for an unequal product and the library for the rest. Zero, one and every small operand take
    * the library.
    */
  private[scarab] def method(x: BigInteger, y: BigInteger): Method =
    if x.bitLength < SmallestBits || y.bitLength < SmallestBits then Method.Library
    else
      val a = x.abs
      val b = y.abs
      val large = if a.bitLength >= b.bitLength then a else b
      val small = if large eq a then b else a
      val unequal = large.bitLength.toLong >= PiecesRatio.toLong * small.bitLength
      NumberTheoreticTransform
        .plan(large, small)
        .filter(plan =>
          if unequal then
            small.bitLength >= UnequalTransformBits &&
            plan.coefficients >= math.max(fewestCoefficients(plan.length), plan.length / 4 * 3)
          else plan.coefficients >= fewestCoefficients(plan.length)
        )
        .fold(if unequal then Method.Pieces(large, small, Width.of(small)) else Method.Library)(
          Method.Transform(_)
        )

  /** The product of two magnitudes with the sign of `x * y`. */
  private def signed(x: BigInteger, y: BigInteger, magnitude: BigInteger): BigInteger =
    if x.signum == y.signum then magnitude else magnitude.negate

  /** `large * small` for magnitudes, `large` read as pieces of `width` bytes from its low end, each
    * multiplied by `small`. With `large = sum piece(i) 2^(8 width i)`, the product is
    * `sum (piece(i) * small) 2^(8 width i)`, which [[combined]] adds. `toByteArray` is big-endian
    * and at least one byte long, and a width at least one, so there are `1 + (size - 1) / width`
    * pieces, at least one, with no overflow for any width. Piece `i` is bytes `[end - width, end)`
    * with `end = size - width i`, clipped at 0: for `i` below the count, `width i <= size - 1`, so
    * `end` is positive and at most `size`. A single piece is the product itself, shifted by
    * nothing; with two or more, `width < size <= 2^28`, so the shift `8 width` fits an `Int`.
    */
  private[scarab] def byPieces(large: BigInteger, small: BigInteger, width: Width): BigInteger =
    val bytes = large.toByteArray
    val count = 1 + (bytes.length - 1) / width
    val products = List.tabulate(count) { i =>
      val end = bytes.length - width * i
      val start = math.max(0, end - width)
      new BigInteger(1, bytes, start, end - start).multiply(small)
    }
    products match
      case only :: Nil => only
      case _           => combined(products, width * 8)

  /** `sum parts(i) 2^(shift i)`: each pair of adjacent parts added as one, the higher shifted by
    * `shift`, and the same again with the shift doubled, until one part is left. A shift that is
    * used is the offset of a piece of the larger operand, below its `bitLength`, so it fits an
    * `Int`; a doubled shift is used only while two parts are left.
    */
  @tailrec
  private def combined(parts: List[BigInteger], shift: Int): BigInteger =
    parts match
      case Nil         => BigInteger.ZERO
      case only :: Nil => only
      case _ =>
        combined(
          parts
            .grouped(2)
            .flatMap(_.reduceLeftOption((low, high) => low.add(high.shiftLeft(shift))))
            .toList,
          shift << 1
        )
