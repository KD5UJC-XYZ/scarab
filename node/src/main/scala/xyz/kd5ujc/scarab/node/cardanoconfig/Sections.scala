// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.syntax.all.*
import com.comcast.ip4s.{IpAddress, ipv4}
import xyz.kd5ujc.scarab.codec.{Bytes, HaskellShow}
import xyz.kd5ujc.scarab.ledger.json.{JsonObject, JsonValue, Scientific}
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.network.DiffTime
import xyz.kd5ujc.scarab.node.{LeiosAnnouncementAgeLimits, ReadIp}
import xyz.kd5ujc.scarab.node.cardanoconfig.Codec.*
import xyz.kd5ujc.scarab.node.cardanoconfig.ObjectCodec.{optional, optionalWithDefault, required}

/** The sections of a cardano-config configuration and their codecs, ported from the modules under
  * `src/Cardano/Configuration/File` and `Common.hs` at 6ab54503 (2.2.3.0) and, for what its format
  * changes, at a0a47d43 (5.0.0.0). A codec that differs between the two takes the [[ConfigFormat]].
  * A section's type takes the reference's `f`: `Option` for a section as a file writes it, `Id`
  * once resolution has given every such field a value; a field that may stay unset in both is an
  * `Option` in both. Durations are the `Scientific` of seconds the file writes (`diffTimeCodec`);
  * `realToFrac` to a `DiffTime` is the reader of them.
  */
object Sections:
  type Partial[A] = Option[A]

  private def text: Codec[String] = Text.map(_.asString)

  /** `filePathCodec`: a path, `codec @FilePath`. */
  val filePath: Codec[String] = text

  /** `HasCodec Word64`, `Word32`, `Word` (64 bits), `Int` (64 bits) and `PortNumber` (16 bits):
    * autodocodec 0.6.0.0's `boundedIntegralCodec`.
    */
  val word64: Codec[Word64] = unsigned(64).map(n => Word64.fromUnsigned(n.toLong))
  val word32: Codec[Long] = unsigned(32).map(_.toLong)
  val word16: Codec[Int] = unsigned(16).map(_.toInt)
  val int64: Codec[Long] =
    Integer(Bounds(Some(BigInt(Long.MinValue)), Some(BigInt(Long.MaxValue)))).map(_.toLong)

  /** `diffTimeCodec`: seconds, `scientificCodec`. */
  val seconds: Codec[Scientific] = Number

  // Common.hs -------------------------------------------------------------------------------------

  /** `NodeDatabasePaths`. */
  enum DatabasePaths:
    case Single(path: String)
    case Split(immutable: String, volatile: String)

  /** `HasCodec NodeDatabasePaths` (`Common.hs:60-73` at 6ab54503): a path, or else an object of the
    * two.
    */
  val databasePaths: Codec[DatabasePaths] =
    matchChoice(
      filePath.map(DatabasePaths.Single(_)),
      Object(
        "SplitDB",
        (required("ImmutablePath", filePath), required("VolatilePath", filePath)).mapN(
          DatabasePaths.Split(_, _)
        )
      )
    )

  final case class GrpcTlsFiles(certificate: String, privateKey: String, chain: List[String])

  /** `GrpcEndpoint`: where the gRPC server listens. */
  enum GrpcEndpoint:
    case UnixSocket(path: String)
    case Http(address: IpAddress, port: Int)
    case Https(address: IpAddress, port: Int, tls: GrpcTlsFiles)

  /** `defaultGrpcListenAddress`. */
  val DefaultGrpcListenAddress: IpAddress = ipv4"127.0.0.1"

  /** `ipCodec` (`Common.hs`): `readMaybe` of the text's characters. */
  val ipAddress: Codec[IpAddress] =
    text.emap(s => ReadIp.readCharacters(s).toRight(ConfigRule.IpAddress(s)))

  private final case class GrpcFields(
      socketPath: Option[String],
      listenAddress: Option[IpAddress],
      listenPort: Option[Int],
      certificate: Option[String],
      privateKey: Option[String],
      chain: Option[List[String]]
  )

  /** `toTlsFiles` (`Common.hs`). */
  private def tlsFiles(f: GrpcFields): Either[ConfigRule, Option[GrpcTlsFiles]] =
    (f.certificate, f.privateKey) match
      case (Some(c), Some(k)) => Right(Some(GrpcTlsFiles(c, k, f.chain.getOrElse(Nil))))
      case (None, None) =>
        if f.chain.isDefined then Left(ConfigRule.GrpcChainWithoutPair) else Right(None)
      case _ => Left(ConfigRule.GrpcCertificateAndKeyApart)

  /** `toEndpoint` (`Common.hs`), its cases in the reference's order. */
  private def endpoint(f: GrpcFields): Either[ConfigRule, Option[GrpcEndpoint]] =
    tlsFiles(f).flatMap { tls =>
      val address = f.listenAddress.getOrElse(DefaultGrpcListenAddress)
      (f.socketPath, f.listenAddress, f.listenPort, tls) match
        case (Some(_), Some(_), _, _)       => Left(ConfigRule.GrpcSocketAndAddress)
        case (Some(_), _, Some(_), _)       => Left(ConfigRule.GrpcSocketAndPort)
        case (Some(_), _, _, Some(_))       => Left(ConfigRule.GrpcSocketAndTls)
        case (Some(path), None, None, None) => Right(Some(GrpcEndpoint.UnixSocket(path)))
        case (None, Some(_), None, _)       => Left(ConfigRule.GrpcAddressWithoutPort)
        case (None, _, None, Some(_))       => Left(ConfigRule.GrpcTlsWithoutPort)
        case (None, _, Some(port), Some(files)) =>
          Right(Some(GrpcEndpoint.Https(address, port, files)))
        case (None, _, Some(port), None) => Right(Some(GrpcEndpoint.Http(address, port)))
        case (None, None, None, None)    => Right(None)
    }

  /** `grpcEndpointObjectCodec` (`Common.hs`). */
  val grpcEndpoint: ObjectCodec[Option[GrpcEndpoint]] =
    (
      optional("GrpcSocketPath", filePath),
      optional("GrpcListenAddress", ipAddress),
      optional("GrpcListenPort", word16),
      optional("GrpcTlsCertificateFile", filePath),
      optional("GrpcTlsPrivateKeyFile", filePath),
      optional("GrpcTlsChainCertificateFiles", ArrayOf(filePath).map(_.toList))
    ).mapN(GrpcFields.apply).emap(endpoint)

  // File/Storage.hs -------------------------------------------------------------------------------

  final case class SnapshotOptions(
      interval: Option[Word64],
      offset: Option[Word64],
      rateLimit: Option[Word64],
      minDelay: Option[Word64],
      maxDelay: Option[Word64],
      numOfDiskSnapshots: Option[Word64]
  )

  /** `mithrilSnapshotOptions`. */
  val MithrilSnapshotOptions: SnapshotOptions =
    def w(n: Long) = Some(Word64.fromUnsigned(n))
    SnapshotOptions(w(86400), w(0), w(600), w(300), w(21600), w(2))

  enum SnapshotPolicy:
    case Mithril
    case Custom(options: SnapshotOptions)

  enum LedgerDbBackend:
    case V2InMemory
    case V2Lsm(databasePath: Option[String], exportPath: Option[String])

  final case class LedgerDb(
      snapshots: Option[SnapshotPolicy],
      queryBatchSize: Option[Word64],
      backend: Option[LedgerDbBackend]
  )

  private val snapshotInterval: Codec[Word64] =
    word64.emap(w => Either.cond(!w.isZero, w, ConfigRule.NonPositiveInterval))

  /** `HasCodec SnapshotOptions`, with `validateDelays`. */
  val snapshotOptions: Codec[SnapshotOptions] =
    Object(
      "SnapshotOptions",
      (
        optional("Interval", snapshotInterval),
        optional("Offset", word64),
        optional("RateLimit", word64),
        optional("MinDelay", word64),
        optional("MaxDelay", word64),
        optional("NumOfDiskSnapshots", word64)
      ).mapN(SnapshotOptions.apply)
    ).emap { so =>
      (so.minDelay, so.maxDelay) match
        case (Some(lo), Some(hi)) if lo.toBigInt > hi.toBigInt =>
          Left(ConfigRule.DelayRange(lo.toBigInt, hi.toBigInt))
        case _ => Right(so)
    }

  val snapshotPolicy: Codec[SnapshotPolicy] =
    matchChoice(
      literalValue(SnapshotPolicy.Mithril, "Mithril"),
      snapshotOptions.map(SnapshotPolicy.Custom(_))
    )

  val ledgerDbBackend: Codec[LedgerDbBackend] =
    matchChoice(
      literalValue(LedgerDbBackend.V2InMemory, "V2InMemory"),
      Object(
        "V2LSM",
        required(
          "LSM",
          Object(
            "LSMOptions",
            (optional("DatabasePath", filePath), optional("ExportPath", filePath)).mapN(
              LedgerDbBackend.V2Lsm(_, _)
            )
          )
        )
      )
    )

  val ledgerDb: Codec[LedgerDb] =
    Object(
      "LedgerDB",
      (
        optional("Snapshots", snapshotPolicy),
        optional("QueryBatchSize", word64),
        optional("Backend", ledgerDbBackend)
      ).mapN(LedgerDb.apply)
    )

  final case class Storage[F[_]](databasePath: F[DatabasePaths], ledgerDb: F[LedgerDb])

  val storage: Codec[Storage[Partial]] =
    Object(
      "StorageConfiguration",
      (optional("DatabasePath", databasePaths), optional("LedgerDB", ledgerDb)).mapN(
        Storage[Partial](_, _)
      )
    )

  // File/Consensus.hs -----------------------------------------------------------------------------

  final case class GenesisConfigFlags(
      enableCsj: Boolean,
      enableLoEAndGdd: Boolean,
      enableLoP: Boolean,
      blockFetchGracePeriod: Option[Scientific],
      bucketCapacity: Option[BigInt],
      bucketRate: Option[BigInt],
      csjJumpSize: Option[Word64],
      gddRateLimit: Option[Scientific]
  )

  /** `def :: GenesisConfigFlags`. */
  val DefaultGenesisConfigFlags: GenesisConfigFlags =
    GenesisConfigFlags(true, true, true, None, None, None, None, None)

  enum ConsensusMode:
    case Praos
    case Genesis(flags: GenesisConfigFlags)

  /** `HasCodec GenesisConfigFlags`; `Integer` is `integerCodec`, unbounded but for the safety
    * bounds.
    */
  val genesisConfigFlags: Codec[GenesisConfigFlags] =
    Object(
      "GenesisConfigFlags",
      (
        optionalWithDefault("EnableCSJ", Bool, true),
        optionalWithDefault("EnableLoEAndGDD", Bool, true),
        optionalWithDefault("EnableLoP", Bool, true),
        optional("BlockFetchGracePeriod", seconds),
        optional("BucketCapacity", Integer(Bounds(None, None))),
        optional("BucketRate", Integer(Bounds(None, None))),
        optional("CSJJumpSize", word64),
        optional("GDDRateLimit", seconds)
      ).mapN(GenesisConfigFlags.apply)
    )

  private enum ModeName:
    case Praos, Genesis

  /** `preparedForging` is format 5's; format 2 has no such setting and leaves it unset. */
  final case class Consensus[F[_]](mode: F[ConsensusMode], preparedForging: Option[Boolean])

  /** The mode and its options, with `toConfig` (`toMode` at a0a47d43). */
  private val consensusMode: ObjectCodec[Option[ConsensusMode]] =
    (
      optional(
        "ConsensusMode",
        stringConst(ModeName.Praos -> "PraosMode", ModeName.Genesis -> "GenesisMode")
      ),
      optional("LowLevelGenesisOptions", genesisConfigFlags)
    ).tupled.emap {
      case (Some(ModeName.Genesis), flags) =>
        Right(Some(ConsensusMode.Genesis(flags.getOrElse(DefaultGenesisConfigFlags))))
      case (_, Some(_))                 => Left(ConfigRule.GenesisOptionsWithoutGenesisMode)
      case (None, None)                 => Right(None)
      case (Some(ModeName.Praos), None) => Right(Some(ConsensusMode.Praos))
    }

  /** `HasCodec (ConsensusConfiguration StrictMaybe)` (`File/Consensus.hs`). */
  def consensus(format: ConfigFormat): Codec[Consensus[Partial]] =
    val preparedForging: ObjectCodec[Option[Boolean]] = format match
      case ConfigFormat.V2 => ObjectCodec.Pure(None)
      case ConfigFormat.V5 => optional("PreparedForging", Bool)
    Object(
      "ConsensusConfiguration",
      (consensusMode, preparedForging).mapN(Consensus[Partial](_, _))
    )

  // File/Protocol.hs ------------------------------------------------------------------------------

  /** A Blake2b-256 hash: its 32 bytes. */
  final case class Hash(bytes: Bytes)

  /** `hashCodec` (`File/Protocol.hs:44-50` at 6ab54503): `hashFromTextAsHex` of
    * cardano-crypto-class, base16-bytestring's `decode` of the text, either case, then exactly the
    * 32 bytes of the hash.
    */
  val hash: Codec[Hash] =
    text.emap(s =>
      Bytes.fromHex(s).toOption.filter(_.size == 32).map(Hash(_)).toRight(ConfigRule.InvalidHash)
    )

  final case class Hashed(file: String, hash: Hash)
  final case class MaybeHashed(file: String, hash: Option[Hash])

  enum RequiresNetworkMagic:
    case RequiresNoMagic, RequiresMagic

  final case class ByronGenesis(file: Hashed, requiresNetworkMagic: Option[RequiresNetworkMagic])

  private def hashedGenesis(keys: GenesisKeys): ObjectCodec[Hashed] =
    (required(keys.file, filePath), required(keys.hash, hash)).mapN(Hashed(_, _))

  def optionalHashedGenesis(keys: GenesisKeys): ObjectCodec[Option[Hashed]] =
    (optional(keys.file, filePath), optional(keys.hash, hash)).tupled.emap {
      case (None, None)       => Right(None)
      case (Some(f), Some(h)) => Right(Some(Hashed(f, h)))
      case (Some(_), None)    => Left(ConfigRule.HashRequired(keys))
      case (None, Some(_))    => Left(ConfigRule.HashWithoutFile(keys))
    }

  /** `shownBoundedEnumCodec` of an enum: its constructors' names, in `[minBound .. maxBound]`
    * order.
    */
  private def shownEnum[A](first: A, rest: A*): Codec[A] =
    stringConst(first -> first.toString, rest.map(v => v -> v.toString)*)

  /** `dijkstra` is format 5's, which requires it; format 2 names the file under `Testing`
    * ([[Testing.experimentalGenesis]]) and leaves it unset here.
    */
  final case class Protocol[F[_]](
      byron: ByronGenesis,
      shelley: Hashed,
      alonzo: Hashed,
      conway: Hashed,
      dijkstra: Option[Hashed],
      startAsNonProducingNode: F[Boolean],
      checkpoints: Option[MaybeHashed]
  )

  def protocol(format: ConfigFormat): Codec[Protocol[Partial]] =
    val dijkstra: ObjectCodec[Option[Hashed]] = format match
      case ConfigFormat.V2 => ObjectCodec.Pure(None)
      case ConfigFormat.V5 => hashedGenesis(GenesisKeys.Dijkstra).map(Some(_))
    Object(
      "ProtocolConfiguration",
      (
        (
          hashedGenesis(GenesisKeys.Byron),
          optional(
            "RequiresNetworkMagic",
            shownEnum(RequiresNetworkMagic.RequiresNoMagic, RequiresNetworkMagic.RequiresMagic)
          )
        )
          .mapN(ByronGenesis(_, _)),
        hashedGenesis(GenesisKeys.Shelley),
        hashedGenesis(GenesisKeys.Alonzo),
        hashedGenesis(GenesisKeys.Conway),
        dijkstra,
        optional("StartAsNonProducingNode", Bool),
        (optional("CheckpointsFile", filePath), optional("CheckpointsFileHash", hash)).mapN(
          (f, h) => f.map(MaybeHashed(_, h))
        )
      ).mapN(Protocol[Partial].apply)
    )

  // File/Network.hs -------------------------------------------------------------------------------

  enum DiffusionMode:
    case InitiatorOnly, InitiatorAndResponder

  enum ResponderCoreAffinityPolicy:
    case NoResponderCoreAffinity, ResponderCoreAffinity

  /** `NodeTxSubmissionConfig`: the transaction submission window, and how many ids to ask for at a
    * time.
    */
  final case class TxSubmissionWindow(maxUnacknowledged: Int, maxToRequest: Int)

  object TxSubmissionWindow:
    /** `defaultNodeTxSubmissionConfig` (ouroboros-network e1d9cb90
      * `cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs`).
      */
    val Default: TxSubmissionWindow = TxSubmissionWindow(10, 10)

  /** `TxSubmissionLogic` (`File/Network.hs:108-111` at a0a47d43). Format 2 names the version alone
    * (`TxSubmissionLogicVersion`), so its V2 states no window.
    */
  enum TxSubmissionLogic:
    case V1
    case V2(window: Option[TxSubmissionWindow])

  final case class AcceptedConnectionsLimit[F[_]](
      hard: F[Long],
      soft: F[Long],
      delay: F[Scientific]
  )

  final case class Network[F[_]](
      diffusionMode: F[DiffusionMode],
      maxConcurrencyBulkSync: F[Word64],
      maxConcurrencyDeadline: F[Word64],
      protocolIdleTimeout: F[Scientific],
      timeWaitTimeout: F[Scientific],
      egressPollInterval: F[Scientific],
      chainSyncIdleTimeout: F[Scientific],
      acceptedConnectionsLimit: AcceptedConnectionsLimit[F],
      deadlineTargets: PeerTargets[Option],
      syncTargets: PeerTargets[F],
      minBigLedgerPeersForTrustedState: F[Long],
      peerSharing: Option[Boolean],
      responderCoreAffinityPolicy: F[ResponderCoreAffinityPolicy],
      experimentalProtocolsEnabled: F[Boolean],
      txSubmissionLogic: F[TxSubmissionLogic],
      txSubmissionInitDelay: F[Scientific]
  )

  /** The seven peer selection targets of one kind, `Deadline` or `Sync`, in the codec's order. */
  final case class PeerTargets[F[_]](
      root: F[Long],
      known: F[Long],
      established: F[Long],
      active: F[Long],
      knownBigLedger: F[Long],
      establishedBigLedger: F[Long],
      activeBigLedger: F[Long]
  )

  private def peerTargets(kind: String): ObjectCodec[PeerTargets[Partial]] =
    (
      optional(s"${kind}TargetNumberOfRootPeers", int64),
      optional(s"${kind}TargetNumberOfKnownPeers", int64),
      optional(s"${kind}TargetNumberOfEstablishedPeers", int64),
      optional(s"${kind}TargetNumberOfActivePeers", int64),
      optional(s"${kind}TargetNumberOfKnownBigLedgerPeers", int64),
      optional(s"${kind}TargetNumberOfEstablishedBigLedgerPeers", int64),
      optional(s"${kind}TargetNumberOfActiveBigLedgerPeers", int64)
    ).mapN(PeerTargets[Partial].apply)

  /** `acceptedConnectionsLimitField`: absent is all three unset. */
  private val acceptedConnectionsLimit: ObjectCodec[AcceptedConnectionsLimit[Partial]] =
    optional(
      "AcceptedConnectionsLimit",
      Object(
        "AcceptedConnectionsLimit",
        (optional("HardLimit", word32), optional("SoftLimit", word32), optional("Delay", seconds))
          .mapN(AcceptedConnectionsLimit[Partial](_, _, _))
      )
    ).map(_.getOrElse(AcceptedConnectionsLimit[Partial](None, None, None)))

  /** `txIdCountCodec` (a0a47d43 `File/Network.hs`): at least 1, and a `Word16`. */
  private val txIdCount: Codec[Int] =
    Integer(Bounds(Some(BigInt(1)), Some(BigInt(65535)))).map(_.toInt)

  /** Format 2's `TxSubmissionLogicVersion` (`shownBoundedEnumCodec`), or format 5's
    * `HasCodec TxSubmissionLogic`: `"V1"`, or an object of `V2` and its settings.
    */
  private def txSubmissionLogic(format: ConfigFormat): ObjectCodec[Option[TxSubmissionLogic]] =
    format match
      case ConfigFormat.V2 =>
        optional(
          "TxSubmissionLogicVersion",
          stringConst(
            TxSubmissionLogic.V1 -> "TxSubmissionLogicV1",
            TxSubmissionLogic.V2(None) -> "TxSubmissionLogicV2"
          )
        )
      case ConfigFormat.V5 =>
        val default = TxSubmissionWindow.Default
        val window = Object(
          "NodeTxSubmissionConfig",
          (
            optionalWithDefault("MaxUnacknowledgedTxIds", txIdCount, default.maxUnacknowledged),
            optionalWithDefault("MaxTxIdsToRequest", txIdCount, default.maxToRequest)
          ).mapN(TxSubmissionWindow(_, _))
        )
        optional(
          "TxSubmissionLogic",
          matchChoice[TxSubmissionLogic](
            literalValue(TxSubmissionLogic.V1, "V1"),
            Object(
              "TxSubmissionLogicV2",
              required("V2", window).map(w => TxSubmissionLogic.V2(Some(w)))
            )
          )
        )

  def network(format: ConfigFormat): Codec[Network[Partial]] =
    Object(
      "NetworkConfiguration",
      (
        optional(
          "DiffusionMode",
          stringConst(
            DiffusionMode.InitiatorOnly -> "InitiatorOnly",
            DiffusionMode.InitiatorAndResponder -> "InitiatorAndResponder"
          )
        ),
        optional("MaxConcurrencyBulkSync", word64),
        optional("MaxConcurrencyDeadline", word64),
        optional("ProtocolIdleTimeout", seconds),
        optional("TimeWaitTimeout", seconds),
        optional("EgressPollInterval", seconds),
        optional("ChainSyncIdleTimeout", seconds),
        acceptedConnectionsLimit,
        peerTargets("Deadline"),
        peerTargets("Sync"),
        optional("MinBigLedgerPeersForTrustedState", int64),
        optional("PeerSharing", Bool),
        optional(
          "ResponderCoreAffinityPolicy",
          shownEnum(
            ResponderCoreAffinityPolicy.NoResponderCoreAffinity,
            ResponderCoreAffinityPolicy.ResponderCoreAffinity
          )
        ),
        optional("ExperimentalProtocolsEnabled", Bool),
        txSubmissionLogic(format),
        optional("TxSubmissionInitDelay", seconds)
      ).mapN(Network[Partial].apply)
    )

  final case class LocalConnections[F[_]](
      socketPath: Option[String],
      enableGrpc: F[Boolean],
      grpcEndpoint: Option[GrpcEndpoint]
  )

  val localConnections: Codec[LocalConnections[Partial]] =
    Object(
      "LocalConnectionsConfig",
      (optional("SocketPath", filePath), optional("EnableGrpc", Bool), grpcEndpoint).mapN(
        LocalConnections[Partial](_, _, _)
      )
    )

  // File/Mempool.hs -------------------------------------------------------------------------------

  final case class Mempool[F[_]](
      capacityOverride: Option[Word64],
      timeoutSoft: F[Scientific],
      timeoutHard: F[Scientific],
      timeoutCapacity: F[Scientific]
  )

  val mempool: Codec[Mempool[Partial]] =
    Object(
      "MempoolConfiguration",
      (
        optional("CapacityBytesOverride", word64),
        optional("MempoolTimeoutSoft", seconds),
        optional("MempoolTimeoutHard", seconds),
        optional("MempoolTimeoutCapacity", seconds)
      ).mapN(Mempool[Partial].apply)
    )

  // File/Testing.hs -------------------------------------------------------------------------------

  /** An era's `Test<Era>HardForkAtEpoch` and `Test<Era>HardForkAtVersion`. */
  final case class HardForkAt(epoch: Option[Word64], version: Option[Word64])

  /** `experimentalGenesis` is format 2's; format 5 names the file under `Protocol`
    * ([[Protocol.dijkstra]]) and leaves it unset here.
    */
  final case class Testing[F[_]](
      experimentalHardForksEnabled: F[Boolean],
      shelley: HardForkAt,
      allegra: HardForkAt,
      mary: HardForkAt,
      alonzo: HardForkAt,
      babbage: HardForkAt,
      conway: HardForkAt,
      dijkstra: HardForkAt,
      experimentalGenesis: Option[Hashed]
  )

  private def hardForkAt(era: String): ObjectCodec[HardForkAt] =
    (
      optional(s"Test${era}HardForkAtEpoch", word64),
      optional(s"Test${era}HardForkAtVersion", word64)
    )
      .mapN(HardForkAt(_, _))

  def testing(format: ConfigFormat): Codec[Testing[Partial]] =
    val experimentalGenesis: ObjectCodec[Option[Hashed]] = format match
      case ConfigFormat.V2 => optionalHashedGenesis(GenesisKeys.Dijkstra)
      case ConfigFormat.V5 => ObjectCodec.Pure(None)
    Object(
      "TestingConfiguration",
      (
        optional("ExperimentalHardForksEnabled", Bool),
        hardForkAt("Shelley"),
        hardForkAt("Allegra"),
        hardForkAt("Mary"),
        hardForkAt("Alonzo"),
        hardForkAt("Babbage"),
        hardForkAt("Conway"),
        hardForkAt("Dijkstra"),
        experimentalGenesis
      ).mapN(Testing[Partial].apply)
    )

  // File/Peras.hs and File/Leios.hs (a0a47d43) -----------------------------------------------------

  final case class Peras[F[_]](enabled: F[Boolean])

  val peras: Codec[Peras[Partial]] =
    Object("PerasConfiguration", optional("PerasEnabled", Bool).map(Peras[Partial](_)))

  /** `LeiosConfiguration`: each option left out is the consensus default's, so the section as a
    * file writes it is also the resolved one.
    */
  final case class Leios(announcementAgeLimits: Option[LeiosAnnouncementAgeLimits])

  /** `nonNegativeDiffTimeCodec` (`Basic.hs:61-66` at a0a47d43), and the `realToFrac` to the
    * `DiffTime` the limits are compared as.
    */
  private val nonNegativeSeconds: Codec[DiffTime] =
    NonNegativeNumber.emap(s => Adapter.diffTime(s).leftMap(ConfigRule.AgeOutOfRange(_)))

  val leios: Codec[Leios] =
    Object(
      "LeiosConfiguration",
      optional(
        "AnnouncementAgeLimits",
        Object(
          "AnnouncementAgeLimits",
          (required("Send", nonNegativeSeconds), required("Receive", nonNegativeSeconds)).tupled
        ).emap((send, receive) =>
          LeiosAnnouncementAgeLimits.of(send, receive).leftMap(ConfigRule.AnnouncementAges(_))
        )
      ).map(Leios(_))
    )

  /** The sections format 5 adds. */
  final case class Added[F[_]](peras: Peras[F], leios: Leios)

  // File/Tracing.hs ------------------------------------------------------------------------------

  /** `TracingConfigSource`: `HermodTracing` as a path to a file of its own, or the object inline.
    */
  enum TracingSource:
    case File(path: String)
    case Inline(options: JsonObject)

  /** `HasCodec TracingConfiguration`: the configuration's optional `HermodTracing`, a path or else
    * an object of any values (`inlineObjectCodec`, `mapCodec valueCodec`). The reader runs it on
    * the whole configuration as the section `Tracing` (`runCodec "Tracing"`).
    */
  val tracing: Codec[Option[TracingSource]] =
    Object(
      "TracingConfiguration",
      optional(
        "HermodTracing",
        matchChoice(
          filePath.map(TracingSource.File(_)),
          ObjectOfValues.map(TracingSource.Inline(_))
        )
      )
    )

  /** The sections as a file writes them, read in `parseConfigurationBody` 's order; `added` is none
    * in format 2, which has no such section.
    */
  final case class FromFile(
      storage: Storage[Partial],
      consensus: Consensus[Partial],
      protocol: Protocol[Partial],
      network: Network[Partial],
      localConnections: LocalConnections[Partial],
      mempool: Mempool[Partial],
      testing: Testing[Partial],
      added: Option[Added[Partial]]
  )

  /** A section that did not parse: its name and the failure, as `runCodec` reports it
    * (`File/Merge.hs:70-79` at 6ab54503), a `ConfigurationParsingError` with no file, shown as
    * `File/Error.hs:35-43` shows it.
    */
  final case class SectionFailure(section: Section, failure: Failure):
    def message: String =
      s"Error parsing the cardano-node configuration (section ${HaskellShow.text(section.name)}) in the main " +
        s"configuration file:\n  Error in ${PathElement.format(failure.path)}: ${failure.instanceMessage}"

  /** `parseSection` (`File/Merge.hs` at 6ab54503): `sectionUserLayer`, the section's object or an
    * empty one when it is absent, refusing any other value under its key; then the section's codec.
    */
  def parse[A](
      configuration: JsonObject,
      section: Section,
      codec: Codec[A]
  ): Either[SectionFailure, A] =
    configuration.get(section.key) match
      case None                      => decode(configuration, section, codec)
      case Some(JsonValue.Object(_)) => decode(configuration, section, codec)
      case Some(_) =>
        Left(
          SectionFailure(
            section,
            Failure(List(PathElement.Key(section.key)), Reason.Rule(ConfigRule.SectionNotInline))
          )
        )

  /** `decodeSection` (`File/Merge.hs:193-201` at 6ab54503), which resolution reads the merge with:
    * the section's value, or an empty object when it is absent, through the section's codec.
    */
  def decode[A](
      configuration: JsonObject,
      section: Section,
      codec: Codec[A]
  ): Either[SectionFailure, A] =
    codec
      .decode(configuration.get(section.key).getOrElse(JsonValue.Object(JsonObject.empty)))
      .leftMap(SectionFailure(section, _))

  /** `parseConfigurationBody` 's `parseSection` s (`File.hs:308-315` at 6ab54503, `:314-323` at
    * a0a47d43), in its order.
    */
  def read(
      format: ConfigFormat,
      configuration: JsonObject
  ): Either[SectionFailure, FromFile] =
    for
      s <- parse(configuration, Section.Storage, storage)
      c <- parse(configuration, Section.Consensus, consensus(format))
      p <- parse(configuration, Section.Protocol, protocol(format))
      n <- parse(configuration, Section.Network, network(format))
      l <- parse(configuration, Section.LocalConnections, localConnections)
      m <- parse(configuration, Section.Mempool, mempool)
      t <- parse(configuration, Section.Testing, testing(format))
      added <- format match
        case ConfigFormat.V2 => Right(None)
        case ConfigFormat.V5 =>
          (parse(configuration, Section.Peras, peras), parse(configuration, Section.Leios, leios))
            .mapN((peras, leios) => Some(Added[Partial](peras, leios)))
    yield FromFile(s, c, p, n, l, m, t, added)
