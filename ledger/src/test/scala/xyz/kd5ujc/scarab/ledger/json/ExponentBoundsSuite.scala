// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import io.circe.{Json, parser}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The decimal exponent bounds of the readers that mirror aeson's `parseIntegral` and
  * `withBoundedScientific'`, by build (#1544): cardano-node 11.1.3 links aeson 2.2.5.0, which
  * bounds the exponent above only (`src/Data/Aeson/Types/FromJSON.hs:796-805`, aeson v2.2.5.0);
  * 11.2.1 and the Leios build link aeson 2.2.5.1, which also refuses an exponent below -1024
  * (`:796-808`, aeson v2.2.5.1). The readers of `parseBoundedIntegral` take neither bound in either
  * version (`:204-212`), nor does `FromJSON Scientific`, which the bounded ratios read their
  * decimal form with.
  */
class ExponentBoundsSuite extends FunSuite:
  private val earlier = ReferenceBuild.Release11_1
  private val later =
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios, ReferenceBuild.Release12_0)

  test("every build is one of the two aeson versions") {
    assertEquals(ReferenceBuild.values.toSet, later.toSet + earlier)
  }

  private def number(text: String): Json = parser.parse(text).fold(e => fail(e.message), identity)

  /** `1` written with `zeros` zeros and the exponent `-zeros`: the value 1, its exponent -zeros. */
  private def one(zeros: Int): Json = number("1" + "0" * zeros + s"e-$zeros")

  private def all[A](read: ReferenceBuild ?=> Json => A)(json: Json): Vector[A] =
    ReferenceBuild.values.toVector.map(build => read(using build)(json))

  test("an Integer whose exponent is -1024 is read under every build") {
    assertEquals(
      all(FromJson.integer)(one(1024)),
      Vector.fill(ReferenceBuild.values.length)(Right(BigInt(1)))
    )
    assertEquals(
      all(FromJson.integer)(number("0e-1024")),
      Vector.fill(ReferenceBuild.values.length)(Right(BigInt(0)))
    )
    assertEquals(
      all(FromJson.natural)(one(1024)),
      Vector.fill(ReferenceBuild.values.length)(Right(BigInt(1)))
    )
  }

  test("an Integer whose exponent is -1025 is read under 11.1 and refused under the later builds") {
    Vector(one(1025) -> BigInt(1), number("0e-1025") -> BigInt(0)).foreach { (json, value) =>
      assertEquals(FromJson.integer(json)(using earlier), Right(value))
      assertEquals(FromJson.natural(json)(using earlier), Right(value))
      val written = FromJson.scientific(json).fold(e => fail(e.message), identity)
      later.foreach { build =>
        assertEquals(
          FromJson.integer(json)(using build),
          Left(NumberError.ExponentBelowBound(written))
        )
        assertEquals(
          FromJson.natural(json)(using build),
          Left(NumberError.ExponentBelowBound(written))
        )
      }
    }
  }

  test("the bound is on the exponent as written, and is checked before the number is whole") {
    // `1.0e-1024` is 10 * 10^-1025: its exponent is -1025, and it is not whole
    val fractional = number("1.0e-1024")
    assertEquals(
      FromJson.integer(fractional)(using earlier),
      Left(NumberError.Floating(Scientific(10, -1025)))
    )
    later.foreach(build =>
      assertEquals(
        FromJson.integer(fractional)(using build),
        Left(NumberError.ExponentBelowBound(Scientific(10, -1025)))
      )
    )
    // above 1024 is refused under every build, as before
    assertEquals(
      all(FromJson.integer)(number("1e1025")),
      Vector.fill(ReferenceBuild.values.length)(
        Left(NumberError.ExponentOutOfBounds(Scientific(1, 1025)))
      )
    )
    assertEquals(
      all(FromJson.integer)(number("1e1024")),
      Vector.fill(ReferenceBuild.values.length)(Right(BigInt(10).pow(1024)))
    )
  }

  test("the refusal renders as aeson 2.2.5.1 words it") {
    // `msg req`, `src/Data/Aeson/Types/FromJSON.hs:805`, aeson v2.2.5.1, under `parseIntegral
    // "Integer"`'s context
    assertEquals(
      FromJson.integer(number("0e-1025"))(using ReferenceBuild.Leios).left.map(_.message),
      Left(
        "parsing Integer failed, found a number with exponent -1025, but it must not be less than -1024"
      )
    )
  }

  test("the object form of a ratio reads its components as the build's Integer") {
    val zero = Json.obj("numerator" -> number("0e-1025"), "denominator" -> number("1"))
    val obj = zero.asObject.getOrElse(fail("an object"))
    assertEquals(FromJson.rational(obj)(using earlier), Right(Rational.zero))
    assertEquals(BoundedRatio.Unit.fromJson(zero)(using earlier), Right(Rational.zero))
    later.foreach { build =>
      val refused = Left(
        NumberError.InComponent(
          RatioKey.Numerator,
          NumberError.ExponentBelowBound(Scientific(0, -1025))
        )
      )
      assertEquals(FromJson.rational(obj)(using build), refused)
      assertEquals(BoundedRatio.Unit.fromJson(zero)(using build), refused)
    }
  }

  test("a Rational's number form is bounded at -1024 and 1024 under every build (#1547)") {
    // `FromJSON (Ratio a)`: aeson 2.2.5.0 checks both bounds in the instance
    // (`src/Data/Aeson/Types/FromJSON.hs:1709-1712`, aeson v2.2.5.0), 2.2.5.1 through
    // `withBoundedScientific` (`:1711`, aeson v2.2.5.1); the value is exact (`realToFrac`)
    assertEquals(
      all(FromJson.ratio)(number("0.25")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational(1, 4)))
    )
    assertEquals(
      all(FromJson.ratio)(number("-3e2")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational(-300)))
    )
    // exactly the upper and the lower bound, both inclusive
    assertEquals(
      all(FromJson.ratio)(number("1e1024")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational(BigInt(10).pow(1024))))
    )
    assertEquals(
      all(FromJson.ratio)(number("1e-1024")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational(1, BigInt(10).pow(1024))))
    )
    assertEquals(
      all(FromJson.ratio)(number("0e-1025")),
      Vector.fill(ReferenceBuild.values.length)(
        Left(NumberError.ExponentBelowBound(Scientific(0, -1025)))
      )
    )
    assertEquals(
      all(FromJson.ratio)(number("1e1025")),
      Vector.fill(ReferenceBuild.values.length)(
        Left(NumberError.ExponentOutOfBounds(Scientific(1, 1025)))
      )
    )
    // the exponent is aeson's machine-width `Int`, which wraps: 2^64 is 0 and 2^64 - 1 is -1
    assertEquals(
      all(FromJson.ratio)(number("1e18446744073709551616")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational.one))
    )
    assertEquals(
      all(FromJson.ratio)(number("1e18446744073709551615")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational(1, 10)))
    )
  }

  test("a Rational's object form takes the build's component bounds; nothing else is read") {
    val third = Json.obj("numerator" -> number("-1"), "denominator" -> number("-3"))
    assertEquals(
      all(FromJson.ratio)(third),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational(1, 3)))
    )
    val component = Json.obj("numerator" -> one(1025), "denominator" -> number("2"))
    assertEquals(FromJson.ratio(component)(using earlier), Right(Rational(1, 2)))
    later.foreach(build =>
      assertEquals(
        FromJson.ratio(component)(using build),
        Left(
          NumberError.InComponent(
            RatioKey.Numerator,
            NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025))
          )
        )
      )
    )
    assertEquals(
      all(FromJson.ratio)(Json.obj("numerator" -> number("1"), "denominator" -> number("0"))),
      Vector.fill(ReferenceBuild.values.length)(Left(NumberError.ZeroDenominator))
    )
    // `withObject "Rational"` (`:719-721`, aeson v2.2.5.0)
    Vector(Json.fromString("1") -> JsonKind.String, Json.Null -> JsonKind.Null).foreach {
      (json, kind) =>
        assertEquals(
          all(FromJson.ratio)(json),
          Vector.fill(ReferenceBuild.values.length)(Left(NumberError.NotRatio(kind)))
        )
    }
    assertEquals(
      NumberError.NotRatio(JsonKind.String).message,
      "parsing Rational failed, expected Object, but encountered String"
    )
  }

  test("the decimal form of a bounded ratio is a Scientific, unbounded under every build") {
    // `fromScientificBoundedRatioWord64 <=< parseJSON` (`BaseTypes.hs:437-442`, cardano-ledger
    // f649f975): `FromJSON Scientific` has no exponent bound; the normalized zero is 0
    assertEquals(
      all(BoundedRatio.Unit.fromJson)(number("0e-1025")),
      Vector.fill(ReferenceBuild.values.length)(Right(Rational.zero))
    )
  }

  test("withBoundedScientific' takes the build's bounds, the Fixed reader of the slot length") {
    assertEquals(
      FromJson.boundedScientific(one(1025))(using earlier),
      Right(Scientific(BigInt(10).pow(1025), -1025))
    )
    later.foreach(build =>
      assertEquals(
        FromJson.boundedScientific(one(1025))(using build),
        Left(NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025)))
      )
    )
    assertEquals(
      all(FromJson.boundedScientific)(number("1e1025")),
      Vector.fill(ReferenceBuild.values.length)(
        Left(NumberError.ExponentOutOfBounds(Scientific(1, 1025)))
      )
    )
  }

  test("the parseBoundedIntegral readers take no exponent bound under any build") {
    // they do not depend on the build: the same spelling is read by each
    Vector(one(1025) -> BigInt(1), number("0e-1025") -> BigInt(0)).foreach { (json, value) =>
      assertEquals(FromJson.word64(json).map(_.toBigInt), Right(value))
      assertEquals(FromJson.word(16)(json), Right(value))
      assertEquals(FromJson.word(32)(json), Right(value))
      assertEquals(FromJson.int64(json), Right(value.toLong))
      assertEquals(FromJson.int(json), Right(value.toLong))
      assertEquals(FromJson.machineWord(json).map(_.toBigInt), Right(value))
      assertEquals(FromJson.word(8)(json), Right(value))
    }
    assertEquals(FromJson.nonZeroWord64(one(1025)).map(_.value), Right(Word64.fromUnsigned(1)))
  }

  test(
    "Int and Word are the machine's, 64 bits wide, read as parseBoundedIntegral reads them (#1549)"
  ) {
    // `FromJSON Int` and `FromJSON Word` (`src/Data/Aeson/Types/FromJSON.hs:1733-1734, 1790-1791`,
    // aeson v2.2.5.0; `:1728-1729, 1785-1786`, aeson v2.2.5.1)
    assertEquals(FromJson.int(number("9223372036854775807")), Right(Long.MaxValue))
    assertEquals(FromJson.int(number("-9223372036854775808")), Right(Long.MinValue))
    assertEquals(
      FromJson.int(number("9223372036854775808")),
      Left(NumberError.NotInt(Scientific(BigInt("9223372036854775808"), 0)))
    )
    assertEquals(FromJson.int(number("1.5")), Left(NumberError.NotInt(Scientific(15, -1))))
    assertEquals(
      FromJson.int(Json.fromString("5")),
      Left(NumberError.TypeMismatch(JsonKind.String))
    )
    // the exponent is a machine `Int` too, so 2^64 wraps to 0 and 2^64 - 1 to -1
    assertEquals(FromJson.int(number("5e18446744073709551616")), Right(5L))
    assertEquals(
      FromJson.int(number("50e18446744073709551615")),
      Right(5L)
    )
    assertEquals(FromJson.machineWord(number("18446744073709551615")), Right(Word64.max))
    assertEquals(
      FromJson.machineWord(number("18446744073709551616")),
      Left(NumberError.NotMachineWord(Scientific(BigInt("18446744073709551616"), 0)))
    )
    assertEquals(
      FromJson.machineWord(number("-1")),
      Left(NumberError.NotMachineWord(Scientific(-1, 0)))
    )
    assertEquals(FromJson.word(8)(number("255")), Right(BigInt(255)))
    assertEquals(FromJson.word(8)(number("256")), Left(NumberError.NotWord(8, Scientific(256, 0))))
    // a word's bound is its range, not the exponent's: `1e1025` is past it, refused as a word
    assertEquals(
      FromJson.int(number("1e1025")),
      Left(NumberError.NotInt(Scientific(1, 1025)))
    )
  }
