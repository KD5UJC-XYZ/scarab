// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.Id
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.json.Scientific
import xyz.kd5ujc.scarab.ledger.state.{NonZero, Word64}
import xyz.kd5ujc.scarab.network.{
  AcceptedConnectionsLimit as NodeAcceptedConnectionsLimit,
  DiffTime,
  Word32
}
import xyz.kd5ujc.scarab.network.selection.{
  ConsensusMode as NodeConsensusMode,
  DiffusionMode as NodeDiffusionMode
}
import xyz.kd5ujc.scarab.node.{
  NetworkSettings,
  TxSubmissionLogic as NodeTxSubmissionLogic,
  ConfigSettings,
  GenesisFiles,
  GenesisHashes,
  GenesisSettings,
  LedgerDbBackend as NodeLedgerDbBackend,
  LedgerDbSettings,
  LedgerQueryBatchSize,
  LedgerSnapshotInterval,
  LedgerSnapshotSettings,
  LeiosSettings,
  NodeConfig,
  PeerTargetOverrides,
  RpcSettings
}
import xyz.kd5ujc.scarab.node.cardanoconfig.Sections.*
import xyz.kd5ujc.scarab.node.forge.PreparationLeadSlots
import xyz.kd5ujc.scarab.node.mempool.MempoolTimeouts
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** cardano-node 11.2.4's `cardanoConfigToPartialNodeConfiguration` and
  * `nodeProtocolConfigurationFromCardanoConfig`
  * (`Cardano/Node/Configuration/CardanoConfigAdapter.hs` at 206291115): a resolved cardano-config
  * 2.2.3.0 configuration as the node's own, which the node then runs on as it runs on a flat one.
  * The settings the node's flat reader does not read either are left at what it leaves them: the
  * timeouts of the mini-protocols and of `TxSubmission`, `EgressPollInterval`, the responder's core
  * affinity and the `TxSubmission` logic version, and the gRPC endpoint beyond whether the server
  * is enabled. cardano-node 12.0.0's adapter (the same file at d9ee5c7a), of a cardano-config
  * 5.0.0.0 configuration, also sets `PreparedForging`, the Leios announcement age limits,
  * `EgressPollInterval`, the timeouts and `TxSubmissionInitDelay`, which the node takes under the
  * `12.0` build, and the settings of the second `TxSubmission` logic and the core affinity, which
  * it does not use; it leaves `PerasEnabled` at the node's default.
  */
object Adapter:

  /** What the node cannot take from a configuration the reference runs on. */
  enum AdapterError:
    /** `DatabasePath` as an object of the immutable and volatile paths (`MultipleDbPaths`): the
      * node keeps its chain in one directory.
      */
    case SplitDatabase(immutable: String, volatile: String)

    /** A non-zero duration whose power of ten, as picoseconds, is past what the JVM's integers hold
      * (about 10^646456992). The reference takes `realToFrac` of it through a `Rational`
      * (`diffTimeCodec`, cardano-config 6ab54503 `src/Cardano/Configuration/Basic.hs:55-56`, of an
      * unbounded `scientificCodec`), whose `Integer` has no such limit: it computes the power, or
      * runs out of memory doing so. Only an operator's file can write such a number.
      */
    case DurationOutOfRange(seconds: Scientific)

    def message: String = this match
      case SplitDatabase(immutable, volatile) =>
        s"DatabasePath splits the immutable database ($immutable) from the volatile one ($volatile); " +
          "the node keeps its chain in one directory (#1002)"
      case DurationOutOfRange(seconds) =>
        s"a duration of ${seconds.coefficient}e${seconds.base10Exponent} seconds is beyond what the " +
          "node can represent"

  /** `realToFrac` of a number of seconds to a `DiffTime`: `fromRational`, floored to a picosecond
    * (`Fixed`'s `fromRational`).
    */
  def diffTime(seconds: Scientific): Either[AdapterError, DiffTime] =
    val (coefficient, shift) = (seconds.coefficient, BigInt(seconds.base10Exponent) + 12)
    if coefficient == 0 then Right(DiffTime.picoseconds(BigInt(0)))
    // a coefficient of fewer digits than the shift is less than one picosecond in size
    else if -shift > coefficient.abs.toString.length then
      Right(DiffTime.picoseconds(if coefficient.signum < 0 then BigInt(-1) else BigInt(0)))
    else if shift < 0 then
      val (quotient, remainder) = coefficient /% BigInt(10).pow((-shift).toInt)
      Right(DiffTime.picoseconds(if remainder.signum < 0 then quotient - 1 else quotient))
    else if !shift.isValidInt then Left(AdapterError.DurationOutOfRange(seconds))
    else
      // a power past the JVM's largest integer, about 10^646456992, raises ArithmeticException
      Either
        .catchOnly[ArithmeticException](coefficient * BigInt(10).pow(shift.toInt))
        .bimap(_ => AdapterError.DurationOutOfRange(seconds), DiffTime.picoseconds)

  /** `fromCfgGenesisFlags`, each tuning left unset taking the node's default. */
  private def genesisSettings(flags: GenesisConfigFlags): Either[AdapterError, GenesisSettings] =
    val defaults = GenesisSettings()
    (
      flags.blockFetchGracePeriod.traverse(diffTime),
      flags.gddRateLimit.traverse(diffTime)
    ).mapN((grace, gdd) =>
      GenesisSettings(
        flags.enableCsj,
        flags.enableLoEAndGdd,
        flags.enableLoP,
        grace.fold(defaults.blockFetchGracePicos)(_.toPicoseconds),
        flags.bucketCapacity.getOrElse(defaults.bucketCapacity),
        flags.bucketRate.fold(defaults.bucketRate)(Rational(_)),
        flags.csjJumpSize.fold(defaults.jumpSlots)(_.toBigInt),
        gdd.fold(defaults.gddIntervalPicos)(_.toPicoseconds)
      )
    )

  /** `fromCfgSnapshotPolicy`: the options of the policy (`resolveSnapshotPolicy`), each unset one
    * the build's default; a zero interval is the default one (`nonZero`), and the delays are taken
    * only as a pair.
    */
  private def snapshots(
      policy: Option[SnapshotPolicy],
      build: ReferenceBuild
  ): LedgerSnapshotSettings =
    val defaults = LedgerSnapshotSettings.defaults(build)
    policy.fold(defaults) { p =>
      val o = Resolve.resolveSnapshotPolicy(p)
      val (minimum, maximum) = (o.minDelay, o.maxDelay)
        .mapN((lo, hi) => (lo.toBigInt, hi.toBigInt))
        .getOrElse((defaults.minimumDelaySeconds, defaults.maximumDelaySeconds))
      LedgerSnapshotSettings(
        o.interval
          .flatMap(NonZero.from(_).toOption)
          .fold(defaults.interval)(LedgerSnapshotInterval.Requested(_)),
        o.numOfDiskSnapshots.getOrElse(defaults.number),
        o.offset.getOrElse(defaults.slotOffset),
        o.rateLimit.fold(defaults.rateLimitSeconds)(_.toBigInt),
        minimum,
        maximum
      )
    }

  private def ledgerDb(l: LedgerDb, build: ReferenceBuild): LedgerDbSettings =
    LedgerDbSettings(
      l.backend.fold(NodeLedgerDbBackend.V2InMemory) {
        case LedgerDbBackend.V2InMemory            => NodeLedgerDbBackend.V2InMemory
        case LedgerDbBackend.V2Lsm(path, exported) => NodeLedgerDbBackend.V2LSM(path, exported)
      },
      l.queryBatchSize.fold(LedgerQueryBatchSize.Default)(LedgerQueryBatchSize.Requested(_)),
      snapshots(l.snapshots, build),
      configured = true
    )

  private def targets(t: PeerTargets[Partial]): PeerTargetOverrides =
    PeerTargetOverrides(
      t.root,
      t.known,
      t.established,
      t.active,
      t.knownBigLedger,
      t.establishedBigLedger,
      t.activeBigLedger
    )

  /** `pncPreparedForging` and `pncLeiosAnnouncementAgeLimits` (cardano-node d9ee5c7a
    * `CardanoConfigAdapter.hs:121-124`), each default where the format has no such setting, and
    * `pncEgressPollInterval` (`:164`), which the earlier adapters leave.
    */
  private def leiosSettings(
      consensus: Consensus[Id],
      added: Option[Added[Id]],
      network: Network[Id],
      build: ReferenceBuild
  ): Either[AdapterError, LeiosSettings] =
    val defaults = LeiosSettings()
    val poll = build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
        Right(defaults.egressPollInterval)
      case ReferenceBuild.Release12_0 =>
        diffTime(network.egressPollInterval).map(LeiosSettings.boundedPoll)
    poll.map(interval =>
      defaults.copy(
        preparedForging = PreparationLeadSlots.of(consensus.preparedForging),
        egressPollInterval = interval,
        configured = unused(network, added, build),
        announcementAges =
          added.flatMap(_.leios.announcementAgeLimits).getOrElse(defaults.announcementAges)
      )
    )

  /** What the `Network` and `Peras` sections ask for under the `11.2` and `12.0` builds and the node
    * does not do, by the envelope's names, for the log to say: an envelope resolves every field, so
    * only a value other than the reference's default tells that it was asked for. The node uses what the
    * other sections set, or says that it does not ([[ConfigSettings.unsupported]]), but for the
    * gRPC server, of which it says nothing under any build ([[RpcSettings]]).
    */
  private def unused(
      network: Network[Id],
      added: Option[Added[Id]],
      build: ReferenceBuild
  ): Set[String] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Set.empty
    case ReferenceBuild.Release11_2 | ReferenceBuild.Release12_0 =>
      val affinity = network.responderCoreAffinityPolicy match
        case ResponderCoreAffinityPolicy.NoResponderCoreAffinity => None
        case ResponderCoreAffinityPolicy.ResponderCoreAffinity =>
          Some("ResponderCoreAffinityPolicy")
      val logic = network.txSubmissionLogic match
        case TxSubmissionLogic.V1    => None
        case TxSubmissionLogic.V2(_) => Some(submissionLogicKey(build))
      val peras = added.filter(_.peras.enabled).as("PerasEnabled")
      (affinity ++ logic ++ peras).toSet

  /** The envelope's name of the submission logic, which format 5 changed. */
  private def submissionLogicKey(build: ReferenceBuild): String = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      "TxSubmissionLogicVersion"
    case ReferenceBuild.Release12_0 => "TxSubmissionLogic"

  /** `pncProtocolIdleTimeout`, `pncTimeWaitTimeout`, `pncChainSyncIdleTimeout`,
    * `pncTxSubmissionInitDelay` and the submission logic of `txSubmissionLogicParameters`
    * (cardano-node d9ee5c7a `CardanoConfigAdapter.hs:162-163,165-167,185-192`; 206291115
    * `:155-156,158-160,178-179`). What becomes of the
    * other fields of the `Network` section: `EgressPollInterval` is the writers'
    * ([[leiosSettings]]), `ResponderCoreAffinityPolicy` has no use here, since a fiber belongs to
    * no core ([[unused]]), and all others are read under every build ([[nodeConfig]]).
    */
  private def networkSettings(
      network: Network[Id],
      build: ReferenceBuild
  ): Either[AdapterError, NetworkSettings] = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Right(NetworkSettings())
    case ReferenceBuild.Release11_2 | ReferenceBuild.Release12_0 =>
      (
        diffTime(network.protocolIdleTimeout),
        diffTime(network.timeWaitTimeout),
        diffTime(network.chainSyncIdleTimeout),
        diffTime(network.txSubmissionInitDelay)
      ).mapN((idle, timeWait, chainSyncIdle, delay) =>
        NetworkSettings(
          Some(idle),
          Some(timeWait),
          NetworkSettings.idleOf(chainSyncIdle),
          delay,
          network.txSubmissionLogic match
            case TxSubmissionLogic.V1 => NodeTxSubmissionLogic.V1
            case TxSubmissionLogic.V2(stated) =>
              val window = stated.getOrElse(TxSubmissionWindow.Default)
              NodeTxSubmissionLogic.V2(window.maxUnacknowledged, window.maxToRequest)
        )
      )

  /** The node's configuration of a resolved one, read under `build`. */
  def nodeConfig(
      resolved: Resolve.Resolved,
      build: ReferenceBuild
  ): Either[AdapterError, NodeConfig] =
    val Resolve.Resolved(storage, consensus, protocol, network, local, testing, mempool, added) =
      resolved
    // format 5 names the file under `Protocol`, format 2 under `Testing`
    val dijkstraGenesis = protocol.dijkstra.orElse(testing.experimentalGenesis)
    val database = storage.databasePath match
      case DatabasePaths.Single(path) => Right(path)
      case DatabasePaths.Split(immutable, volatile) =>
        Left(AdapterError.SplitDatabase(immutable, volatile))
    for
      path <- database
      genesisFlags <- consensus.mode match
        case ConsensusMode.Praos          => Right(None)
        case ConsensusMode.Genesis(flags) => genesisSettings(flags).map(Some(_))
      delay <- diffTime(network.acceptedConnectionsLimit.delay)
      soft <- diffTime(mempool.timeoutSoft)
      hard <- diffTime(mempool.timeoutHard)
      capacityTimeout <- diffTime(mempool.timeoutCapacity)
      nodeNetwork <- networkSettings(network, build)
      leios <- leiosSettings(consensus, added, network, build)
    yield
      val eras = List(
        Era.Shelley -> testing.shelley,
        Era.Allegra -> testing.allegra,
        Era.Mary -> testing.mary,
        Era.Alonzo -> testing.alonzo,
        Era.Babbage -> testing.babbage,
        Era.Conway -> testing.conway
      )
      val limit = network.acceptedConnectionsLimit
      // `ByteSize32 . fromIntegral`: the low 32 bits of the override
      val capacity = mempool.capacityOverride.map(w => Word32.fromUnsigned(w.toBigInt.toInt))
      val (mode, genesis) = genesisFlags.fold((NodeConsensusMode.PraosMode, GenesisSettings()))(
        (NodeConsensusMode.GenesisMode, _)
      )
      NodeConfig(
        hardForkEpochs = eras.flatMap((era, at) => at.epoch.map(era -> _.toBigInt)).toMap,
        requiresNetworkMagic =
          Some(protocol.byron.requiresNetworkMagic.contains(RequiresNetworkMagic.RequiresMagic)),
        pbftSignatureThreshold = None,
        files = GenesisFiles(
          protocol.byron.file.file,
          protocol.shelley.file,
          protocol.alonzo.file,
          protocol.conway.file,
          dijkstraGenesis.map(_.file),
          protocol.checkpoints.map(_.file)
        ),
        hashes = GenesisHashes(
          Some(protocol.byron.file.hash.bytes),
          Some(protocol.shelley.hash.bytes),
          Some(protocol.alonzo.hash.bytes),
          Some(protocol.conway.hash.bytes),
          dijkstraGenesis.map(_.hash.bytes),
          protocol.checkpoints.flatMap(_.hash).map(_.bytes)
        ),
        settings = ConfigSettings(
          protocol = "Cardano",
          lastKnownBlockVersion = Some((1, 0, 0)),
          experimentalHardForksEnabled = testing.experimentalHardForksEnabled,
          experimentalProtocolsEnabled = network.experimentalProtocolsEnabled,
          consensusMode = mode,
          peerSharing = network.peerSharing,
          diffusionMode = Some(network.diffusionMode match
            case DiffusionMode.InitiatorOnly         => NodeDiffusionMode.InitiatorOnly
            case DiffusionMode.InitiatorAndResponder => NodeDiffusionMode.InitiatorAndResponder),
          socketPath = local.socketPath,
          databasePath = Some(path),
          mempoolCapacityBytes = capacity,
          hardForkVersions = eras.flatMap((era, at) => at.version.map(era -> _.toBigInt)).toMap,
          peerTargets = targets(network.deadlineTargets),
          syncPeerTargets = targets(
            PeerTargets[Partial](
              Some(network.syncTargets.root),
              Some(network.syncTargets.known),
              Some(network.syncTargets.established),
              Some(network.syncTargets.active),
              Some(network.syncTargets.knownBigLedger),
              Some(network.syncTargets.establishedBigLedger),
              Some(network.syncTargets.activeBigLedger)
            )
          ),
          minBigLedgerPeersForTrustedState = network.minBigLedgerPeersForTrustedState,
          maxConcurrencyDeadline = Some(network.maxConcurrencyDeadline),
          maxConcurrencyBulkSync = Some(network.maxConcurrencyBulkSync),
          genesis = genesis,
          acceptedConnectionsLimit = NodeAcceptedConnectionsLimit(
            Word32.fromUnsigned(limit.hard.toInt),
            Word32.fromUnsigned(limit.soft.toInt),
            delay
          ),
          dijkstraHardForkEpoch = testing.dijkstra.epoch.map(_.toBigInt),
          dijkstraHardForkVersion = testing.dijkstra.version.map(_.toBigInt),
          ledgerDb = ledgerDb(storage.ledgerDb, build),
          startAsNonProducingNode = Some(protocol.startAsNonProducingNode),
          mempoolTimeouts = MempoolTimeouts(soft, hard, capacityTimeout),
          leios = leios,
          rpc = if local.enableGrpc then RpcSettings.Enabled else RpcSettings.Disabled,
          network = nodeNetwork
        )
      )
