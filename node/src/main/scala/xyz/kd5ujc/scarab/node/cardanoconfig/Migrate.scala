// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.{Applicative, Eval, Traverse}
import cats.data.NonEmptyList
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{HaskellShow, WordedError}
import xyz.kd5ujc.scarab.ledger.json.{JsonKey, JsonObject, JsonText, JsonValue, Scientific}
import xyz.kd5ujc.scarab.uplc.Schemes

/** cardano-config 2.2.3.0 `Cardano.Configuration.File.Migrate` (`src/Cardano/Configuration/File/
  * Migrate.hs`, 6ab54503), as cardano-node 11.2.4 links it: a configuration document reshaped into
  * the envelope `{ $schema, Version, MinNodeVersion, Configuration }`, every component under its
  * section, renamed keys at their current names and removed ones dropped. It keeps the values as
  * written: no default, no genesis file.
  *
  * The document is aeson's `Value` ([[JsonValue]]), whose objects are maps in `Text` order; the
  * reshape's merges depend on that order (`place` folds the keys from the last). Documents nest
  * without a limit, so the walks over them are [[Schemes.hylo]].
  */
object Migrate:
  /** `currentFormatVersion` (`Schema.hs:372-373` at 6ab54503). */
  val CurrentFormatVersion: Long = 2

  /** `schemaId "config.schema.json"` at the current version's tag (`Schema.hs:412-422` at
    * 6ab54503).
    */
  val SchemaId: String =
    "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v2/schemas/config.schema.json"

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

  /** `migrate` (`93-97`): the renames everywhere, then the reshape, and the warnings of both. */
  def migrate(value: JsonValue): Either[MigrationError, (JsonValue, Vector[ConfigWarning])] =
    val (renamed, renameWarnings) = renameLegacy(value)
    reshape(renamed).map((reshaped, warnings) => (reshaped, renameWarnings ++ warnings))

  private def key(name: String): JsonKey = JsonKey.fromString(name)
  private def text(value: String): JsonValue = JsonValue.String(JsonText.pack(value))
  private def objectOf(fields: JsonObject): JsonValue = JsonValue.Object(fields)

  private def isObject(value: JsonValue): Boolean = value match
    case JsonValue.Object(_) => true
    case _                   => false

  /** `renamedFields` (`126-146`), `(old, current)`, rewritten at every depth. */
  private val renamedFields: List[(JsonKey, JsonKey)] = List(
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
  private def renameLegacy(value: JsonValue): (JsonValue, Vector[ConfigWarning]) =
    def isNoOverride(name: JsonKey, v: JsonValue) =
      mempoolCapacityOverrideKeys.contains(name) && v == noOverride
    def isRemoved(name: JsonKey, v: JsonValue) =
      removedFields.contains(name) && !(name == protocolKey && isObject(v))
    def unfold(v: JsonValue): Layer[JsonValue] = v match
      case JsonValue.Object(fields) =>
        val kept = fields.filter((name, v) => !isNoOverride(name, v))
        val collisions =
          renamedFields.filter((old, current) => kept.contains(old) && kept.contains(current))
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
            val (scopedValue, scopedWarnings) = scoped(name, v)
            ((rename(renamedFields)(name), scopedValue), warnings ++ scopedWarnings)
          }
          (objectOf(JsonObject.fromList(rekeyed.map(_._1))), collisions ++ rekeyed.flatMap(_._2))
        case Layer.Items(items) => (JsonValue.Array(items.map(_._1)), items.flatMap(_._2))
        case Layer.Leaf(leaf)   => (leaf, Vector.empty)
    Schemes.hylo[Layer, JsonValue, (JsonValue, Vector[ConfigWarning])](value)(unfold, fold)

  /** The reshape of one renamed field (`scoped`, `239-243`). */
  private def scoped(name: JsonKey, value: JsonValue): (JsonValue, Vector[ConfigWarning]) =
    if name == acceptedConnectionsLimitKey then
      (renameTopKeys(acceptedConnectionsLimitFields, value), Vector.empty)
    else if name == ledgerDbKey then
      val (renamed, warnings) = renameSnapshotOptions(nestSnapshotOptions(value))
      (nestBackend(renamed), warnings)
    else (value, Vector.empty)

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
  private def isNewer(value: JsonValue): Boolean = value match
    case JsonValue.Number(n) =>
      n.toBoundedInteger(BigInt(Long.MinValue), BigInt(Long.MaxValue))
        .exists(_ > CurrentFormatVersion)
    case _ => false

  private val currentVersion: JsonValue =
    JsonValue.Number(Scientific(BigInt(CurrentFormatVersion), 0))

  /** `reshape` (`378-478`). */
  private def reshape(
      value: JsonValue
  ): Either[MigrationError, (JsonValue, Vector[ConfigWarning])] =
    value match
      case JsonValue.Object(top) =>
        val declared = top.get(VersionKey)
        val version = declared.filter(isNewer).getOrElse(currentVersion)
        val schema =
          if declared.contains(version) then top.get(SchemaKey).getOrElse(text(SchemaId))
          else text(SchemaId)
        val envelopeBody = top.get(ConfigurationKey) match
          case Some(JsonValue.Object(body)) => body
          case _                            => JsonObject.empty
        val siblings = top.filter((name, _) => !envelopeAnnotations.contains(name))
        // `KeyMap.unionWith mergeValues siblings envelopeBody`: inside `Configuration` wins.
        val body = envelopeBody.toVector.foldLeft(siblings) { case (acc, (name, v)) =>
          acc.updated(name, acc.get(name).fold(v)(mergeValues(_, v)))
        }
        val sectionCollisions =
          sectionRenames.filter(s => body.contains(s.previousKey) && body.contains(s.key))
        val warnings =
          siblings.keys.filter(envelopeBody.contains).map(ConfigWarning.EnvelopeKeyCollision(_)) ++
            sectionCollisions.map(s => ConfigWarning.RenamedKeyCollision(s.previousKey, s.key))
        val renamedBody = JsonObject.fromList(
          body.toVector
            .filter((name, _) => !sectionCollisions.exists(_.previousKey == name))
            .map((name, v) => Section.previouslyNamed(name).fold(name)(_.key) -> v)
        )
        val notInline = body.toVector.filter((name, v) =>
          (Section.named(name) orElse Section.previouslyNamed(name)).isDefined && !isObject(v)
        )
        NonEmptyList.fromList(notInline.toList) match
          case Some(sections) => Left(MigrationError.SectionsNotInline(sections))
          case None           =>
            // `KeyMap.foldrWithKey place KeyMap.empty`: the last key is placed first.
            val configuration = renamedBody.toVector.reverse.foldLeft(JsonObject.empty) {
              case (acc, (name, v)) => place(acc, name, v)
            }
            val envelope = JsonObject.fromList(
              List(
                SchemaKey -> schema,
                VersionKey -> version,
                ConfigurationKey -> objectOf(configuration)
              ) ++
                top.get(MinNodeVersionKey).map(MinNodeVersionKey -> _).toList
            )
            Right((objectOf(envelope), warnings))
      case other => Right((other, Vector.empty))

  /** `place` (`465-476`): one key of the body under the section that owns it. */
  private def place(acc: JsonObject, name: JsonKey, value: JsonValue): JsonObject =
    def nestUnderAs(section: JsonKey, target: JsonKey) =
      acc.insertWith(mergeValues)(section, objectOf(JsonObject.singleton(target, value)))
    if tracingObsoleteKeys.contains(name) then acc
    else if tracingLegacyKeys.contains(name) then nestUnderAs(HermodTracingKey, name)
    else if name == applicationNameKey then nestUnderAs(HermodTracingKey, traceOptionNodeNameKey)
    else
      Section.owning(name) match
        case Some(section) => nestUnderAs(section.key, name)
        case None          => acc.insertWith(mergeValues)(name, value)
