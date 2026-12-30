// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.FileText.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import io.circe.Json
import io.circe.syntax.*
import com.comcast.ip4s.{Host, Port, SocketAddress, host, ip, port}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.crypto.bls.{BlstReport, CpuFeature, CpuSupport, LibraryBuild, Platform}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, FollowerEvent, SchedulingReport, SelectView}
import xyz.kd5ujc.scarab.ledger.state.Word64 as TotalsWord
import xyz.kd5ujc.scarab.consensus.ChainSelection.ReasonForSwitch
import xyz.kd5ujc.scarab.consensus.state.StateMirrorError
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  ChainError,
  FormatVersion,
  FileKind,
  ForgeError,
  Header,
  NetworkIdentity,
  OCertError,
  PeerError,
  PlutusStats,
  StorageError,
  ValidationError
}
import xyz.kd5ujc.scarab.network.{
  AcceptFailure,
  BearerServer,
  ConnectionEnd,
  ConnectionError,
  ConnectionEvent,
  ConnectionId,
  DiffTime,
  DiffusionEvent,
  DiffusionFailure,
  Errno,
  ErrnoCause,
  FileDescriptor,
  LocalAddress,
  LocalConnectionId,
  LocalServer,
  NetworkError,
  ServedChange,
  SocketConfigError,
  SystemCall,
  SystemCallError,
  Word32
}
import xyz.kd5ujc.scarab.node.{
  InboundEnd,
  InboundEvent,
  DnsName,
  LedgerPeersTrace,
  PoolResolverFailure,
  LeiosPrevalidation,
  LocalRootsTrace,
  NodeSetup,
  PeerSnapshotError,
  ResourceStats,
  Topology
}
import xyz.kd5ujc.scarab.ledger.state.{Derived, MirrorError}
import xyz.kd5ujc.scarab.ledger.PoolRelayError
import xyz.kd5ujc.scarab.node.forge.{
  NoExchange,
  BlockForgingState,
  CannotForge,
  DiscardReason,
  ClockTrace,
  ForgeEpochStats,
  ForgeEvent,
  ForgeTrace,
  ForgedInvalid,
  KesEvolutionError,
  KesInfo,
  OutsideForecastRange,
  ReloadRefusal
}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.mempool.{MempoolEvent, Rejection}
import xyz.kd5ujc.scarab.protocol.{ChainSync, ConnectionState, Era}
import xyz.kd5ujc.scarab.storage.{
  ImmutableStore,
  Migrated,
  SnapshotRefusal,
  StorageEvent,
  VolatileStore
}

/** One value of every event the node logs, and of every case of the event types it logs, for the
  * rendering golden (`node/src/test/resources/log/golden.jsonl`).
  */
object LogSamples:
  private def bytes(hex: String): Bytes =
    Bytes.fromHex(hex).fold(e => sys.error(e.toString), identity)
  val hash: Bytes = bytes("ab" * 32)
  val other: Bytes = bytes("cd" * 28)
  val block: BlockRef = BlockRef(BigInt(4200), hash, BigInt(17))
  val point: ChainSync.Point = ChainSync.Point.Block(ChainSync.UInt64.saturating(4200), hash)
  val tip: ChainSync.Tip = ChainSync.Tip(point, ChainSync.UInt64.saturating(17))

  /** The eras capture: a real genesis and a real header. */
  private val fixtures = Path.of("fixtures/eras")
  val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixtures.resolve("genesis"))
      .fold(e => sys.error(e.message), identity)
  val header: Header =
    val raw = Files.readAllLines(fixtures.resolve("blocks.hex")).asScala.find(_.nonEmpty).get
    Block
      .decode(bytes(raw), setup.geometry.byron.epochSlots)
      .fold(e => sys.error(e.message), _.header)

  val peers: List[SocketAddress[Host]] =
    List(SocketAddress(Host.fromString("127.0.0.1").get, Port.fromInt(3001).get))
  val topology: Topology = parseTopology(
    """{"localRoots":[{"accessPoints":[{"address":"127.0.0.1","port":3001}],"advertise":false,"valency":1}],"publicRoots":[{"accessPoints":[],"advertise":false}],"bootstrapPeers":null,"useLedgerAfterSlot":-1}"""
  )
    .fold(e => sys.error(e.message), identity)

  val blstReports: List[BlstReport] = List(
    BlstReport(
      Platform.LinuxAmd64,
      CpuSupport.Known(Set(CpuFeature.Adx, CpuFeature.Bmi2)),
      LibraryBuild.Portable
    ),
    BlstReport(Platform.Other, CpuSupport.Unknown, LibraryBuild.Other("00ff")),
    BlstReport(Platform.LinuxAmd64, CpuSupport.Known(Set.empty), LibraryBuild.OnLibraryPath)
  )

  private val peerA: SocketAddress[Host] = SocketAddress(host"10.0.0.1", port"3001")
  private val peerB: SocketAddress[Host] = SocketAddress(host"relay.example.org", port"3001")
  private val peerC: SocketAddress[Host] = SocketAddress(host"10.0.0.3", port"3001")

  /** Every case of the governor's trace. */
  val peerSelection: List[Trace[SocketAddress[Host]]] = List(
    Trace.TargetsChanged(Targets.relay),
    Trace.LocalRootsChanged(3, 2),
    Trace.JudgementChanged(LedgerStateJudgement.TooOld),
    Trace.OnlyBootstrapPeers(),
    Trace.RootsRequest(60, 2),
    Trace.RootsResults(Set(peerB, peerA), 0, 3600.seconds),
    Trace.RootsFailure(-2, 4.seconds),
    Trace.Promote(Temperature.Cold, List(peerA, peerB), local = true, 30, 1),
    Trace.PromoteDone(Temperature.Warm, peerA, 30, 2),
    Trace.PromoteFailed(Temperature.Cold, peerB, FailureClass.Transient, Some(5.seconds), false),
    Trace.PromoteFailed(Temperature.Warm, peerB, FailureClass.Misbehaved, None, true),
    Trace.PromoteAborted(Temperature.Warm, peerA),
    Trace.Demote(
      Temperature.Hot,
      List(peerA),
      local = false,
      20,
      21,
      Map(peerA -> None, peerB -> Some(0L))
    ),
    Trace.DemoteDone(Temperature.Warm, peerA, 29),
    Trace.DemoteFailed(Temperature.Hot, peerB, timedOut = true),
    Trace.DemoteAsynchronous(
      peerA,
      Temperature.Warm,
      None,
      None,
      xyz.kd5ujc.scarab.node.SessionEnd.returnReason(xyz.kd5ujc.scarab.node.SessionEnd.Returned),
      Some(10.seconds)
    ),
    Trace.DemoteAsynchronous(
      peerA,
      Temperature.Warm,
      None,
      None,
      xyz.kd5ujc.scarab.node.SessionEnd
        .returnReason(xyz.kd5ujc.scarab.node.SessionEnd.NoMoreIntersection),
      Some(120.seconds)
    ),
    Trace.DemoteAsynchronous(
      peerA,
      Temperature.Warm,
      None,
      None,
      xyz.kd5ujc.scarab.node.SessionEnd
        .returnReason(xyz.kd5ujc.scarab.node.SessionEnd.RolledBackPastIntersection(point)),
      Some(180.seconds)
    ),
    Trace.DemoteAsynchronous(
      peerB,
      Temperature.Cold,
      Some(FailureClass.Transient),
      Some("unavailable: connection closed"),
      None,
      Some(12.5.seconds)
    ),
    Trace.PeerActionFailed(
      peerA,
      xyz.kd5ujc.scarab.network.PeerOperation.Deactivate,
      xyz.kd5ujc.scarab.network.PeerActionError.ApplicationFailures(
        cats.data.NonEmptyVector.of(
          xyz.kd5ujc.scarab.network.ProtocolResults
            .MiniProtocolFailure(2, xyz.kd5ujc.scarab.network.NetworkError.Timeout(2, "idle")),
          xyz.kd5ujc.scarab.network.ProtocolResults.MiniProtocolFailure(
            3,
            xyz.kd5ujc.scarab.network.NetworkError
              .BearerClosed(xyz.kd5ujc.scarab.network.NetworkError.Closure.PeerClosed)
          )
        )
      )
    ),
    Trace.CachedBlockRejected(
      peerA,
      SourceRefusal.Typed(ValidationError(point, BlockFailure.HeaderDiffers)),
      BigInt(7),
      true
    ),
    Trace.CachedBlockRejected(
      peerA,
      SourceRefusal.Typed(ValidationError(point, BlockFailure.HeaderDiffers)),
      BigInt(8),
      false
    ),
    Trace.ForgetCold(150, 160, List(peerB)),
    Trace.Forgotten(List(peerA)),
    Trace.BigLedgerRequest(15, 3),
    Trace.BigLedgerResults(Set(peerB, peerA), 0, 5.seconds),
    Trace.BigLedgerFailure(-1, 2.seconds),
    Trace.ForgetBigLedger(15, 17, List(peerA)),
    Trace.PromoteBigLedger(Temperature.Cold, List(peerA, peerB), 10, 4),
    Trace
      .DemoteBigLedger(Temperature.Hot, List(peerB), 5, 6, Map(peerA -> Some(3L), peerB -> None)),
    Trace.PickInbound(List(peerA)),
    Trace.ShareRequests(8, List(peerA)),
    Trace.ShareResults(List(peerA -> PeerShare.Result.Peers(Vector(peerB))), List(peerB))
  )

  /** Every case of the ledger-peers worker's trace. */
  val ledgerPeers: List[LedgerPeersTrace] = List(
    LedgerPeersTrace.SnapshotLoaded(WithOrigin.At(BigInt(123624952)), 37),
    LedgerPeersTrace.SnapshotIgnored(PeerSnapshotError.Missing("bigLedgerPools")),
    LedgerPeersTrace.SnapshotVerified(matches = true),
    LedgerPeersTrace.SnapshotVerificationFailed(
      xyz.kd5ujc.scarab.ledger.StorageError.Io("immutable", new java.io.IOException("read failed"))
    ),
    LedgerPeersTrace.Refreshed(StakeSource.Ledger, 612, 118, WithOrigin.At(BigInt(125430904))),
    LedgerPeersTrace.Refreshed(StakeSource.Nothing, 0, 0, WithOrigin.Origin),
    LedgerPeersTrace
      .PoolSkipped(Bytes.fromArray(Array.fill(28)(7.toByte)), PoolRelayError.BadPort(1)),
    LedgerPeersTrace.PoolRelaysResolveFailed(
      PoolResolverFailure.Resolver(new java.net.UnknownHostException("relay.example"))
    ),
    LedgerPeersTrace.Unreadable(MirrorError.DerivedMismatch(Derived.VrfKeyHashes))
  )

  /** Every case of the local roots' DNS trace (an invalid name leaves it empty, and the coverage
    * check fails).
    */
  val localRoots: List[LocalRootsTrace] =
    DnsName
      .from("relay.example")
      .toOption
      .toList
      .map(LocalRootsTrace.Error(_, new IllegalStateException("injected lookup defect")))

  private val counters: GovernorState.Counters =
    given Ordering[SocketAddress[Host]] = Ordering.by(_.toString)
    val roots = LocalRoots.fromGroups(
      List(
        RootGroupSpec(
          1,
          2,
          List(
            peerA -> RootConfig(
              false,
              DiffusionMode.InitiatorOnly,
              ConnectionState.Provenance.Outbound,
              true
            )
          )
        )
      )
    )
    val state = GovernorState
      .initial[SocketAddress[Host]](
        1L,
        roots,
        Targets.relay,
        Sensitivity.initial(BootstrapPeers.Use(BootstrapSources(BigInt(0))))
      )
      .copy(
        peers = scala.collection.immutable.SortedMap(
          peerA -> PeerRecord.cold(Origin.Local).copy(status = Status.Hot),
          peerB -> PeerRecord.cold(Origin.Bootstrap).copy(status = Status.Warm(Duration.Zero)),
          peerC -> PeerRecord.cold(Origin.BigLedger).copy(status = Status.Hot)
        ),
        localRoots = roots
      )
    state.view(1.second).counters

  val peerCounters: List[GovernorState.Counters] = List(counters)

  /** One of each trace of the churn governor. */
  val churnTraces: List[Churn.Trace] = List(
    Churn.Trace.Mode(ChurnMode.Praos(FetchMode.Deadline)),
    Churn.Trace.Mode(ChurnMode.Genesis),
    Churn.Trace.Action(Churn.Step.DecreaseActive, 1500.millis, -4),
    Churn.Trace.Timeout(Churn.Step.IncreaseKnown, 80.seconds, 0),
    Churn.Trace.Wait(3412.seconds)
  )

  val outboundStates: List[OutboundConnectionsState] = OutboundConnectionsState.values.toList

  val gsmEvents: List[(Gsm.Phase, Gsm.Event)] = List(
    (Gsm.Phase.Syncing, Gsm.Event.PreSyncingToSyncing),
    (Gsm.Phase.PreSyncing, Gsm.Event.SyncingToPreSyncing),
    (Gsm.Phase.CaughtUp, Gsm.Event.EnterCaughtUp(2)),
    (Gsm.Phase.PreSyncing, Gsm.Event.LeaveCaughtUp(Gsm.DurationFromNow.Already)),
    (Gsm.Phase.PreSyncing, Gsm.Event.LeaveCaughtUp(Gsm.DurationFromNow.After(90.seconds)))
  )

  private val socket = LocalAddress("/ipc/node.socket")
  private val descriptor = FileDescriptor(20)
  private val exhausted =
    SystemCallError(SystemCall.Accept, ErrnoCause.Known(Errno.EMFILE), None)

  /** The node-to-client socket set up, warned of (a socket left to the umask 022, `0o140755`, and a
    * directory anyone may write, `0o41777`), and its server: a client accepted, an accept that
    * failed, the server stopped and ended by an error.
    */
  val localServer: List[LocalServer.Trace] = List(
    LocalServer.Trace.CreateSystemdSocketForSnocketPath(socket),
    LocalServer.Trace.CreatedLocalSocket(socket),
    LocalServer.Trace.ConfiguringLocalSocket(socket, descriptor),
    LocalServer.Trace.ConfiguredLocalSocket(socket, descriptor),
    LocalServer.Trace.ListeningLocalSocket(socket, descriptor),
    LocalServer.Trace.LocalSocketUp(socket, descriptor),
    LocalServer.Trace.InsecureLocalSocketPermissions(socket, 0xc1ed),
    LocalServer.Trace.InsecureLocalSocketDirectory(LocalAddress("/tmp/node é.socket"), 0x43ff),
    LocalServer.Trace.RunLocalServer(socket),
    LocalServer.Trace.ServerStarted(List(socket)),
    LocalServer.Trace.AcceptConnection(
      LocalConnectionId(socket, LocalAddress("/ipc/node.socket@0"))
    ),
    LocalServer.Trace.AcceptError(AcceptFailure.System(exhausted)),
    LocalServer.Trace.ServerStopped,
    LocalServer.Trace.ServerError(DiffusionFailure.System(exhausted))
  )

  /** The node-to-node server's accept loop: an accept that failed, the server stopped and ended by
    * that error.
    */
  val remoteServer: List[BearerServer.Trace] = List(
    BearerServer.Trace.AcceptError(AcceptFailure.System(exhausted)),
    BearerServer.Trace.ServerStopped,
    BearerServer.Trace.ServerError(DiffusionFailure.System(exhausted))
  )

  /** A directory where the socket should be, as the reference names it. */
  val socketConfigError: SocketConfigError = SocketConfigError.LocalSocketError(
    "/ipc/node.socket",
    SystemCallError(SystemCall.RemoveLink, ErrnoCause.Known(Errno.EISDIR), Some("/ipc/node.socket"))
  )

  /** A bind into a directory that is not there. */
  val diffusionErrored: DiffusionFailure =
    DiffusionFailure.System(SystemCallError(SystemCall.Bind, ErrnoCause.Known(Errno.ENOENT), None))

  val inbound: List[InboundEvent] = List(
    InboundEvent.Accepted,
    InboundEvent.Duplex,
    InboundEvent.Unidirectional,
    InboundEvent.Closed(
      InboundEnd.Connection(
        ConnectionEnd
          .Closed(NetworkError.Closure.PeerClosed)
      )
    ),
    InboundEvent.Refused(ConnectionError.InboundLimit("10.0.0.2:4000", 64))
  )

  val connection: List[ConnectionEvent] = List(
    ConnectionEvent.Opened("10.0.0.1:3001", ConnectionState.Provenance.Outbound),
    ConnectionEvent.Pruned(Vector("10.0.0.3:3001"), 1, 3),
    ConnectionEvent.Changed(
      "10.0.0.1:3001",
      ConnectionState.ReservedOutbound,
      ConnectionState.Unnegotiated(ConnectionState.Provenance.Outbound)
    ),
    ConnectionEvent.Refused(ConnectionError.InboundLimit("10.0.0.2:4000", 64)),
    ConnectionEvent.Closed(
      "10.0.0.1:3001",
      ConnectionState.Provenance.Inbound,
      ConnectionEnd
        .Closed(NetworkError.Closure.PeerClosed)
    ),
    ConnectionEvent.AcceptRateLimited(DiffTime.of(2500.millis), 448),
    ConnectionEvent.AcceptHardLimit(Word32.fromUnsigned(512)),
    ConnectionEvent.AcceptResumed(511)
  )

  val mempool: List[MempoolEvent] = List(
    MempoolEvent.Added(hash, 300, 2, 600L),
    MempoolEvent.Rejected(
      None,
      Rejection.Malformed(
        xyz.kd5ujc.scarab.ledger.TransactionDecodeProblem.Ledger(
          xyz.kd5ujc.scarab.ledger.LedgerDecodeError
            .ArrayLength(xyz.kd5ujc.scarab.ledger.DecodeField.Transaction, 3, 2)
        )
      ),
      2,
      600L
    ),
    MempoolEvent.Rejected(
      Some(hash),
      Rejection.Full(TxMeasure(300, 0, 0, 0), TxMeasure(100, 0, 0, 0)),
      2,
      600L
    ),
    MempoolEvent.Dropped(
      hash,
      Rejection.AlreadyHeld(hash),
      xyz.kd5ujc.scarab.node.mempool.DropCause.Revalidation
    ),
    MempoolEvent.Dropped(
      hash,
      Rejection.AlreadyHeld(hash),
      xyz.kd5ujc.scarab.node.mempool.DropCause.Withdrawal
    ),
    MempoolEvent.Waiting(Some(hash), TxMeasure(300, 0, 0, 0), TxMeasure(100, 0, 0, 0)),
    MempoolEvent.WaitingForTime(
      Some(hash),
      xyz.kd5ujc.scarab.network.DiffTime.picoseconds(BigInt("5250000000000")),
      xyz.kd5ujc.scarab.network.DiffTime.picoseconds(BigInt("5000000000000"))
    ),
    MempoolEvent.Rejected(
      Some(hash),
      Rejection.TooSlow(
        hash,
        xyz.kd5ujc.scarab.protocol.Era.Conway,
        1234567891.nanos,
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
      ),
      2,
      600L
    ),
    MempoolEvent.Rejected(
      Some(hash),
      Rejection.TimedOut(xyz.kd5ujc.scarab.node.mempool.MempoolTimeout(Some(hash), 1500.millis)),
      2,
      600L
    ),
    MempoolEvent.Adopted(hash),
    MempoolEvent.Removed(hash),
    MempoolEvent.Synced(3, 900L, 1),
    MempoolEvent.Synced(3, 900L, 0),
    MempoolEvent.Invalidated(cats.data.NonEmptyVector.of(hash, hash), 1, 300L),
    MempoolEvent.GetSnapshotFor(
      500.millis,
      4201,
      Some(hash),
      501.millis,
      3,
      xyz.kd5ujc.scarab.node.mempool.TimeBoundedLoop.Done.TimeoutReached
    )
  )

  val forgeStats: ForgeEpochStats = ForgeEpochStats(
    slotsChecked = 100,
    blockFromFuture = 2,
    noLedgerView = 1,
    notLeader = 92,
    leaderSlots = 5,
    forged = 5,
    adopted = 4,
    didntAdopt = 1,
    replaced = 1,
    latencyCount = 4,
    latencyTotalMs = 50,
    latencyMaxMs = 20
  )

  /** Every trace of the forging loop once. */
  val forgeTraces: List[ForgeTrace] =
    val tip = BlockRef(BigInt(4203), Bytes.fromArray(Array.fill(32)(9.toByte)), BigInt(170)).point
    // The final four traces: the first block, on genesis; a key already poisoned; the mempool at
    // the origin
    List(
      ForgeTrace.StartLeadershipCheck(BigInt(4201)),
      ForgeTrace.SlotIsImmutable(BigInt(4203), tip, BigInt(170)),
      ForgeTrace.BlockFromFuture(BigInt(4204), BigInt(4206)),
      ForgeTrace.BlockContext(BigInt(4201), BigInt(18), point),
      ForgeTrace.LedgerState(BigInt(4201), point),
      ForgeTrace.NoLedgerView(BigInt(4201), OutsideForecastRange(Some(BigInt(10)), 141, 4201)),
      ForgeTrace.LedgerView(BigInt(4201)),
      ForgeTrace.ForgeStateUpdateError(
        BigInt(6200),
        KesEvolutionError.CouldNotEvolve(KesInfo(BigInt(0), BigInt(62), 61), BigInt(62))
      ),
      ForgeTrace.NodeCannotForge(BigInt(4201), CannotForge.KeyNotUsableYet(33, 40)),
      ForgeTrace.NodeNotLeader(BigInt(4201)),
      ForgeTrace.NodeIsLeader(BigInt(4201)),
      ForgeTrace.ForgeTickedLedgerState(BigInt(4201), point),
      ForgeTrace.ForgePrepared(BigInt(4201), 12),
      ForgeTrace.ForgePreparedPartial(BigInt(4201), 4),
      ForgeTrace.ForgeUnprepared(BigInt(4201)),
      ForgeTrace.ForgingMempoolSnapshot(BigInt(4201), point, Some(hash), BigInt(4201)),
      ForgeTrace.ForgedBlock(BigInt(4201), point, hash, BigInt(18), Some(hash)),
      ForgeTrace.DidntAdoptBlock(BigInt(4201), hash),
      ForgeTrace.ForgedInvalidBlock(
        BigInt(4201),
        hash,
        ForgedInvalid.Block(ValidationError(point, BlockFailure.HeaderDiffers))
      ),
      ForgeTrace.AdoptedBlock(BigInt(4201), hash, 1890L, Vector(hash))
    ) ++ List(
      ForgeTrace.BlockContext(BigInt(1), BigInt(0), ChainSync.Point.Origin),
      ForgeTrace.ForgeStateUpdateError(
        BigInt(6201),
        KesEvolutionError.KeyAlreadyPoisoned(KesInfo(BigInt(0), BigInt(62), 61), BigInt(62))
      ),
      ForgeTrace.ForgingMempoolSnapshot(BigInt(1), ChainSync.Point.Origin, None, BigInt(0)),
      ForgeTrace.ForgedBlock(BigInt(1), ChainSync.Point.Origin, hash, BigInt(0), None)
    )
  // The StateInfo entries: far from expiry, at seven periods left, and at one
  val forge: List[ForgeEvent] = List(
    ForgeEvent.Started(other, hash, BigInt(0), BigInt(62), BigInt(3), BigInt(10))
  ) ++ forgeTraces.map(ForgeEvent.Loop(_)) ++ List(
    ForgeEvent.Clock(
      ClockTrace.StartTimeInTheFuture(java.time.Instant.parse("2026-10-01T00:00:00Z"), 1500.millis)
    ),
    ForgeEvent.Clock(
      ClockTrace.CurrentSlotUnknown(java.time.Instant.parse("2026-10-01T05:00:00Z"))
    ),
    ForgeEvent.Clock(
      ClockTrace.SystemClockMovedBack(
        java.time.Instant.parse("2026-10-01T05:00:10Z"),
        java.time.Instant.parse("2026-10-01T05:00:02Z")
      )
    ),
    ForgeEvent.StateInfo(KesInfo(BigInt(30), BigInt(92), 3)),
    ForgeEvent.StateInfo(KesInfo(BigInt(30), BigInt(92), 55)),
    ForgeEvent.StateInfo(KesInfo(BigInt(30), BigInt(92), 61)),
    ForgeEvent.Forged(
      BigInt(4200),
      BigInt(3),
      BigInt(17),
      hash,
      Some(hash),
      Vector(hash),
      1024L,
      BigInt(32),
      1,
      BigInt(500),
      BigInt(1000),
      BigInt(3)
    ),
    ForgeEvent.Forged(
      BigInt(1),
      BigInt(0),
      BigInt(0),
      hash,
      None,
      Vector.empty,
      0L,
      BigInt(0),
      0,
      BigInt(0),
      BigInt(0),
      BigInt(0)
    ),
    ForgeEvent.Adopted(block, Some(12L)),
    ForgeEvent.Adopted(block, None),
    ForgeEvent.Lost(BigInt(4200), hash, "slot battle"),
    ForgeEvent.NotKept(
      BigInt(4200),
      hash,
      xyz.kd5ujc.scarab.node.Follower.Retention.Defect(new IllegalStateException("keeping fault"))
    ),
    ForgeEvent.AdoptionPending(BigInt(4200), hash, 1250.millis),
    ForgeEvent.KesEvolved(BigInt(33), 2),
    ForgeEvent.KesReloaded(BigInt(4), BigInt(30), BigInt(62), BigInt(33)),
    ForgeEvent.BlockForgingUpdate(BlockForgingState.EnabledBlockForging),
    ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging),
    ForgeEvent.BlockForgingUpdate(BlockForgingState.NotEffective),
    ForgeEvent.KesReloadRefused(ReloadRefusal.Counter(OCertError.CounterTooSmall(5, 3))),
    ForgeEvent.KesPersistFailed(
      BigInt(33),
      ForgeError.KeyFile(
        "kes.skey",
        xyz.kd5ujc.scarab.ledger.ForgeKeyProblem.Io(new java.io.IOException("disk full"))
      ),
      xyz.kd5ujc.scarab.node.forge.KesRetry.ByNode
    ),
    ForgeEvent.KeyFileGroupAccess("vrf.skey", 0x1a0),
    ForgeEvent.KesFileAbsent(BigInt(34), "/keys/kes.skey"),
    ForgeEvent.KesWrittenByRename(NoExchange.Refused(22)),
    ForgeEvent.KesWrittenByRename(NoExchange.NotLinux),
    ForgeEvent.KesKeyAhead(BigInt(53), BigInt(50)),
    ForgeEvent.Failed(BigInt(4202), ForgeError.KeyPeriodOutOfRange(33, 0, 32)),
    ForgeEvent.Defect(
      BigInt(4203),
      xyz.kd5ujc.scarab.ledger.ForgeDefect.BodySize(90116, BigInt(90112)),
      Vector(hash)
    ),
    ForgeEvent.Defect(
      BigInt(4205),
      xyz.kd5ujc.scarab.ledger.ForgeDefect.BlockDecode(ChainError.NoIntersection),
      Vector.empty
    ),
    ForgeEvent.EpochSummary(BigInt(3), forgeStats),
    ForgeEvent.EpochSummary(BigInt(4), ForgeEpochStats()),
    ForgeEvent.Scheduled(BigInt(4), Vector(BigInt(4207), BigInt(4291)), 8.3333333, settled = true),
    ForgeEvent.Scheduled(BigInt(5), Vector.empty, 0.0, settled = false),
    ForgeEvent.Discarded(BigInt(4207), DiscardReason.BlockContext, Some(hash)),
    ForgeEvent.Discarded(BigInt(4208), DiscardReason.Inputs, Some(hash)),
    ForgeEvent.Discarded(BigInt(4209), DiscardReason.Credentials, Some(hash)),
    ForgeEvent.Discarded(BigInt(4210), DiscardReason.Refused, None),
    ForgeEvent.Discarded(BigInt(4211), DiscardReason.NotLed, None),
    ForgeEvent.Discarded(BigInt(4212), DiscardReason.Certificate, Some(hash)),
    ForgeEvent.StartSlotSkipped(
      BigInt(4213),
      java.time.Instant.parse("2026-10-01T05:00:30.300Z"),
      java.time.Instant.parse("2026-10-01T05:00:20.300Z")
    )
  ) ++ leiosForge.map(ForgeEvent.Leios(_))

  /** The forge loop's Leios lines, one of each. */
  lazy val leiosForge: List[xyz.kd5ujc.scarab.node.forge.LeiosForgeTrace] =
    import xyz.kd5ujc.scarab.node.forge.LeiosForgeTrace
    import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
    import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
    val point = EbPoint(Word64.fromUnsigned(4200L), EbHash.fromBytes(hash))
    List(
      LeiosForgeTrace.NoLeiosCert(BigInt(4200), hash),
      LeiosForgeTrace.BlockCertified(BigInt(4214), point),
      LeiosForgeTrace.BlockForged(BigInt(4214), point, 3, 120L, 42000L),
      LeiosForgeTrace.BlockAnnounced(hash, point),
      LeiosForgeTrace.CertifiedAndAnnounced(BigInt(4214), hash),
      LeiosForgeTrace.NoEndorserBlock(point),
      LeiosForgeTrace.EndorserBlockNotApplicable(
        point,
        xyz.kd5ujc.scarab.ledger.ForgeError.Certify(
          xyz.kd5ujc.scarab.ledger.ForgeCertifyProblem.OnGenesis
        )
      ),
      LeiosForgeTrace.EndorserBlockCutShort(point)
    )

  val scheduling: SchedulingReport = SchedulingReport(
    120L,
    35L,
    2L,
    1L,
    Map(
      "rules" -> SchedulingReport.Step(10L, 40L, 200L),
      "select" -> SchedulingReport.Step(5L, 3L, 9L)
    )
  )

  val praosView: SelectView = SelectView(
    blockNo = BigInt(17),
    slot = BigInt(4200),
    issuer = Some(bytes("0a" * 32)),
    issueNo = BigInt(3),
    tieBreak = Some(bytes("3f29" * 32)),
    era = Some(Era.Conway)
  )
  private val byronView: SelectView =
    SelectView(BigInt(17), BigInt(4200), None, BigInt(0), None, era = Some(Era.Byron))

  val switchReasons: List[ReasonForSwitch] = List(
    ReasonForSwitch.Longer(BigInt(16), BigInt(17)),
    ReasonForSwitch.Boundary,
    ReasonForSwitch.HigherOCert(BigInt(3), BigInt(4)),
    ReasonForSwitch.VRFTiebreak(bytes("3f29"), bytes("3e00"))
  )

  /** A remote set's snapshot: a peer's close and a ChainSync initiator's failure counted, and bytes
    * both ways, out of order in the maps as a snapshot may hold them.
    */
  val muxCounts: xyz.kd5ujc.scarab.network.MuxCounters.Counts =
    import xyz.kd5ujc.scarab.network.{Mux, MuxCounters}
    MuxCounters.Counts(
      MuxCounters.Failures.none
        .counted(MuxCounters.Failure.PeerClosed)
        .counted(MuxCounters.Failure.MiniProtocol(2, Mux.Role.Initiator)),
      Map(
        (3, Mux.Role.Initiator) -> 120L,
        (2, Mux.Role.Responder) -> 40L,
        (2, Mux.Role.Initiator) -> 96L
      ),
      Map((2, Mux.Role.Initiator) -> 1520L, (3, Mux.Role.Initiator) -> 65536L)
    )

  val resources: ResourceStats =
    ResourceStats(7912, 1212, 6700, 11, 3524, 94701592520L, 5630880536L, 9528410112L, 9599819776L,
      2, 4096, 8192, 41)

  val diffusion: List[DiffusionEvent] = List(
    DiffusionEvent.DownloadedHeader(BigInt(4200), BigInt(17), hash),
    DiffusionEvent.SendFetchRequest(hash, 2),
    DiffusionEvent.CompletedBlockFetch(hash, 828L, 144527697.nanos),
    DiffusionEvent.ServerUpdate(tip, ServedChange.AddBlock(point), blocking = true),
    DiffusionEvent.ServerUpdate(
      ChainSync.Tip.Origin,
      ServedChange.RollBack(ChainSync.Point.Origin),
      blocking = false
    ),
    DiffusionEvent.SendBlock(hash),
    DiffusionEvent.TransactionsCollected(3),
    DiffusionEvent.TransactionsProcessed(2, 1)
  )

  /** The connection the block diffusion samples are on. */
  val diffusionConnection: ConnectionId = ConnectionId
    .fromSocketAddresses(
      SocketAddress(ip"127.0.0.1", port"45415"),
      SocketAddress(ip"127.0.0.1", port"37467")
    )
    .fold(e => sys.error(e.toString), identity)

  lazy val follower: List[FollowerEvent] = List(
    FollowerEvent.Connected(ChainSync.Point.Origin),
    FollowerEvent.Connected(point),
    FollowerEvent.Extended(block, BigInt(3), Some(tip), Era.Conway),
    FollowerEvent.RolledBack(point, ChainSync.Point.Origin, 2),
    FollowerEvent.AddedToCurrentChain(point, praosView),
    FollowerEvent.AddedToCurrentChain(point, byronView),
    FollowerEvent.SwitchedToAFork(point, praosView, praosView.copy(blockNo = BigInt(16)), None),
    FollowerEvent.AppliedBlockTotals(
      point,
      xyz.kd5ujc.scarab.ledger.TxsTotals(
        TotalsWord.fromUnsigned(323L),
        TotalsWord.fromUnsigned(98765L),
        TotalsWord.fromUnsigned(1400000L),
        TotalsWord.fromUnsigned(-1L)
      )
    ),
    FollowerEvent.EpochEntered(BigInt(4), block),
    FollowerEvent.Immutable(block),
    FollowerEvent.Reconnecting(
      PeerError.Unavailable(
        PeerError.Unavailability.Network(
          xyz.kd5ujc.scarab.network.ConnectFailures
            .connect(SocketAddress(ip"10.0.0.1", port"3001"))
        )
      ),
      3
    ),
    FollowerEvent.NoVerdict(
      point,
      xyz.kd5ujc.scarab.consensus.BlockNoVerdict
        .Defect(new IllegalStateException("injected rules defect")),
      2,
      xyz.kd5ujc.scarab.consensus.NoVerdictRetry.After(2.seconds)
    ),
    FollowerEvent.NoVerdictRetried(point, 3),
    FollowerEvent.EraEntered(None, Era.Byron, block, BigInt(0)),
    FollowerEvent.EraEntered(Some(Era.Babbage), Era.Conway, block, BigInt(5)),
    FollowerEvent.EpochValidated(BigInt(2), Era.Shelley, 10L, 20L, 3L),
    FollowerEvent.ByronEpochValidated(BigInt(1), 1L, 40L, 2L, 7L),
    FollowerEvent.LedgerEpoch(
      BigInt(5),
      1000,
      20,
      3,
      BigInt("1000000000"),
      BigInt("44000000000000000"),
      (BigInt(10), BigInt(0)),
      PlutusStats(4, 1, 7, 5)
    )
  )

  val anchor: Option[BlockRef] = Some(block)
  val network: NetworkIdentity = NetworkIdentity(
    42L,
    hash,
    Some(hash),
    xyz.kd5ujc.scarab.ledger.GenesisFileHash(hash),
    xyz.kd5ujc.scarab.ledger.GenesisFileHash(hash),
    Some(xyz.kd5ujc.scarab.ledger.GenesisFileHash(hash))
  )
  val storage: List[StorageEvent] = List(
    StorageEvent.ImmutableOpened(ImmutableStore.OpenReport(anchor, 100L, 2, 1, 64L)),
    StorageEvent.ImmutableOpened(ImmutableStore.OpenReport(None, 0L, 0, 0, 0L)),
    StorageEvent.FormatMigrated(
      Migrated(FileKind.SnapshotFile, FormatVersion.V3, FormatVersion.V4, 3)
    ),
    StorageEvent.SnapshotSkipped(
      "4200-abab",
      StorageError.Corrupt("snapshot", xyz.kd5ujc.scarab.codec.BinaryError.UnexpectedEnd(0))
    ),
    StorageEvent.SnapshotDeleted("4200-abab"),
    StorageEvent.SnapshotNotDeleted(
      "4200-abab",
      StorageError.Io("4200-abab", new java.nio.file.AccessDeniedException("4200-abab"))
    ),
    StorageEvent.CheckpointNotDeleted(
      "4200-abab",
      StorageError.Io("4200-abab", new java.nio.file.AccessDeniedException("4200-abab"))
    ),
    StorageEvent.SnapshotRestored("4200-abab", anchor),
    StorageEvent.SnapshotRestored("genesis", None),
    StorageEvent.SnapshotUnbound("4200-abab", anchor),
    StorageEvent.SnapshotStarted(block),
    StorageEvent.SnapshotWritten("4200-abab", anchor, 2048L, 15L),
    StorageEvent.SnapshotFailed(
      xyz.kd5ujc.scarab.storage.SnapshotFailure.Defect(new java.io.IOException("disk full"))
    ),
    StorageEvent.SnapshotRefused(
      "4200-abab",
      anchor,
      SnapshotRefusal.Mirror(StateMirrorError.MissingEra(Era.Conway))
    ),
    StorageEvent.ReplayStarted(None, anchor),
    StorageEvent.ReplayProgress(block, 1000L, 2000L),
    StorageEvent.ReplayFinished(anchor, 1000L, 2500L),
    StorageEvent.NetworkRecorded(network, adopted = false, dijkstraAdopted = false),
    StorageEvent.NetworkRecorded(network, adopted = false, dijkstraAdopted = true),
    StorageEvent.NetworkRecorded(
      NetworkIdentity(
        1L,
        hash,
        None,
        xyz.kd5ujc.scarab.ledger.GenesisFileHash(hash),
        xyz.kd5ujc.scarab.ledger.GenesisFileHash(hash),
        None
      ),
      adopted = true,
      dijkstraAdopted = false
    ),
    StorageEvent.VolatileOpened(VolatileStore.OpenReport(10, 2, 0L, 0)),
    StorageEvent.ReceivedInvalidFileNames(Vector("notes.txt")),
    StorageEvent.ReceivedTruncated(
      VolatileStore.Cut(
        "00000003.log",
        4096L,
        VolatileStore.CutCause.ReadFailed(VolatileStore.ReadFailure.Unreadable)
      )
    ),
    StorageEvent.ReceivedTruncated(
      VolatileStore.Cut(
        "00000004.log",
        0L,
        VolatileStore.CutCause.ReadFailed(
          VolatileStore.ReadFailure.Undecodable(
            StorageError.Corrupt("received block", xyz.kd5ujc.scarab.codec.Cbor.Error.UnexpectedEnd)
          )
        )
      )
    ),
    StorageEvent.ReceivedTruncated(
      VolatileStore.Cut("00000004.log", 64L, VolatileStore.CutCause.Corrupted(hash))
    ),
    StorageEvent.ReceivedTruncated(
      VolatileStore.Cut(
        "00000005.log",
        120L,
        VolatileStore.CutCause.Duplicated(hash, "00000002.log", "00000005.log")
      )
    ),
    StorageEvent.ReceivedOpened(VolatileStore.OpenReport(12, 6, 4216L, 0)),
    StorageEvent.ReceivedBlockAlreadyHere(hash),
    StorageEvent.ReceivedReadmittedForgottenBlock(hash),
    StorageEvent.ScheduledGC(BigInt(1234), scala.concurrent.duration.FiniteDuration(70, "s")),
    StorageEvent.PerformedGC(BigInt(1234)),
    StorageEvent.ImmutableIncomplete(block),
    StorageEvent.VolatileResumed(10, 1, 300L),
    StorageEvent.ShutdownSnapshot(anchor, written = true)
  )

  val errors: List[xyz.kd5ujc.scarab.ledger.NodeError] = List(
    PeerError.NoIntersection,
    ChainError.Decode(
      xyz.kd5ujc.scarab.ledger.DecodeField.Block,
      xyz.kd5ujc.scarab.ledger.LedgerDecodeError
        .Syntax(xyz.kd5ujc.scarab.codec.Cbor.Error.UnexpectedEnd)
    ),
    StorageError.Missing("immutable/format")
  )

  val memory: Json = Json.obj("heapUsed" -> 1024L.asJson, "rssAnon" -> Json.Null)

  /** One of each line the Leios build's LeiosNotify client writes ([[LeiosNotifyEvent]]): the vote
    * is signed with a throwaway key made here.
    */
  val leiosNotify: List[xyz.kd5ujc.scarab.node.LeiosNotifyEvent] =
    import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
    import xyz.kd5ujc.scarab.crypto.bls.{SeatId, Vote, Weight}
    import xyz.kd5ujc.scarab.node.{LeiosNotifyEvent, ShouldRelay}
    val leiosPoint = xyz.kd5ujc.scarab.protocol.EbPoint(
      xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(2425L),
      xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(Bytes(Vector.fill(32)(0x25.toByte)))
    )
    val announcing = rbHash(7)
    val vote = right(Vote.sign(key(970)._1, right(SeatId.fromInt(2)), announcing))
    def quarters(n: Int) = Weight(xyz.kd5ujc.scarab.codec.Rational(n, 4))
    List(
      LeiosNotifyEvent.Announced(3L, leiosPoint, ShouldRelay.DoRelay, 34.millis),
      LeiosNotifyEvent.BlockOffered(
        3L,
        leiosPoint,
        xyz.kd5ujc.scarab.consensus.leios.BytesSize.wrap(149L)
      ),
      LeiosNotifyEvent.BlockTxsOffered(3L, leiosPoint),
      LeiosNotifyEvent.VoteAcquired(
        3L,
        vote,
        xyz.kd5ujc.scarab.consensus.leios.VoteTally(quarters(1), quarters(3), quarters(3))
      ),
      LeiosNotifyEvent.Certified(announcing),
      LeiosNotifyEvent.VoteArrivedTooLate(
        3L,
        vote,
        xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(4214L)
      ),
      LeiosNotifyEvent.AggregationFailed(
        announcing,
        xyz.kd5ujc.scarab.crypto.bls.BlsError
          .AggregateIsInfinity(xyz.kd5ujc.scarab.crypto.bls.Operand.Signature)
      )
    )

  /** One of each line the Leios build's LeiosFetch clients write, of the values the reference's
    * tests of them take where they have any (ouroboros-consensus ee9649b0
    * `tracing/test/Test/Consensus/Tracing/LeiosFetch.hs`), a body whose transactions the cache did
    * not look up, one of an unknown age, and each case the policy tells of.
    */
  val leiosFetch: List[
    xyz.kd5ujc.scarab.consensus.leios.fetch.FetchEvent[
      xyz.kd5ujc.scarab.node.LeiosPeerLifetimeId[xyz.kd5ujc.scarab.node.LeiosPeer]
    ]
  ] =
    import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, InsertBodySummary, LeiosJobId}
    import xyz.kd5ujc.scarab.consensus.leios.fetch.*
    import xyz.kd5ujc.scarab.node.{LeiosPeer, LeiosPeerLifetimeId}
    import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
    val point = xyz.kd5ujc.scarab.protocol.EbPoint(
      Word64.fromUnsigned(2425L),
      xyz.kd5ujc.scarab.protocol.EbHash.fromBytes(Bytes(Vector.fill(32)(0x25.toByte)))
    )
    val peer = LeiosPeerLifetimeId(LeiosPeer(3L, Some(diffusionConnection)), 0L)
    val inMemory = LeiosPeerLifetimeId(LeiosPeer(4L, None), 1L)
    def bytes(n: Long) = BytesSize.wrap(n)
    def word(n: Long) = Word64.fromUnsigned(n)
    val job = RequestSummary(Ordinal(word(7)), Work.Job(point, LeiosJobId(2)), bytes(20000))
    val body = RequestSummary(Ordinal(word(8)), Work.Body(point), bytes(149))
    val before = MonotonicTime.of(1500.millis)
    val now = MonotonicTime.of(12345678901L.nanos)
    val charged = PeerPenalty.Clear.charge(before)
    List(
      FetchEvent.BlockArrived(
        peer,
        point,
        ArrivalBytes(bytes(1), bytes(2), bytes(3), bytes(4))
      ),
      FetchEvent.BlockArrived(inMemory, point, ArrivalBytes.good(bytes(149))),
      FetchEvent
        .TxSources(point, BlockTxSources(1, 2, 3), Some(InsertBodySummary(6, 4, 2, 1048576))),
      FetchEvent.TxSources(point, BlockTxSources(0, 0, 6), None),
      FetchEvent.TxsArrived(
        peer,
        point,
        ArrivalBytes(bytes(5), bytes(6), bytes(7), bytes(8))
      ),
      FetchEvent.BlockAcquired(point, Some(1234567890L.nanos)),
      FetchEvent.BlockAcquired(point, None),
      FetchEvent.BlockTxsAcquired(point, Some(2.seconds)),
      FetchEvent.ClosureCompleted(
        point,
        ClosureSummary(
          word(100),
          word(40),
          word(60),
          2,
          Some(word(60)),
          ClosureCompletion.Fetched
        )
      ),
      FetchEvent.ClosureCompleted(
        point,
        ClosureSummary(word(100), word(100), word(0), 0, None, ClosureCompletion.Forged)
      ),
      FetchEvent
        .Policy(
          peer,
          Invocation.first,
          FetchRoutine.HedgeOpened(body, HedgeCause.OwnHeadExpiry)
        ),
      FetchEvent.Policy(
        peer,
        Invocation.first.next,
        FetchRoutine.HedgeOpened(job, HedgeCause.BlockedFollower)
      ),
      FetchEvent.Policy(
        peer,
        Invocation.first.next,
        FetchRoutine.PenaltyCharged(
          job,
          now,
          charged.snapshot,
          charged.effectiveScore(now),
          charged.charge(now).snapshot
        )
      )
    )

  /** The voting thread's lines: a vote of a throwaway key made here, and every reason not to vote
    * (`NotVotedReason`, ouroboros-consensus a65b396b
    * `Ouroboros/Consensus/Leios/Voting.hs:168-198`), the ledger's verdict of each kind.
    */
  val leios
      : List[xyz.kd5ujc.scarab.node.LeiosKernelEvent[xyz.kd5ujc.scarab.node.LeiosVoter.Invalid]] =
    import xyz.kd5ujc.scarab.node.LeiosKernelEvent
    import xyz.kd5ujc.scarab.consensus.leios.{
      AddVoteResult,
      LeiosNotVotedReason,
      ValidationInfo,
      VoteInvalid,
      VoteTally
    }
    import xyz.kd5ujc.scarab.crypto.bls.{SeatId, Vote, Weight}
    import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.{key, rbHash, right}
    import xyz.kd5ujc.scarab.ledger.era.rules.LeiosClosureDefect
    import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
    import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
    val point = EbPoint(Word64.fromUnsigned(4200L), EbHash.fromBytes(hash))
    val vote = right(Vote.sign(key(5)._1, right(SeatId.fromInt(2)), rbHash(7)))
    val tally = VoteTally(
      Weight(xyz.kd5ujc.scarab.codec.Rational(1, 3)),
      Weight(xyz.kd5ujc.scarab.codec.Rational(2, 3)),
      Weight(xyz.kd5ujc.scarab.codec.Rational(3, 4))
    )
    val undecodable = xyz.kd5ujc.scarab.ledger.LedgerDecodeError
      .Empty(xyz.kd5ujc.scarab.ledger.DecodeField.AuxiliaryData)
    List(
      LeiosKernelEvent.VotingDisabled,
      LeiosKernelEvent.VoteScheduled(point, 3.seconds, 7.seconds),
      LeiosKernelEvent.EbValidating(point),
      LeiosKernelEvent.EbTxValidated(point, ValidationInfo.Applied(LeiosTxHash.fromBytes(hash))),
      LeiosKernelEvent.EbTxValidated(point, ValidationInfo.Reapplied(LeiosTxHash.fromBytes(hash))),
      LeiosKernelEvent.EbValidated(point, 300, 23, 1500.millis),
      LeiosKernelEvent.TxsPrevalidated(point, 323, 296, 290, 700.millis),
      LeiosKernelEvent.PrevalidationSkipped(point, LeiosPrevalidation.Skip.NoDijkstraTip),
      LeiosKernelEvent.PrevalidationSkipped(point, LeiosPrevalidation.Skip.OtherEpoch(143, 144)),
      LeiosKernelEvent.PrevalidationSkipped(
        point,
        LeiosPrevalidation.Skip.Tick(xyz.kd5ujc.scarab.ledger.rules.TickFailure.NoDijkstraGenesis)
      ),
      LeiosKernelEvent.PrevalidationSkipped(
        point,
        LeiosPrevalidation.Skip.Store(StorageError.DatabaseInUse("utxo"))
      ),
      LeiosKernelEvent.Voted(point, vote),
      LeiosKernelEvent.VoteAcquired(vote, tally),
      LeiosKernelEvent.Certified(rbHash(7)),
      LeiosKernelEvent.AdaptiveEb(
        xyz.kd5ujc.scarab.node.LeiosAdaptiveEndorsements.Sample(point, true, false, 0.8)
      ),
      LeiosKernelEvent.WindowOpenAtStart(
        point,
        BigInt("1790000030300000000000"),
        BigInt("1790000020300000000000")
      ),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.NoLeiosLedgerView),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.NotOnCommittee),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.NotAccepted),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.AnnouncedLate(1500.millis)),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.TipDoesNotAnnounce),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.BodyUnavailable),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.TxsUnavailable),
      LeiosKernelEvent
        .NotVoted(point, LeiosNotVotedReason.EbInvalid(Rejection.WrongEra(6, Era.Dijkstra))),
      LeiosKernelEvent.NotVoted(
        point,
        LeiosNotVotedReason.EbInvalid(
          xyz.kd5ujc.scarab.node.EbRefusal.UndecodableReferences(undecodable)
        )
      ),
      LeiosKernelEvent.NotVoted(
        point,
        LeiosNotVotedReason.EbInvalid(
          LeiosClosureDefect.TxUndecodable(
            EbHash.fromBytes(hash),
            LeiosTxHash.fromBytes(hash),
            xyz.kd5ujc.scarab.ledger.era.EraTxError.Decode(undecodable)
          )
        )
      ),
      LeiosKernelEvent.NotVoted(
        point,
        LeiosNotVotedReason.EbInvalid(LeiosClosureDefect.NotSupported(EbHash.fromBytes(hash)))
      ),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.Equivocated),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.TooLate),
      LeiosKernelEvent
        .NotVoted(point, LeiosNotVotedReason.VoteNotAdded(AddVoteResult.AlreadyKnown)),
      LeiosKernelEvent.NotVoted(
        point,
        LeiosNotVotedReason.VoteNotAdded(AddVoteResult.Invalid(VoteInvalid.SignerHasNoKey))
      ),
      LeiosKernelEvent.NotVoted(point, LeiosNotVotedReason.Superseded(Word64.fromUnsigned(4201L)))
    )

  /** One of each Genesis trace ([[xyz.kd5ujc.scarab.node.GenesisTrace]]), each kind of ChainSync
    * jumping event among them, with peers on IPv4 and IPv6 connections.
    */
  val genesis: List[xyz.kd5ujc.scarab.node.GenesisTrace] =
    import cats.data.NonEmptyVector
    import com.comcast.ip4s.IpAddress
    import xyz.kd5ujc.scarab.network.selection.ChainSyncJumping.{Event, Reason, RotatedDynamo}
    import xyz.kd5ujc.scarab.node.{GenesisTrace, PeerOrder}
    def connection(local: SocketAddress[IpAddress], remote: SocketAddress[IpAddress]) =
      ConnectionId
        .fromSocketAddresses(local, remote)
        .fold(e => sys.error(e.toString), PeerOrder.Tcp(_))
    val v4 =
      connection(SocketAddress(ip"10.0.0.2", port"3001"), SocketAddress(ip"192.0.2.7", port"3001"))
    val v6 =
      connection(SocketAddress(ip"::1", port"40123"), SocketAddress(ip"2001:db8::7", port"6000"))
    val at: ChainSync.Point.Block = ChainSync.Point.Block(ChainSync.UInt64.saturating(4200), hash)
    List(
      GenesisTrace.GddDebug(Vector(v6), at, BigInt(36000)),
      GenesisTrace.GddDebug(Vector.empty, ChainSync.Point.Origin, BigInt(36000)),
      GenesisTrace.GddDisconnected(NonEmptyVector.of(v6, v4)),
      GenesisTrace.Csj(v4, Event.BecomingObjector(Some(v6))),
      GenesisTrace.Csj(v6, Event.BecomingObjector(None)),
      GenesisTrace.Csj(v4, Event.BlockedOnJump),
      GenesisTrace.Csj(v4, Event.InitializedAsDynamo),
      GenesisTrace.Csj(PeerOrder.Model(3), Event.InitializedAsDynamo),
      GenesisTrace.Csj(v4, Event.NoLongerDynamo(Some(v6), Reason.Disengage)),
      GenesisTrace.Csj(v4, Event.NoLongerDynamo(None, Reason.Disconnect)),
      GenesisTrace.Csj(v6, Event.NoLongerObjector(Some(v4), Reason.Disconnect)),
      GenesisTrace.Csj(v4, Event.SentJumpInstruction(at)),
      GenesisTrace.Csj(v4, Event.SentJumpInstruction(ChainSync.Point.Origin)),
      GenesisTrace.Dbf(RotatedDynamo(v4, v6)),
      GenesisTrace.PeerStarvedUs(v4),
      GenesisTrace.PeerStarvedUs(v6),
      GenesisTrace.ChainSelStarvation(GenesisTrace.Edge.Rising),
      GenesisTrace.ChainSelStarvation(GenesisTrace.Edge.FallingWith(at))
    )
