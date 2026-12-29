// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.{Apply, Order}
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.HaskellShow
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonText, JsonValue, Scientific}

/** An element of aeson 2.2.5.1's `JSONPath` (`Data/Aeson/Types/Internal.hs:96-99`, aeson 2.2.5.1).
  */
enum PathElement:
  case Key(key: JsonKey)
  case Index(index: Int)

object PathElement:
  /** `formatPath` (`Data/Aeson/Types/Internal.hs:602-630`, aeson 2.2.5.1): `$`, then `.key` for a
    * key that is a letter followed by letters and digits (Haskell's `isAlpha` and `isAlphaNum`, by
    * Unicode general category), `['key']` with `'` and `\` escaped for any other, and `[i]` for an
    * index.
    */
  def format(path: List[PathElement]): String =
    def alpha(c: Int): Boolean = Character.getType(c) match
      case Character.UPPERCASE_LETTER | Character.LOWERCASE_LETTER | Character.TITLECASE_LETTER |
          Character.MODIFIER_LETTER | Character.OTHER_LETTER =>
        true
      case _ => false
    def alphaNum(c: Int): Boolean = alpha(c) || (Character.getType(c) match
      case Character.DECIMAL_DIGIT_NUMBER | Character.LETTER_NUMBER | Character.OTHER_NUMBER => true
      case _ => false)
    def key(k: JsonKey): String =
      val text: String = k.text.asString
      val points = text.codePoints.toArray.toList
      points match
        case first :: rest if alpha(first) && rest.forall(alphaNum) => s".$text"
        case _ =>
          s"['${text.flatMap { case '\'' => "\\'"; case '\\' => "\\\\"; case c => c.toString }}']"
    "$" + path.map {
      case Key(k)   => key(k)
      case Index(i) => s"[$i]"
    }.mkString

/** The JSON types aeson's `typeMismatch` names (`Data/Aeson/Types/FromJSON.hs:537-563`, aeson
  * 2.2.5.1): what was expected, and `typeOf` of what was found. `Bool` is the word of aeson's
  * `FromJSON Bool` (`:1655-1657`), which calls `typeMismatch "Bool"`; `typeOf` says `Boolean`.
  */
enum JsonType:
  case Object, Array, String, Number, Bool, Boolean, Null

object JsonType:
  def of(value: JsonValue): JsonType = value match
    case JsonValue.Object(_) => Object
    case JsonValue.Array(_)  => Array
    case JsonValue.String(_) => String
    case JsonValue.Number(_) => Number
    case JsonValue.Bool(_)   => Boolean
    case JsonValue.Null      => Null

/** A number in autodocodec's `checkBounds` message, shown as the reference shows it: an `Integer`
  * of `IntegerCodec`, or the `Scientific` of its safety bounds
  * (`Autodocodec/Aeson/Decode.hs:84-104`, autodocodec 0.6.0.0).
  */
enum Shown:
  case Whole(value: BigInt)
  case Decimal(value: Scientific)

  def show: String = this match
    case Whole(v)   => v.toString
    case Decimal(v) => v.toString

/** Why one parse failed: the message aeson's `fail` was given, as a value. Every text is the
  * reference's: aeson 2.2.5.1 for the type mismatches and missing keys, autodocodec 0.6.0.0
  * (`Autodocodec/Aeson/Decode.hs`, `Autodocodec/Codec.hs:316-360`) for its own, and cardano-config
  * 2.2.3.0 for its validations ([[ConfigRule]]).
  */
enum Reason:
  /** `typeMismatch`, after `prependContext` of a named `with*` (`FromJSON.hs:537-543, 709-760`,
    * aeson 2.2.5.1).
    */
  case Mismatch(context: Option[String], expected: JsonType, found: JsonType)

  /** `.:` of a missing key (`explicitParseField`, `FromJSON.hs`): `key "K" not found`. */
  case KeyNotFound(key: JsonKey)

  /** `IntegerCodec` of a number with a fraction (`Decode.hs:93-95`, autodocodec 0.6.0.0). */
  case NotInteger(value: Scientific)

  /** `checkBounds` (`Codec.hs:348-353`, autodocodec 0.6.0.0). */
  case BelowLower(value: Shown, bound: Shown)
  case AboveUpper(value: Shown, bound: Shown)

  /** `EqCodec` of a text (`Decode.hs:133-137`, autodocodec 0.6.0.0): `Expected "a" but got "b"`. */
  case NotExpected(expected: JsonText, actual: JsonText)

  /** A `DisjointUnion` whose branches both failed, or both succeeded (`Decode.hs:150-162`,
    * autodocodec 0.6.0.0).
    */
  case BothBranchesFailed(left: Failure, right: Failure)
  case BothBranchesSucceeded

  /** A `PossiblyJointUnion` whose second branch failed after the first (`Decode.hs:146-149`,
    * autodocodec 0.6.0.0).
    */
  case AfterPreviousBranch(previous: Failure, reason: Reason)

  /** A validation of cardano-config's, in a `bimapCodec` (`Decode.hs:138-142`, autodocodec
    * 0.6.0.0).
    */
  case Rule(rule: ConfigRule)

  /** Whether the message holds a line break: only a union's, which lists its branches. Every other
    * message is one line, a text shown as Haskell shows it escaping its line breaks.
    */
  def spansLines: Boolean = this match
    case BothBranchesFailed(_, _) | AfterPreviousBranch(_, _) => true
    case Mismatch(_, _, _) | KeyNotFound(_) | NotInteger(_) | BelowLower(_, _) | AboveUpper(_, _) |
        NotExpected(_, _) | BothBranchesSucceeded | Rule(_) =>
      false

  def message: String = this match
    case Mismatch(context, expected, found) =>
      context.fold("")(name =>
        s"parsing $name failed, "
      ) + s"expected $expected, but encountered $found"
    case KeyNotFound(key)  => s"key ${HaskellShow.text(key.text.asString)} not found"
    case NotInteger(value) => s"Number was not integer: $value"
    case BelowLower(value, bound) =>
      s"Number ${value.show} is smaller than the lower bound ${bound.show}"
    case AboveUpper(value, bound) =>
      s"Number ${value.show} is bigger than the upper bound ${bound.show}"
    case NotExpected(expected, got) =>
      s"Expected ${HaskellShow.text(expected.asString)} but got ${HaskellShow.text(got.asString)}"
    case BothBranchesFailed(left, right) =>
      List(
        "Both branches of a disjoint union failed: ",
        s"Left:   ${left.formatted}",
        s"Right:  ${right.formatted}"
      ).map(_ + "\n").mkString
    case BothBranchesSucceeded => "Both branches of a disjoint union succeeded."
    case AfterPreviousBranch(previous, reason) =>
      s"  Previous branch failure: ${previous.formatted}\n${reason.message}"
    case Rule(rule) => rule.message

/** A failed parse: aeson's path to the value and its message. */
final case class Failure(path: List[PathElement], reason: Reason):
  def at(element: PathElement): Failure = copy(path = element :: path)

  /** aeson's `formatError` (`Data/Aeson/Types/Internal.hs:597-598`, aeson 2.2.5.1). */
  def formatted: String = s"Error in ${PathElement.format(path)}: ${reason.message}"

  /** `parseJSONContextVia` (`Decode.hs:55-58`, autodocodec 0.6.0.0): a message of more than one
    * line starts on a line of its own. This is the failure of a codec run as a `FromJSON` instance,
    * a section's.
    */
  def instanceMessage: String =
    if reason.spansLines then "\n" + reason.message else reason.message

/** Integer bounds of autodocodec's `IntegerCodec` (`Codec.hs:328-345`, autodocodec 0.6.0.0),
  * inclusive.
  */
final case class Bounds(lower: Option[BigInt], upper: Option[BigInt])

object Bounds:
  /** `boundedIntegralBounds` of an unsigned type of `bits` bits. */
  def unsigned(bits: Int): Bounds = Bounds(Some(BigInt(0)), Some(BigInt(2).pow(bits) - 1))

/** Which way an `EitherCodec` tries its branches (`Autodocodec/Codec.hs`, `Union`). */
enum Union:
  case PossiblyJoint, Disjoint

/** autodocodec 0.6.0.0's value codecs, for decoding: a port of `Codec` 's value constructors that
  * cardano-config 2.2.3.0 builds its sections from, each decoded as `parseJSONContextVia` 's `go`
  * does (`Autodocodec/Aeson/Decode.hs:59-180`). The recursion follows the codec, which this file
  * builds, never the depth of the document: a codec decodes a value of the depth the codec has.
  */
sealed trait Codec[A]:
  def decode(value: JsonValue): Either[Failure, A]

  def map[B](f: A => B): Codec[B] = Codec.Mapped(this, f)

  def emap[B](f: A => Either[ConfigRule, B]): Codec[B] = Codec.Validated(this, f)

object Codec:
  private def fail(reason: Reason): Failure = Failure(Nil, reason)

  /** `BoolCodec Nothing`: aeson's `FromJSON Bool`. */
  case object Bool extends Codec[Boolean]:
    def decode(value: JsonValue): Either[Failure, Boolean] = value match
      case JsonValue.Bool(b) => Right(b)
      case other             => Left(fail(Reason.Mismatch(None, JsonType.Bool, JsonType.of(other))))

  /** `StringCodec Nothing emptyStringBounds`: aeson's `FromJSON Text`, `withText "Text"`. */
  case object Text extends Codec[JsonText]:
    def decode(value: JsonValue): Either[Failure, JsonText] = value match
      case JsonValue.String(t) => Right(t)
      case other => Left(fail(Reason.Mismatch(Some("Text"), JsonType.String, JsonType.of(other))))

  /** `NumberCodec Nothing emptyBounds`: aeson's `FromJSON Scientific`. */
  case object Number extends Codec[Scientific]:
    def decode(value: JsonValue): Either[Failure, Scientific] = value match
      case JsonValue.Number(n) => Right(n)
      case other =>
        Left(fail(Reason.Mismatch(Some("Scientific"), JsonType.Number, JsonType.of(other))))

  /** `scientificWithBoundsCodec` with a lower bound of 0: a number, then `checkBounds`. */
  case object NonNegativeNumber extends Codec[Scientific]:
    private val zero = Scientific(0, 0)
    def decode(value: JsonValue): Either[Failure, Scientific] =
      Number
        .decode(value)
        .flatMap(n =>
          Either.cond(
            Order[Scientific].gteqv(n, zero),
            n,
            fail(Reason.BelowLower(Shown.Decimal(n), Shown.Decimal(zero)))
          )
        )

  /** The safety bounds of `IntegerCodec`: `±1e1024` (`Decode.hs:85-90`, autodocodec 0.6.0.0). */
  private val SafetyLower = Scientific(-1, 1024)
  private val SafetyUpper = Scientific(1, 1024)

  /** `IntegerCodec Nothing bounds` (`Decode.hs:81-105`, autodocodec 0.6.0.0): a number within the
    * safety bounds, whole, then within `bounds`.
    */
  final case class Integer(bounds: Bounds) extends Codec[BigInt]:
    def decode(value: JsonValue): Either[Failure, BigInt] =
      for
        n <- Number.decode(value)
        _ <- Either.cond(
          Order[Scientific].gteqv(n, SafetyLower),
          (),
          fail(Reason.BelowLower(Shown.Decimal(n), Shown.Decimal(SafetyLower)))
        )
        _ <- Either.cond(
          Order[Scientific].lteqv(n, SafetyUpper),
          (),
          fail(Reason.AboveUpper(Shown.Decimal(n), Shown.Decimal(SafetyUpper)))
        )
        i <- n.wholeNumber.toRight(fail(Reason.NotInteger(n)))
        _ <- bounds.lower
          .filter(i < _)
          .map(lo => fail(Reason.BelowLower(Shown.Whole(i), Shown.Whole(lo))))
          .toLeft(())
        _ <- bounds.upper
          .filter(i > _)
          .map(hi => fail(Reason.AboveUpper(Shown.Whole(i), Shown.Whole(hi))))
          .toLeft(())
      yield i

  /** `ArrayOfCodec Nothing`: aeson's `FromJSON (Vector a)`, `withArray "Vector"`, each item at its
    * index.
    */
  final case class ArrayOf[A](item: Codec[A]) extends Codec[Vector[A]]:
    def decode(value: JsonValue): Either[Failure, Vector[A]] = value match
      case JsonValue.Array(items) =>
        items.zipWithIndex.traverse((v, i) => item.decode(v).leftMap(_.at(PathElement.Index(i))))
      case other => Left(fail(Reason.Mismatch(Some("Vector"), JsonType.Array, JsonType.of(other))))

  /** `MapCodec valueCodec`: aeson's `FromJSON (Map Text Value)`, whose `Text` keys are
    * `FromJSONKeyCoerce`, so `withObject "Map ~Text"` (aeson 2.2.5.1
    * `src/Data/Aeson/Types/FromJSON.hs:2015`).
    */
  case object ObjectOfValues extends Codec[JsonObject]:
    def decode(value: JsonValue): Either[Failure, JsonObject] = value match
      case JsonValue.Object(fields) => Right(fields)
      case other =>
        Left(fail(Reason.Mismatch(Some("Map ~Text"), JsonType.Object, JsonType.of(other))))

  /** `object name`: `ObjectOfCodec (Just name)`, `withObject name`. */
  final case class Object[A](name: String, fields: ObjectCodec[A]) extends Codec[A]:
    def decode(value: JsonValue): Either[Failure, A] = value match
      case JsonValue.Object(o) => fields.decode(o)
      case other => Left(fail(Reason.Mismatch(Some(name), JsonType.Object, JsonType.of(other))))

  /** `literalTextCodec`: `EqCodec text textCodec`. */
  final case class Literal(expected: JsonText) extends Codec[JsonText]:
    def decode(value: JsonValue): Either[Failure, JsonText] =
      Text
        .decode(value)
        .flatMap(actual =>
          Either.cond(actual == expected, actual, fail(Reason.NotExpected(expected, actual)))
        )

  /** `dimapCodec`: the decoded value mapped; it cannot fail. */
  final case class Mapped[A, B](inner: Codec[A], f: A => B) extends Codec[B]:
    def decode(value: JsonValue): Either[Failure, B] = inner.decode(value).map(f)

  /** `bimapCodec`: the decoded value validated (`Decode.hs:138-142`, autodocodec 0.6.0.0). */
  final case class Validated[A, B](inner: Codec[A], f: A => Either[ConfigRule, B]) extends Codec[B]:
    def decode(value: JsonValue): Either[Failure, B] =
      inner.decode(value).flatMap(a => f(a).leftMap(rule => fail(Reason.Rule(rule))))

  /** `EitherCodec` (`Decode.hs:143-162`, autodocodec 0.6.0.0). A possibly joint union tries the
    * left branch on its own and, when it fails, the right, whose failure is prefixed with the
    * left's; a disjoint one tries both and takes the one that succeeded.
    */
  final case class Choice[A, B](union: Union, left: Codec[A], right: Codec[B])
      extends Codec[Either[A, B]]:
    def decode(value: JsonValue): Either[Failure, Either[A, B]] = union match
      case Union.PossiblyJoint =>
        left.decode(value) match
          case Right(l) => Right(Left(l))
          case Left(previous) =>
            right
              .decode(value)
              .bimap(f => f.copy(reason = Reason.AfterPreviousBranch(previous, f.reason)), Right(_))
      case Union.Disjoint =>
        (left.decode(value), right.decode(value)) match
          case (Right(l), Left(_))  => Right(Left(l))
          case (Left(_), Right(r))  => Right(Right(r))
          case (Right(_), Right(_)) => Left(fail(Reason.BothBranchesSucceeded))
          case (Left(l), Left(r))   => Left(fail(Reason.BothBranchesFailed(l, r)))

  /** `matchChoiceCodec`: a possibly joint union of two codecs of one type. */
  def matchChoice[A](first: Codec[A], second: Codec[A]): Codec[A] =
    Choice(Union.PossiblyJoint, first, second).map(_.merge)

  /** `literalTextValueCodec value text`. */
  def literalValue[A](value: A, text: String): Codec[A] =
    Literal(JsonText.pack(text)).map(_ => value)

  /** `stringConstCodec`, through `enumCodec` (`Codec.hs:1935-1998`, autodocodec 0.6.0.0): the first
    * constant against a disjoint union of the rest, nested to the right.
    */
  def stringConst[A](first: (A, String), rest: (A, String)*): Codec[A] =
    rest.toList match
      case Nil => literalValue(first._1, first._2)
      case next :: more =>
        Choice(Union.Disjoint, literalValue(first._1, first._2), stringConst(next, more*))
          .map(_.merge)

  /** `boundedIntegralCodec` of an unsigned type of `bits` bits. */
  def unsigned(bits: Int): Codec[BigInt] = Integer(Bounds.unsigned(bits))

/** autodocodec 0.6.0.0's object codecs, for decoding: `RequiredKeyCodec`, `OptionalKeyCodec`,
  * `OptionalKeyWithDefaultCodec`, `PureCodec` and `ApCodec` (`Decode.hs:166-180`), the fields of an
  * object decoded left to right, the first failure ending the parse as aeson's `Parser` does.
  */
sealed trait ObjectCodec[A]:
  def decode(fields: JsonObject): Either[Failure, A]

  def emap[B](f: A => Either[ConfigRule, B]): ObjectCodec[B] = ObjectCodec.Validated(this, f)

object ObjectCodec:
  /** `requiredFieldWith key codec`: `.:`, then the value at its key. */
  final case class Required[A](key: JsonKey, codec: Codec[A]) extends ObjectCodec[A]:
    def decode(fields: JsonObject): Either[Failure, A] =
      fields.get(key) match
        case None    => Left(Failure(Nil, Reason.KeyNotFound(key)))
        case Some(v) => codec.decode(v).leftMap(_.at(PathElement.Key(key)))

  /** `optionalFieldWith key codec`: absent is `None`; present, `null` included, is decoded. */
  final case class Optional[A](key: JsonKey, codec: Codec[A]) extends ObjectCodec[Option[A]]:
    def decode(fields: JsonObject): Either[Failure, Option[A]] =
      fields.get(key).traverse(v => codec.decode(v).leftMap(_.at(PathElement.Key(key))))

  /** `optionalFieldWithDefaultWith key codec default`. */
  final case class OptionalWithDefault[A](key: JsonKey, codec: Codec[A], default: A)
      extends ObjectCodec[A]:
    def decode(fields: JsonObject): Either[Failure, A] =
      Optional(key, codec).decode(fields).map(_.getOrElse(default))

  final case class Pure[A](value: A) extends ObjectCodec[A]:
    def decode(fields: JsonObject): Either[Failure, A] = Right(value)

  final case class Ap[A, B](function: ObjectCodec[A => B], argument: ObjectCodec[A])
      extends ObjectCodec[B]:
    def decode(fields: JsonObject): Either[Failure, B] =
      function.decode(fields).flatMap(f => argument.decode(fields).map(f))

  /** `bimapCodec` over an object codec: the fields validated together. */
  final case class Validated[A, B](inner: ObjectCodec[A], f: A => Either[ConfigRule, B])
      extends ObjectCodec[B]:
    def decode(fields: JsonObject): Either[Failure, B] =
      inner.decode(fields).flatMap(a => f(a).leftMap(rule => Failure(Nil, Reason.Rule(rule))))

  def required[A](key: String, codec: Codec[A]): ObjectCodec[A] =
    Required(JsonKey.fromString(key), codec)

  def optional[A](key: String, codec: Codec[A]): ObjectCodec[Option[A]] =
    Optional(JsonKey.fromString(key), codec)

  def optionalWithDefault[A](key: String, codec: Codec[A], default: A): ObjectCodec[A] =
    OptionalWithDefault(JsonKey.fromString(key), codec, default)

  /** `<$>` and `<*>`: the object codecs are an applicative, sequenced left to right. */
  given Apply[ObjectCodec] with
    def map[A, B](fa: ObjectCodec[A])(f: A => B): ObjectCodec[B] = Ap(Pure(f), fa)
    def ap[A, B](ff: ObjectCodec[A => B])(fa: ObjectCodec[A]): ObjectCodec[B] = Ap(ff, fa)
