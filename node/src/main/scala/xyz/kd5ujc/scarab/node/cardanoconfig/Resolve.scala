// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.cardanoconfig

import cats.Id
import cats.data.NonEmptyList
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.json.{JsonObject, JsonValue, Scientific}
import xyz.kd5ujc.scarab.network.selection.Targets
import xyz.kd5ujc.scarab.node.cardanoconfig.Sections.*

/** cardano-config 2.2.3.0's resolution (`resolveConfigurationWith`, `src/Cardano/Configuration.hs`
  * at 6ab54503, and `:457-557` at a0a47d43 for 5.0.0.0's): the user's configuration merged over the
  * defaults of the node's role, each section decoded from the merge and given its defaults, the
  * command line over the file, and the consistency checks.
  */
object Resolve:

  /** `KESSource`: where the KES signing key comes from. */
  enum KesSource:
    case KeyFile(path: String)
    case AgentSocket(path: String)

  /** `Credentials` (`CliArgs.hs`): the files a block producer signs with, as the command line names
    * them. Resolution reads none of them; their presence makes the node a block producer.
    */
  final case class Credentials(
      byronDelegationCertificate: Option[String],
      byronSigningKey: Option[String],
      shelleyKes: Option[KesSource],
      shelleyVrfKey: Option[String],
      shelleyOperationalCertificate: Option[String],
      shelleyBlsKey: Option[String],
      bulkCredentialsFile: Option[String]
  ):
    /** `roleFromCredentials`: any credential at all makes a block producer. */
    def role: Role =
      if byronDelegationCertificate.isDefined || byronSigningKey.isDefined || shelleyKes.isDefined ||
        shelleyVrfKey.isDefined || shelleyOperationalCertificate.isDefined || shelleyBlsKey.isDefined ||
        bulkCredentialsFile.isDefined
      then Role.BlockProducer
      else Role.Relay

  object Credentials:
    /** `emptyCredentials`. */
    val empty: Credentials = Credentials(None, None, None, None, None, None, None)

  /** The settings of `CliArgs` that resolution reads: the command line over the file. The rest of
    * `CliArgs` (the topology file, host addresses, port, tracer socket, shutdown) it carries to the
    * result unread, and the node takes those from its own command line.
    */
  final case class CommandLine(
      databasePath: Option[DatabasePaths],
      socketPath: Option[String],
      credentials: Credentials,
      startAsNonProducingNode: Option[Boolean],
      enableGrpc: Option[Boolean],
      grpcEndpoint: Option[GrpcEndpoint]
  )

  object CommandLine:
    /** `defaultCliArgs`: every setting from the file. */
    val empty: CommandLine = CommandLine(None, None, Credentials.empty, None, None, None)

  /** The resolved sections: `NodeConfiguration` 's, but for the genesis values and the command
    * line's own settings, which the node reads apart.
    */
  final case class Resolved(
      storage: Storage[Id],
      consensus: Consensus[Id],
      protocol: Protocol[Id],
      network: Network[Id],
      localConnections: LocalConnections[Id],
      testing: Testing[Id],
      mempool: Mempool[Id],
      added: Option[Added[Id]]
  )

  enum CheckSeverity:
    case Error, Warning

  /** The peer target groups `peerSelectionTargetsCheck` checks. */
  enum TargetGroup:
    case Deadline, Sync

  /** `defaultConfigChecks`, in its order, each with its severity and description. */
  enum ConfigCheck(val severity: CheckSeverity):
    case GrpcWithoutSocket extends ConfigCheck(CheckSeverity.Error)
    case MithrilLsmWithoutExport extends ConfigCheck(CheckSeverity.Warning)
    case SoftLimitAboveHard extends ConfigCheck(CheckSeverity.Error)
    case PeerTargets(group: TargetGroup) extends ConfigCheck(CheckSeverity.Error)

    def description: String = this match
      case GrpcWithoutSocket =>
        "Enabling the gRPC endpoint requires a node socket path: the gRPC server serves every " +
          "request over the node-to-client socket, so it needs one whichever endpoint it listens on"
      case MithrilLsmWithoutExport =>
        "the Mithril snapshot policy under the V2LSM backend has no LSMExportPath, so the LSM backend " +
          "cannot export snapshots; set an LSMExportPath, or use the V2InMemory backend"
      case SoftLimitAboveHard =>
        "AcceptedConnectionsLimit's SoftLimit must be no greater than its HardLimit: the node " +
          "starts delaying new connections at the soft limit and refuses them at the hard one"
      case PeerTargets(group) =>
        def field(name: String) = s"${group}TargetNumberOf$name"
        s"the $group peer targets must be ones ouroboros-network accepts: each of " +
          s"${field("ActivePeers")}, ${field("EstablishedPeers")} and ${field("KnownPeers")} no greater " +
          s"than the next, ${field("RootPeers")} no greater than ${field("KnownPeers")}, the same order " +
          s"among ${field("ActiveBigLedgerPeers")}, ${field("EstablishedBigLedgerPeers")} and " +
          s"${field("KnownBigLedgerPeers")}, none of them negative, and the active, established and " +
          "known targets no greater than 100, 1000 and 10000 respectively (both the peer and the big " +
          "ledger peer group). The node does not reject these itself: it runs peer selection on them, " +
          "and its governor is written assuming they hold"

    /** `checkHolds`. */
    def holds(nc: Resolved): Boolean = this match
      case GrpcWithoutSocket =>
        !nc.localConnections.enableGrpc || nc.localConnections.socketPath.isDefined
      case MithrilLsmWithoutExport =>
        nc.storage.ledgerDb.snapshots match
          case Some(policy) if resolveSnapshotPolicy(policy) == MithrilSnapshotOptions =>
            nc.storage.ledgerDb.backend match
              case None | Some(LedgerDbBackend.V2InMemory)    => true
              case Some(LedgerDbBackend.V2Lsm(_, exportPath)) => exportPath.isDefined
          case _ => true
      case SoftLimitAboveHard =>
        nc.network.acceptedConnectionsLimit.soft <= nc.network.acceptedConnectionsLimit.hard
      case PeerTargets(TargetGroup.Deadline) =>
        val t = nc.network.deadlineTargets
        (
          t.root,
          t.known,
          t.established,
          t.active,
          t.knownBigLedger,
          t.establishedBigLedger,
          t.activeBigLedger
        )
          .mapN(Targets.validated)
          .forall(_.isRight)
      case PeerTargets(TargetGroup.Sync) =>
        val t = nc.network.syncTargets
        Targets
          .validated(
            t.root,
            t.known,
            t.established,
            t.active,
            t.knownBigLedger,
            t.establishedBigLedger,
            t.activeBigLedger
          )
          .isRight

  object ConfigCheck:
    val defaults: List[ConfigCheck] = List(
      GrpcWithoutSocket,
      MithrilLsmWithoutExport,
      SoftLimitAboveHard,
      PeerTargets(TargetGroup.Deadline),
      PeerTargets(TargetGroup.Sync)
    )

  /** A reason resolution refuses the configuration: a failed check, or one of the `ErrorMessage` s
    * of a section's finalisation, which `finalize` reports as a violated check.
    */
  enum Violation:
    /** `requireField`: a setting neither the file nor the defaults give. */
    case MissingDefault(setting: String)

    /** `require`: a setting neither the command line, the file nor the defaults give. */
    case NoValue(setting: String)

    /** `finalizeMempool`: some of the three timeouts set and not all. */
    case PartialMempoolTimeouts

    /** `finalizeTesting`: experimental hard forks without the Dijkstra genesis. */
    case ExperimentalWithoutGenesis

    case Failed(check: ConfigCheck)

    def message: String = this match
      case MissingDefault(setting) => s"missing default value for $setting"
      case NoValue(setting)        => s"$setting has no value and no base default"
      case PartialMempoolTimeouts =>
        "mempool timeouts (Soft, Hard, Capacity) must be all set or all unset"
      case ExperimentalWithoutGenesis =>
        "ExperimentalHardForksEnabled is true, so Testing must also give a DijkstraGenesisFile (with " +
          "its DijkstraGenesisHash); add them, or set ExperimentalHardForksEnabled to false"
      case Failed(check) => check.description

  /** `ConfigResolutionError`, whose message is its `displayException`. */
  enum ResolutionError:
    case ViolatedChecks(violations: NonEmptyList[Violation])

    /** A section of the merge that does not decode: since the file's own sections decoded, a fault
      * in the defaults, as the reference's message says.
      */
    case SectionDecode(section: Section, failure: Failure)

    def message: String = this match
      case ViolatedChecks(violations) =>
        ("The configuration is inconsistent:" :: violations.toList.map(v => s"  - ${v.message}"))
          .mkString("\n")
      case SectionDecode(section, failure) =>
        s"Could not decode the ${section.name} section of the resolved configuration: " +
          s"Error in ${PathElement.format(failure.path)}: ${failure.instanceMessage}\n" +
          "The configuration parsed on its own, so this is a fault in cardano-config rather than in the file."

  /** `mergeValues` (`File/Merge.hs:86-88` at 6ab54503): objects merge key by key, the later value
    * winning anywhere else. Its recursion goes only as deep as both sides are objects, which the
    * defaults bound at four levels.
    */
  def mergeValues(earlier: JsonValue, later: JsonValue): JsonValue = (earlier, later) match
    case (JsonValue.Object(e), JsonValue.Object(l)) =>
      JsonValue.Object(l.toVector.foldLeft(e) { case (acc, (k, v)) =>
        acc.updated(k, acc.get(k).fold(v)(mergeValues(_, v)))
      })
    case (_, _) => later

  /** `resolveSnapshotPolicy`: a custom policy's unset settings are Mithril's. */
  def resolveSnapshotPolicy(policy: SnapshotPolicy): SnapshotOptions = policy match
    case SnapshotPolicy.Mithril => MithrilSnapshotOptions
    case SnapshotPolicy.Custom(user) =>
      val m = MithrilSnapshotOptions
      SnapshotOptions(
        user.interval.orElse(m.interval),
        user.offset.orElse(m.offset),
        user.rateLimit.orElse(m.rateLimit),
        user.minDelay.orElse(m.minDelay),
        user.maxDelay.orElse(m.maxDelay),
        user.numOfDiskSnapshots.orElse(m.numOfDiskSnapshots)
      )

  private def requireField[A](setting: String, value: Option[A]): Either[Violation, A] =
    value.toRight(Violation.MissingDefault(setting))

  private def finalizeAcceptedConnectionsLimit(
      l: AcceptedConnectionsLimit[Partial]
  ): Either[Violation, AcceptedConnectionsLimit[Id]] =
    for
      hard <- requireField("AcceptedConnectionsLimit.HardLimit", l.hard)
      soft <- requireField("AcceptedConnectionsLimit.SoftLimit", l.soft)
      delay <- requireField("AcceptedConnectionsLimit.Delay", l.delay)
    yield AcceptedConnectionsLimit[Id](hard, soft, delay)

  /** `finalizeNetwork` (`File/Network.hs`), its requirements in its order. */
  def finalizeNetwork(
      format: ConfigFormat,
      c: Network[Partial]
  ): Either[Violation, Network[Id]] =
    val s = c.syncTargets
    val logicSetting = format match
      case ConfigFormat.V2 => "TxSubmissionLogicVersion"
      case ConfigFormat.V5 => "TxSubmissionLogic"
    for
      diffusionMode <- requireField("DiffusionMode", c.diffusionMode)
      maxBulk <- requireField("MaxConcurrencyBulkSync", c.maxConcurrencyBulkSync)
      maxDeadline <- requireField("MaxConcurrencyDeadline", c.maxConcurrencyDeadline)
      protocolIdle <- requireField("ProtocolIdleTimeout", c.protocolIdleTimeout)
      timeWait <- requireField("TimeWaitTimeout", c.timeWaitTimeout)
      egress <- requireField("EgressPollInterval", c.egressPollInterval)
      chainSyncIdle <- requireField("ChainSyncIdleTimeout", c.chainSyncIdleTimeout)
      accepted <- finalizeAcceptedConnectionsLimit(c.acceptedConnectionsLimit)
      root <- requireField("SyncTargetNumberOfRootPeers", s.root)
      known <- requireField("SyncTargetNumberOfKnownPeers", s.known)
      established <- requireField("SyncTargetNumberOfEstablishedPeers", s.established)
      active <- requireField("SyncTargetNumberOfActivePeers", s.active)
      knownBig <- requireField("SyncTargetNumberOfKnownBigLedgerPeers", s.knownBigLedger)
      establishedBig <- requireField(
        "SyncTargetNumberOfEstablishedBigLedgerPeers",
        s.establishedBigLedger
      )
      activeBig <- requireField("SyncTargetNumberOfActiveBigLedgerPeers", s.activeBigLedger)
      minBigTrusted <- requireField(
        "MinBigLedgerPeersForTrustedState",
        c.minBigLedgerPeersForTrustedState
      )
      responderCore <- requireField("ResponderCoreAffinityPolicy", c.responderCoreAffinityPolicy)
      experimental <- requireField("ExperimentalProtocolsEnabled", c.experimentalProtocolsEnabled)
      txLogic <- requireField(logicSetting, c.txSubmissionLogic)
      txInitDelay <- requireField("TxSubmissionInitDelay", c.txSubmissionInitDelay)
    yield Network[Id](
      diffusionMode,
      maxBulk,
      maxDeadline,
      protocolIdle,
      timeWait,
      egress,
      chainSyncIdle,
      accepted,
      c.deadlineTargets,
      PeerTargets[Id](root, known, established, active, knownBig, establishedBig, activeBig),
      minBigTrusted,
      c.peerSharing,
      responderCore,
      experimental,
      txLogic,
      txInitDelay
    )

  /** `finalizeTesting` (`File/Testing.hs`). Format 5 has no rule on the genesis, which its
    * `Protocol` always names (`:101-122` at a0a47d43).
    */
  def finalizeTesting(
      format: ConfigFormat,
      c: Testing[Partial]
  ): Either[Violation, Testing[Id]] =
    val genesisMissing = format match
      case ConfigFormat.V2 => c.experimentalGenesis.isEmpty
      case ConfigFormat.V5 => false
    requireField("ExperimentalHardForksEnabled", c.experimentalHardForksEnabled).flatMap {
      enabled =>
        if enabled && genesisMissing then Left(Violation.ExperimentalWithoutGenesis)
        else
          Right(
            Testing[Id](
              enabled,
              c.shelley,
              c.allegra,
              c.mary,
              c.alonzo,
              c.babbage,
              c.conway,
              c.dijkstra,
              c.experimentalGenesis
            )
          )
    }

  /** `finalizeMempool` (`File/Mempool.hs`): the three timeouts all set, or all their defaults of 1,
    * 1.5 and 5 seconds.
    */
  def finalizeMempool(c: Mempool[Partial]): Either[Violation, Mempool[Id]] =
    (c.timeoutSoft, c.timeoutHard, c.timeoutCapacity) match
      case (Some(s), Some(h), Some(cap)) => Right(Mempool[Id](c.capacityOverride, s, h, cap))
      case (None, None, None) =>
        Right(
          Mempool[Id](c.capacityOverride, Scientific(1, 0), Scientific(15, -1), Scientific(5, 0))
        )
      case _ => Left(Violation.PartialMempoolTimeouts)

  /** `finalizeLocalConnections` (`File/Network.hs`). */
  def finalizeLocalConnections(
      c: LocalConnections[Partial]
  ): Either[Violation, LocalConnections[Id]] =
    requireField("EnableGrpc", c.enableGrpc).map(
      LocalConnections[Id](c.socketPath, _, c.grpcEndpoint)
    )

  /** `adjustDbPath` (`File/Storage.hs`): the database path settled, and the V2LSM backend's own
    * path `lsm` when unset.
    */
  def adjustDbPath(sc: Storage[Partial], db: DatabasePaths): Storage[Id] =
    val ldb = sc.ledgerDb.getOrElse(LedgerDb(None, None, None))
    val backend = ldb.backend.map {
      case LedgerDbBackend.V2Lsm(path, exportPath) =>
        LedgerDbBackend.V2Lsm(path.orElse(Some("lsm")), exportPath)
      case LedgerDbBackend.V2InMemory => LedgerDbBackend.V2InMemory
    }
    Storage[Id](db, ldb.copy(backend = backend))

  /** `resolveSnapshotOptions`: a snapshot policy, once checked, as the options it stands for. */
  def resolveSnapshotOptions(sc: Storage[Id]): Storage[Id] =
    sc.copy(ledgerDb =
      sc.ledgerDb.copy(snapshots =
        sc.ledgerDb.snapshots.map(p => SnapshotPolicy.Custom(resolveSnapshotPolicy(p)))
      )
    )

  /** `grpcTlsDowngradeWarning`: the command line's endpoint replaces a TLS one of the file's with
    * one that serves no TLS.
    */
  def grpcTlsDowngrade(
      file: Option[GrpcEndpoint],
      cli: Option[GrpcEndpoint]
  ): Option[ConfigWarning] =
    (file, cli) match
      case (
            Some(GrpcEndpoint.Https(_, _, _)),
            Some(GrpcEndpoint.UnixSocket(_) | GrpcEndpoint.Http(_, _))
          ) =>
        Some(ConfigWarning.GrpcTlsDowngrade)
      case _ => None

  /** `runConfigChecks`: every failed error check refuses, in the checks' order; otherwise every
    * failed warning check warns.
    */
  def runConfigChecks(
      checks: List[ConfigCheck],
      nc: Resolved
  ): Either[ResolutionError, (Resolved, Vector[ConfigWarning])] =
    val failed = checks.filterNot(_.holds(nc))
    NonEmptyList.fromList(failed.filter(_.severity == CheckSeverity.Error)) match
      case Some(errors) => Left(ResolutionError.ViolatedChecks(errors.map(Violation.Failed(_))))
      case None =>
        Right(
          (
            nc,
            failed
              .filter(_.severity == CheckSeverity.Warning)
              .map(ConfigWarning.CheckFailed(_))
              .toVector
          )
        )

  /** `resolveConfigurationWith` over the user's `Configuration` object, after its sections have
    * decoded on their own.
    */
  def resolveWith(
      format: ConfigFormat,
      checks: List[ConfigCheck],
      cli: CommandLine,
      userConfiguration: JsonValue
  ): Either[ResolutionError, (Resolved, Vector[ConfigWarning])] =
    val merged = mergeValues(RoleDefaults.of(format, cli.credentials.role), userConfiguration) match
      case JsonValue.Object(o) => o
      case _                   => JsonObject.empty
    def section[A](s: Section, codec: Codec[A]): Either[ResolutionError, A] =
      Sections
        .decode(merged, s, codec)
        .leftMap(f => ResolutionError.SectionDecode(f.section, f.failure))
    def finalize[A](result: Either[Violation, A]): Either[ResolutionError, A] =
      result.leftMap(v => ResolutionError.ViolatedChecks(NonEmptyList.one(v)))
    def require[A](setting: String, value: Option[A]): Either[ResolutionError, A] =
      finalize(value.toRight(Violation.NoValue(setting)))
    for
      network <- section(Section.Network, Sections.network(format)).flatMap(n =>
        finalize(finalizeNetwork(format, n))
      )
      testing <- section(Section.Testing, Sections.testing(format)).flatMap(t =>
        finalize(finalizeTesting(format, t))
      )
      mempool <- section(Section.Mempool, Sections.mempool).flatMap(m =>
        finalize(finalizeMempool(m))
      )
      added <- format match
        case ConfigFormat.V2 => Right(None)
        case ConfigFormat.V5 =>
          for
            p <- section(Section.Peras, Sections.peras)
            enabled <- finalize(requireField("PerasEnabled", p.enabled))
            l <- section(Section.Leios, Sections.leios)
          yield Some(Added[Id](Peras[Id](enabled), l))
      lcc <- section(Section.LocalConnections, Sections.localConnections)
      localConnections <- finalize(
        finalizeLocalConnections(
          LocalConnections[Partial](
            cli.socketPath.orElse(lcc.socketPath),
            cli.enableGrpc.orElse(lcc.enableGrpc),
            cli.grpcEndpoint.orElse(lcc.grpcEndpoint)
          )
        )
      )
      sc <- section(Section.Storage, Sections.storage)
      pc <- section(Section.Protocol, Sections.protocol(format))
      consensus <- section(Section.Consensus, Sections.consensus(format))
      dbPath <- require("DatabasePath", cli.databasePath.orElse(sc.databasePath))
      consensusMode <- require("ConsensusMode", consensus.mode)
      preparedForging <- format match
        case ConfigFormat.V2 => Right(None)
        case ConfigFormat.V5 => require("PreparedForging", consensus.preparedForging).map(Some(_))
      startNonProducing <- require(
        "StartAsNonProducingNode",
        cli.startAsNonProducingNode.orElse(pc.startAsNonProducingNode)
      )
      checked <- runConfigChecks(
        checks,
        Resolved(
          adjustDbPath(sc, dbPath),
          Consensus[Id](consensusMode, preparedForging),
          pc.copy[Id](startAsNonProducingNode = startNonProducing),
          network,
          localConnections,
          testing,
          mempool,
          added
        )
      )
      (resolved, warnings) = checked
    yield (
      resolved.copy(storage = resolveSnapshotOptions(resolved.storage)),
      grpcTlsDowngrade(lcc.grpcEndpoint, cli.grpcEndpoint).toVector ++ warnings
    )

  /** `resolveConfiguration`: with the default checks. */
  def resolve(
      format: ConfigFormat,
      cli: CommandLine,
      userConfiguration: JsonValue
  ): Either[ResolutionError, (Resolved, Vector[ConfigWarning])] =
    resolveWith(format, ConfigCheck.defaults, cli, userConfiguration)
