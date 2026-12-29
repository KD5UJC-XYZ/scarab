// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, HaskellShow, WordedError}
import xyz.kd5ujc.scarab.ledger.json.{JsonObject, JsonValue, NativeJson}
import xyz.kd5ujc.scarab.node.NodeConfig

/** A cardano-config envelope configuration, read as cardano-node 11.2.4 reads one
  * (`buildFromCardanoConfig`, `Cardano/Node/Configuration/CardanoConfigResolve.hs` at 206291115):
  * cardano-config 2.2.3.0's reader (`parseConfigurationFiles`), its resolution against the command
  * line (`resolveConfiguration`) and the node's adapter (`cardanoConfigToNodeConfiguration`).
  * cardano-node 12.0.0 (d9ee5c7a) reads one the same way through cardano-config 5.0.0.0, whose
  * [[ConfigFormat]] differs.
  */
object Envelope:

  /** `classifyConfigurationFile`: a document is an envelope when it is an object with a top-level
    * `Configuration` key, whatever that key's value.
    */
  def classify(document: JsonValue): Boolean = document match
    case JsonValue.Object(top) => top.contains(Migrate.ConfigurationKey)
    case _                     => false

  /** The failure of the section `Tracing`, which the reader decodes from the whole configuration
    * (`runCodec "Tracing"`).
    */
  final case class TracingFailure(failure: Failure):
    def message: String =
      s"Error parsing the cardano-node configuration (section ${HaskellShow.text("Tracing")}) in the main " +
        s"configuration file:\n  Error in ${PathElement.format(failure.path)}: ${failure.instanceMessage}"

  /** Why an envelope configuration is refused, at the step that refused it. */
  enum EnvelopeError extends WordedError:
    case Syntax(file: String, cause: NativeJson.DecodeError)
    case Reader(cause: ConfigFile.ConfigFileError)
    case InSection(cause: Sections.SectionFailure)
    case InTracing(cause: TracingFailure)
    case Resolution(cause: Resolve.ResolutionError)
    case Adapter(cause: xyz.kd5ujc.scarab.node.cardanoconfig.Adapter.AdapterError)

    def message: String = this match
      case Syntax(file, cause) => s"$file: ${cause.message}"
      case Reader(cause)       => cause.message
      case InSection(cause)    => cause.message
      case InTracing(cause)    => cause.message
      // `NodeConfigurationError` 's `Show` (11.2.4 `CardanoConfigResolve.hs` 102-106)
      case Resolution(cause) => s"Error in creating the NodeConfiguration: ${cause.message}"
      case Adapter(cause)    => cause.message

  /** The configuration an envelope resolves to, the tracing it names, and the lines the node
    * reports at start (`rncReport`): that cardano-config read it, then each warning.
    */
  final case class Resolved(
      config: NodeConfig,
      tracing: Option[Sections.TracingSource],
      warnings: Vector[ConfigWarning]
  ):
    def report: Vector[String] =
      ("cardano-config: resolved the configuration (the node's own parser was not run: this is a " +
        "cardano-config envelope configuration, which it cannot read)") +:
        warnings.map(w => s"cardano-config: ${w.message}")

  /** What the reader makes of a document (`parseConfigurationFiles`): the migrated `Configuration`,
    * its tracing source and the reader's warnings, once every section has been read.
    */
  private final case class Read(
      configuration: JsonObject,
      tracing: Option[Sections.TracingSource],
      warnings: Vector[ConfigWarning]
  )

  private def readDocument(
      format: ConfigFormat,
      file: String,
      document: JsonValue
  ): Either[EnvelopeError, Read] =
    for
      read <- ConfigFile.read(format, Some(file), document).leftMap(EnvelopeError.Reader(_))
      (envelope, readerWarnings) = read
      configuration = envelope.configuration match
        case JsonValue.Object(o) => o
        case _                   => JsonObject.empty
      _ <- Sections.read(format, configuration).leftMap(EnvelopeError.InSection(_))
      tracing <- Sections.tracing
        .decode(JsonValue.Object(configuration))
        .leftMap(f => EnvelopeError.InTracing(TracingFailure(f)))
    yield Read(configuration, tracing, readerWarnings)

  /** The tracing source of the envelope `document`, as the reader finds it: in the document as
    * migrated, so that a legacy document's options moved into `HermodTracing` are the ones taken,
    * and only once the reader's own checks (the version, each section) have passed, as they run
    * first in the reference.
    */
  def tracingSource(
      format: ConfigFormat,
      file: String,
      document: JsonValue
  ): Either[EnvelopeError, Option[Sections.TracingSource]] =
    readDocument(format, file, document).map(_.tracing)

  /** The envelope `document` of the file named `file`, resolved against `cli` and adapted to the
    * node's configuration under the build that reads `format`. The genesis files it names are read
    * after, as the node reads those of a flat configuration.
    */
  def resolve(
      format: ConfigFormat,
      file: String,
      document: JsonValue,
      cli: Resolve.CommandLine
  ): Either[EnvelopeError, Resolved] =
    for
      read <- readDocument(format, file, document)
      resolved <- Resolve
        .resolve(format, cli, JsonValue.Object(read.configuration))
        .leftMap(EnvelopeError.Resolution(_))
      (sections, resolutionWarnings) = resolved
      config <- Adapter.nodeConfig(sections, format.build).leftMap(EnvelopeError.Adapter(_))
    yield Resolved(config, read.tracing, read.warnings ++ resolutionWarnings)

  /** [[resolve]] of the file's bytes. */
  def read(
      format: ConfigFormat,
      file: String,
      bytes: Bytes,
      cli: Resolve.CommandLine
  ): Either[EnvelopeError, Resolved] =
    NativeJson
      .decodeStrict(bytes, format.repeatedKey)
      .leftMap(EnvelopeError.Syntax(file, _))
      .flatMap(resolve(format, file, _, cli))
