// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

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
  ConfigSettings,
  GenesisFiles,
  GenesisHashes,
  GenesisSettings,
  LedgerDbBackend as NodeLedgerDbBackend,
  LedgerDbSettings,
  LedgerQueryBatchSize,
  LedgerSnapshotInterval,
  LedgerSnapshotSettings,
  NodeConfig,
  PeerTargetOverrides,
  RpcSettings
}
import xyz.kd5ujc.scarab.node.cardanoconfig.Sections.*
import xyz.kd5ujc.scarab.node.mempool.MempoolTimeouts
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}

/** cardano-node 11.2.4's `cardanoConfigToPartialNodeConfiguration` and
  * `nodeProtocolConfigurationFromCardanoConfig`
  * (`Cardano/Node/Configuration/CardanoConfigAdapter.hs` at 206291115): a resolved cardano-config
  * 2.2.3.0 configuration as the node's own, which the node then runs on as it runs on a flat one.
  * The settings the node's flat reader does not read either are left at what it leaves them: the
  * timeouts of the mini-protocols and of `TxSubmission`, `EgressPollInterval`, the responder's core
  * affinity and the `TxSubmission` logic version, and the gRPC endpoint beyond whether the server is
  * enabled.
  */
object Adapter:

  /** What the node cannot take from a configuration the reference runs on. */
  enum AdapterError:
    /** `DatabasePath` as an object of the immutable and volatile paths (`MultipleDbPaths`): the
      * node keeps its chain in one directory.
      */
    case SplitDatabase(immutable: String, volatile: String)

    def message: String = this match
      case SplitDatabase(immutable, volatile) =>
        s"DatabasePath splits the immutable database ($immutable) from the volatile one ($volatile); " +
          "the node keeps its chain in one directory (#1002)"

  /** `realToFrac` of a number of seconds to a `DiffTime`: `fromRational`, floored to a picosecond
    * (`Fixed`'s `fromRational`).
    */
  def diffTime(seconds: Scientific): DiffTime =
    val shift = BigInt(seconds.base10Exponent) + 12
    if shift >= 0 then DiffTime.picoseconds(seconds.coefficient * BigInt(10).pow(shift.toInt))
    else
      val (quotient, remainder) = seconds.coefficient /% BigInt(10).pow((-shift).toInt)
      DiffTime.picoseconds(if remainder.signum < 0 then quotient - 1 else quotient)

  /** `fromCfgGenesisFlags`, each tuning left unset taking the node's default. */
  private def genesisSettings(flags: GenesisConfigFlags): GenesisSettings =
    val defaults = GenesisSettings()
    GenesisSettings(
      flags.enableCsj,
      flags.enableLoEAndGdd,
      flags.enableLoP,
      flags.blockFetchGracePeriod.fold(defaults.blockFetchGracePicos)(diffTime(_).toPicoseconds),
      flags.bucketCapacity.getOrElse(defaults.bucketCapacity),
      flags.bucketRate.fold(defaults.bucketRate)(Rational(_)),
      flags.csjJumpSize.fold(defaults.jumpSlots)(_.toBigInt),
      flags.gddRateLimit.fold(defaults.gddIntervalPicos)(diffTime(_).toPicoseconds)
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

  /** The node's configuration of a resolved one, read under `build`. */
  def nodeConfig(
      resolved: Resolve.Resolved,
      build: ReferenceBuild
  ): Either[AdapterError, NodeConfig] =
    val Resolve.Resolved(storage, consensus, protocol, network, local, testing, mempool) = resolved
    val database = storage.databasePath match
      case DatabasePaths.Single(path) => Right(path)
      case DatabasePaths.Split(immutable, volatile) =>
        Left(AdapterError.SplitDatabase(immutable, volatile))
    database.map { path =>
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
      val (mode, genesis) = consensus.mode match
        case ConsensusMode.Praos          => (NodeConsensusMode.PraosMode, GenesisSettings())
        case ConsensusMode.Genesis(flags) => (NodeConsensusMode.GenesisMode, genesisSettings(flags))
      NodeConfig(
        byronGenesisHash = Some(protocol.byron.file.hash.bytes),
        hardForkEpochs = eras.flatMap((era, at) => at.epoch.map(era -> _.toBigInt)).toMap,
        requiresNetworkMagic =
          Some(protocol.byron.requiresNetworkMagic.contains(RequiresNetworkMagic.RequiresMagic)),
        pbftSignatureThreshold = None,
        files = GenesisFiles(
          protocol.byron.file.file,
          protocol.shelley.file,
          protocol.alonzo.file,
          protocol.conway.file,
          testing.experimentalGenesis.map(_.file),
          protocol.checkpoints.map(_.file)
        ),
        hashes = GenesisHashes(
          Some(protocol.byron.file.hash.bytes),
          Some(protocol.shelley.hash.bytes),
          Some(protocol.alonzo.hash.bytes),
          Some(protocol.conway.hash.bytes),
          testing.experimentalGenesis.map(_.hash.bytes),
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
            diffTime(limit.delay)
          ),
          dijkstraHardForkEpoch = testing.dijkstra.epoch.map(_.toBigInt),
          dijkstraHardForkVersion = testing.dijkstra.version.map(_.toBigInt),
          ledgerDb = ledgerDb(storage.ledgerDb, build),
          startAsNonProducingNode = Some(protocol.startAsNonProducingNode),
          mempoolTimeouts = MempoolTimeouts(
            diffTime(mempool.timeoutSoft),
            diffTime(mempool.timeoutHard),
            diffTime(mempool.timeoutCapacity)
          ),
          rpc = if local.enableGrpc then RpcSettings.Enabled else RpcSettings.Disabled
        )
      )
    }
