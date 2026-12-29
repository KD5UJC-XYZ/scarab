// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.{Applicative, Eval, Traverse}
import cats.data.NonEmptyList
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{HaskellShow, WordedError}
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonText, JsonValue, Scientific}
import xyz.kd5ujc.scarab.uplc.Schemes

/** `Cardano.Configuration.File.Migrate` (`src/Cardano/Configuration/File/Migrate.hs`) of
  * cardano-config 2.2.3.0 (6ab54503), as cardano-node 11.2.4 links it, and of 5.0.0.0 (a0a47d43),
  * as 12.0.0 does, by the [[ConfigFormat]] each writes: a configuration document reshaped into the
  * envelope `{ $schema, Version, MinNodeVersion, Configuration }`, every component under its
  * section, renamed keys at their current names and removed ones dropped. It keeps the values as
  * written: no default, no genesis file.
  *
  * The document is aeson's `Value` ([[JsonValue]]), whose objects are maps in `Text` order; the
  * reshape's merges depend on that order (`place` folds the keys from the last). Documents nest
  * without a limit, so the walks over them are [[Schemes.hylo]].
  */
object Migrate:
  /** `MigrationError` (`100-105`): sections holding something other than an object, under the name
    * the document gave them, with what they held.
    */
  enum MigrationError extends WordedError:
    case SectionsNotInline(sections: NonEmptyList[(JsonKey, JsonValue)])

    /** `renderMigrationError` (`108-116`). */
    def message: String = this match
      case SectionsNotInline(sections) =>
        def describe(name: JsonKey, value: JsonValue) = value match
          case JsonValue.String(path) =>
            s"${name.text.asString} names the file ${HaskellShow.text(path.asString)}"
          case _ => s"${name.text.asString} is not an object"
        "the configuration is not held in one file: " +
          sections.toList.map(describe.tupled).mkString(", ") +
          ". A section holds its configuration object directly, so copy each of those files' " +
          "contents in under its section key and migrate again."

  /** `migrate` (`93-97`; `105-109` at a0a47d43): the renames everywhere, then the reshape, and the
    * warnings of both. A line of `Migrate.hs` with no pin beside it is at 6ab54503.
    */
  def migrate(
      format: ConfigFormat,
      value: JsonValue
  ): Either[MigrationError, (JsonValue, Vector[ConfigWarning])] =
    val (renamed, renameWarnings) = renameLegacy(format, value)
    reshape(format, renamed).map((reshaped, warnings) => (reshaped, renameWarnings ++ warnings))

  private def key(name: String): JsonKey = JsonKey.fromString(name)
  private def text(value: String): JsonValue = JsonValue.String(JsonText.pack(value))
  private def objectOf(fields: JsonObject): JsonValue = JsonValue.Object(fields)

  private def isObject(value: JsonValue): Boolean = value match
    case JsonValue.Object(_) => true
    case _                   => false

  /** `renamedFields` (`126-146`), `(old, current)`, rewritten at every depth in either format. */
  private val sharedRenamedFields: List[(JsonKey, JsonKey)] = List(
    "EnableRpc" -> "EnableGrpc",
    "RpcSocketPath" -> "GrpcSocketPath",
    "RpcListenAddress" -> "GrpcListenAddress",
    "RpcListenPort" -> "GrpcListenPort",
    "RpcTlsCertificateFile" -> "GrpcTlsCertificateFile",
    "RpcTlsPrivateKeyFile" -> "GrpcTlsPrivateKeyFile",
    "RpcTlsChainCertificateFiles" -> "GrpcTlsChainCertificateFiles",
    "TargetNumberOfRootPeers" -> "DeadlineTargetNumberOfRootPeers",
    "TargetNumberOfKnownPeers" -> "DeadlineTargetNumberOfKnownPeers",
    "TargetNumberOfEstablishedPeers" -> "DeadlineTargetNumberOfEstablishedPeers",
    "TargetNumberOfActivePeers" -> "DeadlineTargetNumberOfActivePeers",
    "TargetNumberOfKnownBigLedgerPeers" -> "DeadlineTargetNumberOfKnownBigLedgerPeers",
    "TargetNumberOfEstablishedBigLedgerPeers" -> "DeadlineTargetNumberOfEstablishedBigLedgerPeers",
    "TargetNumberOfActiveBigLedgerPeers" -> "DeadlineTargetNumberOfActiveBigLedgerPeers",
    "MempoolCapacityBytesOverride" -> "CapacityBytesOverride"
  ).map((old, current) => key(old) -> key(current))

  private val txSubmissionLogicVersionKey = key("TxSubmissionLogicVersion")
  private val txSubmissionLogicKey = key("TxSubmissionLogic")

  /** The two names cardano-config 5.0.0.0 adds after them (`158-163` at a0a47d43). */
  private val renamedFieldsOf5: List[(JsonKey, JsonKey)] = List(
    key("LeiosAnnouncementAgeLimits") -> key("AnnouncementAgeLimits"),
    txSubmissionLogicVersionKey -> txSubmissionLogicKey
  )

  private def renamedFields(format: ConfigFormat): List[(JsonKey, JsonKey)] = format match
    case ConfigFormat.V2 => sharedRenamedFields
    case ConfigFormat.V5 => sharedRenamedFields ++ renamedFieldsOf5

  private val v1Logic = text("V1")
  private val v2Key = key("V2")

  /** `txSubmissionLogicValue` (`252-256` at a0a47d43): the value of a `TxSubmissionLogicVersion` in
    * the form of the `TxSubmissionLogic` it becomes; any other is kept for the reader to refuse.
    */
  private def txSubmissionLogicValue(value: JsonValue): JsonValue =
    if value == text("TxSubmissionLogicV1") then v1Logic
    else if value == text("TxSubmissionLogicV2") then
      objectOf(JsonObject.singleton(v2Key, objectOf(JsonObject.empty)))
    else value

  /** `txSubmissionSettingKeys` (`170-174` at a0a47d43): the node's flat settings of the V2 logic,
    * `(flat name, name inside the V2 object)`.
    */
  private val txSubmissionSettingKeys: List[(JsonKey, JsonKey)] =
    List(
      "TxSubmissionMaxUnacknowledgedTxIds" -> "MaxUnacknowledgedTxIds",
      "TxSubmissionMaxTxIdsToRequest" -> "MaxTxIdsToRequest"
    ).map((old, current) => key(old) -> key(current))

  private val networkKey = Section.Network.key
  private val testingKey = Section.Testing.key

  /** `foldTxSubmissionSettings` (`186-211` at a0a47d43): the flat settings, which the reshape has
    * grouped under `Network`, moved into the V2 object of its `TxSubmissionLogic`, whose own win
    * with a warning; dropped where the logic is V1 or unset; left where it is anything else, for
    * the reader to refuse.
    */
  private def foldTxSubmissionSettings(
      configuration: JsonObject
  ): (JsonObject, Vector[ConfigWarning]) =
    configuration.get(networkKey) match
      case Some(JsonValue.Object(network)) =>
        val settings = txSubmissionSettingKeys.flatMap((old, current) =>
          network.get(old).map(value => (old, current, value))
        )
        val rest = txSubmissionSettingKeys.foldLeft(network)((o, names) => o.removed(names._1))
        def withNetwork(o: JsonObject) = configuration.updated(networkKey, objectOf(o))
        if settings.isEmpty then (configuration, Vector.empty)
        else
          rest.get(txSubmissionLogicKey) match
            case None                            => (withNetwork(rest), Vector.empty)
            case Some(logic) if logic == v1Logic => (withNetwork(rest), Vector.empty)
            case Some(JsonValue.Object(logic)) =>
              logic.get(v2Key) match
                case Some(JsonValue.Object(v2)) =>
                  val folded = settings.foldLeft(v2) { case (acc, (_, current, value)) =>
                    if v2.contains(current) then acc else acc.updated(current, value)
                  }
                  (
                    withNetwork(
                      rest.updated(
                        txSubmissionLogicKey,
                        objectOf(logic.updated(v2Key, objectOf(folded)))
                      )
                    ),
                    settings.collect {
                      case (old, current, _) if v2.contains(current) =>
                        ConfigWarning.RenamedKeyCollision(old, current)
                    }.toVector
                  )
                case _ => (configuration, Vector.empty)
            case Some(_) => (configuration, Vector.empty)
      case _ => (configuration, Vector.empty)

  /** `dijkstraGenesisKeys` (`217-218` at a0a47d43). */
  private val dijkstraGenesisKeys: List[JsonKey] =
    List(GenesisKeys.Dijkstra.file, GenesisKeys.Dijkstra.hash).map(key)

  /** `moveDijkstraGenesis` (`224-246` at a0a47d43): the Dijkstra genesis's file and hash moved from
    * `Testing` to `Protocol`, together: where `Protocol` states either, both of `Testing` 's are
    * dropped, each with a warning. A `Testing` this empties is removed.
    */
  private def moveDijkstraGenesis(configuration: JsonObject): (JsonObject, Vector[ConfigWarning]) =
    configuration.get(testingKey) match
      case Some(JsonValue.Object(testing)) =>
        val moved = testing.filter((name, _) => dijkstraGenesisKeys.contains(name))
        val rest = testing.filter((name, _) => !dijkstraGenesisKeys.contains(name))
        if moved.isEmpty then (configuration, Vector.empty)
        else
          val protocol = configuration.get(protocolKey) match
            case Some(JsonValue.Object(p)) => p
            case _                         => JsonObject.empty
          val stated = dijkstraGenesisKeys.exists(protocol.contains)
          val withTesting =
            if rest.isEmpty then configuration.removed(testingKey)
            else configuration.updated(testingKey, objectOf(rest))
          val united =
            if stated then protocol
            else moved.toVector.foldLeft(protocol) { case (acc, (name, v)) => acc.updated(name, v) }
          def under(section: Section, name: JsonKey) =
            key(s"${section.name}.${name.text.asString}")
          (
            withTesting.updated(protocolKey, objectOf(united)),
            if stated then
              moved.keys.map(name =>
                ConfigWarning.RenamedKeyCollision(
                  under(Section.Testing, name),
                  under(Section.Protocol, name)
                )
              )
            else Vector.empty
          )
      case _ => (configuration, Vector.empty)

  /** `mempoolCapacityOverrideKeys` (`151-152`): under either, `"NoOverride"` is dropped. */
  private val mempoolCapacityOverrideKeys: List[JsonKey] =
    List("MempoolCapacityBytesOverride", "CapacityBytesOverride").map(key)

  private val noOverride: JsonValue = text("NoOverride")

  /** `acceptedConnectionsLimitFields` (`158-163`), rewritten only inside that object. */
  private val acceptedConnectionsLimitFields: List[(JsonKey, JsonKey)] =
    List("hardLimit" -> "HardLimit", "softLimit" -> "SoftLimit", "delay" -> "Delay")
      .map((old, current) => key(old) -> key(current))

  /** `removedFields` (`181-191`), dropped at every depth; `Protocol` only when not an object. */
  private val removedFields: List[JsonKey] = List(
    "PBftSignatureThreshold",
    "LastKnownBlockVersion-Major",
    "LastKnownBlockVersion-Minor",
    "LastKnownBlockVersion-Alt",
    "ApplicationVersion",
    "EnableP2P",
    "Protocol",
    "MaxKnownMajorProtocolVersion"
  ).map(key)

  private val protocolKey = key("Protocol")

  /** `snapshotOptionFields` (`260-264`), rewritten only inside `LedgerDB.Snapshots`. */
  private val snapshotOptionFields: List[(JsonKey, JsonKey)] =
    List("SnapshotInterval" -> "Interval", "SlotOffset" -> "Offset")
      .map((old, current) => key(old) -> key(current))

  /** `snapshotOptionKeys` (`270-278`), the flat snapshot options under `LedgerDB`. */
  private val snapshotOptionKeys: List[JsonKey] =
    List(
      "SnapshotInterval",
      "SlotOffset",
      "RateLimit",
      "MinDelay",
      "MaxDelay",
      "NumOfDiskSnapshots"
    )
      .map(key)

  /** `tracingLegacyKeys` (`346-355`), gathered verbatim under `HermodTracing`. */
  private val tracingLegacyKeys: List[JsonKey] = List(
    "TraceOptions",
    "TraceOptionForwarder",
    "TraceOptionNodeName",
    "TraceOptionMetricsPrefix",
    "TraceOptionResourceFrequency",
    "TraceOptionLedgerMetricsFrequency",
    "TracePrometheusSimpleRun"
  ).map(key)

  /** `tracingObsoleteKeys` (`363-374`), dropped at the top level only. */
  private val tracingObsoleteKeys: List[JsonKey] = List(
    "UseTraceDispatcher",
    "TurnOnLogging",
    "TurnOnLogMetrics",
    "defaultBackends",
    "defaultScribes",
    "setupBackends",
    "setupScribes",
    "minSeverity",
    "options"
  ).map(key)

  private[cardanoconfig] val SchemaKey = key("$schema")
  private[cardanoconfig] val VersionKey = key("Version")
  private[cardanoconfig] val MinNodeVersionKey = key("MinNodeVersion")
  private[cardanoconfig] val ConfigurationKey = key("Configuration")
  private[cardanoconfig] val HermodTracingKey = key("HermodTracing")

  /** `envelopeAnnotations` (`486-487`). */
  private[cardanoconfig] val envelopeAnnotations: List[JsonKey] =
    List(SchemaKey, VersionKey, MinNodeVersionKey, ConfigurationKey)

  private val applicationNameKey = key("ApplicationName")
  private val traceOptionNodeNameKey = key("TraceOptionNodeName")
  private val acceptedConnectionsLimitKey = key("AcceptedConnectionsLimit")
  private val ledgerDbKey = key("LedgerDB")
  private val snapshotsKey = key("Snapshots")
  private val backendKey = key("Backend")
  private val lsmKey = key("LSM")
  private val lsmDatabasePathKey = key("LSMDatabasePath")
  private val lsmExportPathKey = key("LSMExportPath")
  private val v2Lsm = text("V2LSM")

  /** `sectionRenames` (`492-501`), in its order, which is that of its collision warnings. */
  private val sectionRenames: List[Section] = List(
    Section.Consensus,
    Section.LocalConnections,
    Section.Mempool,
    Section.Network,
    Section.Protocol,
    Section.Storage,
    Section.Testing
  )

  /** [[sectionRenames]] with the key each had. */
  private val renamedSections: List[(JsonKey, Section)] =
    sectionRenames.flatMap(section => section.previousKey.map(_ -> section))

  /** `rename` (`333-334`). */
  private def rename(table: List[(JsonKey, JsonKey)])(name: JsonKey): JsonKey =
    table.collectFirst { case (old, current) if old == name => current }.getOrElse(name)

  /** A layer of a document: an object's fields with the collisions found among its keys, an array's
    * items, or a value with nothing below it. The base functor of the walks here.
    */
  private enum Layer[A]:
    case Fields(fields: Vector[(JsonKey, A)], collisions: Vector[ConfigWarning])
    case Items(items: Vector[A])
    case Leaf(value: JsonValue)

  private given Traverse[Layer] with
    def traverse[G[_]: Applicative, A, B](layer: Layer[A])(f: A => G[B]): G[Layer[B]] =
      layer match
        case Layer.Fields(fields, collisions) =>
          fields.traverse((name, a) => f(a).map(name -> _)).map(Layer.Fields(_, collisions))
        case Layer.Items(items) => items.traverse(f).map(Layer.Items(_))
        case Layer.Leaf(value)  => Applicative[G].pure(Layer.Leaf(value))

    def foldLeft[A, B](layer: Layer[A], b: B)(f: (B, A) => B): B = layer match
      case Layer.Fields(fields, _) => fields.foldLeft(b)((acc, field) => f(acc, field._2))
      case Layer.Items(items)      => items.foldLeft(b)(f)
      case Layer.Leaf(_)           => b

    def foldRight[A, B](layer: Layer[A], lb: Eval[B])(f: (A, Eval[B]) => Eval[B]): Eval[B] =
      layer match
        case Layer.Fields(fields, _) => Traverse[Vector].foldRight(fields.map(_._2), lb)(f)
        case Layer.Items(items)      => Traverse[Vector].foldRight(items, lb)(f)
        case Layer.Leaf(_)           => lb

  /** `renameLegacy` (`201-247`): in each object a `"NoOverride"` capacity override, a removed key
    * and the old name of a colliding rename are dropped, then each field is renamed and, under
    * `AcceptedConnectionsLimit` or `LedgerDB`, reshaped. A collision is one warning, in the order
    * of [[renamedFields]], before those of the fields, in key order.
    */
  private def renameLegacy(
      format: ConfigFormat,
      value: JsonValue
  ): (JsonValue, Vector[ConfigWarning]) =
    val renames = renamedFields(format)
    def isNoOverride(name: JsonKey, v: JsonValue) =
      mempoolCapacityOverrideKeys.contains(name) && v == noOverride
    def isRemoved(name: JsonKey, v: JsonValue) =
      removedFields.contains(name) && !(name == protocolKey && isObject(v))
    def unfold(v: JsonValue): Layer[JsonValue] = v match
      case JsonValue.Object(fields) =>
        val kept = fields.filter((name, v) => !isNoOverride(name, v))
        val collisions =
          renames.filter((old, current) => kept.contains(old) && kept.contains(current))
        val collidingOld = collisions.map(_._1)
        Layer.Fields(
          kept.toVector.filter((name, v) => !isRemoved(name, v) && !collidingOld.contains(name)),
          collisions.map(ConfigWarning.RenamedKeyCollision(_, _)).toVector
        )
      case JsonValue.Array(items) => Layer.Items(items)
      case leaf                   => Layer.Leaf(leaf)
    def fold(layer: Layer[(JsonValue, Vector[ConfigWarning])]): (JsonValue, Vector[ConfigWarning]) =
      layer match
        case Layer.Fields(fields, collisions) =>
          val rekeyed = fields.map { case (name, (v, warnings)) =>
            val (scopedValue, scopedWarnings) = scoped(format, name, v)
            ((rename(renames)(name), scopedValue), warnings ++ scopedWarnings)
          }
          (objectOf(JsonObject.fromList(rekeyed.map(_._1))), collisions ++ rekeyed.flatMap(_._2))
        case Layer.Items(items) => (JsonValue.Array(items.map(_._1)), items.flatMap(_._2))
        case Layer.Leaf(leaf)   => (leaf, Vector.empty)
    Schemes.hylo[Layer, JsonValue, (JsonValue, Vector[ConfigWarning])](value)(unfold, fold)

  /** The reshape of one renamed field (`scoped`, `239-243`; `349-354` at a0a47d43), under the name
    * the document gave it.
    */
  private def scoped(
      format: ConfigFormat,
      name: JsonKey,
      value: JsonValue
  ): (JsonValue, Vector[ConfigWarning]) =
    if name == acceptedConnectionsLimitKey then
      (renameTopKeys(acceptedConnectionsLimitFields, value), Vector.empty)
    else if name == ledgerDbKey then
      val (renamed, warnings) = renameSnapshotOptions(nestSnapshotOptions(value))
      (nestBackend(renamed), warnings)
    else
      format match
        case ConfigFormat.V5 if name == txSubmissionLogicVersionKey =>
          (txSubmissionLogicValue(value), Vector.empty)
        case ConfigFormat.V2 | ConfigFormat.V5 => (value, Vector.empty)

  /** `renameTopKeys` (`251-254`): `KeyMap.fromList` of the renamed pairs, the last of two that meet
    * under one name winning.
    */
  private def renameTopKeys(table: List[(JsonKey, JsonKey)], value: JsonValue): JsonValue =
    value match
      case JsonValue.Object(fields) =>
        objectOf(JsonObject.fromList(fields.toVector.map((name, v) => rename(table)(name) -> v)))
      case other => other

  /** `nestSnapshotOptions` (`286-294`). */
  private def nestSnapshotOptions(value: JsonValue): JsonValue = value match
    case JsonValue.Object(fields) =>
      val flat = fields.filter((name, _) => snapshotOptionKeys.contains(name))
      val rest = fields.filter((name, _) => !snapshotOptionKeys.contains(name))
      if flat.isEmpty then value
      else if rest.contains(snapshotsKey) then objectOf(rest)
      else objectOf(rest.updated(snapshotsKey, objectOf(flat)))
    case other => other

  /** `renameSnapshotOptions` (`300-310`). */
  private def renameSnapshotOptions(value: JsonValue): (JsonValue, Vector[ConfigWarning]) =
    value match
      case JsonValue.Object(ledgerDb) =>
        ledgerDb.get(snapshotsKey) match
          case Some(JsonValue.Object(snapshots)) =>
            val collisions = snapshotOptionFields.filter((old, current) =>
              snapshots.contains(old) && snapshots.contains(current)
            )
            val kept = snapshots.filter((name, _) => !collisions.map(_._1).contains(name))
            val renamed = renameTopKeys(snapshotOptionFields, objectOf(kept))
            (
              objectOf(ledgerDb.updated(snapshotsKey, renamed)),
              collisions.map(ConfigWarning.RenamedKeyCollision(_, _)).toVector
            )
          case _ => (value, Vector.empty)
      case other => (other, Vector.empty)

  /** `nestBackend` (`316-330`): a `"V2LSM"` backend becomes `{ "LSM": { ... } }`. */
  private def nestBackend(value: JsonValue): JsonValue = value match
    case JsonValue.Object(fields) if fields.get(backendKey).contains(v2Lsm) =>
      val lsm = JsonObject.fromList(
        fields.get(lsmDatabasePathKey).map(key("DatabasePath") -> _).toList ++
          fields.get(lsmExportPathKey).map(key("ExportPath") -> _).toList
      )
      objectOf(
        fields
          .removed(lsmExportPathKey)
          .removed(lsmDatabasePathKey)
          .updated(backendKey, objectOf(JsonObject.singleton(lsmKey, objectOf(lsm))))
      )
    case other => other

  /** A pair of values to merge, or a value no merge reaches below. */
  private enum Merging:
    case Both(earlier: JsonValue, later: JsonValue)
    case One(value: JsonValue)

  /** `mergeValues` (`Merge.hs:86-88` at 6ab54503): two objects merged key by key, a key in both
    * merged again; otherwise the later value.
    */
  private[cardanoconfig] def mergeValues(earlier: JsonValue, later: JsonValue): JsonValue =
    def unfold(seed: Merging): Layer[Merging] = seed match
      case Merging.Both(JsonValue.Object(a), JsonValue.Object(b)) =>
        val fields =
          b.toVector.foldLeft(a.toVector.map((name, v) => name -> Merging.One(v)).toMap) {
            case (acc, (name, v)) =>
              acc.updated(name, a.get(name).fold(Merging.One(v))(Merging.Both(_, v)))
          }
        Layer.Fields(fields.toVector, Vector.empty)
      case Merging.Both(_, later) => Layer.Leaf(later)
      case Merging.One(value)     => Layer.Leaf(value)
    def fold(layer: Layer[JsonValue]): JsonValue = layer match
      case Layer.Fields(fields, _) => objectOf(JsonObject.fromList(fields))
      case Layer.Items(items)      => JsonValue.Array(items)
      case Layer.Leaf(value)       => value
    Schemes.hylo[Layer, Merging, JsonValue](Merging.Both(earlier, later))(unfold, fold)

  /** `isNewer` (`398-399`): a version past the current one, as a machine `Int`. */
  private def isNewer(format: ConfigFormat, value: JsonValue): Boolean = value match
    case JsonValue.Number(n) =>
      n.toBoundedInteger(BigInt(Long.MinValue), BigInt(Long.MaxValue))
        .exists(_ > format.version)
    case _ => false

  /** `reshape` (`378-478`; `489-617` at a0a47d43). */
  private def reshape(
      format: ConfigFormat,
      value: JsonValue
  ): Either[MigrationError, (JsonValue, Vector[ConfigWarning])] =
    value match
      case JsonValue.Object(top) =>
        val declared = top.get(VersionKey)
        val version = declared
          .filter(isNewer(format, _))
          .getOrElse(JsonValue.Number(Scientific(BigInt(format.version), 0)))
        val schema =
          if declared.contains(version) then top.get(SchemaKey).getOrElse(text(format.schemaId))
          else text(format.schemaId)
        val envelopeBody = top.get(ConfigurationKey) match
          case Some(JsonValue.Object(body)) => body
          case _                            => JsonObject.empty
        val siblings = top.filter((name, _) => !envelopeAnnotations.contains(name))
        // `KeyMap.unionWith mergeValues siblings envelopeBody`: inside `Configuration` wins.
        val body = envelopeBody.toVector.foldLeft(siblings) { case (acc, (name, v)) =>
          acc.updated(name, acc.get(name).fold(v)(mergeValues(_, v)))
        }
        val sectionCollisions =
          renamedSections.filter((previous, s) => body.contains(previous) && body.contains(s.key))
        val warnings =
          siblings.keys.filter(envelopeBody.contains).map(ConfigWarning.EnvelopeKeyCollision(_)) ++
            sectionCollisions.map((previous, s) =>
              ConfigWarning.RenamedKeyCollision(previous, s.key)
            )
        val renamedBody = JsonObject.fromList(
          body.toVector
            .filter((name, _) => !sectionCollisions.exists(_._1 == name))
            .map((name, v) => Section.previouslyNamed(format, name).fold(name)(_.key) -> v)
        )
        val notInline = body.toVector.filter((name, v) =>
          (Section.named(format, name) orElse Section.previouslyNamed(format, name)).isDefined &&
            !isObject(v)
        )
        NonEmptyList.fromList(notInline.toList) match
          case Some(sections) => Left(MigrationError.SectionsNotInline(sections))
          case None =>
            val (configuration, placingWarnings) = place(format, renamedBody)
            val envelope = JsonObject.fromList(
              List(
                SchemaKey -> schema,
                VersionKey -> version,
                ConfigurationKey -> objectOf(configuration)
              ) ++
                top.get(MinNodeVersionKey).map(MinNodeVersionKey -> _).toList
            )
            Right((objectOf(envelope), warnings ++ placingWarnings))
      case other => Right((other, Vector.empty))

  /** The section a flat key of the body nests under and the key it takes there (`nestingOf`,
    * `598-605` at a0a47d43; the guards of `place`, `465-476` at 6ab54503), or none for a key that
    * stays where it is.
    */
  private def nestingOf(format: ConfigFormat, name: JsonKey): Option[(JsonKey, JsonKey)] =
    if tracingLegacyKeys.contains(name) then Some(HermodTracingKey -> name)
    else if name == applicationNameKey then Some(HermodTracingKey -> traceOptionNodeNameKey)
    else
      val setting = format match
        case ConfigFormat.V2 => false
        case ConfigFormat.V5 => txSubmissionSettingKeys.exists(_._1 == name)
      if setting then Some(networkKey -> name)
      else Section.owning(format, name).map(_.key -> name)

  /** The body's keys, each under the section that owns it (`place`, `465-476`; `587-594` at
    * a0a47d43). Format 2 merges a flat key into a section that states it too, the one placed last
    * winning. Format 5 drops the flat one with a warning, then moves the settings of the
    * transaction submission logic and the Dijkstra genesis to where it reads them.
    */
  private def place(
      format: ConfigFormat,
      body: JsonObject
  ): (JsonObject, Vector[ConfigWarning]) =
    val shadowed = format match
      case ConfigFormat.V2 => Vector.empty
      case ConfigFormat.V5 =>
        body.keys
          .filterNot(tracingObsoleteKeys.contains)
          .flatMap(name =>
            nestingOf(format, name)
              .filter((section, target) =>
                body.get(section) match
                  case Some(JsonValue.Object(o)) => o.contains(target)
                  case _                         => false
              )
              .map((section, target) => name -> ConfigWarning.SectionKeyCollision(section, target))
          )
    // `KeyMap.foldrWithKey place KeyMap.empty`: the last key is placed first.
    val placed = body.toVector.reverse.foldLeft(JsonObject.empty) { case (acc, (name, value)) =>
      if tracingObsoleteKeys.contains(name) || shadowed.exists(_._1 == name) then acc
      else
        val (at, v) = nestingOf(format, name).fold(name -> value)((section, target) =>
          section -> objectOf(JsonObject.singleton(target, value))
        )
        acc.insertWith(mergeValues)(at, v)
    }
    format match
      case ConfigFormat.V2 => (placed, Vector.empty)
      case ConfigFormat.V5 =>
        val (folded, txSubmissionWarnings) = foldTxSubmissionSettings(placed)
        val (moved, dijkstraWarnings) = moveDijkstraGenesis(folded)
        (moved, shadowed.map(_._2) ++ txSubmissionWarnings ++ dijkstraWarnings)
