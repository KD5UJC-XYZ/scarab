// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import xyz.kd5ujc.scarab.network.DiffusionEvent
import java.time.Instant

/** What one event says in the log: its kind (which gives its namespace), its severity, and the
  * fields of its JSON line after `event` and `at`, in order. Only this package builds one, from an
  * event through its [[Traced]] instance.
  *
  * @param time
  *   When the event happened, if that is not when it is emitted: a line the forger held until its
  *   slot's outcome was final (#1101). The log writes it as the line's `at`; otherwise `at` is the
  *   time the line is emitted, read where it is emitted.
  */
final case class Line private[log] (
    kind: EventKind,
    severity: Severity,
    fields: List[(String, Json)],
    time: Option[Instant] = None
):
  /** The line at another severity than its kind's usual one. */
  private[log] def at(other: Severity): Line = copy(severity = other)

object Line:
  extension [F[_]](log: Log[F])
    /** Log `event`: its line, as its [[Traced]] instance writes it. */
    def emit[E](event: E)(using traced: Traced[E]): F[Unit] = log.tell(traced.line(event))

/** The first part of a namespace: the part of the node an event comes from. */
enum Area:
  /** Start, stop, the process and its environment. */
  case Node

  /** Following peers: the chain, its epochs and eras, and how the peers serve it. */
  case Chain

  /** The ledger state: epoch accounts. */
  case Ledger

  /** Connections, in either direction. */
  case Net
  case Mempool
  case Forge

  /** The slot clock over the era history (the reference's `BlockchainTime`). */
  case BlockchainTime

  /** The chain database: blocks, snapshots, replay. */
  case Storage

  /** What the libraries log through SLF4J (http4s, fs2, ...). */
  case Library

/** Every kind of line the node logs, with its namespace and its usual severity: the node's
  * `MetaTrace` (hermod-tracing `trace-dispatcher/src/Cardano/Logging/Types.hs` 170-179, which gives
  * each message a namespace and a severity and lists `allNamespaces`). The closed list is what the
  * log configuration names, what `docs/running/logging.md` tabulates (`LogDocsSuite`), and what the
  * golden renders once each.
  *
  * The name of the case is the last part of the namespace (`Chain.Extended`), and the `event` field
  * of the JSON line is the same name with a lower-case initial (`extended`): the names the devnet
  * scenarios and the run watchers match on. A `Traced` instance may raise or lower the severity of
  * one event (an inbound connection refused is a `Warning`, one accepted is `Info`).
  *
  * The two-level namespace (area, kind) is flatter than the Haskell node's
  * (`ChainDB.AddBlockEvent.AddedToCurrentChain`): it is enough to configure each event on its own
  * or a whole area at once, and both levels are closed types here, so a configuration that names a
  * namespace that does not exist is refused at start.
  */
enum EventKind(val area: Area, val severity: Severity):
  // the node
  case Started extends EventKind(Area.Node, Severity.Notice)
  case Blst extends EventKind(Area.Node, Severity.Info)
  case PraosSyncUntrusted extends EventKind(Area.Node, Severity.Warning)

  /** The reference build the node mirrors (`--reference-build`, #826), with its pins. */
  case ReferenceBuild extends EventKind(Area.Node, Severity.Notice)

  /** An unstable reference build runs without `ExperimentalHardForksEnabled`, which it is meant
    * for.
    */
  case UnstableReferenceBuild extends EventKind(Area.Node, Severity.Warning)

  /** Lazy start-up check of `libscalus_crypto` under `--plutus-vm scalus` (ADR 0020). */
  case PlutusCrypto extends EventKind(Area.Node, Severity.Info)

  /** The Plutus evaluator the node runs (`--plutus-vm`, ADR 0027). */
  case PlutusVm extends EventKind(Area.Node, Severity.Notice)

  /** `--network`: the official set of files built into the node that it reads (#1635). */
  case OfficialConfiguration extends EventKind(Area.Node, Severity.Notice)

  /** A genesis directory's configuration has top-level keys the node does not read. */
  case ConfigKeysIgnored extends EventKind(Area.Node, Severity.Warning)
  case Listening extends EventKind(Area.Node, Severity.Notice)
  // the node-to-client socket as the network layer sets it up, the reference's
  // `Startup.DiffusionInit` traces of it (ouroboros-network c45735a5,
  // `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection.hs` 155-174)
  case CreateSystemdSocketForSnocketPath extends EventKind(Area.Node, Severity.Info)
  case CreatedLocalSocket extends EventKind(Area.Node, Severity.Info)
  case ConfiguringLocalSocket extends EventKind(Area.Node, Severity.Info)
  case InsecureLocalSocketPermissions extends EventKind(Area.Node, Severity.Warning)
  case InsecureLocalSocketDirectory extends EventKind(Area.Node, Severity.Warning)
  case ConfiguredLocalSocket extends EventKind(Area.Node, Severity.Info)
  case ListeningLocalSocket extends EventKind(Area.Node, Severity.Info)
  case LocalSocketUp extends EventKind(Area.Node, Severity.Info)
  case RunLocalServer extends EventKind(Area.Node, Severity.Info)
  case DiffusionErrored extends EventKind(Area.Node, Severity.Critical)
  // the reference's `Shutdown.ArmedAt` and `Shutdown.Requesting` (cardano-node 11.1.3,
  // `Cardano/Node/Tracing/Tracers/Shutdown.hs` 59-73)
  case ShutdownArmedAt extends EventKind(Area.Node, Severity.Warning)
  case RequestingShutdown extends EventKind(Area.Node, Severity.Warning)
  case Memory extends EventKind(Area.Node, Severity.Info)

  /** The reference's `Resources` (cardano-node 11.1.3 `Tracing/Tracers/Resources.hs`), once a
    * second where a `--log-severity` asks for it ([[LogSettings.defaultThreshold]]).
    */
  case ResourceStats extends EventKind(Area.Node, Severity.Info)

  /** The reference's figures of the ledger once a slot (cardano-node 11.1.3
    * `Tracers/LedgerMetrics.hs`). Not written, nor taken, unless a `--log-severity` asks for them.
    */
  case LedgerMetrics extends EventKind(Area.Node, Severity.Info)
  case CpuStarvation extends EventKind(Area.Node, Severity.Warning)

  /** A sink's queue was full and the sink dropped lines: written by that sink's writer just before
    * the next line its queue took, in that sink alone ([[LogRouter]], ADR 0028).
    */
  case LogLinesDropped extends EventKind(Area.Node, Severity.Warning)
  case StateDump extends EventKind(Area.Node, Severity.Info)
  case StateDumpRefused extends EventKind(Area.Node, Severity.Warning)
  case StateDumpNotWritten extends EventKind(Area.Node, Severity.Warning)
  case PlutusCaseNotWritten extends EventKind(Area.Node, Severity.Warning)
  case VerificationCache extends EventKind(Area.Node, Severity.Debug)
  case Error extends EventKind(Area.Node, Severity.Error)
  // the reference's `Startup.SocketConfigError` (cardano-node 11.1.3,
  // `cardano-node/src/Cardano/Node/Tracing/Tracers/Startup.hs` 323-324, 372)
  case SocketConfigError extends EventKind(Area.Node, Severity.Error)

  /** The reference's `Startup.NetworkConfigUpdateInfo` and `Startup.NetworkConfigUpdateWarning`,
    * with their severities and their `message` (cardano-node 11.1.3,
    * `cardano-node/src/Cardano/Node/Tracing/Tracers/Startup.hs` 226-231, 341-344, 374-375): what
    * the reading of the topology says of it, at start-up and at each reload, and, at start-up only,
    * a block producer with peer sharing on (`Run.hs` 360-366).
    */
  case NetworkConfigUpdateInfo extends EventKind(Area.Node, Severity.Info)
  case NetworkConfigUpdateWarning extends EventKind(Area.Node, Severity.Warning)
  case Fatal extends EventKind(Area.Node, Severity.Error)
  case Finished extends EventKind(Area.Node, Severity.Notice)

  // following the chain
  case Connected extends EventKind(Area.Chain, Severity.Info)
  case Extended extends EventKind(Area.Chain, Severity.Info)
  case RolledBack extends EventKind(Area.Chain, Severity.Notice)

  // A block's way through the node, the reference's traces of block diffusion and chain selection
  // with their severities (ouroboros-consensus d6856cd1 `tracing/Ouroboros/Consensus/Tracing`,
  // the same in cardano-node 11.1.3). Not written unless a `--log-severity` asks for them
  // ([[LogSettings.defaultThreshold]]): `Extended` and `RolledBack` say the chain's changes.
  case AddedToCurrentChain extends EventKind(Area.Chain, Severity.Notice)
  case SwitchedToAFork extends EventKind(Area.Chain, Severity.Notice)

  /** The transactions applied through a block, of the Leios build only (ouroboros-consensus
    * ee9649b0 `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs:1587-1620`). Not written unless a
    * `--log-severity` asks for it.
    */
  case AppliedBlockTotals extends EventKind(Area.Chain, Severity.Info)
  case DownloadedHeader extends EventKind(Area.Chain, Severity.Info)
  case SendFetchRequest extends EventKind(Area.Chain, Severity.Info)
  case CompletedBlockFetch extends EventKind(Area.Chain, Severity.Info)
  case ServerHeaderUpdate extends EventKind(Area.Chain, Severity.Info)
  case SendBlock extends EventKind(Area.Chain, Severity.Info)
  case Epoch extends EventKind(Area.Chain, Severity.Notice)
  case EraTransition extends EventKind(Area.Chain, Severity.Notice)
  case EpochValidated extends EventKind(Area.Chain, Severity.Info)
  case Reconnecting extends EventKind(Area.Chain, Severity.Warning)

  /** The node has no verdict on a block (issue 567): an error of its own implementation. */
  case BlockNoVerdict extends EventKind(Area.Chain, Severity.Error)

  /** The node judges again a block it had no verdict on (issue 693). */
  case BlockNoVerdictRetry extends EventKind(Area.Chain, Severity.Notice)
  case Stalled extends EventKind(Area.Chain, Severity.Warning)
  case StallState extends EventKind(Area.Chain, Severity.Warning)
  case StallDump extends EventKind(Area.Chain, Severity.Warning)
  case StallExit extends EventKind(Area.Chain, Severity.Error)
  case HeadersChecked extends EventKind(Area.Chain, Severity.Info)
  case ChainSyncRounds extends EventKind(Area.Chain, Severity.Info)
  case SlowFetch extends EventKind(Area.Chain, Severity.Info)

  /** What the Leios build's LeiosNotify client received (ouroboros-consensus 2416493b
    * `NodeToNode.hs` 683-765): a peer's announcement taken as new and each offer, as the
    * reference's `TraceLeiosPeer` lines; each vote the vote state counted and the certificate it
    * completed, as its `TraceLeiosVoteAcquired` and `TraceLeiosCertified`; and each vote it
    * accepted that the vote state had only after its deadline
    * (`TraceLeiosNotifyClientVoteArrivedTooLate`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/MiniProtocol/LeiosNotify/Trace.hs:10-14`); and each certificate the vote
    * state could not assemble at the quorum (`TraceLeiosAggregationFailed`,
    * `Ouroboros/Consensus/Leios/VoteState.hs:189-191`).
    */
  case LeiosNotifyAnnouncement extends EventKind(Area.Chain, Severity.Debug)
  case LeiosNotifyOffer extends EventKind(Area.Chain, Severity.Debug)
  case LeiosVoteAcquired extends EventKind(Area.Chain, Severity.Info)
  case LeiosCertified extends EventKind(Area.Chain, Severity.Info)

  /** A sample of the adaptive-endorsement controller: the announcement, whether the next block
    * could certify it, whether it missed its quorum, and the share of the endorser-block capacity
    * the forger forges with now (`LeiosAdaptiveEb`, Info, cardano-node 2d43d1c5
    * `cardano-node/src/Cardano/Node/Tracing/Tracers/LeiosKernel.hs:188-195, 289`).
    */
  case LeiosAdaptiveEb extends EventKind(Area.Chain, Severity.Info)
  case LeiosVoteArrivedTooLate extends EventKind(Area.Chain, Severity.Info)
  case LeiosAggregationFailed extends EventKind(Area.Chain, Severity.Warning)

  /** What the Leios build's LeiosFetch clients did, each named as the reference's trace of it with
    * `Leios` before, and of its severity ([[LeiosFetchLines]]; ouroboros-consensus ee9649b0
    * `tracing/Ouroboros/Consensus/Tracing/LeiosFetch.hs:146-163`).
    */
  case LeiosBlockArrived extends EventKind(Area.Chain, Severity.Debug)
  case LeiosBlockTxSources extends EventKind(Area.Chain, Severity.Info)
  case LeiosTxsArrived extends EventKind(Area.Chain, Severity.Debug)
  case LeiosBlockAcquired extends EventKind(Area.Chain, Severity.Info)
  case LeiosBlockTxsAcquired extends EventKind(Area.Chain, Severity.Info)
  case LeiosClosureSummary extends EventKind(Area.Chain, Severity.Info)
  case LeiosHedgeOpened extends EventKind(Area.Chain, Severity.Info)
  case LeiosPenaltyCharged extends EventKind(Area.Chain, Severity.Info)

  /** The Genesis traces (issue 1397), under the last part of the reference's namespace and with its
    * severity (cardano-node 11.1.3, `Cardano/Node/Tracing/Tracers/Consensus.hs`): the GDD's
    * evaluations and disconnections (`Consensus.GDD.TraceGDDEvent`, Debug, 946-953), ChainSync
    * jumping's events of a peer (`Consensus.CSJ.*`, Debug, 2048-2064), the rotation of the dynamo
    * (`Consensus.DevotedBlockFetch.RotatedDynamo`, Info, 2102-2111) and Genesis BlockFetch's
    * demotion of a peer that starved chain selection (`BlockFetch.Decision.PeerStarvedUs`, Info,
    * 661). The reference's default configuration lets only `PeerStarvedUs` through
    * ([[LogSettings.defaultThreshold]]).
    */
  case TraceGDDEvent extends EventKind(Area.Chain, Severity.Debug)
  case BecomingObjector extends EventKind(Area.Chain, Severity.Debug)
  case BlockedOnJump extends EventKind(Area.Chain, Severity.Debug)
  case InitializedAsDynamo extends EventKind(Area.Chain, Severity.Debug)
  case NoLongerDynamo extends EventKind(Area.Chain, Severity.Debug)
  case NoLongerObjector extends EventKind(Area.Chain, Severity.Debug)
  case SentJumpInstruction extends EventKind(Area.Chain, Severity.Debug)
  case RotatedDynamo extends EventKind(Area.Chain, Severity.Info)
  case PeerStarvedUs extends EventKind(Area.Chain, Severity.Info)

  // the ledger state
  case LedgerEpoch extends EventKind(Area.Ledger, Severity.Info)

  // connections
  case Connection extends EventKind(Area.Net, Severity.Info)

  /** The node-wide counters of the node-to-node muxes, and of the node-to-client ones, every seven
    * seconds under the 11.2 build: the reference's `Net.Mux.Counters.Remote` and
    * `Net.Mux.Counters.Local` (ouroboros-network f4bf3dd0 `tracing/Network/Mux/Tracing.hs`
    * 667-750). Not written unless a `--log-severity`, or under `run` the configuration's
    * `TraceOptions`, admits them, as the reference's defaults do not; their metrics are set anyway.
    */
  case MuxCountersRemote extends EventKind(Area.Net, Severity.Info)
  case MuxCountersLocal extends EventKind(Area.Net, Severity.Info)
  case Inbound extends EventKind(Area.Net, Severity.Info)
  // the node-to-client server, the reference's `Net.Server.Local` traces (ouroboros-network
  // c45735a5, `ouroboros-network/tracing/Ouroboros/Network/Tracing/Server.hs` 99-113)
  case ServerStarted extends EventKind(Area.Net, Severity.Notice)
  case AcceptConnection extends EventKind(Area.Net, Severity.Debug)
  case AcceptError extends EventKind(Area.Net, Severity.Error)
  case ServerStopped extends EventKind(Area.Net, Severity.Notice)
  case ServerError extends EventKind(Area.Net, Severity.Critical)

  /** A client at node-to-client V16 to V22 was answered `DebugNewEpochState` or `DebugEpochState`
    * in the 11.1 layout, as cardano-node 11.1.3 answers, from a state the 11.2 build holds in the
    * 11.2 layout, which leaves out the mark snapshot's epoch ([[ntc.DebugStateForm]]). Scarab's own
    * line: the reference defines no such version, so it has no such trace. At `Notice`, so that the
    * reference's default `TraceOptions` let it through under `run`.
    */
  case DebugStateInOlderLayout extends EventKind(Area.Net, Severity.Notice)
  // the node-to-node server's accept loop, the reference's `Net.Server.Remote` traces of the same
  // kinds and severities
  case RemoteAcceptError extends EventKind(Area.Net, Severity.Error)
  case RemoteServerStopped extends EventKind(Area.Net, Severity.Notice)
  case RemoteServerError extends EventKind(Area.Net, Severity.Critical)

  // the peer governor (G1): the targets, the roots, the moves between temperatures, the sensitive
  // state, the counters, the Genesis State Machine
  case PeerSelectionTargets extends EventKind(Area.Net, Severity.Notice)
  case PeerSelectionRoots extends EventKind(Area.Net, Severity.Info)
  case PeerSelectionPromote extends EventKind(Area.Net, Severity.Info)
  case PeerSelectionDemote extends EventKind(Area.Net, Severity.Info)
  case PeerSelectionSource extends EventKind(Area.Net, Severity.Warning)
  case PeerSelectionForget extends EventKind(Area.Net, Severity.Info)
  case PeerSelectionSensitive extends EventKind(Area.Net, Severity.Notice)
  case PeerSelectionCounters extends EventKind(Area.Net, Severity.Info)
  case PeerSelectionChurn extends EventKind(Area.Net, Severity.Info)
  case LedgerPeers extends EventKind(Area.Net, Severity.Info)
  case LocalRoots extends EventKind(Area.Net, Severity.Info)
  case OutboundConnections extends EventKind(Area.Net, Severity.Info)
  case GsmTransition extends EventKind(Area.Net, Severity.Notice)
  case FetchModeChanged extends EventKind(Area.Net, Severity.Info)

  // the mempool
  case MempoolAdded extends EventKind(Area.Mempool, Severity.Info)
  case MempoolRejected extends EventKind(Area.Mempool, Severity.Info)
  case MempoolWaiting extends EventKind(Area.Mempool, Severity.Info)
  case MempoolDropped extends EventKind(Area.Mempool, Severity.Info)
  case MempoolAdopted extends EventKind(Area.Mempool, Severity.Info)
  case MempoolRemoved extends EventKind(Area.Mempool, Severity.Info)
  case MempoolSynced extends EventKind(Area.Mempool, Severity.Info)
  case GetSnapshotFor extends EventKind(Area.Mempool, Severity.Debug)

  // The reference's traces of the mempool and of the transactions peers send, with their severities
  // (cardano-node 11.1.3 `Tracers/Consensus.hs` 1179-1193, ouroboros-network c45735a5
  // `tracing/Ouroboros/Network/Tracing/TxSubmission/Inbound.hs` 115-116). Not written unless a
  // `--log-severity` asks for them, as those of a block's way through the node.
  case AddedTx extends EventKind(Area.Mempool, Severity.Info)
  case RejectedTx extends EventKind(Area.Mempool, Severity.Info)
  case RemoveTxs extends EventKind(Area.Mempool, Severity.Info)
  case TxSubmissionCollected extends EventKind(Area.Mempool, Severity.Debug)
  case TxSubmissionProcessed extends EventKind(Area.Mempool, Severity.Debug)

  // forging
  case ForgeStarted extends EventKind(Area.Forge, Severity.Notice)

  /** cardano-node 11.1.3 `Startup.BlockForgingUpdate`, with its severity (the default, `Info`) and
    * its field (`Tracers/Startup.hs` 201-204 and 391): whether the node forges, at start-up and at
    * each reload.
    */
  case BlockForgingUpdate extends EventKind(Area.Forge, Severity.Info)

  /** The forging loop's traces, cardano-node 11.1.3 `Forge.Loop.*` one level shallower, with the
    * reference's names and severities (`Cardano/Node/Tracing/Tracers/Consensus.hs` 1541-1600).
    */
  case StartLeadershipCheck extends EventKind(Area.Forge, Severity.Info)
  case SlotIsImmutable extends EventKind(Area.Forge, Severity.Error)
  case BlockFromFuture extends EventKind(Area.Forge, Severity.Error)
  case BlockContext extends EventKind(Area.Forge, Severity.Debug)
  case LedgerState extends EventKind(Area.Forge, Severity.Debug)
  case NoLedgerView extends EventKind(Area.Forge, Severity.Error)
  case LedgerView extends EventKind(Area.Forge, Severity.Debug)
  case ForgeStateUpdateError extends EventKind(Area.Forge, Severity.Critical)
  case NodeCannotForge extends EventKind(Area.Forge, Severity.Error)
  case NodeNotLeader extends EventKind(Area.Forge, Severity.Info)
  case NodeIsLeader extends EventKind(Area.Forge, Severity.Info)
  case ForgeTickedLedgerState extends EventKind(Area.Forge, Severity.Debug)
  case ForgePrepared extends EventKind(Area.Forge, Severity.Info)
  case ForgePreparedPartial extends EventKind(Area.Forge, Severity.Warning)
  case ForgeUnprepared extends EventKind(Area.Forge, Severity.Info)
  case ForgingMempoolSnapshot extends EventKind(Area.Forge, Severity.Debug)
  case ForgedBlock extends EventKind(Area.Forge, Severity.Info)
  case DidntAdoptBlock extends EventKind(Area.Forge, Severity.Error)
  case ForgedInvalidBlock extends EventKind(Area.Forge, Severity.Error)
  case AdoptedBlock extends EventKind(Area.Forge, Severity.Info)

  /** No certificate to certify the endorser block the parent announced (`TraceForgeNoLeiosCert`,
    * ouroboros-consensus a65b396b `tracing/Ouroboros/Consensus/Tracing/Consensus.hs:1948`, Info).
    */
  case ForgeNoLeiosCert extends EventKind(Area.Forge, Severity.Info)

  /** Why the forger certifies nothing, or nothing more, although it has a certificate
    * (`TraceNoEndorserBlock`, `TraceEndorserBlockNotApplicable` and `TraceEndorserBlockCutShort`,
    * ouroboros-consensus ee9649b0 `tracing/Ouroboros/Consensus/Tracing/Consensus.hs:1947-1949`).
    */
  case NoEndorserBlock extends EventKind(Area.Forge, Severity.Warning)
  case EndorserBlockNotApplicable extends EventKind(Area.Forge, Severity.Error)
  case EndorserBlockCutShort extends EventKind(Area.Forge, Severity.Warning)

  /** The blockchain time's traces (cardano-node 11.1.3 `BlockchainTime.*`, `Tracers/Consensus.hs`
    * 1841-1846).
    */
  case StartTimeInTheFuture extends EventKind(Area.BlockchainTime, Severity.Warning)
  case CurrentSlotUnknown extends EventKind(Area.BlockchainTime, Severity.Warning)
  case SystemClockMovedBack extends EventKind(Area.BlockchainTime, Severity.Warning)

  /** cardano-node 11.1.3 `Forge.StateInfo`: `Info`, raised to `Warning` with seven KES periods or
    * fewer left and to `Alert` with one or none (`Tracers/KESInfo.hs` 129-150).
    */
  case StateInfo extends EventKind(Area.Forge, Severity.Info)

  // Scarab's own accounts of the forger
  case Forged extends EventKind(Area.Forge, Severity.Info)
  case Adopted extends EventKind(Area.Forge, Severity.Info)
  case Lost extends EventKind(Area.Forge, Severity.Notice)
  case NotKept extends EventKind(Area.Forge, Severity.Warning)

  /** A forged block's wait for chain selection's verdict still pending at the onset of the next
    * slot (ADR 0029's amendment of 2026-12-16, an approved Deviation); the reference waits
    * silently.
    */
  case AdoptionPending extends EventKind(Area.Forge, Severity.Warning)
  case KesEvolved extends EventKind(Area.Forge, Severity.Info)
  case KesReloaded extends EventKind(Area.Forge, Severity.Notice)
  case KesReloadRefused extends EventKind(Area.Forge, Severity.Error)
  case KesPersistFailed extends EventKind(Area.Forge, Severity.Error)
  case KesFileAbsent extends EventKind(Area.Forge, Severity.Warning)
  case KesWrittenByRename extends EventKind(Area.Forge, Severity.Warning)
  case KesKeyAhead extends EventKind(Area.Forge, Severity.Warning)
  case KeyFileGroupAccess extends EventKind(Area.Forge, Severity.Warning)
  case ForgeFailed extends EventKind(Area.Forge, Severity.Error)
  case ForgeDefect extends EventKind(Area.Forge, Severity.Critical)
  case ForgeEpoch extends EventKind(Area.Forge, Severity.Notice)

  /** An epoch's leader schedule, when it is complete and whenever a restart changes it (#1101,
    * decision 7); the reference keeps its schedule to itself.
    */
  case LeaderSchedule extends EventKind(Area.Forge, Severity.Info)

  /** An attempt at a slot that did not count: a block built ahead of the slot and not handed over,
    * or an attempt made again (#1101, Q4).
    */
  case ForgeDiscarded extends EventKind(Area.Forge, Severity.Debug)

  /** A slot the pool leads that had begun when the node started: no block is forged for it (an
    * approved Deviation, #1970).
    */
  case StartSlotSkipped extends EventKind(Area.Forge, Severity.Notice)

  /** The clock fiber's first reading is in a slot before the node's start: the clock was ahead at
    * the start and was put back since (#1970).
    */
  case ClockBehindStart extends EventKind(Area.Forge, Severity.Warning)

  // the chain database
  case FormatMigrated extends EventKind(Area.Storage, Severity.Notice)
  case ImmutableOpened extends EventKind(Area.Storage, Severity.Info)
  case VolatileOpened extends EventKind(Area.Storage, Severity.Info)
  case ReceivedOpened extends EventKind(Area.Storage, Severity.Info)

  /** Debug, as the reference's VolatileDB traces `Truncate` (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs` 2714; ouroboros-consensus 808e40054
    * `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs` 3288).
    */
  case ReceivedTruncated extends EventKind(Area.Storage, Severity.Debug)

  /** Debug, as the reference's VolatileDB traces `InvalidFileNames` and `BlockAlreadyHere`
    * (cardano-node 11.1.3 `cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs` 2713 and 2715;
    * ouroboros-consensus 808e40054 `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs` 3287 and 3289).
    */
  case ReceivedInvalidFileNames extends EventKind(Area.Storage, Severity.Debug)
  case ReceivedBlockAlreadyHere extends EventKind(Area.Storage, Severity.Debug)

  /** Debug, as the reference's ChainDB traces `ScheduledGC` and `PerformedGC` (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs` 1183-1184; ouroboros-consensus
    * 808e40054 `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs` 1349-1350).
    */
  case ScheduledGC extends EventKind(Area.Storage, Severity.Debug)
  case PerformedGC extends EventKind(Area.Storage, Severity.Debug)

  /** The immutable store's open cut the chain before a block whose certified endorser block the
    * Leios store's immutable partition does not hold.
    */
  case ImmutableIncomplete extends EventKind(Area.Storage, Severity.Warning)

  /** Debug, as the reference's ChainDB traces `ChainSelStarvationEvent` (cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Tracing/Tracers/ChainDB.hs` 182-183 and 212): an edge of chain
    * selection's starvation.
    */
  case ChainSelStarvationEvent extends EventKind(Area.Storage, Severity.Debug)
  case ReceivedBlockDiscarded extends EventKind(Area.Storage, Severity.Warning)
  case VolatileResumed extends EventKind(Area.Storage, Severity.Info)
  case NetworkRecorded extends EventKind(Area.Storage, Severity.Info)
  case SnapshotSkipped extends EventKind(Area.Storage, Severity.Warning)

  /** A skipped snapshot was deleted, as the reference's `DeletedSnapshot`. */
  case SnapshotDeleted extends EventKind(Area.Storage, Severity.Info)

  /** A skipped snapshot could not be deleted; the restore went on, as the reference's does. */
  case SnapshotNotDeleted extends EventKind(Area.Storage, Severity.Warning)

  /** A checkpoint no snapshot lists could not be deleted at the start; the start went on. */
  case CheckpointNotDeleted extends EventKind(Area.Storage, Severity.Warning)
  case SnapshotRestored extends EventKind(Area.Storage, Severity.Info)
  case SnapshotUnbound extends EventKind(Area.Storage, Severity.Warning)
  case SnapshotWritten extends EventKind(Area.Storage, Severity.Info)

  /** The reference's trace of a ledger snapshot, when it begins and when it is done (cardano-node
    * 11.1.3 `Tracers/ChainDB.hs` 1885). Not written unless a `--log-severity` asks for it.
    */
  case TookSnapshot extends EventKind(Area.Storage, Severity.Info)
  case SnapshotFailed extends EventKind(Area.Storage, Severity.Error)
  case SnapshotRefused extends EventKind(Area.Storage, Severity.Error)
  case ReplayStarted extends EventKind(Area.Storage, Severity.Info)
  case ReplayProgress extends EventKind(Area.Storage, Severity.Info)
  case ReplayFinished extends EventKind(Area.Storage, Severity.Info)
  case ShutdownSnapshot extends EventKind(Area.Storage, Severity.Info)

  // Leios voting, `TraceLeiosVoting` 's cases with their severities (ouroboros-consensus ee9649b0
  // `tracing/Ouroboros/Consensus/Tracing/LeiosVoting.hs:94-99`), and the lines Scarab keeps beside
  // them
  case LeiosKernelMsg extends EventKind(Area.Chain, Severity.Info)
  case LeiosVoteScheduled extends EventKind(Area.Chain, Severity.Info)
  case LeiosEbValidating extends EventKind(Area.Chain, Severity.Info)
  case LeiosEbTxValidated extends EventKind(Area.Chain, Severity.Debug)
  case LeiosEbValidated extends EventKind(Area.Chain, Severity.Info)
  case LeiosTxsPrevalidated extends EventKind(Area.Chain, Severity.Info)
  case LeiosPrevalidationSkipped extends EventKind(Area.Chain, Severity.Info)
  case LeiosVoted extends EventKind(Area.Chain, Severity.Info)
  case LeiosNotVoted extends EventKind(Area.Chain, Severity.Info)

  /** No vote for an endorser block whose election's vote window had opened when the voter started
    * (an approved Deviation, #1970).
    */
  case LeiosWindowOpenAtStart extends EventKind(Area.Chain, Severity.Notice)

  /** A certifying block's claim recorded by the certificate precheck (`TraceLeiosValidClaim`, Debug
    * as the reference's, `LeiosDemoTypes.hs:2684-2687` at 2416493b).
    */
  case LeiosValidClaim extends EventKind(Area.Chain, Severity.Debug)

  /** A certifying block's claim the certificate precheck did not record ([[LeiosClaimCheck]]):
    * Scarab's own, so that a claim it rejects is seen before a rejection refuses the block at
    * arrival, as `checkLeiosCert` does at ouroboros-consensus d6856cd1 (`ChainSel.hs:1505-1546`,
    * issue 1589).
    */
  case LeiosClaimNotRecorded extends EventKind(Area.Chain, Severity.Info)

  /** The certifying blocks the start did not select, forgotten (`ForgotLeiosCertBlocks`, Info as
    * the reference's, `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs:3350` at 2416493b).
    */
  case ForgotLeiosCertBlocks extends EventKind(Area.Storage, Severity.Info)

  /** A forgotten block put in the received-block log again, no longer forgotten
    * (`ReadmittedForgottenBlock`, Debug as the reference's,
    * `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs:3319-3323, 3351` at 2416493b).
    */
  case ReadmittedForgottenBlock extends EventKind(Area.Storage, Severity.Debug)

  // Leios forging, the `TraceLeiosKernel` cases the forge loop traces, with their `kind` s and
  // severities (`LeiosDemoTypes.hs:2019-2047, 2133-2137, 2341-2344, 2402` at ouroboros-consensus 2416493b)
  case LeiosBlockForged extends EventKind(Area.Chain, Severity.Info)
  case LeiosBlockAnnounced extends EventKind(Area.Chain, Severity.Info)
  case LeiosBlockCertified extends EventKind(Area.Chain, Severity.Info)
  case LeiosCertifiedAndAnnounced extends EventKind(Area.Chain, Severity.Info)

  // the libraries
  case Slf4j extends EventKind(Area.Library, Severity.Info)

  /** A line of this kind, at its usual severity. */
  def line(fields: (String, Json)*): Line = Line(this, severity, fields.toList)

  /** The `event` field of the JSON line: the case name with a lower-case initial. */
  lazy val name: String = toString.head.toLower.toString + toString.tail

  /** `Area.Kind`, as the configuration names it. */
  def namespace: String = s"$area.$this"

object EventKind:
  /** The kind of the line of `event` ([[DiffusionLines]]), for a caller that makes the line only
    * where a sink wants it.
    */
  def of(event: DiffusionEvent): EventKind = event match
    case _: DiffusionEvent.DownloadedHeader      => DownloadedHeader
    case _: DiffusionEvent.SendFetchRequest      => SendFetchRequest
    case _: DiffusionEvent.CompletedBlockFetch   => CompletedBlockFetch
    case _: DiffusionEvent.ServerUpdate          => ServerHeaderUpdate
    case _: DiffusionEvent.SendBlock             => SendBlock
    case _: DiffusionEvent.TransactionsCollected => TxSubmissionCollected
    case _: DiffusionEvent.TransactionsProcessed => TxSubmissionProcessed

  /** The kinds of the lines the servers tell of. */
  val served: Vector[EventKind] =
    Vector(ServerHeaderUpdate, SendBlock, TxSubmissionCollected, TxSubmissionProcessed)
