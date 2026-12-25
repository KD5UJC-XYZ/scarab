// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The severities a configuration file's `TraceOptions` sets, as cardano-node reads them
  * (`readConfigurationWithDefault` with `defaultCardanoConfig`, cardano-node 11.1.3
  * `Cardano/Node/Tracing/API.hs` 74-76; hermod-tracing 3d7aeb85
  * `trace-dispatcher/src/Cardano/Logging/ConfigurationParser.hs`): for each kind of event, the
  * threshold of the namespace its line carries in the reference's format
  * ([[ReferenceName.namespace]]), so that a file written for the reference node chooses the same
  * lines of this one. Only the severity is read; the detail, the backends and `maxFrequency` are
  * not (#222).
  */
object TraceOptions:
  /** A namespace, its parts as the file's keys separate them with dots (`""` the root). */
  private type Namespace = Vector[String]

  private val Root: Namespace = Vector.empty

  /** `defaultCardanoConfig` 's severities (cardano-node 11.1.3,
    * `Cardano/Node/Tracing/DefaultTraceConfig.hs` 16-56); its limiters set none.
    */
  private val Defaults: Map[Namespace, Threshold] = Map(
    Root -> Threshold.AtLeast(Severity.Notice),
    Vector("BlockFetch", "Decision") -> Threshold.Silence,
    Vector("ChainDB") -> Threshold.AtLeast(Severity.Info),
    Vector("ChainDB", "AddBlockEvent", "AddBlockValidation") -> Threshold.Silence,
    Vector("ChainSync", "Client") -> Threshold.AtLeast(Severity.Warning),
    Vector("Net", "ConnectionManager", "Remote") -> Threshold.AtLeast(Severity.Info),
    Vector("Startup", "DiffusionInit") -> Threshold.AtLeast(Severity.Info),
    Vector("Net", "ErrorPolicy") -> Threshold.AtLeast(Severity.Info),
    Vector("Forge", "Loop") -> Threshold.AtLeast(Severity.Info),
    Vector("Forge", "StateInfo") -> Threshold.AtLeast(Severity.Info),
    Vector("Net", "InboundGovernor", "Remote") -> Threshold.AtLeast(Severity.Info),
    Vector("Mempool") -> Threshold.AtLeast(Severity.Info),
    Vector("Net", "Mux", "Remote") -> Threshold.AtLeast(Severity.Info),
    Vector("Net", "InboundGovernor") -> Threshold.AtLeast(Severity.Warning),
    Vector("Net", "PeerSelection") -> Threshold.Silence,
    Vector("LedgerMetrics") -> Threshold.Silence,
    Vector("Resources") -> Threshold.Silence
  )

  /** The thresholds the configuration file of `text` sets. Without a file (`--genesis-dir`,
    * `--network`), or one that could not be read or is not a JSON object, the defaults: the node's
    * start reads the file again and reports what is wrong with it.
    */
  def fromConfig(
      text: Option[String],
      build: ReferenceBuild
  ): Either[ConfigError, Map[EventKind, Threshold]] =
    text
      .flatMap(io.circe.parser.parse(_).toOption)
      .flatMap(_.asObject)
      .fold(Right(chosen(Defaults)))(thresholds(_, Base.CardanoDefaults, build))

  /** The threshold of every kind under the options of `config`, the configuration file's object, in
    * the first of the forms the reference under `build` reads that holds options it can read
    * (`FromJSON ConfigRepresentation`, `ConfigurationParser.hs` 63-94): `TraceOptions`
    * (`parseAsLegacy`); within `HermodTracing`, `Options` and, under the builds whose
    * trace-dispatcher reads it, `TraceOptions` (`parseAsOuter`, [[outerLegacy]]); or `Options`
    * (`parseAsInner`); where none can be read, the first one's refusal. The file's own options when
    * it has any, else the defaults (`mergeWithDefault`, 235-246), the root at `Notice` where they
    * set it no severity (`applyFallback`, 261-283). A file with none of these forms is refused, as
    * the reference refuses to start without them (cardano-node 11.1.3 `Cardano/Node/Run.hs`
    * 235-242). `HermodTracing` naming another file is not followed (#222).
    */
  def thresholds(
      config: JsonObject,
      base: Base,
      build: ReferenceBuild
  ): Either[ConfigError, Map[EventKind, Threshold]] =
    val outer = config("HermodTracing").flatMap(_.asObject)
    val forms = List(
      config("TraceOptions"),
      outer.flatMap(_("Options")),
      outer.filter(_ => outerLegacy(build)).flatMap(_("TraceOptions")),
      config("Options")
    ).flatten.map(options)
    forms
      .collectFirst { case read @ Right(_) => read }
      .orElse(forms.headOption)
      .getOrElse(Left(problem(ConfigProblem.MissingField("configuration", "TraceOptions"))))
      .map((any, own) =>
        chosen(base match
          case Base.CardanoDefaults => if any then own else Defaults
          case Base.FallbackOnly    => own)
      )

  /** Whether `parseAsOuter` reads the legacy `TraceOptions` within `HermodTracing` too, as the
    * trace-dispatcher of the build's release does. cardano-node 11.1.3 links trace-dispatcher
    * 2.13.0, whose `parseAsOuter` reads `Options` alone (hermod-tracing 3d7aeb85
    * `trace-dispatcher/src/Cardano/Logging/ConfigurationParser.hs` 79-80); 11.2.4 and the Leios
    * build's rc-2026w51 link 2.13.4, which tries `Options` and then `TraceOptions` (9b52e7bb,
    * 79-80), each read from the release binary's unit ids.
    */
  private def outerLegacy(build: ReferenceBuild): Boolean = build match
    case ReferenceBuild.Release11_1                                                     => false
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 => true

  /** What a configuration's options are taken over. cardano-node merges a flat file's over its own
    * defaults (`readConfigurationWithDefault` with `defaultCardanoConfig`, 11.2.4
    * `cardano-node/src/Cardano/Node/Tracing/API.hs` 86-91, at 206291115); an envelope's are read by
    * cardano-config with `readConfiguration`, the root's fallback alone (trace-dispatcher 2.13.4
    * `src/Cardano/Logging/ConfigurationParser.hs` 154-155), and the node takes them as they are
    * (`rncTraceConfig`).
    */
  enum Base:
    case CardanoDefaults, FallbackOnly

  /** `mkConfiguration` (trace-dispatcher 2.13.4 `src/Cardano/Logging/ConfigurationParser.hs`
    * 144-150): only the root, at `Notice`. cardano-config takes it for an envelope that names no
    * `HermodTracing`.
    */
  val fallback: Map[EventKind, Threshold] = chosen(Map.empty)

  private def chosen(options: Map[Namespace, Threshold]): Map[EventKind, Threshold] =
    val rooted = options.updatedWith(Root)(_.orElse(Some(Threshold.AtLeast(Severity.Notice))))
    EventKind.values.toVector
      .map(kind => kind -> lookup(rooted, ReferenceName.namespace(kind).split('.').toVector))
      .toMap

  /** Whether the file has any option, and the severities among them: `_root_` is the root
    * (`unAliasRoot`, 285-305; its severity first where both are given), and a key's dots part its
    * namespace.
    */
  private def options(json: Json): Either[ConfigError, (Boolean, Map[Namespace, Threshold])] =
    json.asObject
      .toRight(problem(ConfigProblem.ExpectedObject("TraceOptions", json)))
      .flatMap { entries =>
        entries.toVector
          .sortBy((key, _) => key == "_root_")
          .traverse((key, value) => severity(key, value).map(_.map(namespace(key) -> _)))
          .map(found => (entries.nonEmpty, found.flatten.toMap))
      }

  /** A key's namespace, split at every dot with the empty names kept, as `splitOn "."` splits it
    * (hermod-tracing 3d7aeb85 `trace-dispatcher/src/Cardano/Logging/ConfigurationParser.hs`
    * 305-312): `Shutdown.` is not `Shutdown`, nor `.` the root.
    */
  private def namespace(key: String): Namespace =
    if key.isEmpty || key == "_root_" then Root else key.split("\\.", -1).toVector

  /** An option's `severity`, where it has one (`FromJSON SeverityF`, `Types.hs` 296-306): read with
    * `.:?` (`ConfigurationParser.hs` 120-126), so a `null` is none.
    */
  private def severity(key: String, value: Json): Either[ConfigError, Option[Threshold]] =
    value.asObject
      .toRight(problem(ConfigProblem.ExpectedObject(s"TraceOptions.$key", value)))
      .flatMap(_("severity").filterNot(_.isNull).traverse { stated =>
        stated.asString
          .flatMap(Threshold.parse)
          .toRight(
            problem(ConfigProblem.Selection(s"TraceOptions.$key.severity", stated.noSpaces, Names))
          )
      })

  private val Names: Set[String] = Severity.values.map(_.toString).toSet + "Silence"

  /** The option of the namespace's longest prefix that sets a severity (`getOption`, hermod-tracing
    * 3d7aeb85 `trace-dispatcher/src/Cardano/Logging/Configuration.hs` 421-425).
    */
  private def lookup(options: Map[Namespace, Threshold], namespace: Namespace): Threshold =
    namespace.inits
      .collectFirst(Function.unlift(options.get))
      .getOrElse(Threshold.AtLeast(Severity.Notice))

  private def problem(cause: ConfigProblem): ConfigError = ConfigError(cause)
