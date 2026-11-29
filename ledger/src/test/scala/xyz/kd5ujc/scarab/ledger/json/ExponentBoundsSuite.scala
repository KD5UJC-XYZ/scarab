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
  private val later = Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios)

  test("every build is one of the two aeson versions") {
    assertEquals(ReferenceBuild.values.toSet, later.toSet + earlier)
  }

  private def number(text: String): Json = parser.parse(text).fold(e => fail(e.message), identity)

  /** `1` written with `zeros` zeros and the exponent `-zeros`: the value 1, its exponent -zeros. */
  private def one(zeros: Int): Json = number("1" + "0" * zeros + s"e-$zeros")

  private def all[A](read: ReferenceBuild ?=> Json => A)(json: Json): Vector[A] =
    ReferenceBuild.values.toVector.map(build => read(using build)(json))

  test("an Integer whose exponent is -1024 is read under every build") {
    assertEquals(all(FromJson.integer)(one(1024)), Vector.fill(3)(Right(BigInt(1))))
    assertEquals(all(FromJson.integer)(number("0e-1024")), Vector.fill(3)(Right(BigInt(0))))
    assertEquals(all(FromJson.natural)(one(1024)), Vector.fill(3)(Right(BigInt(1))))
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
      Vector.fill(3)(Left(NumberError.ExponentOutOfBounds(Scientific(1, 1025))))
    )
    assertEquals(
      all(FromJson.integer)(number("1e1024")),
      Vector.fill(3)(Right(BigInt(10).pow(1024)))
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

  test("the decimal form of a bounded ratio is a Scientific, unbounded under every build") {
    // `fromScientificBoundedRatioWord64 <=< parseJSON` (`BaseTypes.hs:437-442`, cardano-ledger
    // f649f975): `FromJSON Scientific` has no exponent bound; the normalized zero is 0
    assertEquals(
      all(BoundedRatio.Unit.fromJson)(number("0e-1025")),
      Vector.fill(3)(Right(Rational.zero))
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
      Vector.fill(3)(Left(NumberError.ExponentOutOfBounds(Scientific(1, 1025))))
    )
  }

  test("the parseBoundedIntegral readers take no exponent bound under any build") {
    // they do not depend on the build: the same spelling is read by each
    Vector(one(1025) -> BigInt(1), number("0e-1025") -> BigInt(0)).foreach { (json, value) =>
      assertEquals(FromJson.word64(json).map(_.toBigInt), Right(value))
      assertEquals(FromJson.word(16)(json), Right(value))
      assertEquals(FromJson.word(32)(json), Right(value))
      assertEquals(FromJson.int64(json), Right(value.toLong))
    }
    assertEquals(FromJson.nonZeroWord64(one(1025)).map(_.value), Right(Word64.fromUnsigned(1)))
  }
