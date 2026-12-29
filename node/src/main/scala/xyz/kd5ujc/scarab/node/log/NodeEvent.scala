// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import cats.syntax.show.*
import io.circe.{Encoder, Json}
import io.circe.syntax.*
import scala.concurrent.duration.FiniteDuration
import com.comcast.ip4s.{Host, SocketAddress}
import xyz.kd5ujc.scarab.crypto.bls.{BlstReport, CpuSupport, LibraryBuild}
import xyz.kd5ujc.scarab.plutus.PlutusVm
import xyz.kd5ujc.scarab.plutus.scalus.{CryptoLibrary, NativeCryptoReport, ScalusSupport}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, VolatileChain}
import xyz.kd5ujc.scarab.ledger.{NodeError, ShelleyGenesis, StorageError}
import xyz.kd5ujc.scarab.node.assertions.AssertionsFailure
import xyz.kd5ujc.scarab.crypto.bls.Weight
import xyz.kd5ujc.scarab.node.{
  BuildInfo,
  LeiosClaimCheck,
  LeiosNotifyEvent,
  LeiosPeer,
  LeiosPeerLifetimeId,
  ShouldRelay,
  ShutdownOn,
  Fatal,
  InboundEvent,
  LedgerPeersTrace,
  LocalRootsTrace,
  Main,
  NodeConfig,
  StallDiagnostics,
  SyncAdvisory,
  Topology,
  TopologyNotice
}
import xyz.kd5ujc.scarab.network.{BearerServer, DiffusionFailure, LocalServer as LocalServerTraces}
import xyz.kd5ujc.scarab.network.SocketConfigError as SocketConfig
import xyz.kd5ujc.scarab.network.selection.{
  AfterSlot,
  Churn,
  FetchMode,
  Gsm,
  GovernorState,
  OutboundConnectionsState,
  Trace,
  UseLedgerPeers
}
import xyz.kd5ujc.scarab.protocol.ChainSync

/** The Plutus evaluator chosen for a node run, carrying eligibility only for Scalus (TYP-1). */
enum PlutusVmSelection:
  case Scarab
  case Scalus(eligibility: ScalusSupport.Eligibility)

/** What the node itself reports, apart from the event types of its parts (the follower, the chain
  * database, the mempool, the forger, the connections), which are logged as they are. Closed: every
  * line the node writes is one of these or one of those.
  */
enum NodeEvent:
  /** The node is running: what it is and what it was told, and when it started (`startedAt`, the
    * start its forger and voter sign after, #1970).
    */
  case Started(
      build: NodeEvent.Build,
      peers: List[SocketAddress[Host]],
      genesis: ShelleyGenesis,
      config: NodeConfig,
      topology: Option[Topology],
      startedAt: java.time.Instant
  )

  /** The BLS12-381 library in use and the processor it runs on (checked at start-up, ADR 0012). */
  case Blst(report: BlstReport)

  /** The node starts in Praos mode with a long way to sync and no trusted roots
    * ([[xyz.kd5ujc.scarab.node.SyncAdvisory]], ADR 0022).
    */
  case PraosSyncUntrusted(position: SyncAdvisory.Position)

  /** The reference build the node mirrors (`--reference-build`): its name, stability and pins, the
    * exact pinned release among them.
    */
  case ReferenceBuildChosen(build: xyz.kd5ujc.scarab.protocol.ReferenceBuild)

  /** `build` is unstable and the configuration does not set `ExperimentalHardForksEnabled`, which
    * it is meant for.
    */
  case UnstableReferenceBuild(build: xyz.kd5ujc.scarab.protocol.ReferenceBuild)

  /** `jvm` runs without the JIT workaround of #1521 ([[xyz.kd5ujc.scarab.node.JitWorkaround]]). */
  case JitWorkaroundMissing(jvm: xyz.kd5ujc.scarab.node.JitWorkaround.Jvm)

  /** A debug state answered in the 11.1 layout from the 11.2 layout ([[ntc.DebugStateForm]]). */
  case DebugStateInOlderLayout(rewritten: xyz.kd5ujc.scarab.node.ntc.DebugStateForm.Rewritten)

  /** Lazy start-up check of `libscalus_crypto` passed under `--plutus-vm scalus` (ADR 0020). */
  case PlutusCrypto(report: NativeCryptoReport)

  /** The Plutus evaluator of the rules, the mempool and the forger (`--plutus-vm`, ADR 0027). */
  case PlutusVmChosen(selection: PlutusVmSelection)

  /** `--network`: the node reads the official files of `network` built into it, the set
    * [[xyz.kd5ujc.scarab.node.OfficialNetwork]] pins (#1635); the revision and date are those of
    * the configuration `build` reads.
    */
  case OfficialConfiguration(
      network: xyz.kd5ujc.scarab.node.OfficialNetwork,
      build: xyz.kd5ujc.scarab.protocol.ReferenceBuild
  )

  /** The configuration of a genesis directory (`--genesis-dir`) has top-level keys the node does
    * not read ([[NodeConfig.ignoredKeys]]), in the file's order.
    */
  case ConfigKeysIgnored(keys: cats.data.NonEmptyList[String])

  /** A listener is open (`--listen`, `--local-socket`). */
  case Listening(address: String)

  /** What the process has used by now. */
  case Resources(stats: xyz.kd5ujc.scarab.node.ResourceStats)

  /** What the ledger at the tip holds in this slot. */
  case LedgerMeasured(metrics: xyz.kd5ujc.scarab.node.LedgerMetrics)

  /** A snapshot of the node-wide counters of one set of muxes. */
  case MuxCountersRead(
      set: xyz.kd5ujc.scarab.node.MuxSet,
      counts: xyz.kd5ujc.scarab.network.MuxCounters.Counts
  )

  /** A [[xyz.kd5ujc.scarab.node.MemoryReport]] sample (`--memory-report-seconds`). */
  case Memory(sample: Json)

  /** The cats-effect runtime's starvation check fired: its timer ran `clockDrift` late, more than
    * `threshold` of its `interval` (`IOApp.onCpuStarvationWarn`, which
    * [[xyz.kd5ujc.scarab.node.Main]] turns into this line instead of the runtime's plain-text
    * warning).
    */
  case CpuStarvation(clockDrift: FiniteDuration, threshold: Double, interval: FiniteDuration)

  /** `sink` 's queue was full for `dropped` lines since the line before this one that it took:
    * written by that sink's writer just before the next line it took ([[LogRouter]], ADR 0028).
    */
  case LogLinesDropped(sink: Sink, dropped: Long)

  /** No block was extended for `idle` while a peer announced a longer chain: the follower is at
    * block `ours`, a peer's tip is block `peers` (issue 130,
    * [[xyz.kd5ujc.scarab.node.StallWatchdog]]).
    */
  case Stalled(idle: FiniteDuration, ours: BigInt, peers: BigInt)

  /** The state of every session's pipeline when the stall of the [[Stalled]] event began, and what
    * became of the fiber dump (issue 371, [[xyz.kd5ujc.scarab.node.StallDiagnostics]]). One per
    * stall, logged right after it.
    */
  case StallState(report: StallDiagnostics.Report, dump: StallDiagnostics.Dump)

  /** What became of the files a stall asked for (`--stall-dump`): the `stallState` report written
    * directly beside the fiber dump, which does not depend on this log, and the fiber dump itself.
    * Logged when both have ended, after [[StallState]].
    */
  case StallDumped(state: StallDiagnostics.Dump, fibers: StallDiagnostics.Dump)

  /** The stall went on for `--stall-exit-after`: the node ends (after its shutdown snapshot, exit
    * code 4) so that its supervisor restarts it from the newest snapshot.
    */
  case StallExit(idle: FiniteDuration, ours: BigInt, peers: BigInt)

  /** A ledger-state digest was written (`--dump-state`). */
  case StateDumped(slot: BigInt, hash: Bytes, epoch: BigInt, millis: Long)

  /** A ledger-state digest was not written: the state is one the mirror cannot hold (a value
    * outside the range of its Haskell type), so the projection cannot be read from it.
    */
  case StateDumpRefused(slot: BigInt, hash: Bytes, epoch: BigInt, error: String)

  /** A ledger-state digest was not written (`--dump-state`, [[xyz.kd5ujc.scarab.node.StateDump]]):
    * its file could not be written, or the dumper failed; the block is adopted as without the
    * dumper, and the node goes on.
    */
  case StateDumpNotWritten(
      slot: BigInt,
      hash: Bytes,
      epoch: BigInt,
      failure: xyz.kd5ujc.scarab.node.StateDump.Failure
  )

  /** A case of `--plutus-cases` was not written ([[xyz.kd5ujc.scarab.node.tools.PlutusCases]]): its
    * file could not be written, or the recorder failed; the block it observes is judged as without
    * the recorder, and the node goes on.
    */
  case PlutusCaseNotWritten(failure: xyz.kd5ujc.scarab.node.tools.PlutusCases.Failure)

  /** The verification verdicts found ahead of the rules so far (every 20,000 blocks). */
  case VerificationCache(summary: String)

  /** What the Leios build's LeiosNotify client received ([[LeiosNotifyEvent]]). */
  case LeiosNotify(event: LeiosNotifyEvent)

  /** What the Leios build's LeiosFetch clients did ([[LeiosFetchLines]]). */
  case LeiosFetch(
      event: xyz.kd5ujc.scarab.consensus.leios.fetch.FetchEvent[LeiosPeerLifetimeId[LeiosPeer]]
  )

  /** A block the start leaves out: one of the selected chain that the received log lacks and that
    * fails the log's start-up check, not added to it, or one of the log whose header does not
    * decode when the block pool is seeded, not seeded.
    */
  case ReceivedBlockDiscarded(hash: Bytes, cause: StorageError)

  /** A certifying block's claim was established by the certificate precheck and recorded with the
    * claims (`TraceLeiosValidClaim`, ouroboros-consensus 2416493b `ChainSel.hs:820-822`,
    * `LeiosDemoTypes.hs:2637-2645`): the block's point, the announcing block's, and how many claims
    * are held now ([[LeiosClaimCheck]]).
    */
  case LeiosValidClaim(
      blockSlot: BigInt,
      blockHash: Bytes,
      announcingSlot: BigInt,
      announcingHash: Bytes,
      claimsHeld: Int
  )

  /** A certifying block's claim the certificate precheck did not record, and why
    * ([[EventKind.LeiosClaimNotRecorded]]): recorded already, rejected, its predecessor's committee
    * not known, or no verdict.
    */
  case LeiosClaimNotRecorded(
      blockSlot: BigInt,
      blockHash: Bytes,
      outcome: LeiosClaimCheck.Unrecorded
  )

  /** The certifying blocks the start did not select were forgotten (`ForgotLeiosCertBlocks`,
    * ouroboros-consensus 2416493b `Storage/VolatileDB/Impl.hs:626`): how many.
    */
  case ForgotLeiosCertBlocks(count: Int)

  /** The run stops on an error. */
  case Failed(error: NodeError)

  /** The assertions file of `--assertions-file` could not be written: the node goes on without its
    * assertions ([[xyz.kd5ujc.scarab.node.assertions.Assertions.recording]]).
    */
  case AssertionsFailed(file: java.nio.file.Path, failure: AssertionsFailure)

  /** A session ended in a way no peer policy handles, and the node stops with its own exit code
    * ([[xyz.kd5ujc.scarab.node.FailurePolicy.disposition]], issue 154).
    */
  case Faulted(fault: Fatal)

  /** The run is over: the tip, and how many blocks the volatile chain held. */
  case Finished(tip: ChainSync.Point, retained: Int)

  /** Header-first validation so far: headers that passed every header rule, headers left to their
    * block's validation, and headers that waited for the chain to advance (G6).
    */
  case HeadersChecked(validated: Long, unchecked: Long, waited: Long)

  /** The ChainSync pipeline so far: rounds, instructions, and how long a round took from the first
    * request to the last reply (D3).
    */
  case ChainSyncRounds(rounds: Long, headers: Long, avgMs: Long, maxMs: Long, maxDepth: Int)

  /** A block's download completed this long after its range was requested. */
  case SlowFetch(millis: Long)

  /** What the inbound governor (G2) or the node-to-client listener did on a connection. */
  case Inbound(remote: String, event: InboundEvent)

  /** A step of a block's way through the node on `connection`, none for a bearer that is not a TCP
    * socket.
    */
  case Diffusion(
      connection: Option[xyz.kd5ujc.scarab.network.ConnectionId],
      event: xyz.kd5ujc.scarab.network.DiffusionEvent
  )

  /** The node-to-client socket and its server, as the reference traces them
    * ([[xyz.kd5ujc.scarab.network.LocalServer.Trace]]).
    */
  case LocalServer(trace: LocalServerTraces.Trace)

  /** The accept loop of the node-to-node server, as the reference traces it under
    * `Net.Server.Remote` ([[xyz.kd5ujc.scarab.network.BearerServer.Trace]]).
    */
  case RemoteServer(trace: BearerServer.Trace)

  /** The configured node-to-client socket cannot be used and the node does not start (the
    * reference's `StartupSocketConfigError`).
    */
  case SocketConfigError(error: SocketConfig)

  /** The node-to-client side of the network stopped and the node with it (the reference's
    * `DiffusionErrored`).
    */
  case DiffusionErrored(failure: DiffusionFailure)

  /** The run ends once the chain's tip reaches `limit` (the reference's `ShutdownArmedAt`,
    * cardano-node 11.1.3 `Cardano/Node/Handlers/Shutdown.hs` 159-163).
    */
  case ShutdownArmedAt(limit: ShutdownOn)

  /** The chain's tip, `tip`, reached `limit`, and the run ends (the reference's
    * `RequestingShutdown`, `Shutdown.hs` 176-186).
    */
  case RequestingShutdown(limit: ShutdownOn, tip: BlockRef)

  /** What the reading of the topology says of it ([[xyz.kd5ujc.scarab.node.TopologyNotice]]). */
  case NetworkConfigUpdate(notice: TopologyNotice)

  /** A block producer with peer sharing on, said at start-up
    * ([[xyz.kd5ujc.scarab.node.PeerSharingWarning]]).
    */
  case PeerSharingOnProducer

  /** A decision of the peer governor or what became of one (G1). */
  case PeerSelection(trace: Trace[SocketAddress[Host]])
  case PeerEstablishmentFailed(
      peer: SocketAddress[Host],
      error: xyz.kd5ujc.scarab.node.EstablishmentError
  )
  case PeerChurn(trace: Churn.Trace)

  /** The ledger-peers worker (G1.3): the snapshot, the stake maps it rebuilt, the pools it skipped.
    */
  case LedgerPeers(trace: LedgerPeersTrace)

  /** The local roots' DNS: a lookup that threw. */
  case LocalRoots(trace: LocalRootsTrace)

  /** The counters of the peer governor changed. */
  case PeerCounters(counters: GovernorState.Counters)

  /** The governor's outbound connections state changed (trusted, or untrusted). */
  case OutboundConnections(state: OutboundConnectionsState)

  /** A transition of the Genesis State Machine; `phase` is the state it is in after it. */
  case GsmTransition(phase: Gsm.Phase, event: Gsm.Event)

  /** The fetch mode changed. */
  case FetchModeChanged(mode: FetchMode)

  /** A line a library logged through SLF4J. */
  case Library(logger: String, severity: Severity, message: String, thrown: Option[String])

object NodeEvent:
  /** One session of a stall report: the coordinator's view and, when pipelined, the session's. */
  // The only place these are rendered as text: a stall report's typed values as the log shows
  // them (`slot:hash`, `origin` at genesis; the lower-camel names of the cases).
  private given Encoder[ChainSync.Point] =
    Encoder.instance {
      case ChainSync.Point.Origin            => Json.fromString("origin")
      case ChainSync.Point.Block(slot, hash) => Json.fromString(s"${slot.value}:${hash.hex}")
    }

  private given Encoder[xyz.kd5ujc.scarab.node.FetchCoordinator.DecisionHolder] =
    Encoder.instance {
      case xyz.kd5ujc.scarab.node.FetchCoordinator.DecisionHolder.InstallGenesis =>
        Json.fromString("installGenesis")
      case xyz.kd5ujc.scarab.node.FetchCoordinator.DecisionHolder.TransitionGenesis =>
        Json.fromString("transitionGenesis")
      case xyz.kd5ujc.scarab.node.FetchCoordinator.DecisionHolder.Change =>
        Json.fromString("change")
      case xyz.kd5ujc.scarab.node.FetchCoordinator.DecisionHolder.Decide =>
        Json.fromString("decide")
    }

  private given Encoder[xyz.kd5ujc.scarab.node.BlockAdmissions.WorkKind] =
    Encoder.instance {
      case xyz.kd5ujc.scarab.node.BlockAdmissions.WorkKind.Add       => Json.fromString("add")
      case xyz.kd5ujc.scarab.node.BlockAdmissions.WorkKind.Reprocess => Json.fromString("reprocess")
      case xyz.kd5ujc.scarab.node.BlockAdmissions.WorkKind.ReprocessLeiosEb =>
        Json.fromString("reprocessLeiosEb")
    }

  private given Encoder[xyz.kd5ujc.scarab.node.BlockAdmissions.AdmissionStage] =
    Encoder.instance {
      case xyz.kd5ujc.scarab.node.BlockAdmissions.AdmissionStage.WaitingForApplication =>
        Json.fromString("waitingForApplication")
      case xyz.kd5ujc.scarab.node.BlockAdmissions.AdmissionStage.Applying =>
        Json.fromString("applying")
      case xyz.kd5ujc.scarab.node.BlockAdmissions.AdmissionStage.Selecting =>
        Json.fromString("selecting")
    }

  private def dumpJson(dump: StallDiagnostics.Dump): Json = dump match
    case StallDiagnostics.Dump.Off       => Json.Null
    case StallDiagnostics.Dump.Requested => Json.obj("requested" -> true.asJson)
    case StallDiagnostics.Dump.Skipped =>
      Json.obj("skipped" -> "an earlier dump is still running".asJson)
    case StallDiagnostics.Dump.Written(path) => Json.obj("path" -> path.toString.asJson)
    case StallDiagnostics.Dump.Failed(StallDiagnostics.DumpError.NoMonitor) =>
      Json.obj("failed" -> "noMonitor".asJson)
    case StallDiagnostics.Dump.Failed(StallDiagnostics.DumpError.Io(cause)) =>
      Json.obj("failed" -> "io".asJson, "message" -> String.valueOf(cause.getMessage).asJson)
    case StallDiagnostics.Dump.Failed(StallDiagnostics.DumpError.Defect(cause)) =>
      Json.obj(
        "failed" -> "defect".asJson,
        "message" -> s"${cause.getClass.getName}: ${cause.getMessage}".asJson
      )

  private def session(d: xyz.kd5ujc.scarab.node.FetchCoordinator.SessionDiagnostic): Json =
    Json.obj(
      "session" -> d.session.asJson,
      "busy" -> d.busy.asJson,
      "pendingRequests" -> d.pendingRequests.asJson,
      "pendingHeaders" -> d.pendingHeaders.asJson,
      "active" -> d.active
        .map(a =>
          Json.obj(
            "token" -> a.token.asJson,
            "requests" -> a.requests.asJson,
            "headers" -> a.headers.asJson
          )
        )
        .asJson,
      "candidateHeaders" -> d.candidateHeaders.asJson,
      "pipeline" -> d.pipeline.fold(Json.Null)(p =>
        Json.obj(
          "peer" -> p.peer.toString.asJson,
          "permitsFree" -> p.permitsFree.asJson,
          "permits" -> p.permits.asJson,
          "queued" -> p.queued.asJson,
          "candidateHeaders" -> p.candidateHeaders.asJson,
          "unpublishedHeaders" -> p.unpublishedHeaders.asJson,
          "capacityRoom" -> p.capacityRoom.asJson,
          "candidateBase" -> p.candidateBase.asJson,
          "candidateTip" -> p.candidateTip.asJson,
          "publishedBase" -> p.publishedBase.asJson,
          "publishedTip" -> p.publishedTip.asJson,
          "candidateTipSlot" -> p.candidateTipSlot.asJson,
          "publishedTipSlot" -> p.publishedTipSlot.asJson,
          "lastReplyCollectedAgoMs" -> p.lastReplyCollectedAgo.map(_.toMillis).asJson,
          "lastReplyAcceptedAgoMs" -> p.lastReplyAcceptedAgo.map(_.toMillis).asJson,
          "lastReplyHandledAgoMs" -> p.lastReplyHandledAgo.map(_.toMillis).asJson
        )
      )
    )

  /** What is running: the build of this jar (sbt-buildinfo). */
  final case class Build(
      version: String,
      scalaVersion: String,
      sbtVersion: String,
      gitCommit: String
  )

  object Build:
    val current: Build =
      Build(BuildInfo.version, BuildInfo.scalaVersion, BuildInfo.sbtVersion, BuildInfo.gitCommit)

  def started(
      peers: List[SocketAddress[Host]],
      genesis: ShelleyGenesis,
      config: NodeConfig,
      topology: Option[Topology],
      startedAt: java.time.Instant
  ): NodeEvent = Started(Build.current, peers, genesis, config, topology, startedAt)

  def finished[S](chain: VolatileChain[S]): NodeEvent = Finished(chain.tip, chain.length)

  private def inbound(remote: String, state: String, reason: Option[String]): Line =
    EventKind.Inbound.line(
      "remote" -> remote.asJson,
      "state" -> state.asJson,
      "reason" -> reason.asJson
    )

  given Traced[NodeEvent] =
    case Started(build, peers, genesis, config, topology, startedAt) =>
      // systemStart uses the Byron startTime when present, otherwise the Shelley systemStart.
      // byronEpochs stays null until a derived Byron/Shelley boundary is known.
      // genesisHashes lists configured hashes checked at startup; optional Dijkstra and
      // checkpoints inputs are compared only when present.
      EventKind.Started.line(
        "build" -> Json.obj(
          "version" -> build.version.asJson,
          "scalaVersion" -> build.scalaVersion.asJson,
          "sbtVersion" -> build.sbtVersion.asJson,
          "gitCommit" -> build.gitCommit.asJson
        ),
        "peer" -> peers.headOption.map(_.toString).asJson,
        "peers" -> peers.map(_.toString).asJson,
        "startedAt" -> startedAt.toString.asJson,
        "networkMagic" -> genesis.networkMagic.asJson,
        "systemStart" -> genesis.geometry.systemStart.toString.asJson,
        "epochLength" -> genesis.geometry.epochSize.asJson,
        "securityParam" -> genesis.geometry.k.asJson,
        "byronEpochs" -> Option
          .unless(genesis.geometry.byron.derived)(genesis.geometry.byron.epochs)
          .asJson,
        "byronEpochSlots" -> genesis.geometry.byron.epochSlots.asJson,
        "hardForkEpochs" -> config.hardForkEpochs.map((e, n) => e.toString -> n).asJson,
        "genesisHashes" -> List(
          "Byron" -> config.hashes.byron,
          "Shelley" -> config.hashes.shelley,
          "Alonzo" -> config.hashes.alonzo,
          "Conway" -> config.hashes.conway,
          "Dijkstra" -> config.hashes.dijkstra,
          "Checkpoints" -> config.hashes.checkpoints
        ).collect { case (role, Some(hash)) => role -> hash.hex }.toMap.asJson,
        "configUnsupported" -> config.settings.unsupported.asJson,
        "topology" -> topology
          .map(t =>
            Json.obj(
              "localRoots" -> t.localRoots.map(_.accessPoints.map(_.toString)).asJson,
              "bootstrapPeers" -> t.bootstrapPeers.map(_.map(_.toString)).asJson,
              "publicRoots" -> t.publicRoots.map(_.accessPoints.map(_.toString)).asJson,
              "useLedgerAfterSlot" -> (t.useLedgerAfterSlot match
                case UseLedgerPeers.Disabled                   => "Disabled"
                case UseLedgerPeers.Use(AfterSlot.Always)      => "Always"
                case UseLedgerPeers.Use(AfterSlot.After(slot)) => s"After($slot)"
              ).asJson
            )
          )
          .asJson
      )
    case Blst(report) =>
      EventKind.Blst.line(
        "platform" -> report.platform.toString.asJson,
        "cpu" -> (report.cpu match
          case CpuSupport.Known(features) =>
            Json.obj("features" -> features.toList.map(_.flag).sorted.asJson)
          case CpuSupport.Unknown => Json.obj("features" -> Json.Null)),
        "library" -> (report.build match
          case LibraryBuild.Portable => Json.obj("build" -> "portable".asJson)
          case LibraryBuild.Other(sha256) =>
            Json.obj("build" -> "other".asJson, "sha256" -> sha256.asJson)
          case LibraryBuild.OnLibraryPath => Json.obj("build" -> "library-path".asJson))
      )
    case PraosSyncUntrusted(position) =>
      EventKind.PraosSyncUntrusted.line(
        "consensusMode" -> "PraosMode".asJson,
        "start" -> (position match
          case SyncAdvisory.Position.FromOrigin => "origin"
          case _                                => "behind"
        ).asJson,
        "slotsBehind" -> (position match
          case SyncAdvisory.Position.Behind(slots) => Some(slots)
          case _                                   => None
        ).asJson
      )
    case NetworkConfigUpdate(notice) =>
      (notice.level match
        case TopologyNotice.Level.Info    => EventKind.NetworkConfigUpdateInfo
        case TopologyNotice.Level.Warning => EventKind.NetworkConfigUpdateWarning
      ).line("message" -> notice.message.asJson)
    case PeerSharingOnProducer =>
      EventKind.NetworkConfigUpdateWarning.line(
        "message" -> xyz.kd5ujc.scarab.node.PeerSharingWarning.message.asJson
      )
    case ReferenceBuildChosen(build) =>
      EventKind.ReferenceBuild.line(xyz.kd5ujc.scarab.node.ReferenceBuildFlag.fields(build)*)
    case DebugStateInOlderLayout(rewritten) =>
      EventKind.DebugStateInOlderLayout.line(
        "query" -> rewritten.query.toString.asJson,
        "version" -> rewritten.version.number.asJson,
        "heldIn" -> xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_2.name.asJson,
        "writtenIn" -> xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1.name.asJson,
        "leftOut" -> List("markSnapshotEpoch").asJson
      )
    case UnstableReferenceBuild(build) =>
      EventKind.UnstableReferenceBuild.line(
        "build" -> build.name.asJson,
        "experimentalHardForksEnabled" -> false.asJson
      )
    case JitWorkaroundMissing(jvm) =>
      EventKind.JitWorkaroundMissing.line(
        "vm" -> jvm.name.asJson,
        "version" -> jvm.version.asJson,
        "reduceAllocationMerges" -> jvm.merges.label.asJson,
        "recommendedOptions" -> xyz.kd5ujc.scarab.node.JitWorkaround.Options.asJson,
        "issue" -> "https://github.com/KD5UJC-XYZ/scarab/issues/1521".asJson
      )
    case PlutusCrypto(report) =>
      EventKind.PlutusCrypto.line(
        "platform" -> report.platform.directory.asJson,
        "library" -> (report.library match
          case CryptoLibrary.Resource(name, sha256) =>
            Json.obj(
              "source" -> "resource".asJson,
              "path" -> name.asJson,
              "sha256" -> sha256.hex.asJson
            )
          case CryptoLibrary.OnLibraryPath(file, sha256) =>
            Json.obj(
              "source" -> "library-path".asJson,
              "path" -> file.toString.asJson,
              "sha256" -> sha256.map(_.hex).asJson
            ))
      )
    case PlutusVmChosen(PlutusVmSelection.Scarab) =>
      EventKind.PlutusVm.line("vm" -> PlutusVm.Scarab.name.asJson)
    case PlutusVmChosen(PlutusVmSelection.Scalus(eligibility)) =>
      EventKind.PlutusVm.line(
        "vm" -> PlutusVm.Scalus.name.asJson,
        "eligibility" -> eligibility.label.asJson
      )
    case OfficialConfiguration(network, build) =>
      import xyz.kd5ujc.scarab.node.OfficialNetwork
      val source = OfficialNetwork.source(build)
      EventKind.OfficialConfiguration.line(
        "network" -> network.label.asJson,
        "page" -> OfficialNetwork.page(network).toString.asJson,
        "repository" -> OfficialNetwork.Repository.toString.asJson,
        "revision" -> source.revision.asJson,
        "retrieved" -> source.retrieved.toString.asJson
      )
    case ConfigKeysIgnored(keys) => EventKind.ConfigKeysIgnored.line("keys" -> keys.toList.asJson)
    case Listening(address)      => EventKind.Listening.line("address" -> address.asJson)
    case Memory(sample)          => EventKind.Memory.line("sample" -> sample)
    case CpuStarvation(drift, threshold, interval) =>
      EventKind.CpuStarvation.line(
        "clockDriftMs" -> drift.toMillis.asJson,
        "threshold" -> threshold.asJson,
        "intervalMs" -> interval.toMillis.asJson
      )
    case LogLinesDropped(sink, dropped) =>
      EventKind.LogLinesDropped.line(
        "sink" -> sink.toString.toLowerCase.asJson,
        "dropped" -> dropped.asJson
      )
    case Stalled(idle, ours, peers) =>
      EventKind.Stalled.line(
        "idleSeconds" -> idle.toSeconds.asJson,
        "ourBlock" -> ours.asJson,
        "peerBlock" -> peers.asJson
      )
    case StallState(report, dump) =>
      EventKind.StallState.line(
        "sessions" -> report.sessions.map(NodeEvent.session).asJson,
        "admissions" -> Json.obj(
          "capacity" -> report.admissions.capacity.asJson,
          "held" -> report.admissions.held.asJson,
          "queued" -> report.admissions.queued.asJson,
          "worker" -> report.admissions.worker.fold(Json.Null)(w =>
            Json.obj(
              "work" -> w.work.asJson,
              "stage" -> w.stage.asJson,
              "inStageMs" -> w.inStage.toMillis.asJson,
              "runningMs" -> w.running.toMillis.asJson
            )
          ),
          "publishWaiting" -> report.admissions.publishWaiting.asJson,
          "oldestPublishWaitMs" -> report.admissions.oldestPublishWait.map(_.toMillis).asJson
        ),
        "droppedReports" -> report.droppedReports.asJson,
        "withheld" -> report.withheld
          .map(w =>
            Json.obj(
              "hash" -> w.hash.hex.asJson,
              "slot" -> w.slot.asJson,
              "kind" -> Traced.noVerdictKind(w.cause).asJson,
              "attempts" -> w.attempts.asJson,
              "retryInMs" -> w.retryIn.map(_.toMillis).asJson
            )
          )
          .asJson,
        "decisionLock" -> report.decisionLock.fold(Json.Null)(h =>
          Json.obj("heldBy" -> h.by.asJson, "runningMs" -> h.running.toMillis.asJson)
        ),
        "fiberDump" -> dumpJson(dump)
      )
    case StallDumped(state, fibers) =>
      EventKind.StallDump.line("stateFile" -> dumpJson(state), "fiberDump" -> dumpJson(fibers))
    case StallExit(idle, ours, peers) =>
      EventKind.StallExit.line(
        "idleSeconds" -> idle.toSeconds.asJson,
        "ourBlock" -> ours.asJson,
        "peerBlock" -> peers.asJson
      )
    case StateDumped(slot, hash, epoch, millis) =>
      EventKind.StateDump.line(
        "slot" -> slot.asJson,
        "hash" -> hash.hex.asJson,
        "epoch" -> epoch.asJson,
        "millis" -> millis.asJson
      )
    case StateDumpRefused(slot, hash, epoch, error) =>
      EventKind.StateDumpRefused.line(
        "slot" -> slot.asJson,
        "hash" -> hash.hex.asJson,
        "epoch" -> epoch.asJson,
        "error" -> error.asJson
      )
    case StateDumpNotWritten(slot, hash, epoch, failure) =>
      failure match
        case xyz.kd5ujc.scarab.node.StateDump.Failure.Write(file, cause) =>
          EventKind.StateDumpNotWritten.line(
            "slot" -> slot.asJson,
            "hash" -> hash.hex.asJson,
            "epoch" -> epoch.asJson,
            "file" -> file.toString.asJson,
            "error" -> cause.toString.asJson
          )
        case xyz.kd5ujc.scarab.node.StateDump.Failure.Dumper(cause) =>
          EventKind.StateDumpNotWritten.line(
            "slot" -> slot.asJson,
            "hash" -> hash.hex.asJson,
            "epoch" -> epoch.asJson,
            "error" -> cause.toString.asJson
          )
    case PlutusCaseNotWritten(failure) =>
      failure match
        case xyz.kd5ujc.scarab.node.tools.PlutusCases.Failure.Write(file, cause) =>
          EventKind.PlutusCaseNotWritten.line(
            "file" -> file.toString.asJson,
            "error" -> cause.toString.asJson
          )
        case xyz.kd5ujc.scarab.node.tools.PlutusCases.Failure.Recorder(cause) =>
          EventKind.PlutusCaseNotWritten.line("error" -> cause.toString.asJson)
    case VerificationCache(summary) =>
      EventKind.VerificationCache.line("summary" -> summary.asJson)
    case LeiosNotify(event) => leiosNotify(event)
    case LeiosFetch(event)  => LeiosFetchLines.line(event)
    case LeiosValidClaim(slot, hash, announcingSlot, announcingHash, held) =>
      EventKind.LeiosValidClaim.line(
        "blockSlot" -> slot.asJson,
        "blockHash" -> hash.hex.asJson,
        "announcingSlot" -> announcingSlot.asJson,
        "announcingHash" -> announcingHash.hex.asJson,
        "claimsHeld" -> held.asJson
      )
    case LeiosClaimNotRecorded(slot, hash, outcome) =>
      val (kind, detail) = LeiosClaimCheck.Unrecorded.rendered(outcome)
      EventKind.LeiosClaimNotRecorded.line(
        "blockSlot" -> slot.asJson,
        "blockHash" -> hash.hex.asJson,
        "outcome" -> kind.asJson,
        "detail" -> detail.asJson
      )
    case ForgotLeiosCertBlocks(count) =>
      EventKind.ForgotLeiosCertBlocks.line("count" -> count.asJson)
    case ReceivedBlockDiscarded(hash, cause) =>
      EventKind.ReceivedBlockDiscarded.line(
        "hash" -> hash.hex.asJson,
        "reason" -> cause.message.asJson
      )
    case Failed(e) =>
      EventKind.Error.line("kind" -> e.productPrefix.asJson, "message" -> e.message.asJson)
    case AssertionsFailed(file, failure) =>
      EventKind.Error.line(
        "kind" -> failure.productPrefix.asJson,
        "message" ->
          s"--assertions-file $file: ${failure.message}; the node goes on without its assertions".asJson
      )
    case Faulted(fault) =>
      EventKind.Fatal.line(
        "kind" -> (fault match
          case _: Fatal.Unavailable  => "unavailable"
          case _: Fatal.Storage      => "storage"
          case _: Fatal.Internal     => "internal"
          case _: Fatal.Defect       => "defect"
          case _: Fatal.Unverifiable => "unverifiable"
          case _: Fatal.LeiosVoting  => "leiosVoting"
        ).asJson,
        "message" -> fault.message.asJson,
        "exitCode" -> Main.FaultExitCode(fault).code.asJson
      )
    case Finished(tip, retained) =>
      EventKind.Finished.line("tip" -> Traced.point(tip), "retained" -> retained.asJson)
    case HeadersChecked(validated, unchecked, waited) =>
      EventKind.HeadersChecked.line(
        "validated" -> validated.asJson,
        "unchecked" -> unchecked.asJson,
        "waited" -> waited.asJson
      )
    case ChainSyncRounds(rounds, headers, avgMs, maxMs, maxDepth) =>
      EventKind.ChainSyncRounds.line(
        "rounds" -> rounds.asJson,
        "headers" -> headers.asJson,
        "avgMs" -> avgMs.asJson,
        "maxMs" -> maxMs.asJson,
        "maxDepth" -> maxDepth.asJson
      )
    case SlowFetch(millis) => EventKind.SlowFetch.line("millis" -> millis.asJson)
    case Inbound(remote, event) =>
      event match
        case InboundEvent.Accepted       => inbound(remote, "accepted", None)
        case InboundEvent.Duplex         => inbound(remote, "duplex", None)
        case InboundEvent.Unidirectional => inbound(remote, "unidirectional", None)
        case InboundEvent.Closed(reason) => inbound(remote, "closed", Some(reason.message))
        case InboundEvent.Refused(reason) =>
          inbound(remote, "refused", Some(reason.message)).at(Severity.Warning)
    // `NetRd` and `NetWr` are not measured: the reference's released build writes 0 too
    // (trace-resources 0.2.4 `Linux.hs`, without `WITH_NETSTAT`)
    case Resources(s) =>
      EventKind.ResourceStats.line(
        "Alloc" -> s.allocatedBytes.asJson,
        "CentiBlkIO" -> s.centiBlockIo.asJson,
        "CentiCpu" -> s.centiCpu.asJson,
        "CentiGC" -> s.centiGc.asJson,
        "CentiMut" -> s.centiMutator.asJson,
        "FsRd" -> s.readBytes.asJson,
        "FsWr" -> s.writtenBytes.asJson,
        "GcsMajor" -> s.majorCollections.asJson,
        "GcsMinor" -> s.minorCollections.asJson,
        "Heap" -> s.heapBytes.asJson,
        "Live" -> s.liveBytes.asJson,
        "NetRd" -> 0.asJson,
        "NetWr" -> 0.asJson,
        "RSS" -> s.residentBytes.asJson,
        "Threads" -> s.threads.asJson
      )
    case LedgerMeasured(metrics)      => LedgerLines.metrics(metrics)
    case MuxCountersRead(set, counts) => MuxLines.counters(set, counts)
    case Diffusion(connection, event) => DiffusionLines.line(connection, event)
    case LocalServer(trace)           => LocalServerLines.line(trace)
    case RemoteServer(trace) =>
      trace match
        case BearerServer.Trace.AcceptError(failure) =>
          EventKind.RemoteAcceptError.line("reason" -> failure.show.asJson)
        case BearerServer.Trace.ServerStopped => EventKind.RemoteServerStopped.line()
        case BearerServer.Trace.ServerError(failure) =>
          EventKind.RemoteServerError.line("reason" -> failure.show.asJson)
    case SocketConfigError(error) => EventKind.SocketConfigError.line("error" -> error.show.asJson)
    case DiffusionErrored(failure) =>
      EventKind.DiffusionErrored.line("error" -> failure.show.asJson)
    // `forMachine` of `ShutdownTrace` (cardano-node 11.1.3,
    // `Cardano/Node/Tracing/Tracers/Shutdown.hs` 36-41)
    case ShutdownArmedAt(limit) => EventKind.ShutdownArmedAt.line("limit" -> limit.json)
    case RequestingShutdown(limit, tip) =>
      EventKind.RequestingShutdown.line("reason" -> limit.reason(tip).asJson)
    case PeerEstablishmentFailed(peer, error) =>
      EventKind.PeerSelectionPromote
        .line(
          "action" -> "failed".asJson,
          "peer" -> peer.toString.asJson,
          "operation" -> "Establish".asJson,
          "reason" -> error.message.asJson
        )
        .at(Severity.Warning)
    case PeerSelection(trace)        => PeerSelectionLines.trace(trace)
    case PeerChurn(trace)            => PeerSelectionLines.churn(trace)
    case LedgerPeers(trace)          => PeerSelectionLines.ledger(trace)
    case LocalRoots(trace)           => PeerSelectionLines.localRoots(trace)
    case PeerCounters(counters)      => PeerSelectionLines.counters(counters)
    case OutboundConnections(state)  => PeerSelectionLines.outbound(state)
    case GsmTransition(phase, event) => PeerSelectionLines.gsm(phase, event)
    case FetchModeChanged(mode)      => PeerSelectionLines.fetchMode(mode)
    case Library(logger, severity, message, thrown) =>
      EventKind.Slf4j
        .line(
          "logger" -> logger.asJson,
          "level" -> severity.toString.asJson,
          "message" -> message.asJson,
          "thrown" -> thrown.asJson
        )
        .at(severity)

/** The lines of the node-to-client socket and server: the reference's names, severities and machine
  * fields (ouroboros-network c45735a5,
  * `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection.hs` 29-113 and
  * `ouroboros-network/tracing/Ouroboros/Network/Tracing/Server.hs` 72-97), the event standing for
  * the reference's `kind`. A path is `show` of its `LocalAddress` where the reference shows one
  * (`LocalAddress "/p"`) and the plain path where it encodes the address to JSON.
  */
private object LocalServerLines:
  import LocalServerTraces.Trace

  private def mode(m: Int): Json = s"0o${Integer.toOctalString(m)}".asJson

  def line(trace: Trace): Line = trace match
    case Trace.CreateSystemdSocketForSnocketPath(a) =>
      EventKind.CreateSystemdSocketForSnocketPath.line("path" -> a.show.asJson)
    case Trace.CreatedLocalSocket(a) => EventKind.CreatedLocalSocket.line("path" -> a.show.asJson)
    case Trace.ConfiguringLocalSocket(a, fd) =>
      EventKind.ConfiguringLocalSocket.line("path" -> a.show.asJson, "socket" -> fd.show.asJson)
    case Trace.ConfiguredLocalSocket(a, fd) =>
      EventKind.ConfiguredLocalSocket.line("path" -> a.show.asJson, "socket" -> fd.show.asJson)
    case Trace.ListeningLocalSocket(a, fd) =>
      EventKind.ListeningLocalSocket.line("path" -> a.show.asJson, "socket" -> fd.show.asJson)
    case Trace.LocalSocketUp(a, fd) =>
      EventKind.LocalSocketUp.line("path" -> a.show.asJson, "socket" -> fd.show.asJson)
    case Trace.InsecureLocalSocketPermissions(a, m) =>
      EventKind.InsecureLocalSocketPermissions.line("path" -> a.show.asJson, "mode" -> mode(m))
    case Trace.InsecureLocalSocketDirectory(a, m) =>
      EventKind.InsecureLocalSocketDirectory.line("path" -> a.show.asJson, "mode" -> mode(m))
    case Trace.RunLocalServer(a) => EventKind.RunLocalServer.line("localAddress" -> a.show.asJson)
    case Trace.ServerStarted(addresses) =>
      EventKind.ServerStarted.line(
        "addresses" -> addresses.map(a => Json.obj("path" -> a.path.asJson)).asJson
      )
    case Trace.AcceptConnection(id) =>
      EventKind.AcceptConnection.line(
        "address" -> Json.obj(
          "localAddress" -> id.local.path.asJson,
          "remoteAddress" -> id.remote.path.asJson
        )
      )
    case Trace.AcceptError(error)   => EventKind.AcceptError.line("reason" -> error.show.asJson)
    case Trace.ServerStopped        => EventKind.ServerStopped.line()
    case Trace.ServerError(failure) => EventKind.ServerError.line("reason" -> failure.show.asJson)

/** The line of what the Leios build's LeiosNotify client received. */
private def leiosNotify(event: LeiosNotifyEvent): Line =
  def rational(w: Weight): Json = s"${w.value.numerator}/${w.value.denominator}".asJson
  event match
    case LeiosNotifyEvent.Announced(connection, point, relay, age) =>
      EventKind.LeiosNotifyAnnouncement.line(
        "connection" -> connection.asJson,
        "slot" -> point.slot.toBigInt.asJson,
        "ebHash" -> point.hash.bytes.hex.asJson,
        "relayed" -> (relay == ShouldRelay.DoRelay).asJson,
        "ageMillis" -> age.toMillis.asJson
      )
    case LeiosNotifyEvent.BlockOffered(connection, point, size) =>
      EventKind.LeiosNotifyOffer.line(
        "connection" -> connection.asJson,
        "slot" -> point.slot.toBigInt.asJson,
        "ebHash" -> point.hash.bytes.hex.asJson,
        "part" -> "body".asJson,
        "ebSize" -> size.toLong.asJson
      )
    case LeiosNotifyEvent.BlockTxsOffered(connection, point) =>
      EventKind.LeiosNotifyOffer.line(
        "connection" -> connection.asJson,
        "slot" -> point.slot.toBigInt.asJson,
        "ebHash" -> point.hash.bytes.hex.asJson,
        "part" -> "closure".asJson
      )
    case LeiosNotifyEvent.VoteAcquired(connection, vote, tally) =>
      EventKind.LeiosVoteAcquired.line(
        "connection" -> connection.asJson,
        "rbHash" -> vote.announcingRbHash.bytes.hex.asJson,
        "seat" -> vote.voter.index.asJson,
        "weight" -> rational(tally.weight),
        "tally" -> rational(tally.tally),
        "threshold" -> rational(tally.threshold)
      )
    case LeiosNotifyEvent.Certified(rbHash) =>
      EventKind.LeiosCertified.line("rbHash" -> rbHash.bytes.hex.asJson)
    case LeiosNotifyEvent.AggregationFailed(rbHash, cause) =>
      EventKind.LeiosAggregationFailed.line(
        "rbHash" -> rbHash.bytes.hex.asJson,
        "reason" -> cause.toString.asJson
      )
    case LeiosNotifyEvent.VoteArrivedTooLate(connection, vote, slot) =>
      EventKind.LeiosVoteArrivedTooLate.line(
        "connection" -> connection.asJson,
        "rbHash" -> vote.announcingRbHash.bytes.hex.asJson,
        "seat" -> vote.voter.index.asJson,
        "slot" -> slot.toBigInt.asJson
      )
