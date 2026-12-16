// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import io.circe.{Json, parser}
import java.nio.charset.StandardCharsets.UTF_8
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.PreprodDeepTx

/** [[AesonFile]], and the differences of circe's parser from aeson's that make it the only reader
  * of a file the reference reads with aeson. Each difference listed in
  * `docs/compatibility/native-genesis-start.md` (section "JSON files read as aeson reads them") is
  * shown here on circe's parser, so that a change of circe that removes or adds one fails here.
  */
class AesonFileSuite extends ScalaCheckSuite:
  private def bytes(text: String): Bytes = Bytes.fromArray(text.getBytes(UTF_8))
  private def hex(text: String): Bytes = Bytes.fromHex(text).fold(e => fail(e.toString), identity)
  private def file(input: Bytes): Either[NativeJson.DecodeError, Json] =
    AesonFile.read(input).flatMap(r => r.finish(r.json))
  // circe as the node read these files before: the bytes decoded to a String, then parsed
  private def circe(input: Bytes): Either[io.circe.ParsingFailure, Json] =
    parser.parse(new String(input.toArray, UTF_8))

  private val invalidUtf8 = NativeJson.DecodeError.Syntax(NativeJson.Error.InvalidUtf8Stream)

  test("a repeated key: aeson keeps the first value, circe the last") {
    val input = bytes("""{"a": 1, "b": {"c": true, "c": false}, "a": 2}""")
    assertEquals(
      file(input),
      Right(Json.obj("a" -> Json.fromInt(1), "b" -> Json.obj("c" -> Json.True)))
    )
    assertEquals(circe(input).map(_.hcursor.get[Int]("a")), Right(Right(2)))
  }

  test("invalid UTF-8 in a string: aeson refuses the file, circe reads U+FFFD") {
    // `{"a":"` 0xff `"}`
    val input = hex("7b2261223a22ff227d")
    assertEquals(file(input), Left(invalidUtf8))
    assertEquals(circe(input).map(_.hcursor.get[String]("a")), Right(Right("�")))
  }

  test("an escaped unpaired surrogate: aeson refuses the file, circe keeps it") {
    val input = bytes("""["\ud800"]""")
    assertEquals(file(input), Left(invalidUtf8))
    assertEquals(
      circe(input).map(_.asArray.flatMap(_.headOption).flatMap(_.asString)),
      Right(Some("\ud800"))
    )
  }

  test("a byte-order mark: refused by both") {
    val input = hex("efbbbf7b7d")
    assertEquals(
      file(input),
      Left(
        NativeJson.DecodeError.Syntax(
          NativeJson.Error.Unexpected(hex("efbbbf7b7d"), NativeJson.Expected.Value)
        )
      )
    )
    assert(circe(input).isLeft)
  }

  test("deep nesting: aeson has no limit, circe refuses past its depth") {
    val depth = 20000
    val input = bytes("[" * depth + "]" * depth)
    assert(PreprodDeepTx.onSmallStack(file(input)).isRight)
    assert(circe(input).isLeft)
  }

  test(
    "a number: aeson's Scientific has no negative zero and wraps its exponent, circe keeps the text"
  ) {
    val input = bytes("[-0, 1e18446744073709551616]")
    assertEquals(file(input).map(_.noSpaces), Right("[0,1]"))
    assertEquals(circe(input).map(_.noSpaces), Right("[-0,1e18446744073709551616]"))
  }

  test("an object's keys are in the KeyMap's key order, circe's in the file's") {
    val input = bytes("""{"b": 1, "a": 2, "é": 3, "😀": 4, "￿": 5}""")
    assertEquals(
      file(input).map(_.asObject.map(_.keys.toList)),
      Right(Some(List("a", "b", "é", "￿", "😀")))
    )
    assertEquals(
      circe(input).map(_.asObject.map(_.keys.toList)),
      Right(Some(List("b", "a", "é", "😀", "￿")))
    )
  }

  test("trailing input: refused, after the typed decoder's own refusal") {
    val input = bytes("""{"a": 1} x""")
    val typed =
      AesonFile.decodeStrict(input)(json => json.hcursor.get[Int]("a").left.map(_ => "typed"))(_ =>
        "syntax"
      )
    assertEquals(typed, Left("syntax"))
    val refused = AesonFile.decodeStrict(input)(_ => Left("typed"))(_ => "syntax")
    assertEquals(refused, Left("typed"))
    assertEquals(file(input), Left(NativeJson.DecodeError.TrailingGarbage))
    assertEquals(file(bytes("""{"a": 1} """)).map(_.noSpaces), Right("""{"a":1}"""))
  }

  // the coefficient and the exponent as stored, which `Scientific` 's equality normalizes away
  private def fields(s: Scientific): (BigInt, Long) = (s.coefficient, s.base10Exponent)

  property("a number's text reads back to the same coefficient and exponent") {
    val exponents = Gen.oneOf(
      Gen.choose(-1100L, 1100L),
      Gen.choose(Long.MinValue, Long.MaxValue),
      Gen.oneOf(Long.MinValue, Long.MaxValue, -1024L, -1025L, 0L)
    )
    val coefficients = Gen.oneOf(
      Gen.choose(Long.MinValue, Long.MaxValue).map(BigInt(_)),
      Gen.listOfN(40, Gen.numChar).map(ds => BigInt(ds.mkString)),
      Gen.const(BigInt(0))
    )
    Prop.forAll(coefficients, exponents) { (c, e) =>
      val n = Scientific(c, e)
      val text = AesonFile.numberText(n)
      val back = NativeJson.decodeStrict(bytes(text)) match
        case Right(JsonValue.Number(m)) => Some(fields(m))
        case _                          => None
      assertEquals(back, Some(fields(n)), text)
    }
  }

  test("a genesis decimal keeps its text") {
    List("0.0577", "-0.0577", "0.0000721", "1.50", "0", "45000000000000000", "15e2", "577e-1025")
      .foreach { text =>
        val n = NativeJson.decodeStrict(bytes(text)) match
          case Right(JsonValue.Number(m)) => m
          case other                      => fail(s"$text: $other")
        assertEquals(AesonFile.numberText(n), text)
      }
  }
