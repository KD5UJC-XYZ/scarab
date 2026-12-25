// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.{Eq, Show}
import cats.derived.*
import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import xyz.kd5ujc.scarab.codec.{Bytes, WordedError}
import xyz.kd5ujc.scarab.ledger.json.{AesonFile, FromJson, JsonPreview, NativeJson, NumberError}

/** Where the UTxO of a snapshot is kept (`SnapshotBackend`, `LedgerDB/Snapshots.hs:245-262`,
  * ouroboros-consensus 82ecba32); its name is in the `meta` file.
  */
enum SnapshotBackend(val name: String) derives Eq, Show:
  case InMemory extends SnapshotBackend("utxohd-mem")
  case Lmdb extends SnapshotBackend("utxohd-lmdb")
  case Lsm extends SnapshotBackend("utxohd-lsm")

object SnapshotBackend:
  def named(name: String): Option[SnapshotBackend] = values.find(_.name == name)

/** The three fields of the reference's snapshot metadata. */
enum MetaField(val name: String) derives Eq, Show:
  case Backend extends MetaField("backend")
  case Checksum extends MetaField("checksum")
  case TablesCodecVersion extends MetaField("tablesCodecVersion")

/** Why a `meta` file is not read. */
enum MetaError extends WordedError derives Eq:
  case JsonSyntax(cause: NativeJson.DecodeError)
  case ExpectedObject(actual: Json)
  case MissingField(field: MetaField)
  case FieldTypeMismatch(field: MetaField, actual: Json)

  /** A checksum that is not a `Word32`, or a tables codec version that is not a `Word8`. */
  case Number(field: MetaField, cause: NumberError)

  /** A backend this reader does not know. */
  case UnknownBackend(name: String)

  /** A checksum to write that is outside a `Word32`. */
  case BadChecksum(value: BigInt)

  /** A tables codec version other than 1 (`enforceVersion`, `Snapshots.hs:215-221`,
    * ouroboros-consensus 82ecba32).
    */
  case UnknownTablesCodecVersion(version: BigInt)

  case UnsupportedBackend(backend: SnapshotBackend)
  case ChecksumMismatch(expected: Long, actual: Long)

  /** The refusal as text for a log. What it shows of the file is cut to its first characters: a
    * value nests as deep, and a name or a number is as long, as the file makes it, and circe's own
    * printer recurses.
    */
  def message: String = this match
    case JsonSyntax(cause)      => s"not JSON: ${cause.message}"
    case ExpectedObject(actual) => s"expected an object, found ${JsonPreview.of(actual)}"
    case MissingField(field)    => s"key \"${field.name}\" not found"
    case FieldTypeMismatch(field, actual) =>
      s"${field.name}: expected a string, found ${JsonPreview.of(actual)}"
    case Number(field, cause) => s"${field.name}: ${cause.message.take(MetaError.NumberShown)}"
    case UnknownBackend(name) =>
      s"${MetaField.Backend.name}: unknown SnapshotBackend ${JsonPreview.of(Json.fromString(name))}"
    case BadChecksum(value) => s"${MetaField.Checksum.name}: $value is not a Word32"
    case UnknownTablesCodecVersion(version) =>
      s"${MetaField.TablesCodecVersion.name}: Unknown or outdated tables codec version $version"
    case UnsupportedBackend(backend) =>
      s"${MetaField.Backend.name}: ${backend.name} is not supported"
    case ChecksumMismatch(expected, actual) =>
      s"${MetaField.Checksum.name}: the file has $expected, the state and the tables have $actual"

object MetaError:
  // the length to which a number's refusal, which ends with the number, is shown
  private val NumberShown = 160

  private given Eq[NativeJson.DecodeError] = Eq.fromUniversalEquals
  private given Eq[NumberError] = Eq.fromUniversalEquals
  given Show[MetaError] = Show.show(_.message)

/** The `meta` file of a ledger snapshot (`SnapshotMetadata`, `LedgerDB/Snapshots.hs:223-243`): a
  * JSON object `{"backend": ..., "checksum": <word32>, "tablesCodecVersion": 1}`. The checksum is
  * the CRC32 of the decimal text of the CRC32 of `state` followed by that of `tables`
  * (`crcOfConcat`, `Util/CRC.hs:20-26`; `V2/InMemory.hs:223`, ouroboros-consensus 82ecba32), not
  * the CRC of the two files together. [[SnapshotMeta.verify]] checks that rule for the Mem backend.
  */
final case class SnapshotMeta(backend: SnapshotBackend, checksum: Long, tablesCodecVersion: Int)
    derives Eq,
      Show

object SnapshotMeta:
  def fromCrcs(state: SnapshotCrc, tables: SnapshotCrc): SnapshotMeta =
    SnapshotMeta(SnapshotBackend.InMemory, SnapshotCrc.combined(state, tables).value, 1)

  /** The compact three-field JSON in the reference writer's order (`Snapshots.hs:223-243`,
    * ouroboros-consensus 82ecba32).
    */
  def encode(meta: SnapshotMeta): Either[MetaError, String] =
    valid(meta).as(
      Json
        .obj(
          "backend" -> Json.fromString(meta.backend.name),
          "checksum" -> Json.fromLong(meta.checksum),
          "tablesCodecVersion" -> Json.fromInt(meta.tablesCodecVersion)
        )
        .noSpaces
    )

  def verify(meta: SnapshotMeta, state: SnapshotCrc, tables: SnapshotCrc): Either[MetaError, Unit] =
    for
      _ <- valid(meta)
      _ <- Either.cond(
        meta.backend == SnapshotBackend.InMemory,
        (),
        MetaError.UnsupportedBackend(meta.backend)
      )
      actual = SnapshotCrc.combined(state, tables).value
      _ <- Either.cond(
        meta.checksum == actual,
        (),
        MetaError.ChecksumMismatch(meta.checksum, actual)
      )
    yield ()

  private def valid(meta: SnapshotMeta): Either[MetaError, Unit] =
    for
      _ <- Either.cond(
        meta.checksum >= 0 && meta.checksum <= 0xffffffffL,
        (),
        MetaError.BadChecksum(BigInt(meta.checksum))
      )
      _ <- Either.cond(
        meta.tablesCodecVersion == 1,
        (),
        MetaError.UnknownTablesCodecVersion(BigInt(meta.tablesCodecVersion))
      )
    yield ()

  /** The fields of the file, or what is wrong with it: aeson's `eitherDecode` at `SnapshotMetadata`
    * (`Snapshots.hs:361`, ouroboros-consensus 82ecba32; `:367` at 88ae3dbc, `:365` at ee9649b0), so
    * the value is read first, then its fields, then the check for input after it.
    */
  def parse(file: Bytes): Either[MetaError, SnapshotMeta] =
    AesonFile.decodeStrict(file)(fields)(MetaError.JsonSyntax(_))

  // `FromJSON SnapshotMetadata` (`Snapshots.hs:238-243`, ouroboros-consensus 82ecba32)
  private def fields(json: Json): Either[MetaError, SnapshotMeta] =
    for
      obj <- json.asObject.toRight(MetaError.ExpectedObject(json))
      written <- field(obj, MetaField.Backend)
      name <- written.asString.toRight(MetaError.FieldTypeMismatch(MetaField.Backend, written))
      backend <- SnapshotBackend.named(name).toRight(MetaError.UnknownBackend(name))
      crc <- word(obj, MetaField.Checksum, 32)
      version <- word(obj, MetaField.TablesCodecVersion, 8)
      _ <- Either.cond(version == 1, (), MetaError.UnknownTablesCodecVersion(version))
    yield SnapshotMeta(backend, crc.toLong, version.toInt)

  private def field(obj: JsonObject, field: MetaField): Either[MetaError, Json] =
    obj(field.name).toRight(MetaError.MissingField(field))

  // a `Word32` or a `Word8`, read by `parseBoundedIntegral`
  private def word(obj: JsonObject, name: MetaField, bits: Int): Either[MetaError, BigInt] =
    field(obj, name).flatMap(FromJson.word(bits)(_).leftMap(MetaError.Number(name, _)))
