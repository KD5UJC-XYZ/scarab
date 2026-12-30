// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigNumberField, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.{FromJson, NumberError}
import xyz.kd5ujc.scarab.ledger.state.Word64
import cats.syntax.all.*
import scala.concurrent.duration.*
import io.circe.{Decoder, HCursor, Json, JsonObject, parser}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{
  Era,
  NtcVersionOffer,
  NtcVersionTable,
  NtnVersion,
  NtnVersionTable
}
import xyz.kd5ujc.scarab.network.{AcceptedConnectionsLimit, DiffTime, OutboundLimit, Word32}
import xyz.kd5ujc.scarab.network.selection.{ConsensusMode, DiffusionMode, Targets}
import xyz.kd5ujc.scarab.node.mempool.MempoolTimeouts

/** The genesis files a configuration names (`ByronGenesisFile` or the older `GenesisFile`,
  * `ShelleyGenesisFile`, `AlonzoGenesisFile`, `ConwayGenesisFile`, and, where the build reads
  * Dijkstra's keys, `DijkstraGenesisFile`, plus the optional `CheckpointsFile`), as written. The
  * reference resolves a relative name against the directory of the configuration file.
  */
final case class GenesisFiles(
    byron: String,
    shelley: String,
    alonzo: String,
    conway: String,
    dijkstra: Option[String] = None,
    checkpoints: Option[String] = None
):
  /** Every name, as written. */
  def all: List[String] = List(byron, shelley, alonzo, conway) ++ dijkstra ++ checkpoints

object GenesisFiles:
  /** The names a genesis directory (`--genesis-dir`) uses. */
  val standard: GenesisFiles =
    GenesisFiles(
      "byron-genesis.json",
      "shelley-genesis.json",
      "alonzo-genesis.json",
      "conway-genesis.json"
    )

  /** The Dijkstra genesis's name in a genesis directory, under a build that always reads one. */
  val StandardDijkstra: String = "dijkstra-genesis.json"

/** The hashes a configuration lists (`ByronGenesisHash`, `ShelleyGenesisHash`, `AlonzoGenesisHash`,
  * `ConwayGenesisHash`, `DijkstraGenesisHash`, `CheckpointsFileHash`). The Byron hash is that of
  * the canonical JSON of the file, the others the blake2b-256 of the file's bytes.
  */
final case class GenesisHashes(
    byron: Option[Bytes] = None,
    shelley: Option[Bytes] = None,
    alonzo: Option[Bytes] = None,
    conway: Option[Bytes] = None,
    dijkstra: Option[Bytes] = None,
    checkpoints: Option[Bytes] = None
)

/** The targets of the peer governor a configuration overrides (`TargetNumberOfRootPeers` and the
  * six that follow, `Cardano.Node.Configuration.POM` 378-391); an absent key leaves the default of
  * the node's role. Each is a machine `Int`, 64 bits wide (`pncDeadlineTargetOfRootPeers` and the
  * others, `cardano-node/src/Cardano/Node/Configuration/POM.hs:276-289` at cardano-node 11.1.3,
  * `:278-291` at 11.2.1 and `:290-303` at b9c1dbea), checked for sanity as such
  * ([[Targets.validated]]).
  */
final case class PeerTargetOverrides(
    root: Option[Long] = None,
    known: Option[Long] = None,
    established: Option[Long] = None,
    active: Option[Long] = None,
    knownBig: Option[Long] = None,
    establishedBig: Option[Long] = None,
    activeBig: Option[Long] = None
):
  /** The defaults with these replaced, if the result is sane. */
  def apply(
      defaults: xyz.kd5ujc.scarab.network.selection.Targets
  ): Either[ConfigError, xyz.kd5ujc.scarab.network.selection.Targets] =
    xyz.kd5ujc.scarab.network.selection.Targets
      .validated(
        root.getOrElse(defaults.root),
        known.getOrElse(defaults.known),
        established.getOrElse(defaults.established),
        active.getOrElse(defaults.active),
        knownBig.getOrElse(defaults.knownBig),
        establishedBig.getOrElse(defaults.establishedBig),
        activeBig.getOrElse(defaults.activeBig)
      )
      .leftMap(p => ConfigError(ConfigProblem.PeerTargets(p)))

/** The remaining configuration keys the node reads or records. What it does not act on is kept so
  * the log can say what was configured; `unsupported` lists the settings that ask for something the
  * node does not implement.
  *
  * @param lastKnownBlockVersion
  *   `LastKnownBlockVersion-Major`, `-Minor`, `-Alt`: the Byron block version the node supports,
  *   the major and minor a `Word16` and the alternative a `Word8`
  *   (`npcByronSupportedProtocolVersionMajor` and the others,
  *   `cardano-node/src/Cardano/Node/Types.hs:267-269` at cardano-node 11.1.3, `:268-270` at 11.2.1
  *   and `:271-273` at b9c1dbea).
  * @param mempoolCapacityBytes
  *   `MempoolCapacityBytesOverride` as a number of bytes, a `Word32` (`NoOverride` is `None`).
  * @param hardForkVersions
  *   `Test<Era>HardForkAtVersion`: hard forks triggered by a protocol version.
  * @param peerTargets
  *   `TargetNumberOf...Peers`: the governor's targets, when the file sets any.
  * @param syncPeerTargets
  *   `SyncTargetNumberOf...Peers`: Genesis-mode sync targets, when the file sets any.
  * @param minBigLedgerPeersForTrustedState
  *   `MinBigLedgerPeersForTrustedState`, a `NumberOfBigLedgerPeers`: a machine `Int`, 64 bits wide.
  * @param maxConcurrencyDeadline
  *   `MaxConcurrencyDeadline` (`POM.hs` 345): the target number of active fetching peers in
  *   deadline mode, a `Word` (`MaxConcurrencyDeadline`,
  *   `cardano-node/src/Cardano/Node/Types.hs:122-125` at cardano-node 11.1.3, `:123-126` at 11.2.1
  *   and b9c1dbea); preferred-peer handover follows the reference. Absent is the default, 1
  *   ([[ConfigSettings.deadlineConcurrency]]).
  * @param maxConcurrencyBulkSync
  *   `MaxConcurrencyBulkSync`: the corresponding bulk-sync target, a `Word` too (`Types.hs:117-120`
  *   at 11.1.3, `:118-121` at 11.2.1 and b9c1dbea; default 1).
  * @param acceptedConnectionsLimit
  *   `AcceptedConnectionsLimit` (`POM.hs` 373-375, cardano-node 11.1.3): an object with
  *   `hardLimit`, `softLimit` and `delay` (seconds), all three required when present
  *   (`Ouroboros/Network/OrphanInstances.hs` `FromJSON AcceptedConnectionsLimit`); absent is the
  *   reference's default, hard 512, soft 384, delay 5 s.
  * @param startAsNonProducingNode
  *   `StartAsNonProducingNode` (`POM.hs` 325, cardano-node 11.1.3): start with forging disabled;
  *   absent is the reference's default, false (`POM.hs` 738), and the command line's flag wins
  *   (`Main.Options.startsNonProducing`).
  * @param maxOutboundConnections
  *   `MaxOutboundConnections`: the opt-in outbound limit, a positive number of connections
  *   ([[OutboundLimit]]); `--max-outbound` wins over it. Not a key of the reference, which has no
  *   outbound limit; absent, the node has none either.
  * @param mempoolTimeouts
  *   `MempoolTimeoutSoft`, `MempoolTimeoutHard` and `MempoolTimeoutCapacity` (`POM.hs` 400-402,
  *   889-897, cardano-node 11.1.3): numbers of seconds, all three or none; none is the reference's
  *   defaults, 1, 1.5 and 5 ([[mempool.MempoolTimeouts]]).
  * @param rpc
  *   `EnableRpc` and the keys beside it ([[RpcSettings]]): read for what the reference refuses.
  * @param network
  *   What only the `11.2` and `12.0` builds read of the network's settings ([[NetworkSettings]]).
  */
final case class ConfigSettings(
    protocol: String = "Cardano",
    lastKnownBlockVersion: Option[(Int, Int, Int)] = None,
    experimentalHardForksEnabled: Boolean = false,
    experimentalProtocolsEnabled: Boolean = false,
    consensusMode: ConsensusMode = ConsensusMode.PraosMode,
    peerSharing: Option[Boolean] = None,
    diffusionMode: Option[DiffusionMode] = None,
    socketPath: Option[String] = None,
    databasePath: Option[String] = None,
    mempoolCapacityBytes: Option[Word32] = None,
    hardForkVersions: Map[Era, BigInt] = Map.empty,
    peerTargets: PeerTargetOverrides = PeerTargetOverrides(),
    syncPeerTargets: PeerTargetOverrides = PeerTargetOverrides(),
    minBigLedgerPeersForTrustedState: Long = 5,
    maxConcurrencyDeadline: Option[Word64] = None,
    maxConcurrencyBulkSync: Option[Word64] = None,
    genesis: GenesisSettings = GenesisSettings(),
    acceptedConnectionsLimit: AcceptedConnectionsLimit = AcceptedConnectionsLimit.default,
    dijkstraHardForkEpoch: Option[BigInt] = None,
    dijkstraHardForkVersion: Option[BigInt] = None,
    leios: LeiosSettings = LeiosSettings(),
    ledgerDb: LedgerDbSettings = LedgerDbSettings(),
    startAsNonProducingNode: Option[Boolean] = None,
    maxOutboundConnections: Option[OutboundLimit.Connections] = None,
    mempoolTimeouts: MempoolTimeouts = MempoolTimeouts.default,
    rpc: RpcSettings = RpcSettings.Disabled,
    network: NetworkSettings = NetworkSettings()
):
  /** The highest node-to-node version the node offers and accepts under the build's version table
    * `table`: its latest released one unless `ExperimentalProtocolsEnabled` is set, as the
    * reference's `limitToLatestReleasedVersion`, then its latest.
    */
  def maxNtnVersion(table: NtnVersionTable): NtnVersion =
    table.maximum(experimentalProtocols = experimentalProtocolsEnabled)

  /** The node-to-client versions the node offers and accepts under `build`: its build's table, up
    * to its latest released one unless `ExperimentalProtocolsEnabled` is set, as the reference's
    * `limitToLatestReleasedVersion` (cardano-node 644be620
    * `cardano-node/src/Cardano/Node/Run.hs:592-602`).
    */
  def ntcVersionOffer(build: ReferenceBuild): NtcVersionOffer =
    NtcVersionOffer.of(
      NtcVersionTable.of(build),
      experimentalProtocols = experimentalProtocolsEnabled
    )

  /** The greatest protocol version the node declares it handles under `build`
    * (`cardanoProtocolVersion`, `Cardano.Node.Protocol.Cardano`: lines 182-184 at cardano-node
    * 11.1.3, 192-194 at b004fe0c and 11.2.4): 12.0 with `ExperimentalHardForksEnabled` in every
    * build; without it 11.2 in the 11.1 build (cardano-node 11.1.3), 11.6 in the 11.2 build
    * (cardano-node 11.2.4) and in the Leios build (cardano-node 644be620, lines 192-194). Forged
    * headers carry it in every Shelley-based era: the block configs of every era take it
    * (ouroboros-consensus 82ecba32 `Cardano/Node.hs:703-830`; 2416493b `Cardano/Node.hs:605-737`,
    * Dijkstra's at 732-737) and `forgeShelleyBlock` writes `shelleyProtocolVersion` of the block
    * config (82ecba32 `Shelley/Ledger/Forge.hs:83`; 2416493b `Shelley/Ledger/Forge.hs:144`). A
    * Praos header holds it as `hbProtVer`; a Leios header, Dijkstra's under the Leios build, as its
    * version info, the major as the highest supported one and the minor as the software tag
    * (2416493b `Shelley/Protocol/Praos.hs:184, 275-300`). Only the major reaches a header and the
    * ledger's bound: the minor a header carries is the producer signal (`ProducerSignal`, #1348).
    */
  def protocolVersion(build: ReferenceBuild): (BigInt, BigInt) =
    if experimentalHardForksEnabled then (BigInt(12), BigInt(0))
    else
      build match
        case ReferenceBuild.Release11_1                        => (BigInt(11), BigInt(2))
        case ReferenceBuild.Release11_2 | ReferenceBuild.Leios => (BigInt(11), BigInt(6))
        // `ProtVer (natVersion @12) softwareTag`, whatever the setting says (cardano-node d9ee5c7a
        // `Cardano/Node/Protocol/Cardano.hs:186`); the minor is the node's own tag, which Scarab's
        // headers replace by the producer signal
        case ReferenceBuild.Release12_0 => (BigInt(12), BigInt(0))

  /** POM.hs:899-905 (cardano-node 11.1.3): relays default on, producers off; an explicit setting
    * wins.
    */
  def peerSharingEnabled(producer: Boolean): Boolean = peerSharing.getOrElse(!producer)

  /** How long a connection stays that neither side uses: `ProtocolIdleTimeout`, which the reference
    * gives its inbound governor and its connection manager alike (`dcProtocolIdleTimeout`,
    * ouroboros-network e1d9cb90 `Ouroboros/Network/Diffusion.hs:517,762`), or its default, 5 s.
    */
  def protocolIdleTimeout: FiniteDuration =
    network.protocolIdleTimeout.fold(5.seconds)(_.toTimeout)

  def syncTargets(defaults: Targets): Either[ConfigError, Targets] = syncPeerTargets(defaults)

  /** `MaxConcurrencyDeadline` and `MaxConcurrencyBulkSync` as the fetch policy's count of peers, 1
    * when absent (`bfcMaxConcurrencyDeadline` and `bfcMaxConcurrencyBulkSync`,
    * `cardano-diffusion/lib/Cardano/Network/Diffusion/Configuration.hs:88-89` at ouroboros-network
    * c5117705, `:92-93` at 4646039f and `:111-112` at 2f1c154f). The reference compares a count of
    * peers with the `Word` (`fetchRequestDecision`,
    * `ouroboros-network/lib/Ouroboros/Network/BlockFetch/Decision.hs:1106-1121` at c45735a5,
    * 4646039f and 2f1c154f), so a limit above `Int.MaxValue` is one that no count of peers reaches,
    * as `Int.MaxValue` is. From 2^63 up, its `take (fromIntegral maxConcurrentFetchPeers)`
    * (`Decision.hs:1029-1031`) narrows the limit to a negative `Int` and prefers no peer, which a
    * limit no count reaches leaves without effect (a preferred peer is only exempt from the limit,
    * `:960-961`).
    */
  def deadlineConcurrency: Int = ConfigSettings.fetchConcurrency(maxConcurrencyDeadline)

  /** [[deadlineConcurrency]] of `MaxConcurrencyBulkSync`. */
  def bulkConcurrency: Int = ConfigSettings.fetchConcurrency(maxConcurrencyBulkSync)

  /** Settings that ask for something the node does not implement. */
  def unsupported: List[String] =
    List(
      Option.when(experimentalHardForksEnabled)(
        "ExperimentalHardForksEnabled: the Dijkstra era is not implemented"
      ),
      Option.when(hardForkVersions.nonEmpty)(
        "Test<Era>HardForkAtVersion: hard forks triggered by a version are not honoured"
      )
    ).flatten ++ leios.unused ++ ledgerDb.unused

object ConfigSettings:
  /** A limit of [[ConfigSettings.deadlineConcurrency]]: itself while an `Int` holds it, else
    * `Int.MaxValue`, a limit no count of peers reaches either.
    */
  private def fetchConcurrency(limit: Option[Word64]): Int =
    limit.fold(1)(w => if w.toBigInt.isValidInt then w.toBigInt.toInt else Int.MaxValue)

/** The node configuration keys that shape the era history: the Byron genesis hash and the epochs at
  * which each Shelley-based era starts (`Test<Era>HardForkAtEpoch`). An absent
  * `TestShelleyHardForkAtEpoch` means the Byron ledger decides when the chain enters Shelley (a
  * public network); `0` means the chain starts in Shelley (no Byron prefix), as on Preview. The
  * Byron rules also read `RequiresNetworkMagic` and `PBftSignatureThreshold`. The genesis files and
  * their hashes, the protocol and the other settings are read as `cardano-node` reads them (see
  * [[NodeConfig.parse]]).
  *
  * @param ignoredKeys
  *   The top-level keys of the configuration that the node does not read, in the file's order. The
  *   node reports them at start for a genesis directory's configuration
  *   ([[Main.ignoredKeysReported]]), not for a `--config` file, which it reads as cardano-node
  *   11.1.3 does, and 11.1.3 reports none.
  */
final case class NodeConfig(
    hardForkEpochs: Map[Era, BigInt],
    requiresNetworkMagic: Option[Boolean] = None,
    pbftSignatureThreshold: Option[Double] = None,
    files: GenesisFiles = GenesisFiles.standard,
    hashes: GenesisHashes = GenesisHashes(),
    settings: ConfigSettings = ConfigSettings(),
    ignoredKeys: List[String] = Nil
):
  /** The configured first Shelley epoch, if the configuration fixes it. */
  def firstShelleyEpoch: Option[BigInt] = hardForkEpochs.get(Era.Shelley)

  /** Every file name the configuration gives, as written: the genesis files, `SocketPath` and
    * `DatabasePath`.
    */
  def fileNames: List[String] = files.all ++ settings.socketPath ++ settings.databasePath

object NodeConfig:
  val empty: NodeConfig = NodeConfig(Map.empty)

  /** The ouroboros-consensus default (`defaultPBftSignatureThreshold`), taken when the key is
    * absent or null (82ecba32 `Ouroboros/Consensus/Byron/Node.hs:176-177, 239`).
    */
  val DefaultPBftSignatureThreshold: Double = 0.22

  /** Every top-level key the parser reads, declared once. [[Keys]] and the configuration's
    * [[ConfigFields]] read only these ([[TopLevelKey]]), so a read of a key not declared here does
    * not compile: a new key is added here, beside its read. The keys of a configuration outside the
    * declaration are the ones it lists as not read ([[NodeConfig.ignoredKeys]]). A test
    * (`ConfigDialectSuite`) checks that each declared key is read. `MaxKnownMajorProtocolVersion`,
    * which the published configurations still carry, is not declared: no parser of cardano-node
    * 11.1.3, 11.2.1 or the Leios build (b9c1dbea) reads it (`POM.hs` reads no such key), so any
    * value of it is accepted, and it is among the keys not read (#1547).
    */
  private[node] type TopLevel = (
      "ByronGenesisFile",
      "ShelleyGenesisFile",
      "GenesisFile",
      "AlonzoGenesisFile",
      "ConwayGenesisFile",
      "DijkstraGenesisFile",
      "CheckpointsFile",
      "ByronGenesisHash",
      "ShelleyGenesisHash",
      "AlonzoGenesisHash",
      "ConwayGenesisHash",
      "DijkstraGenesisHash",
      "CheckpointsFileHash",
      "RequiresNetworkMagic",
      "PBftSignatureThreshold",
      "Protocol",
      "LastKnownBlockVersion-Major",
      "LastKnownBlockVersion-Minor",
      "LastKnownBlockVersion-Alt",
      "ExperimentalHardForksEnabled",
      "TestEnableDevelopmentHardForkEras",
      "ExperimentalProtocolsEnabled",
      "TestEnableDevelopmentNetworkProtocols",
      "TestShelleyHardForkAtEpoch",
      "TestShelleyHardForkAtVersion",
      "TestAllegraHardForkAtEpoch",
      "TestAllegraHardForkAtVersion",
      "TestMaryHardForkAtEpoch",
      "TestMaryHardForkAtVersion",
      "TestAlonzoHardForkAtEpoch",
      "TestAlonzoHardForkAtVersion",
      "TestBabbageHardForkAtEpoch",
      "TestBabbageHardForkAtVersion",
      "TestConwayHardForkAtEpoch",
      "TestConwayHardForkAtVersion",
      "TestDijkstraHardForkAtEpoch",
      "TestDijkstraHardForkAtVersion",
      "ConsensusMode",
      "PeerSharing",
      "StartAsNonProducingNode",
      "DiffusionMode",
      "SocketPath",
      "DatabasePath",
      "MempoolCapacityBytesOverride",
      "MempoolTimeoutSoft",
      "MempoolTimeoutHard",
      "MempoolTimeoutCapacity",
      "TargetNumberOfRootPeers",
      "TargetNumberOfKnownPeers",
      "TargetNumberOfEstablishedPeers",
      "TargetNumberOfActivePeers",
      "TargetNumberOfKnownBigLedgerPeers",
      "TargetNumberOfEstablishedBigLedgerPeers",
      "TargetNumberOfActiveBigLedgerPeers",
      "SyncTargetNumberOfRootPeers",
      "SyncTargetNumberOfKnownPeers",
      "SyncTargetNumberOfEstablishedPeers",
      "SyncTargetNumberOfActivePeers",
      "SyncTargetNumberOfKnownBigLedgerPeers",
      "SyncTargetNumberOfEstablishedBigLedgerPeers",
      "SyncTargetNumberOfActiveBigLedgerPeers",
      "LowLevelGenesisOptions",
      "AcceptedConnectionsLimit",
      "MaxOutboundConnections",
      "MaxConcurrencyDeadline",
      "MaxConcurrencyBulkSync",
      "MinBigLedgerPeersForTrustedState",
      "EgressBudgetMbps",
      "EgressPollInterval",
      "LeiosDbConfig",
      "LeiosMinOfferLead",
      "LeiosAdaptiveEndorsements",
      "PreparedForging",
      "LeiosAnnouncementAgeLimits",
      "PerasEnabled",
      "ProtocolIdleTimeout",
      "TimeWaitTimeout",
      "ChainSyncIdleTimeout",
      "ResponderCoreAffinityPolicy",
      "ForkPolicy",
      "TxSubmissionInitDelay",
      "TxSubmissionLogicVersion",
      "TxSubmissionMaxUnacknowledgedTxIds",
      "TxSubmissionMaxTxIdsToRequest",
      "LedgerDB",
      "SnapshotInterval",
      "NumOfDiskSnapshots",
      "EnableRpc",
      "RpcSocketPath",
      "RpcListenAddress",
      "RpcListenPort",
      "RpcTlsCertificateFile",
      "RpcTlsPrivateKeyFile",
      "RpcTlsChainCertificateFiles"
  )

  /** A key of [[TopLevel]]. */
  private[node] type TopLevelKey = Tuple.Union[TopLevel]

  /** The keys of [[TopLevel]], as values. */
  private[node] val TopLevelKeys: Set[String] =
    scala.compiletime.constValueTuple[TopLevel].toList.toSet[String]

  /** The `11.1` build keeps its historical unknown-key handling for the polling control. */
  private[node] def topLevelKeys(build: ReferenceBuild): Set[String] = build match
    case ReferenceBuild.Release11_1 => TopLevelKeys - "EgressPollInterval"
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
      TopLevelKeys

  /** The keys that neither the `11.1` nor the Leios build's parser reads. The `12.0` build's reads
    * them all, the `11.2` build's all but [[ReadBy12Only]].
    */
  private[node] val ReadBy12: Set[String] =
    LeiosSettings.Unused12.toSet[String] ++
      Set("ProtocolIdleTimeout", "TimeWaitTimeout", "ChainSyncIdleTimeout", "TxSubmissionInitDelay")

  /** Those of [[ReadBy12]] that cardano-node 11.2.4 has no field for (206291115
    * `Configuration/POM.hs:305-424`).
    */
  private[node] val ReadBy12Only: Set[String] =
    LeiosSettings.Unused12.toSet[String] -- LeiosSettings.Unused11_2.toSet[String]

  /** The keys of the gRPC listener that cardano-node 11.1.3 does not read ([[RpcSettings.parse]]).
    */
  private val RpcListenerKeys: Set[String] = Set(
    "RpcListenAddress",
    "RpcListenPort",
    "RpcTlsCertificateFile",
    "RpcTlsPrivateKeyFile",
    "RpcTlsChainCertificateFiles"
  )

  /** The eras whose start a test network may fix, with the keys of their triggers
    * (`Test<Era>HardForkAtEpoch`, `Test<Era>HardForkAtVersion`, [[ConfigNumberField]]).
    */
  private[node] val HardForks: Vector[(Era, TopLevelKey, TopLevelKey)] = Vector(
    (Era.Shelley, "TestShelleyHardForkAtEpoch", "TestShelleyHardForkAtVersion"),
    (Era.Allegra, "TestAllegraHardForkAtEpoch", "TestAllegraHardForkAtVersion"),
    (Era.Mary, "TestMaryHardForkAtEpoch", "TestMaryHardForkAtVersion"),
    (Era.Alonzo, "TestAlonzoHardForkAtEpoch", "TestAlonzoHardForkAtVersion"),
    (Era.Babbage, "TestBabbageHardForkAtEpoch", "TestBabbageHardForkAtVersion"),
    (Era.Conway, "TestConwayHardForkAtEpoch", "TestConwayHardForkAtVersion")
  )

  /** How a reader tells a configuration's two dialects apart: the flat one, every key at the top
    * level, and the cardano-config envelope, every setting nested under `Configuration`.
    */
  private enum Dialects:
    /** cardano-node 11.1.3 reads every file flat (`POM.hs` 322-324, `parseNodeConfigurationFP`
      * 1014-1017), and refuses an envelope for its absent genesis files (`POM.hs` 585-593).
      */
    case FlatOnly

    /** cardano-node 11.2.1 and b004fe0c tell an envelope by its top-level `Configuration` key,
      * whatever its value (`classifyConfigurationFile`, `CardanoConfigResolve.hs` 143-147 and
      * 141-145), and read it with cardano-config alone (`buildNodeConfiguration`, 119-122 and
      * 117-120).
      */
    case ByConfigurationKey

  private object Dialects:
    /** A `--config` file (`strict`) is told apart as the selected build's node tells it. A genesis
      * directory, which the reference does not have, tells the envelope apart under every build, so
      * that its configuration never reads as empty.
      */
    def of(build: ReferenceBuild, strict: Boolean): Dialects =
      if !strict then ByConfigurationKey
      else
        build match
          case ReferenceBuild.Release11_1 => FlatOnly
          case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            ByConfigurationKey

  /** The flat dialect, the one this parser reads: an envelope, where `dialects` tells it apart, is
    * refused ([[ConfigProblem.CardanoConfigEnvelope]]). Under 11.2 a `--config` envelope is
    * resolved before it would reach here ([[NodeSetup.readConfigFile]]).
    */
  private def flat(dialects: Dialects, top: JsonObject): Either[ConfigError, Unit] =
    dialects match
      case Dialects.FlatOnly => Right(())
      case Dialects.ByConfigurationKey =>
        Either.cond(
          !top.contains("Configuration"),
          (),
          ConfigError(ConfigProblem.CardanoConfigEnvelope)
        )

  /** aeson's `FromJSON Word32` ([[FromJson.word]], `parseBoundedIntegral`): a JSON number (not a
    * string) with an integral value in `0 .. 2^32 - 1`, in any notation (`512`, `512.0`, `5.12e2`,
    * `512e18446744073709551616`, whose exponent wraps to 0).
    */
  private def word32(json: Json): Either[NumberError, Word32] =
    // the low 32 bits of a value within 0 .. 2^32 - 1 are the word
    FromJson.word(32)(json).map(n => Word32.fromUnsigned(n.toInt))

  /** aeson's `FromJSON DiffTime` (`withBoundedScientific "DiffTime"` and `realToFrac`,
    * `src/Data/Aeson/Types/FromJSON.hs:796-808, 2247-2248`, aeson v2.2.5.1): a JSON number of
    * seconds ([[FromJson.boundedScientific]]: the machine-width exponent as written, within the
    * bounds of the aeson the build links, at most 1024 and, under 11.2 and Leios, at least -1024),
    * of any sign, floored to a picosecond (`Fixed` `fromRational`).
    */
  private[node] def diffTime(json: Json)(using ReferenceBuild): Either[NumberError, DiffTime] =
    FromJson.boundedScientific(json).map { s =>
      val (coefficient, shift) = (s.coefficient, BigInt(s.base10Exponent) + 12)
      if shift >= 0 then DiffTime.picoseconds(coefficient * BigInt(10).pow(shift.toInt))
      else if -shift > coefficient.abs.toString.length then
        DiffTime.picoseconds(if coefficient.signum < 0 then BigInt(-1) else BigInt(0))
      else
        val (quotient, remainder) = coefficient /% BigInt(10).pow((-shift).toInt)
        DiffTime.picoseconds(if remainder.signum < 0 then quotient - 1 else quotient)
    }

  /** A `DiffTime` at `field` of the object `context` ([[diffTime]]), refused as its typed cause. */
  private def diffTimeAt(context: String, field: String)(json: Json)(using
      ReferenceBuild
  ): Either[ConfigError, DiffTime] =
    diffTime(json).leftMap(e => ConfigFields.error(ConfigFieldError.Number(context, field, e)))

  /** The reference's `FromJSON AcceptedConnectionsLimit` (ouroboros-network c45735a5,
    * `ouroboros-network/orphan-instances/Ouroboros/Network/OrphanInstances.hs:302-307`): the three
    * keys are required, the limits `Word32` and the delay a `DiffTime`
    * (`Server/RateLimiting.hs:26-42`).
    */
  private def accepted(json: Json)(using
      ReferenceBuild
  ): Either[ConfigError, AcceptedConnectionsLimit] =
    val c = json.hcursor
    def required[A](name: String)(read: Json => Either[ConfigError, A]) =
      c.downField(name)
        .as[Json]
        .leftMap(e => ConfigError(ConfigProblem.JsonField("AcceptedConnectionsLimit", name, e)))
        .flatMap(read)
    def limit(name: String)(j: Json) =
      word32(j)
        .leftMap(e =>
          ConfigFields.error(
            ConfigFieldError.Number("configuration.AcceptedConnectionsLimit", name, e)
          )
        )
    for
      _ <- json
        .as[JsonObject]
        .leftMap(e =>
          ConfigError(ConfigProblem.JsonField("configuration", "AcceptedConnectionsLimit", e))
        )
      hard <- required("hardLimit")(limit("hardLimit"))
      soft <- required("softLimit")(limit("softLimit"))
      delay <- required("delay")(diffTimeAt("configuration.AcceptedConnectionsLimit", "delay"))
    yield AcceptedConnectionsLimit(hard, soft, delay)

  /** Typed access to the configuration's keys, the declared ones only ([[TopLevel]]); `null` counts
    * as absent.
    */
  private final class Keys(c: HCursor):
    /** Whether the key is there, `null` included. */
    def present(name: TopLevelKey): Boolean = c.downField(name).focus.isDefined

    /** `LastKnownBlockVersion-Major` or `-Minor`, a `Word16` ([[FromJson.word]]). With `strict` it
      * is read as `.:` reads it, a `null` included; without, in a genesis directory, a `null` is
      * absent, as for the other keys.
      */
    def byronVersion(name: TopLevelKey, strict: Boolean): Either[ConfigError, Option[BigInt]] =
      c.downField(name)
        .focus
        .filter(j => strict || !j.isNull)
        .traverse(
          FromJson
            .word(16)(_)
            .leftMap(e => ConfigFields.error(ConfigFieldError.Number("configuration", name, e)))
        )

    def opt[A: Decoder](name: TopLevelKey): Either[ConfigError, Option[A]] =
      c.downField(name)
        .focus
        .filterNot(_.isNull)
        .traverse(
          _.as[A].leftMap(e => ConfigError(ConfigProblem.JsonField("configuration", name, e)))
        )

    /** `FromJSON Word64` (`parseBoundedIntegral`): `EpochNo` derives it, and `Word` is 64 bits wide
      * on the platforms the reference is built for.
      */
    def word64(key: TopLevelKey, field: ConfigNumberField): Either[ConfigError, Option[BigInt]] =
      c.downField(key)
        .focus
        .filterNot(_.isNull)
        .traverse(
          FromJson
            .word64(_)
            .bimap(e => ConfigError(ConfigProblem.ConfigNumber(field, e)), _.toBigInt)
        )

    def hash(name: TopLevelKey): Either[ConfigError, Option[Bytes]] =
      opt[String](name).flatMap(
        _.traverse(h =>
          Bytes
            .fromHex(h)
            .leftMap(e => ConfigError(ConfigProblem.Hex(e)))
            .filterOrElse(
              _.size == 32,
              ConfigError(ConfigProblem.ByteLength(name, 32, h.length / 2))
            )
        )
      )

  private[node] def oneOf(
      name: String,
      value: Option[String],
      allowed: Set[String]
  ): Either[ConfigError, Option[String]] =
    value.traverse(v =>
      Either.cond(
        allowed(v),
        v,
        ConfigError(ConfigProblem.Selection(name, v, allowed))
      )
    )

  /** `name` and the older `GenesisFile` for the Byron and Shelley files: one of them, never both.
    */
  private def fileName(k: Keys, name: TopLevelKey): Either[ConfigError, Option[String]] =
    (k.opt[String](name), k.opt[String]("GenesisFile")).tupled.flatMap {
      case (Some(_), Some(_)) =>
        Left(
          ConfigError(ConfigProblem.ConflictingFields(Set(name, "GenesisFile")))
        )
      case (a, b) => Right(a.orElse(b))
    }

  /** The renamed boolean `name`, which must agree with its old name when both are given. */
  private def renamed(
      k: Keys,
      name: TopLevelKey,
      old: TopLevelKey
  ): Either[ConfigError, Option[Boolean]] =
    (k.opt[Boolean](name), k.opt[Boolean](old)).tupled.flatMap { (value, previous) =>
      Either.cond(
        previous.forall(value.contains),
        value,
        ConfigError(ConfigProblem.RenamedField(old, name))
      )
    }

  /** The mempool's time limits as cardano-node reads them (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Configuration/POM.hs:400-402`; cardano-node 11.2.1 `402-404`):
    * each key a `DiffTime` ([[diffTime]]), `null` or absent as unset (`.:?`). [[timeouts]] checks
    * them together.
    */
  private def timeoutKeys(k: Keys)(using
      ReferenceBuild
  ): Either[ConfigError, List[(TopLevelKey, Option[DiffTime])]] =
    List[TopLevelKey]("MempoolTimeoutSoft", "MempoolTimeoutHard", "MempoolTimeoutCapacity")
      .traverse((name: TopLevelKey) =>
        k.opt[Json](name).flatMap(_.traverse(diffTimeAt("configuration", name))).map(name -> _)
      )

  /** The time limits of [[timeoutKeys]]: all three set, or none, which is the defaults; some and
    * not all refuse the configuration. The reference checks it once every key is read
    * (`makeNodeConfiguration`, `POM.hs:889-897` at cardano-node 11.1.3, `939-947` at 11.2.1).
    */
  private def timeouts(
      read: List[(TopLevelKey, Option[DiffTime])]
  ): Either[ConfigError, MempoolTimeouts] = read match
    case List((_, Some(soft)), (_, Some(hard)), (_, Some(capacity))) =>
      Right(MempoolTimeouts(soft, hard, capacity))
    case _ =>
      val named = read.collect { case (name, Some(_)) => name }.toSet[String]
      Either.cond(
        named.isEmpty,
        MempoolTimeouts.default,
        ConfigError(ConfigProblem.MempoolTimeouts(named))
      )

  /** `MempoolCapacityBytesOverride` as the reference reads it (`parseMempoolCapacityBytesOverride`,
    * `cardano-node/src/Cardano/Node/Configuration/POM.hs:475-487` at cardano-node 11.1.3,
    * `:473-485` at 11.2.1 and `:500-512` at b9c1dbea): a `Word32` ([[word32]]), 0 included, or else
    * the string `NoOverride`, which is no override; a `null` or absent key is no override, and
    * anything else is refused.
    */
  private def capacity(k: Keys): Either[ConfigError, Option[Word32]] =
    k.opt[Json]("MempoolCapacityBytesOverride").flatMap {
      case None => Right(None)
      case Some(j) =>
        word32(j).toOption match
          case Some(n)                                   => Right(Some(n))
          case None if j.asString.contains("NoOverride") => Right(None)
          case None =>
            Left(
              ConfigError(ConfigProblem.MempoolCapacity(j))
            )
    }

  /** Read a configuration (`config.json`). With `strict`, as `cardano-node run` does: the Byron,
    * Shelley, Alonzo and Conway genesis files and `LastKnownBlockVersion-Major`, `-Minor` and
    * `-Alt` must be named (`-Alt` may be `null`, which is 0), and a Dijkstra genesis file where the
    * build reads one ([[readsDijkstra]]). Without it (a genesis directory) a missing genesis file
    * takes the directory's standard name. In both the protocol must be `Cardano`, `GenesisFile`
    * must not be given next to the specific name, a listed hash must be 32 bytes of hexadecimal,
    * and the keys the parser does not read are listed ([[NodeConfig.ignoredKeys]]). A
    * cardano-config envelope is refused where [[Dialects]] tells it apart: in a genesis directory,
    * and with `strict` where the selected build's node tells it.
    */
  def parse(
      build: ReferenceBuild
  )(text: String, strict: Boolean = false): Either[ConfigError, NodeConfig] =
    for
      json <- parser
        .parse(text)
        .leftMap(e => ConfigError(ConfigProblem.JsonSyntax("configuration", e)))
      top <- json.asObject.toRight(ConfigError(ConfigProblem.ExpectedObject("configuration", json)))
      _ <- flat(Dialects.of(build, strict), top)
      config <- declared(build)(json, strict)
    yield
      val recognised = build match
        // the Leios build's node reads the keys of `ReadBy12` too (cardano-node 644be620
        // `Configuration/POM.hs`); the node uses none there, and lists them as not read
        case ReferenceBuild.Leios =>
          topLevelKeys(build) -- Set("LeiosDbConfig", "LeiosMinOfferLead") -- ReadBy12
        // 12.0 reads no egress budget and no adaptive setting
        case ReferenceBuild.Release12_0 =>
          topLevelKeys(build) --
            Set(
              "EgressBudgetMbps",
              "LeiosDbConfig",
              "LeiosMinOfferLead",
              "LeiosAdaptiveEndorsements"
            )
        case ReferenceBuild.Release11_1 =>
          topLevelKeys(build) -- Set("PreparedForging", "LeiosAnnouncementAgeLimits") --
            ReadBy12 -- RpcListenerKeys
        case ReferenceBuild.Release11_2 =>
          topLevelKeys(build) -- Set("PreparedForging", "LeiosAnnouncementAgeLimits") --
            ReadBy12Only
      config.copy(ignoredKeys = top.keys.filterNot(recognised.contains).toList)

  /** Whether `build` reads Dijkstra's keys, its genesis file then being required: up to 11.x and in
    * the Leios build only with `ExperimentalHardForksEnabled`; cardano-node 12.0.0 always
    * (`parseDijkstraProtocol` and `parseHardForkProtocol`, d9ee5c7a
    * `cardano-node/src/Cardano/Node/Configuration/POM.hs:692-698,731-732`), and its trigger and
    * genesis with them (`Cardano/Node/Protocol/Cardano.hs:135-138,248-252`).
    */
  private def readsDijkstra(build: ReferenceBuild, experimentalHardForks: Boolean): Boolean =
    alwaysReadsDijkstra(build) || experimentalHardForks

  private def alwaysReadsDijkstra(build: ReferenceBuild): Boolean = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => false
    case ReferenceBuild.Release12_0                                                     => true

  /** `Protocol`, of which there is one. */
  private def protocolName(k: Keys): Either[ConfigError, Option[String]] =
    k.opt[String]("Protocol").flatMap(oneOf("Protocol", _, Set("Cardano")))

  private def networkMagic(k: Keys): Either[ConfigError, Option[String]] =
    k.opt[String]("RequiresNetworkMagic")
      .flatMap(oneOf("RequiresNetworkMagic", _, Set("RequiresMagic", "RequiresNoMagic")))

  private def consensusModeName(k: Keys): Either[ConfigError, Option[String]] =
    k.opt[String]("ConsensusMode")
      .flatMap(oneOf("ConsensusMode", _, Set("PraosMode", "GenesisMode")))

  private def diffusionMode(k: Keys): Either[ConfigError, Option[DiffusionMode]] =
    k.opt[String]("DiffusionMode")
      .flatMap(_.traverse { name =>
        DiffusionMode.values
          .find(_.toString == name)
          .toRight(
            ConfigError(
              ConfigProblem
                .Selection("DiffusionMode", name, Set("InitiatorOnly", "InitiatorAndResponder"))
            )
          )
      })

  private def required(strict: Boolean)(name: String, present: Boolean): Either[ConfigError, Unit] =
    Either.cond(
      present || !strict,
      (),
      ConfigError(ConfigProblem.MissingField("configuration", name))
    )

  /** The first field of a flat `12.0` file that cannot be read, in the order cardano-node 12.0.0
    * reads them (`FromJSON PartialNodeConfiguration`, d9ee5c7a
    * `cardano-node/src/Cardano/Node/Configuration/POM.hs:352-463`, with `parseHardForkProtocol`
    * `:700-732` and the genesis and checkpoints files `:628-698,759-761`), which stops at the
    * first. [[declared]] reads the fields again, in an order of its own, which the other builds
    * report by.
    */
  private def inOrder12(
      k: Keys,
      fields: ConfigFields[TopLevelKey],
      build: ReferenceBuild,
      strict: Boolean
  ): Either[ConfigError, Unit] =
    given ReferenceBuild = build
    def named[A](name: String)(read: Either[ConfigError, Option[A]]) =
      read.flatMap(value => required(strict)(name, value.isDefined))
    val network = List[Either[ConfigError, Any]](
      k.opt[Boolean]("StartAsNonProducingNode"),
      k.opt[String]("SocketPath"),
      k.opt[String]("DatabasePath"),
      fields.diffusionMode("DiffusionMode"),
      renamed(k, "ExperimentalProtocolsEnabled", "TestEnableDevelopmentNetworkProtocols"),
      fields.optional[Boolean]("PerasEnabled"),
      fields.machineWord("MaxConcurrencyBulkSync"),
      fields.machineWord("MaxConcurrencyDeadline"),
      fields.protocol("Protocol"),
      renamed(k, "ExperimentalHardForksEnabled", "TestEnableDevelopmentHardForkEras")
    )
    val forks: List[Either[ConfigError, Any]] = HardForks.toList.flatMap((era, epoch, version) =>
      List(
        k.word64(epoch, ConfigNumberField.HardForkAtEpoch(era)),
        k.word64(version, ConfigNumberField.HardForkAtVersion(era))
      )
    ) ++ List(
      k.word64("TestDijkstraHardForkAtEpoch", ConfigNumberField.DijkstraHardForkAtEpoch),
      k.word64("TestDijkstraHardForkAtVersion", ConfigNumberField.DijkstraHardForkAtVersion)
    )
    val files = List[Either[ConfigError, Any]](
      fields.genesisFile("ByronGenesisFile", required = false),
      fields.genesisFile("GenesisFile", required = false),
      named("ByronGenesisFile (or GenesisFile)")(fileName(k, "ByronGenesisFile")),
      k.hash("ByronGenesisHash"),
      networkMagic(k),
      fields.realFloat("PBftSignatureThreshold"),
      named("LastKnownBlockVersion-Major")(k.byronVersion("LastKnownBlockVersion-Major", strict)),
      named("LastKnownBlockVersion-Minor")(k.byronVersion("LastKnownBlockVersion-Minor", strict)),
      required(strict)("LastKnownBlockVersion-Alt", k.present("LastKnownBlockVersion-Alt")),
      fields.word(8)("LastKnownBlockVersion-Alt"),
      fields.genesisFile("ShelleyGenesisFile", required = false),
      named("ShelleyGenesisFile (or GenesisFile)")(fileName(k, "ShelleyGenesisFile")),
      k.hash("ShelleyGenesisHash"),
      named("AlonzoGenesisFile")(fields.genesisFile("AlonzoGenesisFile", required = strict)),
      k.hash("AlonzoGenesisHash"),
      named("ConwayGenesisFile")(fields.genesisFile("ConwayGenesisFile", required = strict)),
      k.hash("ConwayGenesisHash"),
      named("DijkstraGenesisFile")(fields.genesisFile("DijkstraGenesisFile", required = strict)),
      k.hash("DijkstraGenesisHash"),
      fields.checkpointsFile("CheckpointsFile"),
      k.hash("CheckpointsFileHash")
    )
    val limits = List[Either[ConfigError, Any]](
      capacity(k),
      ledgerDbAndTimeouts(fields, build),
      k.opt[Json]("AcceptedConnectionsLimit").flatMap(_.traverse(accepted)),
      targets(fields),
      syncTargets(fields),
      fields.int("MinBigLedgerPeersForTrustedState"),
      consensusModeName(k),
      fields.diffTime("ChainSyncIdleTimeout"),
      timeoutKeys(k),
      fields.optional[Boolean]("PreparedForging"),
      LeiosSettings.announcementAges(fields, build),
      k.opt[Boolean]("PeerSharing"),
      k.opt[Json]("LowLevelGenesisOptions").flatMap(GenesisSettings.parse),
      NetworkSettings.coreAffinity(fields),
      RpcSettings.parse(fields, build),
      NetworkSettings.secondLogic(fields),
      fields.diffTime("TxSubmissionInitDelay"),
      fields.word(16)("TxSubmissionMaxUnacknowledgedTxIds"),
      fields.word(16)("TxSubmissionMaxTxIdsToRequest")
    )
    (network ++ forks ++ files ++ limits).sequence_

  /** The first of these fields that cannot be read, in the order cardano-node reads them: the
    * ledger database's, then the network's timeouts (`Configuration/POM.hs:367,370-372` at
    * 206291115, `:399,402-404` at d9ee5c7a).
    */
  private def ledgerDbAndTimeouts(
      fields: ConfigFields[TopLevelKey],
      build: ReferenceBuild
  ): Either[ConfigError, Unit] =
    given ReferenceBuild = build
    LedgerDbSettings.parse(fields, build) *>
      fields.diffTime("ProtocolIdleTimeout") *>
      fields.diffTime("TimeWaitTimeout") *>
      fields.diffTime("EgressPollInterval").void

  private def targets(
      fields: ConfigFields[TopLevelKey]
  ): Either[ConfigError, PeerTargetOverrides] =
    (
      fields.int("TargetNumberOfRootPeers"),
      fields.int("TargetNumberOfKnownPeers"),
      fields.int("TargetNumberOfEstablishedPeers"),
      fields.int("TargetNumberOfActivePeers"),
      fields.int("TargetNumberOfKnownBigLedgerPeers"),
      fields.int("TargetNumberOfEstablishedBigLedgerPeers"),
      fields.int("TargetNumberOfActiveBigLedgerPeers")
    ).mapN(PeerTargetOverrides.apply)

  private def syncTargets(
      fields: ConfigFields[TopLevelKey]
  ): Either[ConfigError, PeerTargetOverrides] =
    (
      fields.int("SyncTargetNumberOfRootPeers"),
      fields.int("SyncTargetNumberOfKnownPeers"),
      fields.int("SyncTargetNumberOfEstablishedPeers"),
      fields.int("SyncTargetNumberOfActivePeers"),
      fields.int("SyncTargetNumberOfKnownBigLedgerPeers"),
      fields.int("SyncTargetNumberOfEstablishedBigLedgerPeers"),
      fields.int("SyncTargetNumberOfActiveBigLedgerPeers")
    ).mapN(PeerTargetOverrides.apply)

  /** The configuration from its declared keys ([[TopLevel]]), the only ones the parser can read. */
  private def declared(
      build: ReferenceBuild
  )(json: Json, strict: Boolean): Either[ConfigError, NodeConfig] =
    // the numbers are read as `build`'s aeson reads them (`ExponentBounds`)
    given ReferenceBuild = build
    val k = Keys(json.hcursor)
    for
      fields <- ConfigFields.keyed[TopLevelKey]("configuration", json)
      _ <- build match
        case ReferenceBuild.Release12_0 => inOrder12(k, fields, build, strict)
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          Right(())
      hardForks <- renamed(k, "ExperimentalHardForksEnabled", "TestEnableDevelopmentHardForkEras")
      dijkstra = readsDijkstra(build, hardForks.contains(true))
      _ <- build match
        case ReferenceBuild.Release11_2 => ledgerDbAndTimeouts(fields, build)
        // read in their order above
        case ReferenceBuild.Release12_0                        => Right(())
        case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Right(())
      leios <- LeiosSettings.parse(fields, build)
      ledgerDb <- LedgerDbSettings.parse(fields, build)
      networkSettings <- NetworkSettings.parse(fields, build)
      dijkstraEpoch <-
        if dijkstra then
          k.word64("TestDijkstraHardForkAtEpoch", ConfigNumberField.DijkstraHardForkAtEpoch)
        else Right(None)
      dijkstraVersion <-
        if dijkstra then
          k.word64("TestDijkstraHardForkAtVersion", ConfigNumberField.DijkstraHardForkAtVersion)
        else Right(None)
      byronHash <- k.hash("ByronGenesisHash")
      forks <- HardForks.traverse((era, epoch, _) =>
        k.word64(epoch, ConfigNumberField.HardForkAtEpoch(era)).map(_.map(era -> _))
      )
      versions <- HardForks.traverse((era, _, version) =>
        k.word64(version, ConfigNumberField.HardForkAtVersion(era)).map(_.map(era -> _))
      )
      magic <- networkMagic(k).map(_.map(_ == "RequiresMagic"))
      // `npcByronPbftSignatureThresh <- v .:? "PBftSignatureThreshold"`, a `Maybe Double`
      // (cardano-node 11.1.3 `POM.hs:600`)
      threshold <- fields.realFloat("PBftSignatureThreshold")
      byronFile <- fileName(k, "ByronGenesisFile")
      shelleyFile <- fileName(k, "ShelleyGenesisFile")
      alonzoFile <- k.opt[String]("AlonzoGenesisFile")
      conwayFile <- k.opt[String]("ConwayGenesisFile")
      dijkstraFile <-
        if dijkstra then k.opt[String]("DijkstraGenesisFile") else Right(None)
      checkpointsFile <- k.opt[String]("CheckpointsFile")
      hashes <- (
        k.hash("ShelleyGenesisHash"),
        k.hash("AlonzoGenesisHash"),
        k.hash("ConwayGenesisHash"),
        if dijkstra then k.hash("DijkstraGenesisHash") else Right(None),
        k.hash("CheckpointsFileHash")
      ).tupled
      protocol <- protocolName(k)
      // `v .: "LastKnownBlockVersion-Major"` and `-Minor`, `Word16`s, and
      // `v .: "LastKnownBlockVersion-Alt" .!= 0`, a `Maybe Word8` (`POM.hs:601-603` at cardano-node
      // 11.1.3, `:599-601` at 11.2.1 and `:626-628` at b9c1dbea)
      // with `strict`, `.:`: a key that is there, `null` included, is read as a `Word16`, so `null`
      // is a type mismatch and only an absent key is missing (`explicitParseField`,
      // `src/Data/Aeson/Types/FromJSON.hs:916-919`, aeson v2.2.5.0; `:918-921`, aeson v2.2.5.1)
      major <- k.byronVersion("LastKnownBlockVersion-Major", strict)
      minor <- k.byronVersion("LastKnownBlockVersion-Minor", strict)
      alt <- fields.word(8)("LastKnownBlockVersion-Alt")
      protocols <- renamed(
        k,
        "ExperimentalProtocolsEnabled",
        "TestEnableDevelopmentNetworkProtocols"
      )
      modeName <- consensusModeName(k)
      mode <- modeName match
        case None                => Right(ConsensusMode.PraosMode)
        case Some("PraosMode")   => Right(ConsensusMode.PraosMode)
        case Some("GenesisMode") => Right(ConsensusMode.GenesisMode)
        case Some(other) =>
          Left(
            ConfigError(
              ConfigProblem.Selection("ConsensusMode", other, Set("PraosMode", "GenesisMode"))
            )
          )
      sharing <- k.opt[Boolean]("PeerSharing")
      nonProducing <- k.opt[Boolean]("StartAsNonProducingNode")
      diffusion <- diffusionMode(k)
      socket <- k.opt[String]("SocketPath")
      database <- k.opt[String]("DatabasePath")
      mempool <- capacity(k)
      timeoutsRead <- timeoutKeys(k)
      rpc <- RpcSettings.parse(fields, build)
      mempoolTimeouts <- timeouts(timeoutsRead)
      targets <- targets(fields)
      syncTargets <- syncTargets(fields)
      genesisOptions <- k.opt[Json]("LowLevelGenesisOptions").flatMap(GenesisSettings.parse)
      accepted <- k.opt[Json]("AcceptedConnectionsLimit").flatMap(_.traverse(accepted))
      // not a key of the reference: read as the reference reads its own `Int` keys, then positive and
      // at most `Int.MaxValue` ([[OutboundLimit.Connections]])
      maxOutbound <- fields
        .int("MaxOutboundConnections")
        .flatMap(
          _.traverse(n =>
            Option
              .when(n.isValidInt)(n.toInt)
              .toRight(
                ConfigFields.error(
                  ConfigFieldError.AboveIntRange("configuration", "MaxOutboundConnections", n)
                )
              )
              .flatMap(c =>
                OutboundLimit.Connections
                  .from(c)
                  .leftMap(_ =>
                    ConfigError(ConfigProblem.NonPositive("MaxOutboundConnections", BigDecimal(c)))
                  )
              )
          )
        )
      // `Word`s (`MaxConcurrencyDeadline` and `MaxConcurrencyBulkSync`, [[ConfigSettings]])
      deadlineConcurrency <- fields.machineWord("MaxConcurrencyDeadline")
      bulkConcurrency <- fields.machineWord("MaxConcurrencyBulkSync")
      // any `Int`, 0 and negative ones included: the reference resolves it as read
      // (`POM.hs:862-864` at cardano-node 11.1.3) and only compares the active big ledger peers
      // with it (`GovernorState.outboundConnectionsState`); absent is its default, 5
      minBigLedgerPeers <- fields.int("MinBigLedgerPeersForTrustedState").map(_.getOrElse(5L))
      _ <- required(strict)("ByronGenesisFile (or GenesisFile)", byronFile.isDefined)
      _ <- required(strict)("ShelleyGenesisFile (or GenesisFile)", shelleyFile.isDefined)
      _ <- required(strict)("AlonzoGenesisFile", alonzoFile.isDefined)
      _ <- required(strict)("ConwayGenesisFile", conwayFile.isDefined)
      _ <- required(strict)("LastKnownBlockVersion-Major", major.isDefined)
      _ <- required(strict)("LastKnownBlockVersion-Minor", minor.isDefined)
      // `.:` and then `.!= 0`: the key must be there, and only `null` is the default
      _ <- required(strict)("LastKnownBlockVersion-Alt", k.present("LastKnownBlockVersion-Alt"))
      _ <- required(strict)("DijkstraGenesisFile", dijkstraFile.isDefined || !dijkstra)
    yield
      val standard = GenesisFiles.standard
      val (shelleyHash, alonzoHash, conwayHash, dijkstraHash, checkpointsHash) = hashes
      NodeConfig(
        forks.flatten.toMap,
        magic,
        threshold,
        GenesisFiles(
          byronFile.getOrElse(standard.byron),
          shelleyFile.getOrElse(standard.shelley),
          alonzoFile.getOrElse(standard.alonzo),
          conwayFile.getOrElse(standard.conway),
          dijkstraFile.orElse(
            Option.when(alwaysReadsDijkstra(build) && !strict)(GenesisFiles.StandardDijkstra)
          ),
          checkpointsFile
        ),
        GenesisHashes(
          byronHash,
          shelleyHash,
          alonzoHash,
          conwayHash,
          dijkstraHash,
          checkpointsHash
        ),
        ConfigSettings(
          protocol.getOrElse("Cardano"),
          (major, minor).mapN((a, b) => (a.toInt, b.toInt, alt.fold(0)(_.toInt))),
          hardForks.getOrElse(false),
          protocols.getOrElse(false),
          mode,
          sharing,
          diffusion,
          socket,
          database,
          mempool,
          versions.flatten.toMap,
          targets,
          syncTargets,
          minBigLedgerPeers,
          deadlineConcurrency,
          bulkConcurrency,
          genesisOptions,
          accepted.getOrElse(AcceptedConnectionsLimit.default),
          dijkstraEpoch,
          dijkstraVersion,
          leios,
          ledgerDb,
          nonProducing,
          maxOutbound,
          mempoolTimeouts,
          rpc,
          networkSettings
        )
      )
