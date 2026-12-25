// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.json

import cats.syntax.show.*
import io.circe.{Json, JsonObject as CirceObject}
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError, Rational}
import xyz.kd5ujc.scarab.ledger.state.{NonZero, Word64}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The head constructor of a JSON value, as aeson's `typeOf` names it in a type mismatch
  * (`Data/Aeson/Types/FromJSON.hs:555-562`, aeson 2.2.5.1).
  */
enum JsonKind:
  case Object, Array, String, Number, Boolean, Null

object JsonKind:
  def of(json: Json): JsonKind =
    json.fold(Null, _ => Boolean, _ => Number, _ => String, _ => Array, _ => Object)

/** A key of the object form of a rational (`FromJSON (Ratio a)`). */
enum RatioKey:
  case Numerator, Denominator

  def key: String = this match
    case Numerator   => "numerator"
    case Denominator => "denominator"

/** Why a JSON value is not the number the reference's `FromJSON` instance reads. */
enum NumberError extends DomainError:
  /** `typeMismatch "Number"`. */
  case TypeMismatch(found: JsonKind)

  /** A defect, not a refusal: circe's text of a number it parsed is not an aeson number. */
  case UnreadNumberText(text: String, cause: Option[NativeJson.Error])

  /** `parseBoundedIntegral "Word64"`: floating, or outside `0 .. 2^64 - 1`. */
  case NotWord64(value: Scientific)

  /** `parseBoundedIntegral` of `Word16` or `Word32`: floating, or outside `0 .. 2^bits - 1`. */
  case NotWord(bits: Int, value: Scientific)

  /** `parseBoundedIntegral "Int64"`: floating, or outside `-2^63 .. 2^63 - 1`. */
  case NotInt64(value: Scientific)

  /** `parseBoundedIntegral "Int"`, the machine `Int`, 64 bits wide on the platforms the reference
    * is built for: floating, or outside `-2^63 .. 2^63 - 1`.
    */
  case NotInt(value: Scientific)

  /** `parseBoundedIntegral "Word"`, the machine `Word`, 64 bits wide on the platforms the reference
    * is built for: floating, or outside `0 .. 2^64 - 1`.
    */
  case NotMachineWord(value: Scientific)

  /** `FromJSON Natural`: a negative whole number. */
  case NotNatural(value: Scientific)

  /** `nonZeroM` (`BaseTypes/NonZero.hs:126-129` at cardano-ledger f649f975). */
  case Zero

  /** A number from 2^64 up where a `floor` into `Word64` is taken (a topology's
    * `useLedgerAfterSlot`, a `SlotNo`): the reference wraps it silently, and Scarab refuses it
    * (REF-2 (c)).
    */
  case FloorBeyondWord64(value: Scientific)

  /** `withBoundedScientific'` of `FromJSON Integer`: a decimal exponent, as written, above 1024. */
  case ExponentOutOfBounds(value: Scientific)

  /** `withBoundedScientific'` of `FromJSON Integer` in aeson 2.2.5.1
    * ([[ExponentBounds.Within1024]]): a decimal exponent, as written, below -1024.
    */
  case ExponentBelowBound(value: Scientific)

  /** `parseIntegralFromScientific`: an `Integer` that is not whole. */
  case Floating(value: Scientific)

  /** `withObject "Rational"` of `FromJSON (Ratio a)`: neither a number nor an object. */
  case NotRatio(found: JsonKind)

  /** `.:` of the object form: the key is absent. */
  case MissingKey(key: RatioKey)

  /** A component of the object form did not decode. */
  case InComponent(key: RatioKey, cause: NumberError)

  /** The object form with denominator 0. */
  case ZeroDenominator

  /** `fromScientificBoundedRatioWord64`: a negative coefficient. */
  case Negative(value: Scientific)

  /** `fromScientificBoundedRatioWord64`: more than 19 decimal places once normalized. */
  case TooPrecise(value: Scientific)

  /** `fromScientificBoundedRatioWord64`: a decimal exponent above 19 once normalized. */
  case TooBig(value: Scientific)

  /** `fromRationalEither`: outside the type's bounds, or a component outside `Word64`. */
  case OutsideOfBounds(value: Rational)

  /** Text for logs, modelled on aeson's messages (`Data/Aeson/Types/FromJSON.hs:194-212, 537-543,
    * 799-810, 918-921, 1708-1724`, aeson 2.2.5.0; the exponent's,
    * `src/Data/Aeson/Types/FromJSON.hs:797-807`, aeson v2.2.5.1) and cardano-ledger's `failWith`
    * (`BaseTypes.hs:464-465`, cardano-ledger f649f975); the cases, not the wording, are what mirror
    * the reference.
    */
  def message: String = this match
    case TypeMismatch(found) => s"expected Number, but encountered $found"
    case UnreadNumberText(text, cause) =>
      s"defect: the number $text is not read by the aeson grammar${cause.fold("")(e => s" ($e)")}"
    case NotWord64(value) =>
      s"parsing Word64 failed, value is either floating or will cause over or underflow ${value.show}"
    case NotWord(bits, value) =>
      s"parsing Word$bits failed, value is either floating or will cause over or underflow ${value.show}"
    case NotInt64(value) =>
      s"parsing Int64 failed, value is either floating or will cause over or underflow ${value.show}"
    case NotInt(value) =>
      s"parsing Int failed, value is either floating or will cause over or underflow ${value.show}"
    case NotMachineWord(value) =>
      s"parsing Word failed, value is either floating or will cause over or underflow ${value.show}"
    case NotNatural(value) => s"parsing Natural failed, unexpected negative number ${value.show}"
    case Zero              => "Encountered zero while trying to construct a NonZero value"
    case FloorBeyondWord64(value) =>
      s"the floor of ${value.show} is not below 2^64, so not a Word64 (the reference wraps it)"
    case ExponentOutOfBounds(value) =>
      s"parsing Integer failed, found a number with exponent ${value.base10Exponent}, but it must not be greater than 1024"
    case ExponentBelowBound(value) =>
      s"parsing Integer failed, found a number with exponent ${value.base10Exponent}, but it must not be less than -1024"
    case Floating(value)     => s"parsing Integer failed, unexpected floating number ${value.show}"
    case NotRatio(found)     => s"parsing Rational failed, expected Object, but encountered $found"
    case MissingKey(key)     => s"key \"${key.key}\" not found"
    case InComponent(key, e) => s"${key.key}: ${e.message}"
    case ZeroDenominator     => "Ratio denominator was 0"
    case Negative(value)     => s"Value is negative: ${value.show}"
    case TooPrecise(value)   => s"Value is too precise: ${value.show}"
    case TooBig(value)       => s"Value is too big: ${value.show}"
    case OutsideOfBounds(r)  => s"Value is outside of bounds: ${FromJson.showRational(r)}"

/** The decimal exponent bounds of aeson's `withBoundedScientific_`, which `parseIntegral` reads
  * every `Integer` and `Natural` through, by the aeson the build links (each binary's unit ids;
  * `docs/data/reference-pins.json`). A bound is on the exponent as written, so `1.5e-1024` has
  * exponent -1025.
  */
enum ExponentBounds derives CanEqual:
  /** aeson 2.2.5.0, which cardano-node 11.1.3 links: `exp10 > 1024` is refused, and a negative
    * exponent has no bound (`src/Data/Aeson/Types/FromJSON.hs:796-805`, aeson v2.2.5.0).
    */
  case Above1024

  /** aeson 2.2.5.1, which 11.2.1 and the Leios build link: `exp10 > 1024` is refused, then
    * `exp10 < -1024` (`src/Data/Aeson/Types/FromJSON.hs:796-808`, aeson v2.2.5.1), the fix of
    * advisory HSEC-2026-0007.
    */
  case Within1024

object ExponentBounds:
  def of(build: ReferenceBuild): ExponentBounds = build match
    case ReferenceBuild.Release11_1 => Above1024
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      Within1024

/** Mirrors of the aeson `FromJSON` instances the genesis numbers are read with. A number is read
  * from its text by the aeson grammar ([[NativeJson]]), so its `Scientific` (coefficient and
  * exponent as written) is the one aeson builds.
  */
object FromJson:
  /** `FromJSON Scientific`: any JSON number. */
  def scientific(json: Json): Either[NumberError, Scientific] =
    json.asNumber.toRight(NumberError.TypeMismatch(JsonKind.of(json))).flatMap { n =>
      val text = n.toString
      NativeJson.parse(Bytes.fromArray(text.getBytes("US-ASCII"))) match
        case Right(NativeJson.Parsed(JsonValue.Number(value), _)) => Right(value)
        case Right(_) => Left(NumberError.UnreadNumberText(text, None))
        case Left(e)  => Left(NumberError.UnreadNumberText(text, Some(e)))
    }

  /** `FromJSON Word64` (`parseBoundedIntegral`, `toBoundedInteger`): a whole number in
    * `0 .. 2^64 - 1`, written in any notation (`5`, `5.0`, `0.5e1`).
    */
  def word64(json: Json): Either[NumberError, Word64] =
    scientific(json).flatMap(s =>
      s.toBoundedInteger(0, Word64.max.toBigInt)
        .toRight(NumberError.NotWord64(s))
        .map(n => Word64.fromUnsigned(n.toLong))
    )

  /** `FromJSON Word16` and `FromJSON Word32` (`parseBoundedIntegral`): as [[word64]], within
    * `0 .. 2^bits - 1`.
    */
  def word(bits: Int)(json: Json): Either[NumberError, BigInt] =
    scientific(json).flatMap(s =>
      s.toBoundedInteger(0, BigInt(2).pow(bits) - 1).toRight(NumberError.NotWord(bits, s))
    )

  /** `FromJSON Int64` (`parseBoundedIntegral`): as [[word64]], within `-2^63 .. 2^63 - 1`. */
  def int64(json: Json): Either[NumberError, Long] =
    scientific(json).flatMap(s =>
      s.toBoundedInteger(BigInt(Long.MinValue), BigInt(Long.MaxValue))
        .toRight(NumberError.NotInt64(s))
        .map(_.toLong)
    )

  /** `FromJSON Int` (`parseBoundedIntegral "Int"`, `src/Data/Aeson/Types/FromJSON.hs:1733-1734`,
    * aeson v2.2.5.0, and `:1728-1729`, aeson v2.2.5.1): as [[int64]], the machine `Int` being 64
    * bits wide. A bounded integral is read through `withScientific'`, not `withBoundedScientific_`
    * (`:210-212` in both), so its reading is the same under every build.
    */
  def int(json: Json): Either[NumberError, Long] =
    scientific(json).flatMap(s =>
      s.toBoundedInteger(BigInt(Long.MinValue), BigInt(Long.MaxValue))
        .toRight(NumberError.NotInt(s))
        .map(_.toLong)
    )

  /** `FromJSON Word` (`parseBoundedIntegral "Word"`, `src/Data/Aeson/Types/FromJSON.hs:1790-1791`,
    * aeson v2.2.5.0, and `:1785-1786`, aeson v2.2.5.1): as [[word64]], the machine `Word` being 64
    * bits wide.
    */
  def machineWord(json: Json): Either[NumberError, Word64] =
    scientific(json).flatMap(s =>
      s.toBoundedInteger(0, Word64.max.toBigInt)
        .toRight(NumberError.NotMachineWord(s))
        .map(n => Word64.fromUnsigned(n.toLong))
    )

  /** `FromJSON Natural` (`parseIntegral`, then the sign): a whole [[integer]] that is not negative.
    */
  def natural(json: Json)(using ReferenceBuild): Either[NumberError, BigInt] =
    integer(json).flatMap(n => Either.cond(n >= 0, n, NumberError.NotNatural(Scientific(n, 0))))

  /** `FromJSON (NonZero Word64)` (`BaseTypes/NonZero.hs:108-109`, cardano-ledger f649f975). */
  def nonZeroWord64(json: Json): Either[NumberError, NonZero[Word64]] =
    word64(json).flatMap(w => NonZero.from(w).left.map(_ => NumberError.Zero))

  /** `withBoundedScientific'` (`src/Data/Aeson/Types/FromJSON.hs:791-805`, aeson v2.2.5.0, and
    * `:791-808`, aeson v2.2.5.1): any JSON number whose decimal exponent, as written, is within the
    * build's [[ExponentBounds]]; the upper bound is checked first.
    */
  def boundedScientific(json: Json)(using build: ReferenceBuild): Either[NumberError, Scientific] =
    within(ExponentBounds.of(build))(json)

  /** A JSON number whose decimal exponent, as written, is within `bounds`, the upper bound first.
    */
  private def within(bounds: ExponentBounds)(json: Json): Either[NumberError, Scientific] =
    scientific(json).flatMap { s =>
      val exp10 = s.base10Exponent
      if exp10 > 1024 then Left(NumberError.ExponentOutOfBounds(s))
      else
        bounds match
          case ExponentBounds.Within1024 if exp10 < -1024 => Left(NumberError.ExponentBelowBound(s))
          case ExponentBounds.Above1024 | ExponentBounds.Within1024 => Right(s)
    }

  /** `FromJSON Integer` (`parseIntegral`, `src/Data/Aeson/Types/FromJSON.hs:194-202, 1743-1744`,
    * aeson v2.2.5.0, and `:194-202, 1738-1739`, aeson v2.2.5.1): a [[boundedScientific]] that is
    * whole. Under the 11.1 build a negative exponent has no bound, so `1` followed by 1025 zeros
    * and `e-1025` is 1; under the later builds it is refused.
    */
  def integer(json: Json)(using ReferenceBuild): Either[NumberError, BigInt] =
    boundedScientific(json).flatMap(s => s.wholeNumber.toRight(NumberError.Floating(s)))

  /** The object form of `FromJSON (Ratio Integer)` (`FromJSON.hs:1717-1724`, aeson 2.2.5.0):
    * `{"numerator": n, "denominator": d}`, reduced, with the sign on the numerator.
    */
  def rational(obj: CirceObject)(using ReferenceBuild): Either[NumberError, Rational] =
    def component(key: RatioKey) =
      obj(key.key)
        .toRight(NumberError.MissingKey(key))
        .flatMap(integer(_).left.map(NumberError.InComponent(key, _)))
    for
      n <- component(RatioKey.Numerator)
      d <- component(RatioKey.Denominator)
      r <- Either.cond(d != 0, Rational(n, d), NumberError.ZeroDenominator)
    yield r

  /** `FromJSON (Ratio Integer)`, a `Rational` (`src/Data/Aeson/Types/FromJSON.hs:1708-1724`, aeson
    * v2.2.5.0, and `:1710-1719`, aeson v2.2.5.1):
    *
    *   - a JSON number is its exact value (`realToFrac`) when its decimal exponent, as written, is
    *     within -1024 .. 1024. Both bounds hold under every build: aeson 2.2.5.0 checks them in the
    *     instance (`:1709-1712`), 2.2.5.1 through `withBoundedScientific` (`:1711`, `:796-808`), so
    *     only the refusal's wording differs;
    *   - an object is [[rational]], whose components are `Integer` s and take the build's bounds;
    *   - any other value is refused by `withObject "Rational"` (`:719-721`, aeson v2.2.5.0).
    */
  def ratio(json: Json)(using ReferenceBuild): Either[NumberError, Rational] =
    json.asObject match
      case Some(obj)             => rational(obj)
      case None if json.isNumber => within(ExponentBounds.Within1024)(json).map(exactly)
      case None                  => Left(NumberError.NotRatio(JsonKind.of(json)))

  /** The exact value of a [[Scientific]] whose exponent is within -1024 .. 1024. */
  private def exactly(s: Scientific): Rational =
    if s.base10Exponent >= 0 then Rational(s.coefficient * BigInt(10).pow(s.base10Exponent.toInt))
    else Rational(s.coefficient, BigInt(10).pow((-s.base10Exponent).toInt))

  /** `show` of a `Rational` (`GHC.Real`): `n % d`, a negative numerator in parentheses. */
  def showRational(r: Rational): String =
    val n = if r.numerator < 0 then s"(${r.numerator})" else r.numerator.toString
    s"$n % ${r.denominator}"
