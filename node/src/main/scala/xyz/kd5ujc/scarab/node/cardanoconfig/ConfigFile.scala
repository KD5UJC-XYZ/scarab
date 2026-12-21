// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.data.NonEmptyList
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonValue, Scientific}

/** The first steps of cardano-config 2.2.3.0 `parseConfigurationFiles`
  * (`src/Cardano/Configuration/File.hs:222-233`) on a decoded document, before any section is read:
  * the declared format version, `migrate`, the split of the envelope and the warnings.
  */
object ConfigFile:
  /** A document split at its envelope (`splitEnvelope`, `Merge.hs:215-236` at 6ab54503). */
  final case class Envelope(version: Long, minNodeVersion: Option[String], configuration: JsonValue)

  /** Why a `Version` is refused (`declaredFormatVersion`, `Merge.hs:250-260` at 6ab54503). */
  enum VersionFault:
    case NotPositive(version: Long)
    case NotWhole(version: Scientific)
    case NotNumber

    def message: String = this match
      case NotPositive(v) => s"expected a positive integer, got $v"
      case NotWhole(n)    => s"expected an integer, got $n"
      case NotNumber      => "expected an integer"

  /** A `ConfigurationParsingError` (`File/Error.hs:12-31` at 6ab54503) of these steps. `file` is
    * the configuration file as it was named, for the message only.
    */
  enum ConfigFileError extends WordedError:
    case InvalidVersion(fault: VersionFault)
    case UnsupportedVersion(file: Option[String], declared: Long)
    case NotInOneFile(file: Option[String], cause: Migrate.MigrationError)
    case NotAnObject
    case InvalidMinNodeVersion

    /** The error's `Show` (`File/Error.hs:35-43` at 6ab54503), with aeson's `formatError` of its
      * path. No error here names a section.
      */
    def message: String =
      val (file, path, text) = this match
        case InvalidVersion(fault) => (None, "$.Version", s"invalid Version: ${fault.message}")
        case UnsupportedVersion(file, declared) =>
          (
            file,
            "$.Version",
            s"unsupported configuration version: $declared. This cardano-config writes version " +
              s"${Migrate.CurrentFormatVersion}, so upgrade cardano-config to read it."
          )
        case NotInOneFile(file, cause) => (file, "$", cause.message)
        case NotAnObject => (None, "$", "expected the configuration to be a JSON/YAML object")
        case InvalidMinNodeVersion =>
          (None, "$.MinNodeVersion", "invalid MinNodeVersion: expected a string")
      "Error parsing the cardano-node configuration" +
        file.fold(" in the main configuration file")(f => s" in $f") +
        s":\n  Error in $path: $text"

  /** `declaredFormatVersion` (`Merge.hs:250-260` at 6ab54503): an absent `Version` is the legacy 1,
    * a present one an integer of at least 1 that fits a machine `Int`; a document that is not an
    * object is 1.
    */
  def declaredFormatVersion(value: JsonValue): Either[ConfigFileError, Long] = value match
    case JsonValue.Object(top) =>
      top.get(Migrate.VersionKey) match
        case None => Right(1L)
        case Some(JsonValue.Number(n)) =>
          n.toBoundedInteger(BigInt(Long.MinValue), BigInt(Long.MaxValue)) match
            case Some(v) if v >= 1 => Right(v.toLong)
            case Some(v) => Left(ConfigFileError.InvalidVersion(VersionFault.NotPositive(v.toLong)))
            case None    => Left(ConfigFileError.InvalidVersion(VersionFault.NotWhole(n)))
        case Some(_) => Left(ConfigFileError.InvalidVersion(VersionFault.NotNumber))
    case _ => Right(1L)

  /** `migrateConfiguration` (`File.hs:238-290` at 6ab54503): a version past the current one is
    * refused before migrating; an older one is reported alone, and a current one only when
    * migrating changed it.
    */
  def migrateConfiguration(
      file: Option[String],
      raw: JsonValue
  ): Either[ConfigFileError, (JsonValue, Vector[ConfigWarning])] =
    for
      declared <- declaredFormatVersion(raw)
      _ <- Either.cond(
        declared <= Migrate.CurrentFormatVersion,
        (),
        ConfigFileError.UnsupportedVersion(file, declared)
      )
      migrated <- Migrate.migrate(raw).leftMap(ConfigFileError.NotInOneFile(file, _))
      (main, warnings) = migrated
    yield
      val current = Migrate.CurrentFormatVersion
      val changed = Vector(ConfigWarning.MigratedToCurrentFormat).filter(_ =>
        main != raw && declared == current
      )
      val outdated = Vector(ConfigWarning.OutdatedFormatVersion(declared, current)).filter(_ =>
        declared < current
      )
      (main, changed ++ outdated ++ warnings)

  /** `splitEnvelope` (`Merge.hs:215-236` at 6ab54503): the version, a `MinNodeVersion` that must be
    * a string, and `Configuration`, or the whole document when it has none.
    */
  def splitEnvelope(value: JsonValue): Either[ConfigFileError, Envelope] = value match
    case JsonValue.Object(top) =>
      for
        version <- declaredFormatVersion(value)
        minNodeVersion <- top.get(Migrate.MinNodeVersionKey).traverse {
          case JsonValue.String(t) => Right(t.asString)
          case _                   => Left(ConfigFileError.InvalidMinNodeVersion)
        }
      yield Envelope(version, minNodeVersion, top.get(Migrate.ConfigurationKey).getOrElse(value))
    case _ => Left(ConfigFileError.NotAnObject)

  /** `recognisedKeys` (`Schema.hs:331-338` at 6ab54503): the envelope's keys, the sections' and the
    * tracing key, the one property of the tracing codec (`File/Tracing.hs:82-92`).
    */
  private val recognisedKeys: List[JsonKey] =
    Migrate.envelopeAnnotations ++ Section.values.toList.map(_.key) :+ Migrate.HermodTracingKey

  /** `checkUnknownKeys` (`File/Lint.hs:106-111` at 6ab54503), in key order. */
  def checkUnknownKeys(configuration: JsonValue): Option[ConfigWarning] = configuration match
    case JsonValue.Object(fields) =>
      NonEmptyList
        .fromList(fields.keys.filter(!recognisedKeys.contains(_)).toList)
        .map(ConfigWarning.UnrecognisedKeys(_))
    case _ => None

  /** `parseConfigurationFiles` up to its sections (`File.hs:224-230` at 6ab54503): the envelope and
    * the warnings, those of migrating first.
    */
  def read(
      file: Option[String],
      raw: JsonValue
  ): Either[ConfigFileError, (Envelope, Vector[ConfigWarning])] =
    for
      migrated <- migrateConfiguration(file, raw)
      (main, warnings) = migrated
      envelope <- splitEnvelope(main)
    yield (envelope, warnings ++ checkUnknownKeys(envelope.configuration).toVector)
