// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.flat

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.uplc.{Constant, DefaultUni}

/** The decoder does not compare the type of each element with its list's, since the compiler knows
  * they agree (`Constant.Typed`, #1403). It gives what a reader gives that builds every list and
  * array with the comparison (`Constant.List.of`): the same constant, type, position and refusal.
  */
final class TypedConstantSuite extends ScalaCheckSuite:
  override protected def scalaCheckTestParameters =
    super.scalaCheckTestParameters.withMinSuccessfulTests(2000)

  private type Read = Either[FlatError, Got[Constant]]

  /** The value of type `uni` at `at`, by recursion on its type, each list and array checked. */
  private def checked(input: Input, at: Long, uni: DefaultUni): Read = uni match
    case DefaultUni.List(e) => elements(input, at, e)
    case DefaultUni.Array(e) =>
      elements(input, at, e).map(got => Got(got.value.toArray, got.at))
    case DefaultUni.Pair(a, b) =>
      for
        first <- checked(input, at, a)
        second <- checked(input, first.at, b)
      yield Got(Constant.Pair(first.value, second.value), second.at)
    case plain => ConstantDecoder.value(input, at, plain)

  private def elements(
      input: Input,
      at: Long,
      element: DefaultUni
  ): Either[FlatError, Got[Constant.List]] =
    @tailrec def go(
        from: Long,
        read: Vector[Constant]
    ): Either[FlatError, Got[Vector[Constant]]] =
      input.bit(from) match
        case Left(err)               => Left(err)
        case Right(Got(false, next)) => Right(Got(read, next))
        case Right(Got(true, next)) =>
          checked(input, next, element) match
            case Left(err)             => Left(err)
            case Right(Got(c, onward)) => go(onward, read :+ c)
    go(at, Vector.empty).flatMap { case Got(items, next) =>
      Constant.List.of(element, items).bimap(FlatError.IllTypedElements(_), Got(_, next))
    }

  // the constants themselves, and the type each reports, which their equality compares only at the
  // top
  private def reported(c: Constant): Vector[DefaultUni] = c match
    case l: Constant.List      => l.typeOf +: l.items.toVector.flatMap(reported)
    case Constant.Array(e, xs) => DefaultUni.Array(e) +: xs.flatMap(reported)
    case Constant.Pair(a, b)   => (c.typeOf +: reported(a)) ++ reported(b)
    case plain                 => Vector(plain.typeOf)

  private def agree(input: Input, at: Long, uni: DefaultUni): Read =
    val typed = ConstantDecoder.value(input, at, uni)
    assertEquals(typed, checked(input, at, uni))
    assertEquals(
      typed.map(g => reported(g.value)),
      checked(input, at, uni).map(g => reported(g.value))
    )
    assertEquals(typed.map(_.value.typeOf).getOrElse(uni), uni)
    typed

  private val nested: Gen[DefaultUni] = Gen.oneOf(
    FlatGen.types(3),
    FlatGen.types(2).map(DefaultUni.List(_)),
    FlatGen.types(2).map(DefaultUni.Array(_)),
    Gen
      .zip(FlatGen.types(1), FlatGen.types(2))
      .map((a, b) => DefaultUni.List(DefaultUni.Pair(a, b)))
  )

  property("a written constant is read back, as with the comparison") {
    Prop.forAll(Gen.zip(nested.flatMap(FlatGen.constantOf), Gen.choose(0, 15))) { (c, at) =>
      val input = Input(Bytes.wrap(FlatWriter.padded("0" * at + FlatWriter.value(at, c))))
      assertEquals(agree(input, at, c.typeOf).map(_.value), Right(c))
    }
  }

  // the bits of a constant cut short, with one bit turned, or read as another type's
  private val broken: Gen[(DefaultUni, String)] = for
    uni <- nested
    other <- nested
    bits <- FlatGen.constantOf(uni).map(FlatWriter.value(0, _))
    at <- Gen.choose(0, bits.length)
    made <- Gen.oneOf(
      uni -> bits.take(at),
      uni -> bits.zipWithIndex
        .map((b, i) => if i == at then (if b == '0' then '1' else '0') else b)
        .mkString,
      other -> bits
    )
  yield made

  property("a constant cut short, altered or of another type gives the same value or refusal") {
    Prop.forAll(broken) { (uni, bits) =>
      val whole = bits + "0" * ((8 - bits.length % 8) % 8)
      val read = agree(Input(Bytes.wrap(FlatWriter.packed(whole))), 0, uni)
      Prop.classify(read.isLeft, "refused", "read")(true)
    }
  }

  property("arbitrary bytes give the same value or refusal") {
    val raw = Gen
      .choose(0, 64)
      .flatMap(Gen.containerOfN[Array, Byte](_, Gen.choose(Byte.MinValue, Byte.MaxValue)))
    Prop.forAll(raw, Gen.choose(0L, 15L), nested) { (bytes, at, uni) =>
      val read = agree(Input(Bytes.wrap(bytes)), at, uni)
      Prop.classify(read.isLeft, "refused", "read")(true)
    }
  }

  test("a list of elements of another type, or of any constant, does not compile") {
    assertNotEquals(
      compileErrors("Constant.Typed.list(Constant.Typed.Uni.bool)(Vector(Constant.Typed.unit))"),
      ""
    )
    assertNotEquals(
      compileErrors("Constant.Typed.list(Constant.Typed.Uni.bool)(Vector(Constant.Bool(true)))"),
      ""
    )
    assertNotEquals(
      compileErrors("Constant.Typed.array(Constant.Typed.Uni.bool, Vector(Constant.Bool(true)))"),
      ""
    )
    assertEquals(
      compileErrors(
        "Constant.Typed.list(Constant.Typed.Uni.bool)(Vector(Constant.Typed.bool(true)))"
      ),
      ""
    )
  }
