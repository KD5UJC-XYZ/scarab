// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.uplc.flat

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.rng.Seed
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.uplc.{Constant, DefaultUni, PlutusData}
import xyz.kd5ujc.scarab.uplc.Value.Invalid

/** The decoder does not compare the type of each element with its list's, since the compiler knows
  * they agree (`Constant.Typed`, #1403). It gives what a reader gives that builds every list and
  * array with the comparison (`Constant.List.of`): the same constant, type, position and refusal.
  * That reader takes the plain types from the decoder; the table of written-out bits holds their
  * refusals and positions, and the order in which nested ones are met, to values worked out by
  * hand.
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

  test("among the altered constants are refused ones and ones that are read") {
    val outcomes = (0L until 500L).toVector
      .flatMap(seed => broken.apply(Gen.Parameters.default, Seed(seed)))
      .map { (uni, bits) =>
        val whole = bits + "0" * ((8 - bits.length % 8) % 8)
        agree(Input(Bytes.wrap(FlatWriter.packed(whole))), 0, uni).isRight
      }
    assert(outcomes.count(identity) > 50, "too few are read")
    assert(outcomes.count(!_) > 50, "too few are refused")
  }

  import DefaultUni.{Array as ArrayOf, List as ListOf, Pair as PairOf, *}
  private val One = "00000010" // the integer 1
  private val NotUtf8 =
    "00000001" + "00000001" + "11111111" + "00000000" // a string of one byte 255
  private val LetterA = "00000001" + "00000001" + "01100001" + "00000000" // the string "a"
  private val NoData = NotUtf8 // the CBOR of a `data` constant, a break on its own

  private def end(at: Long, needed: Long): FlatError = FlatError.NotEnoughSpace(at, needed)

  // a type, the bits from its value on, and what is refused
  private val refused: Vector[(String, DefaultUni, String, FlatError)] = Vector(
    ("no bits for a list", ListOf(Integer), "", end(0, 1)),
    ("a list's second integer", ListOf(Integer), "1" + One + "1" + "000000", end(10, 8)),
    ("an array's second integer", ArrayOf(Integer), "1" + One + "1" + "000000", end(10, 8)),
    ("no end to a list of Bool", ListOf(Bool), "11101111", end(8, 1)),
    ("no end to a list of units", ListOf(DefaultUni.Unit), "11111111", end(8, 1)),
    (
      "a list's second pair, after a list within the first",
      ListOf(PairOf(Integer, ListOf(Bool))),
      "1" + One + "110" + "1" + "000",
      end(13, 8)
    ),
    (
      "a chunk longer than the input, in a list",
      ListOf(ByteString),
      "1" + "0000001" + "00000011" + "01100001",
      end(16, 24)
    ),
    ("a point of G1 before a Bool", PairOf(G1, Bool), "", FlatError.NoFlatValue(G1)),
    ("a Bool that is missing before a point of G2", PairOf(Bool, G2), "", end(0, 1)),
    ("a point of G2 after a Bool", PairOf(Bool, G2), "10000000", FlatError.NoFlatValue(G2)),
    ("the first of two points", PairOf(G1, G2), "00000000", FlatError.NoFlatValue(G1)),
    ("the first of two points, swapped", PairOf(G2, G1), "00000000", FlatError.NoFlatValue(G2)),
    (
      "a Miller loop's result after an empty list",
      PairOf(ListOf(Bool), Ml),
      "00000000",
      FlatError.NoFlatValue(Ml)
    ),
    ("a list of one point", ListOf(G1), "10000000", FlatError.NoFlatValue(G1)),
    ("an array of one result", ArrayOf(Ml), "10000000", FlatError.NoFlatValue(Ml)),
    (
      "a point in the second of two lists",
      ListOf(ListOf(G2)),
      "10110000",
      FlatError.NoFlatValue(G2)
    ),
    (
      "a string before data, both malformed",
      PairOf(String, Data),
      NotUtf8 + NoData,
      FlatError.InvalidUtf8(0)
    ),
    (
      "a list of a value whose currency symbol is of 33 bytes",
      ListOf(DefaultUni.Value),
      "11000001" + "00100001" + "01100001" * 33 + "00000000",
      FlatError.InvalidValue(Invalid.KeyTooLong(Bytes.wrap(Array.fill(33)('a'.toByte))))
    ),
    (
      "the second of two strings",
      PairOf(String, String),
      LetterA + NotUtf8,
      FlatError.InvalidUtf8(32)
    ),
    (
      "the first of two strings, both malformed",
      PairOf(String, String),
      NotUtf8 + NotUtf8,
      FlatError.InvalidUtf8(0)
    ),
    (
      "a byte string off a byte after a Bool",
      PairOf(Bool, ByteString),
      "11000000",
      FlatError.Misaligned(2)
    ),
    (
      "a byte string off a byte before a Bool",
      PairOf(ByteString, Bool),
      "11000000",
      FlatError.Misaligned(1)
    )
  )

  private lazy val G1 = Bls12_381_G1_Element
  private lazy val G2 = Bls12_381_G2_Element
  private lazy val Ml = Bls12_381_MlResult

  private def decoded(uni: DefaultUni, bits: String): Read =
    ConstantDecoder.value(Input(Bytes.wrap(FlatWriter.packed(bits))), 0, uni)

  test("nested values that are refused: the refusal and its position") {
    refused.foreach { (name, uni, bits, refusal) =>
      assertEquals(decoded(uni, bits), Left(refusal), name)
    }
    // the data is `ff`, a break outside an item: additional information 31
    assertEquals(
      decoded(PairOf(Data, String), NoData + NotUtf8),
      Left(
        FlatError.MalformedData(
          PlutusData.DecodeError.Syntax(Cbor.Error.UnsupportedSimpleValue(31))
        )
      ),
      "data before a string, both malformed"
    )
  }

  private def list(element: DefaultUni, items: Constant*): Constant.List =
    Constant.List.of(element, items.toVector).fold(e => fail(s"$e"), identity)

  test("nested values that are read: the constant and the position after it") {
    val one = Constant.Integer(1)
    val unit = Constant.Unit
    Vector[(String, DefaultUni, String, Constant, Long)](
      ("a list of 1", ListOf(Integer), "1" + One + "0000000", list(Integer, one), 10),
      ("an array of 1", ArrayOf(Integer), "1" + One + "0000000", list(Integer, one).toArray, 10),
      (
        "three units",
        ListOf(DefaultUni.Unit),
        "11100000",
        list(DefaultUni.Unit, unit, unit, unit),
        4
      ),
      ("no point of G1", ListOf(G1), "00000000", list(G1), 1),
      (
        "two lists of no point of G2",
        ListOf(ListOf(G2)),
        "10100000",
        list(ListOf(G2), list(G2), list(G2)),
        5
      ),
      (
        "a pair of 1 and True",
        PairOf(Integer, Bool),
        One + "10000000",
        Constant.Pair(one, Constant.Bool(true)),
        9
      )
    ).foreach { (name, uni, bits, constant, at) =>
      assertEquals(decoded(uni, bits), Right(Got(constant, at)), name)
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
