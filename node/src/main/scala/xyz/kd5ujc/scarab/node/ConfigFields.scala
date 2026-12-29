// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import io.circe.{Decoder, Json, JsonObject}
import xyz.kd5ujc.scarab.codec.{HaskellShow, WordedError}
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.{FromJson, JsonKind, JsonPreview, JsonValue, NumberError}
import xyz.kd5ujc.scarab.ledger.state.{NonZero, Word64}
import xyz.kd5ujc.scarab.network.DiffTime
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Primitive instances used by the configuration reader (aeson 2.2.5.0,
  * `src/Data/Aeson/Types/FromJSON.hs:187-212, 1688-1689, 1733-1744, 1814-1815`); optional fields
  * treat missing keys and null as absent (`:858-859, 922-925, 1616-1618`).
  *
  * @tparam K
  *   the keys it may read: the configuration's own ([[NodeConfig.TopLevelKey]]), so that a read of
  *   a key the parser does not declare does not compile, or any (`String`) for a nested object.
  */
private[node] final class ConfigFields[K <: String] private (val name: String, fields: JsonObject):
  def value(key: K): Option[Json] = fields(key).filterNot(_.isNull)

  def optional[A: Decoder](key: K): Either[ConfigError, Option[A]] =
    value(key).traverse(_.as[A].leftMap(e => ConfigError(ConfigProblem.JsonField(name, key, e))))

  def required[A: Decoder](key: K): Either[ConfigError, A] =
    optional[A](key).flatMap(_.toRight(ConfigError(ConfigProblem.MissingField(name, key))))

  /** `FromJSON GenesisFile` (cardano-node d9ee5c7a
    * `cardano-node/src/Cardano/Node/Types.hs:103-106`) of a field read by `.:`, whose null is a
    * value of another type, where it is `required`, and by `.:?`, whose null is an absent field,
    * where it is not. An absent field is none in both.
    */
  def genesisFile(key: K, required: Boolean): Either[ConfigError, Option[String]] =
    fields(key)
      .filter(json => required || !json.isNull)
      .traverse(json =>
        json.asString.toRight(ConfigFields.error(ConfigFieldError.NotGenesisFile(name, key, json)))
      )

  /** `FromJSON CheckpointsFile` (cardano-node d9ee5c7a
    * `cardano-node/src/Cardano/Node/Types.hs:113-116`) of a field read by `.:?`, whose null is an
    * absent field.
    */
  def checkpointsFile(key: K): Either[ConfigError, Option[String]] =
    value(key).traverse(json =>
      json.asString.toRight(
        ConfigFields.error(ConfigFieldError.NotCheckpointsFile(name, key, json))
      )
    )

  /** `FromJSON NodeDiffusionMode` (cardano-node d9ee5c7a
    * `cardano-node/src/Cardano/Node/Types.hs:158-166`): why a value is refused.
    */
  def diffusionMode(key: K): Either[ConfigError, Unit] =
    value(key).traverse_(json =>
      json.asString match
        case Some("InitiatorOnly" | "InitiatorAndResponder") => Right(())
        case Some(_) => Left(ConfigFields.error(ConfigFieldError.UnknownDiffusionMode(name, key)))
        case None    => Left(ConfigFields.error(ConfigFieldError.DiffusionModeNotText(name, key)))
    )

  /** `FromJSON Protocol` (cardano-node d9ee5c7a
    * `cardano-node/src/Cardano/Node/Protocol/Types.hs:38-42`): why a value is refused.
    */
  def protocol(key: K): Either[ConfigError, Unit] =
    value(key).traverse_(json =>
      json.asString match
        case Some("Cardano") => Right(())
        case Some(other) =>
          Left(ConfigFields.error(ConfigFieldError.UnknownProtocol(name, key, other)))
        case None =>
          Left(ConfigFields.error(ConfigFieldError.ProtocolNotText(name, key, JsonKind.of(json))))
    )

  def obj(key: K): Either[ConfigError, Option[ConfigFields[String]]] =
    value(key).traverse(ConfigFields.read(s"$name.$key", _))

  private def number[A](key: K)(read: Json => Either[NumberError, A]) =
    value(key).traverse(j =>
      read(j).leftMap(e => ConfigFields.error(ConfigFieldError.Number(name, key, e)))
    )

  def word64(key: K): Either[ConfigError, Option[Word64]] = number(key)(FromJson.word64)

  def nonZeroWord64(key: K): Either[ConfigError, Option[NonZero[Word64]]] =
    number(key)(FromJson.nonZeroWord64)

  /** `FromJSON Integer`, whose exponent bounds are those of the aeson `build` links
    * ([[FromJson.integer]]; aeson v2.2.5.1, `src/Data/Aeson/Types/FromJSON.hs:796-808`, for 11.2
    * and Leios).
    */
  def integer(key: K)(using ReferenceBuild): Either[ConfigError, Option[BigInt]] =
    number(key)(FromJson.integer)

  /** `FromJSON DiffTime` ([[NodeConfig.diffTime]]): seconds within the exponent bounds of the aeson
    * the build links (aeson v2.2.5.1, `src/Data/Aeson/Types/FromJSON.hs:796-808, 2247-2248`, for
    * 11.2 and Leios), floored to a picosecond.
    */
  def diffTime(key: K)(using ReferenceBuild): Either[ConfigError, Option[DiffTime]] =
    number(key)(NodeConfig.diffTime)

  /** [[diffTime]] of a field that must be there (`.:`), whose null is a value of another type, not
    * an absent field.
    */
  def requiredDiffTime(key: K)(using ReferenceBuild): Either[ConfigError, DiffTime] =
    fields(key)
      .toRight(ConfigError(ConfigProblem.MissingField(name, key)))
      .flatMap(
        NodeConfig
          .diffTime(_)
          .leftMap(e => ConfigFields.error(ConfigFieldError.Number(name, key, e)))
      )

  /** `FromJSON Int` ([[FromJson.int]]): the reference's `Int` is 64 bits wide, independently of
    * Scala's.
    */
  def int(key: K): Either[ConfigError, Option[Long]] = number(key)(FromJson.int)

  /** `FromJSON Word8`, `Word16` and `Word32` ([[FromJson.word]]): a whole number in
    * `0 .. 2^bits - 1`.
    */
  def word(bits: Int)(key: K): Either[ConfigError, Option[BigInt]] =
    number(key)(FromJson.word(bits))

  /** `FromJSON Word` ([[FromJson.machineWord]]): the reference's `Word` is 64 bits wide. */
  def machineWord(key: K): Either[ConfigError, Option[Word64]] = number(key)(FromJson.machineWord)

  /** `.:?` of a `Double`: null is absent before `parseRealFloat` sees it (aeson 2.2.5.0
    * `Data/Aeson/Types/FromJSON.hs:858-859, 922-925, 1616-1618`), so its `Null` clause (`:189`) is
    * never reached; a number is `toRealFloat`, the strings `"+inf"` and `"-inf"` are infinities,
    * and anything else, numeric strings included, is refused (`:187-192`). cardano-node 11.1.3
    * reads the file with yaml 0.11.11.2 (`decodeFileThrow`, `POM.hs:1017`), which keeps a quoted
    * scalar a string and reads a plain one with attoparsec 0.14.4's `scientific`
    * (`Data/Yaml/Internal.hs:235-259`), wrapping the exponent in a machine Int as [[FromJson]]
    * does. `toRealFloat` (scientific 0.3.8.1 `Data/Scientific.hs:720-762`, through `fromRational`,
    * base 4.18.3.0 `GHC/Float.hs:577-591, 1218-1281`) and `toDouble` both round to nearest, ties to
    * even, overflowing to an infinity and underflowing to a signed zero.
    */
  def realFloat(key: K): Either[ConfigError, Option[Double]] =
    value(key).traverse {
      case j if j.asString.contains("+inf") => Right(Double.PositiveInfinity)
      case j if j.asString.contains("-inf") => Right(Double.NegativeInfinity)
      case j if j.isNumber =>
        FromJson
          .scientific(j)
          .leftMap(e => ConfigFields.error(ConfigFieldError.Number(name, key, e)))
          .map(s => s"${s.coefficient}e${s.base10Exponent}".toDouble)
      case j => Left(ConfigFields.error(ConfigFieldError.NotDouble(name, key, JsonKind.of(j))))
    }

private[node] object ConfigFields:
  /** A nested object, whose keys are its own. */
  def read(name: String, json: Json): Either[ConfigError, ConfigFields[String]] = keyed(name, json)

  /** An object read only by the keys `K`. */
  def keyed[K <: String](name: String, json: Json): Either[ConfigError, ConfigFields[K]] =
    json.asObject
      .map(new ConfigFields[K](name, _))
      .toRight(ConfigError(ConfigProblem.ExpectedObject(name, json)))

  def error(cause: ConfigFieldError): ConfigError = ConfigError(ConfigProblem.Ancillary(cause))

private[node] enum ConfigFieldError extends WordedError:
  case Number(context: String, field: String, cause: NumberError)
  case NotDouble(context: String, field: String, found: JsonKind)

  /** A key of the node's own, not the reference's, read as an `Int` of the reference, 64 bits wide,
    * whose value is outside the 32-bit range the node holds it in.
    */
  case AboveIntRange(context: String, field: String, value: Long)
  case SnapshotDelayRange(minimum: BigInt, maximum: BigInt)
  case AnnouncementAges(context: String, cause: LeiosAnnouncementAgeLimits.Invalid)
  case LogicVersion(context: String, cause: LogicVersionError)
  case CoreAffinity(context: String, field: String, cause: CoreAffinityError)

  /** The name of a genesis file that is no text, in the words of `FromJSON GenesisFile`
    * ([[ConfigFields.genesisFile]]).
    */
  case NotGenesisFile(context: String, field: String, found: Json)

  /** The name of the checkpoints file that is no text ([[ConfigFields.checkpointsFile]]). */
  case NotCheckpointsFile(context: String, field: String, found: Json)

  /** A text that names no diffusion mode, and a value of another type
    * ([[ConfigFields.diffusionMode]]).
    */
  case UnknownDiffusionMode(context: String, field: String)
  case DiffusionModeNotText(context: String, field: String)

  /** A text that names no protocol, and `withText` of another type ([[ConfigFields.protocol]]). */
  case UnknownProtocol(context: String, field: String, value: String)
  case ProtocolNotText(context: String, field: String, found: JsonKind)

  def message: String = this match
    case Number(context, field, cause) => s"$context.$field: ${cause.message}"
    case NotDouble(context, field, found) =>
      s"$context.$field: expected a number or +/-inf, found $found"
    case AboveIntRange(context, field, value) =>
      s"$context.$field: $value is outside -2147483648 .. 2147483647"
    case SnapshotDelayRange(minimum, maximum) =>
      s"LedgerDB: MinDelay $minimum exceeds MaxDelay $maximum"
    case AnnouncementAges(context, cause) => s"$context: ${cause.message}"
    case LogicVersion(context, cause)     => s"$context.TxSubmissionLogicVersion: ${cause.message}"
    case CoreAffinity(context, field, cause) => s"$context.$field: ${cause.message}"
    case NotGenesisFile(context, field, found) =>
      s"$context.$field: Parsing of GenesisFile failed due to type mismatch. Encountered: ${shown(found)}"
    case NotCheckpointsFile(context, field, found) =>
      s"$context.$field: Parsing of CheckpointsFile failed due to type mismatch. Encountered: ${shown(found)}"
    case UnknownDiffusionMode(context, field) =>
      s"$context.$field: Parsing NodeDiffusionMode failed: can be either 'InitiatorOnly' or 'InitiatorAndResponder'"
    case DiffusionModeNotText(context, field) =>
      s"$context.$field: Parsing NodeDiffusionMode failed"
    case UnknownProtocol(context, field, value) =>
      s"$context.$field: Parsing of Protocol failed. ${HaskellShow.text(value)} is not a valid protocol"
    case ProtocolNotText(context, field, found) =>
      s"$context.$field: parsing Protocol failed, expected String, but encountered $found"

  // `show` of the value; a list or an object is previewed, since it may be of any size
  private def shown(found: Json): String =
    val scalar: Option[JsonValue] =
      if found.isNull then Some(JsonValue.Null)
      else
        found.asBoolean
          .map(JsonValue.Bool(_))
          .orElse(FromJson.scientific(found).toOption.map(JsonValue.Number(_)))
    scalar.fold(JsonPreview.of(found))(_.show)
