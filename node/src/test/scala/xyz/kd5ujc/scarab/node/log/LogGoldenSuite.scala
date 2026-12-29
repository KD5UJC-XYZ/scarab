// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.time.Instant
import scala.compiletime.constValue
import scala.deriving.Mirror
import cats.Applicative
import cats.effect.{IO, Ref}
import scala.concurrent.duration.*
import cats.mtl.Tell
import cats.syntax.all.*
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.consensus.{BlockRef, FollowerEvent, SchedulingStats, VolatileChain}
import xyz.kd5ujc.scarab.consensus.ChainSelection.ReasonForSwitch
import xyz.kd5ujc.scarab.network.{ConnectionEvent, ConnectionEvents, DiffusionEvent}
import com.comcast.ip4s.{host, port, Host, SocketAddress}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.network.selection.{FetchMode, Gsm, Trace}
import xyz.kd5ujc.scarab.ledger.{ChainError, StorageError}
import xyz.kd5ujc.scarab.ledger.state.SlotNo
import xyz.kd5ujc.scarab.node.{
  Fatal,
  InboundEvent,
  LedgerPeersTrace,
  LocalRootsTrace,
  ShutdownOn,
  SyncAdvisory,
  TopologyNotice
}
import xyz.kd5ujc.scarab.node.forge.{ForgeEvent, ForgeEvents}
import xyz.kd5ujc.scarab.node.mempool.MempoolEvent
import xyz.kd5ujc.scarab.storage.StorageEvent

/** The JSON lines of the log, byte for byte: one line per sample (`LogSamples`), through the same
  * adapters as in the node, against `fixtures/log/golden.jsonl`. The golden was first written by
  * the `JsonLog` this log replaced; the scenarios and the run watchers parse these lines.
  */
class LogGoldenSuite extends CatsEffectSuite:
  import LogSamples.*

  private val golden = Path.of("fixtures/log/golden.jsonl")
  private val goldenCardano = Path.of("fixtures/log/golden-cardano.jsonl")
  private val at = Instant.parse("2026-10-16T12:00:00Z")

  private def point(slot: Long, hash: Int): ChainSync.Point =
    ChainSync.Point.Block(ChainSync.UInt64.saturating(slot), Bytes.wrap(Array(hash.toByte)))

  /** A `Log` that keeps every line. */
  private def collecting(lines: Ref[IO, Vector[Line]]): Log[IO] = new Tell[IO, Line]:
    def functor = Applicative[IO]
    def tell(line: Line) = lines.update(_ :+ line)

  private val build = NodeEvent.Build("0.1.0", "3.3.8", "1.10.7", "0123abcd")
  private val startedAt = java.time.Instant.parse("2026-10-16T11:59:58.250Z")

  private val logged: IO[Vector[Line]] =
    Ref.of[IO, Vector[Line]](Vector.empty).flatMap { lines =>
      given log: Log[IO] = collecting(lines)
      def node(e: NodeEvent) = log.emit(e)
      for
        sched <- SchedulingStats.create[IO]
        _ <- sched.timer(70L) *> sched.step("rules", 40000000L)
        _ <- node(
          NodeEvent.Started(build, peers, setup.genesis, setup.config, Some(topology), startedAt)
        )
        _ <- node(
          NodeEvent.Started(
            build,
            peers,
            setup.genesis,
            xyz.kd5ujc.scarab.node.NodeConfig.empty,
            None,
            startedAt
          )
        )
        _ <- blstReports.traverse_(r => node(NodeEvent.Blst(r)))
        _ <- node(
          NodeEvent.PlutusCrypto(
            xyz.kd5ujc.scarab.plutus.scalus.NativeCryptoReport(
              xyz.kd5ujc.scarab.plutus.scalus.CryptoPlatform.Linux64,
              xyz.kd5ujc.scarab.plutus.scalus.CryptoLibrary.Resource(
                xyz.kd5ujc.scarab.plutus.scalus.CryptoPlatform.Linux64.resource,
                xyz.kd5ujc.scarab.plutus.scalus.CryptoPlatform.Linux64.sha256
              )
            )
          )
        )
        _ <- node(NodeEvent.PlutusVmChosen(PlutusVmSelection.Scarab))
        _ <- node(
          NodeEvent.PlutusVmChosen(
            PlutusVmSelection.Scalus(
              xyz.kd5ujc.scarab.plutus.scalus.ScalusSupport.Eligibility.EvaluationOnly
            )
          )
        )
        _ <- errors.traverse_(e => node(NodeEvent.Failed(e)))
        _ <- node(
          NodeEvent.AssertionsFailed(
            Path.of("/out/sdk.jsonl"),
            xyz.kd5ujc.scarab.node.assertions.AssertionsFailure
              .Unwritable(new java.io.IOException("No space left on device"))
          )
        )
        _ <- node(
          NodeEvent.ReceivedBlockDiscarded(
            hash,
            StorageError.Corrupt("received block", xyz.kd5ujc.scarab.codec.Cbor.Error.UnexpectedEnd)
          )
        )
        _ <- node(NodeEvent.LeiosValidClaim(BigInt(3760121), hash, BigInt(3760120), hash, 3))
        _ <- node(
          NodeEvent.LeiosClaimNotRecorded(
            BigInt(3760122),
            hash,
            xyz.kd5ujc.scarab.node.LeiosClaimCheck.Outcome.PredecessorUnknown
          )
        )
        _ <- node(NodeEvent.ForgotLeiosCertBlocks(2))
        _ <- node(NodeEvent.Memory(memory))
        _ <- node(NodeEvent.Resources(resources))
        _ <- node(
          NodeEvent.LedgerMeasured(
            xyz.kd5ujc.scarab.node.LedgerMetrics(BigInt(4200), 5000053, 1000000, 0.05)
          )
        )
        _ <- node(NodeEvent.MuxCountersRead(xyz.kd5ujc.scarab.node.MuxSet.Remote, muxCounts))
        _ <- node(
          NodeEvent.MuxCountersRead(
            xyz.kd5ujc.scarab.node.MuxSet.Local,
            xyz.kd5ujc.scarab.network.MuxCounters
              .Counts(xyz.kd5ujc.scarab.network.MuxCounters.Failures.none, Map.empty, Map.empty)
          )
        )
        _ <- node(NodeEvent.CpuStarvation(250.millis, 0.1, 1.second))
        _ <- node(NodeEvent.PraosSyncUntrusted(SyncAdvisory.Position.FromOrigin))
        _ <- node(NodeEvent.PraosSyncUntrusted(SyncAdvisory.Position.Behind(BigInt(432001))))
        _ <- localServer.traverse_(t => node(NodeEvent.LocalServer(t)))
        _ <- remoteServer.traverse_(t => node(NodeEvent.RemoteServer(t)))
        _ <- node(NodeEvent.SocketConfigError(socketConfigError))
        _ <- node(NodeEvent.DiffusionErrored(diffusionErrored))
        _ <- node(NodeEvent.ShutdownArmedAt(ShutdownOn.Slot(SlotNo.fromUnsigned(1200L))))
        _ <- node(
          NodeEvent.RequestingShutdown(
            ShutdownOn.Slot(SlotNo.fromUnsigned(1200L)),
            BlockRef(BigInt(1201), Bytes.fromArray(Array.fill[Byte](32)(1)), BigInt(60))
          )
        )
        _ <- node(NodeEvent.NetworkConfigUpdate(TopologyNotice.BootstrapPeersInGenesisMode))
        _ <- node(NodeEvent.NetworkConfigUpdate(TopologyNotice.SnapshotOffOnProducer))
        _ <- node(NodeEvent.PeerSharingOnProducer)
        _ <- node(NodeEvent.Listening("0.0.0.0:3001"))
        _ <- node(NodeEvent.HeadersChecked(50000L, 12L, 3L))
        _ <- node(NodeEvent.Inbound("/tmp/node.socket", InboundEvent.Accepted))
        _ <- node(NodeEvent.ChainSyncRounds(200L, 25600L, 120L, 900L, 128))
        _ <- node(NodeEvent.SlowFetch(300L))
        _ <- node(NodeEvent.Stalled(10.minutes, BigInt(6809207), BigInt(10200000)))
        _ <- node(
          NodeEvent.StallState(
            xyz.kd5ujc.scarab.node.StallDiagnostics.Report(
              Vector(
                xyz.kd5ujc.scarab.node.FetchCoordinator.SessionDiagnostic(
                  session = 3L,
                  busy = true,
                  pendingRequests = 1,
                  pendingHeaders = 20,
                  active = Vector(xyz.kd5ujc.scarab.node.FetchCoordinator.ActiveFetch(5L, 2, 40)),
                  candidateHeaders = Some(100),
                  pipeline = Some(
                    xyz.kd5ujc.scarab.node.Peer.PipelineState(
                      peer = SocketAddress(host"10.0.0.1", port"3001"),
                      permitsFree = 0,
                      permits = 3,
                      queued = 3,
                      candidateHeaders = 100,
                      unpublishedHeaders = Some(60),
                      capacityRoom = false,
                      candidateBase = point(800, 0xaa),
                      candidateTip = point(900, 0xbb),
                      publishedBase = point(800, 0xaa),
                      publishedTip = point(840, 0xcc),
                      candidateTipSlot = Some(900L),
                      publishedTipSlot = Some(840L),
                      lastReplyCollectedAgo = Some(601.seconds),
                      lastReplyAcceptedAgo = Some(600.seconds),
                      lastReplyHandledAgo = None
                    )
                  )
                )
              ),
              xyz.kd5ujc.scarab.node.BlockAdmissions.Occupancy(
                10,
                10,
                4,
                Some(
                  xyz.kd5ujc.scarab.node.BlockAdmissions
                    .Worker(
                      xyz.kd5ujc.scarab.node.BlockAdmissions.WorkKind.Add,
                      xyz.kd5ujc.scarab.node.BlockAdmissions.AdmissionStage.Applying,
                      12.seconds,
                      590.seconds
                    )
                ),
                2,
                Some(30.seconds)
              ),
              Some(
                xyz.kd5ujc.scarab.node.FetchCoordinator.LockHolder(
                  xyz.kd5ujc.scarab.node.FetchCoordinator.DecisionHolder.Decide,
                  580.seconds
                )
              ),
              3L,
              Vector(
                xyz.kd5ujc.scarab.node.NoVerdictBlocks.Report(
                  Bytes.wrap(Array.fill(32)(0xab.toByte)),
                  BigInt(4200),
                  xyz.kd5ujc.scarab.consensus.BlockNoVerdict
                    .Defect(new IllegalStateException("injected rules defect")),
                  3,
                  Some(2500.millis)
                ),
                xyz.kd5ujc.scarab.node.NoVerdictBlocks.Report(
                  Bytes.wrap(Array.fill(32)(0xcd.toByte)),
                  BigInt(4300),
                  xyz.kd5ujc.scarab.consensus.BlockNoVerdict.StateOutOfRange(
                    ChainError.StateOutOfRange(
                      BigInt(4300),
                      xyz.kd5ujc.scarab.ledger.state.VocabError.OutOfRange(
                        xyz.kd5ujc.scarab.ledger.state.VocabError.Kind.CompactCoin,
                        BigInt(-1)
                      )
                    )
                  ),
                  1,
                  None
                )
              )
            ),
            xyz.kd5ujc.scarab.node.StallDiagnostics.Dump.Written(
              Path.of("/stall/fiber-dump-1.txt")
            )
          )
        )
        _ <- node(
          NodeEvent.StallDumped(
            xyz.kd5ujc.scarab.node.StallDiagnostics.Dump.Written(
              Path.of("/stall/stall-state-1.json")
            ),
            xyz.kd5ujc.scarab.node.StallDiagnostics.Dump.Failed(
              xyz.kd5ujc.scarab.node.StallDiagnostics.DumpError.NoMonitor
            )
          )
        )
        _ <- node(
          NodeEvent.StallDumped(
            xyz.kd5ujc.scarab.node.StallDiagnostics.Dump.Skipped,
            xyz.kd5ujc.scarab.node.StallDiagnostics.Dump.Skipped
          )
        )
        _ <- node(NodeEvent.StallExit(30.minutes, BigInt(6809207), BigInt(10200000)))
        _ <- node(
          NodeEvent.Faulted(
            Fatal.Storage(StorageError.Io("volatile", new java.io.IOException("disk full")))
          )
        )
        _ <- node(NodeEvent.Faulted(Fatal.Internal(ChainError.NoIntersection)))
        _ <- node(NodeEvent.Faulted(Fatal.Defect(new IllegalStateException("a bug in the rules"))))
        _ <- inbound.traverse_(Log.inbound[IO].emit("10.0.0.1:3001", _))
        _ <- node(
          NodeEvent.PeerEstablishmentFailed(
            SocketAddress(host"10.0.0.1", port"3001"),
            xyz.kd5ujc.scarab.node.EstablishmentError
              .Defect(new IllegalStateException("injected acquisition defect"))
          )
        )
        _ <- peerSelection.traverse_(t => node(NodeEvent.PeerSelection(t)))
        _ <- peerCounters.traverse_(c => node(NodeEvent.PeerCounters(c)))
        _ <- churnTraces.traverse_(t => node(NodeEvent.PeerChurn(t)))
        _ <- ledgerPeers.traverse_(t => node(NodeEvent.LedgerPeers(t)))
        _ <- localRoots.traverse_(t => node(NodeEvent.LocalRoots(t)))
        _ <- outboundStates.traverse_(c => node(NodeEvent.OutboundConnections(c)))
        _ <- gsmEvents.traverse_((phase, e) => node(NodeEvent.GsmTransition(phase, e)))
        _ <- FetchMode.values.toList.traverse_(m => node(NodeEvent.FetchModeChanged(m)))
        _ <- connection.traverse_(Log.sink[ConnectionEvents, ConnectionEvent, IO].emit)
        _ <- mempool.traverse_(Log.mempool[IO](_ => true).emit)
        _ <- forge.traverse_(Log.sink[ForgeEvents, ForgeEvent, IO].emit)
        _ <- follower.traverse_(Log.follower[IO](Some(sched)).emit)
        _ <- follower.traverse_(Log.follower[IO](None).emit)
        _ <- switchReasons.traverse_(reason =>
          Log
            .follower[IO](None)
            .emit(
              FollowerEvent.SwitchedToAFork(point(4200, 0xab), praosView, praosView, Some(reason))
            )
        )
        _ <- diffusion.traverse_(e => node(NodeEvent.Diffusion(Some(diffusionConnection), e)))
        _ <- diffusion.headOption.traverse_(e => node(NodeEvent.Diffusion(None, e)))
        _ <- storage.traverse_(Log.storage[IO](_ => true).emit)
        _ <- node(NodeEvent.finished(VolatileChain.genesis(2160, setup.mirrorStart, setup.origin)))
        // the lines JsonLog did not write
        _ <- node(NodeEvent.StateDumped(BigInt(4200), hash, BigInt(3), 120L))
        _ <- node(
          NodeEvent.StateDumpRefused(BigInt(4200), hash, BigInt(3), "Vocab(CoinOutOfRange)")
        )
        _ <- node(
          NodeEvent.StateDumpNotWritten(
            BigInt(4200),
            hash,
            BigInt(3),
            xyz.kd5ujc.scarab.node.StateDump.Failure.Write(
              Path.of("dump/000000004200-abab.json"),
              java.nio.file
                .FileSystemException("dump/000000004200-abab.json", null, "No space left on device")
            )
          )
        )
        _ <- node(
          NodeEvent.PlutusCaseNotWritten(
            xyz.kd5ujc.scarab.node.tools.PlutusCases.Failure.Write(
              Path.of("cases/slot7-ab-valid.json"),
              java.nio.file
                .FileSystemException("cases/slot7-ab-valid.json", null, "No space left on device")
            )
          )
        )
        _ <- node(NodeEvent.VerificationCache("witness=1/2 opCert=3/4 vrf=5/6"))
        _ <- node(
          NodeEvent.Library("org.http4s.ember", Severity.Warning, "connection reset", None)
        )
        _ <- node(
          NodeEvent.Library("fs2.io", Severity.Error, "failed", Some("java.io.IOException: x"))
        )
        _ <- xyz.kd5ujc.scarab.protocol.ReferenceBuild.values.toList
          .traverse_(b => node(NodeEvent.ReferenceBuildChosen(b)))
        _ <- node(
          NodeEvent.UnstableReferenceBuild(xyz.kd5ujc.scarab.protocol.ReferenceBuild.Leios)
        )
        _ <- List(
          xyz.kd5ujc.scarab.node.JitWorkaround.Merges.NotReported,
          xyz.kd5ujc.scarab.node.JitWorkaround.Merges.Locked,
          xyz.kd5ujc.scarab.node.JitWorkaround.Merges.On
        ).traverse_(merges =>
          node(
            NodeEvent.JitWorkaroundMissing(
              xyz.kd5ujc.scarab.node.JitWorkaround
                .Jvm("OpenJDK 64-Bit Server VM", "25.0.4.1+1-LTS", 25, merges)
            )
          )
        )
        _ <- xyz.kd5ujc.scarab.node.ntc.DebugStateForm.Query.values.toList.traverse_(q =>
          node(
            NodeEvent.DebugStateInOlderLayout(
              xyz.kd5ujc.scarab.node.ntc.DebugStateForm
                .Rewritten(q, xyz.kd5ujc.scarab.protocol.NtcVersion.V22)
            )
          )
        )
        _ <- xyz.kd5ujc.scarab.node.OfficialNetwork.values.toList
          .traverse_(n =>
            node(
              NodeEvent.OfficialConfiguration(n, xyz.kd5ujc.scarab.protocol.ReferenceBuild.Default)
            )
          )
        _ <- node(
          NodeEvent.ConfigKeysIgnored(cats.data.NonEmptyList.of("MinNodeVersion", "TraceOptions"))
        )
        _ <- leiosNotify.traverse_(e => node(NodeEvent.LeiosNotify(e)))
        _ <- leiosFetch.traverse_(e => node(NodeEvent.LeiosFetch(e)))
        _ <- leios.traverse_(e =>
          log.emit[
            xyz.kd5ujc.scarab.node.LeiosKernelEvent[xyz.kd5ujc.scarab.node.LeiosVoter.Invalid]
          ](e)
        )
        _ <- genesis.traverse_(Log.genesis[IO].emit)
        _ <- node(NodeEvent.LogLinesDropped(Sink.Stdout, 3L))
        all <- lines.get
      yield all
    }

  test("every event renders as the golden says") {
    logged.map { lines =>
      val rendered = lines.map(Render.json(_, at)).toList
      val expected = Files.readString(golden, UTF_8).linesIterator.toList
      if rendered != expected then
        Files.createDirectories(Path.of("target"))
        Files.writeString(
          Path.of("target/log-golden.actual.jsonl"),
          rendered.mkString("", "\n", "\n")
        )
      assertEquals(rendered, expected)
    }
  }

  /** The golden lines of the reference's format: the same samples, written by thread 1 on host
    * `golden`.
    */
  private def cardano(lines: Vector[Line]): List[String] =
    lines.map(Render.cardano(_, at, 1L, HostName.Named("golden"))).toList

  test("every event renders in the reference's format as its golden says") {
    logged.map { lines =>
      val rendered = cardano(lines)
      val expected = Files.readString(goldenCardano, UTF_8).linesIterator.toList
      if rendered != expected then
        Files.createDirectories(Path.of("target"))
        Files.writeString(
          Path.of("target/log-golden-cardano.actual.jsonl"),
          rendered.mkString("", "\n", "\n")
        )
      assertEquals(rendered, expected)
    }
  }

  test(
    "every sample without a control, format or separator character renders in the human format as it did before #1153"
  ) {
    def escaped(s: String): Boolean =
      s.codePoints().anyMatch { cp =>
        Character.getType(cp) match
          case Character.CONTROL | Character.FORMAT | Character.LINE_SEPARATOR |
              Character.PARAGRAPH_SEPARATOR =>
            true
          case _ => false
      }
    def hasEscaped(json: io.circe.Json): Boolean = json.asString.exists(escaped)
    def before(line: Line): String =
      val fields = line.fields.map { (key, value) =>
        val name =
          if key.exists(_.isWhitespace) then io.circe.Json.fromString(key).noSpaces else key
        s"$name=${value.asString.getOrElse(value.noSpaces)}"
      }
      (s"[$at][${line.kind.namespace}](${line.severity}) ${line.kind.name}" :: fields).mkString(" ")
    logged.map { lines =>
      val plain =
        lines.filterNot(_.fields.exists((key, value) => escaped(key) || hasEscaped(value)))
      assert(plain.sizeIs > 100, plain.size)
      plain.foreach(line => assertEquals(Render.human(line, at), before(line)))
    }
  }

  test("a line of the reference's format is trace-dispatcher's envelope and nothing more") {
    // cardano-node 2d43d1c5 bench/trace-schemas/TraceMessage.schema.json: these six keys, required,
    // and no other; `data` an object
    logged.map { lines =>
      cardano(lines).foreach { text =>
        val obj = io.circe.parser.parse(text).toOption.flatMap(_.asObject)
        assertEquals(
          obj.map(_.keys.toList),
          Some(List("at", "ns", "data", "sev", "thread", "host")),
          text
        )
        assert(obj.flatMap(_("data")).exists(_.isObject), text)
      }
    }
  }

  /** The reference's trace for each namespace Scarab mirrors: its `kind`, its severity
    * (ouroboros-consensus d6856cd1 `tracing/Ouroboros/Consensus/Tracing/Consensus.hs` 1928-1952)
    * and the fields it writes after `kind`, in its order (the same file, 1501-1675, `forMachine` at
    * `DNormal`). The traces of block diffusion are `forMachine` of the same file (270-279, 515-527,
    * 766-800, 902-914) after the `peer` of the connection, and those of the ChainDB of `ChainDB.hs`
    * (735-785), `AppliedBlockTotals` at ee9649b0 (1587-1620). `Resources` is `forMachine` of
    * `ResourceStats` (trace-resources 0.2.4 `Types.hs`) under the namespace cardano-node 11.1.3
    * gives it (`Cardano/Node/Tracing/Tracers.hs`); those of cardano-node's `Shutdown` tracer
    * (cardano-node 11.1.3, `Cardano/Node/Tracing/Tracers/Shutdown.hs` 28-41 and 64-73). The
    * mempool's lines are of the same `Consensus.hs` (1194-1226), the inbound transactions' of
    * ouroboros-network c45735a5 `tracing/Ouroboros/Network/Tracing/TxSubmission/Inbound.hs`
    * (19-33), and those of the ledger of cardano-node 11.1.3 `Tracers/ChainDB.hs` (1862-1867) and
    * `Tracers/LedgerMetrics.hs`. The mux counters' are of ouroboros-network f4bf3dd0
    * `tracing/Network/Mux/Tracing.hs` (667-750).
    */
  private val reference: Map[String, (String, Severity, List[String])] = Map(
    "Forge.Loop.StartLeadershipCheck" -> ("TraceStartLeadershipCheck", Severity.Info, List("slot")),
    "Forge.Loop.SlotIsImmutable" ->
      ("TraceSlotIsImmutable", Severity.Error, List("slot", "tip", "tipBlockNo")),
    "Forge.Loop.BlockFromFuture" ->
      ("TraceBlockFromFuture", Severity.Error, List("current slot", "tip")),
    "Forge.Loop.BlockContext" ->
      ("TraceBlockContext", Severity.Debug, List("current slot", "tip", "tipBlockNo")),
    "Forge.Loop.LedgerState" -> ("TraceLedgerState", Severity.Debug, List("slot")),
    "Forge.Loop.NoLedgerView" -> ("TraceNoLedgerView", Severity.Error, List("slot")),
    "Forge.Loop.LedgerView" -> ("TraceLedgerView", Severity.Debug, List("slot")),
    "Forge.Loop.ForgeStateUpdateError" ->
      ("TraceForgeStateUpdateError", Severity.Critical, List("slot", "reason")),
    "Forge.Loop.NodeCannotForge" ->
      ("TraceNodeCannotForge", Severity.Error, List("slot", "reason")),
    "Forge.Loop.NodeNotLeader" -> ("TraceNodeNotLeader", Severity.Info, List("slot")),
    "Forge.Loop.NodeIsLeader" -> ("TraceNodeIsLeader", Severity.Info, List("slot")),
    "Forge.Loop.ForgeTickedLedgerState" ->
      ("TraceForgeTickedLedgerState", Severity.Debug, List("slot", "prev")),
    "Forge.Loop.ForgingMempoolSnapshot" -> (
      "TraceForgingMempoolSnapshot",
      Severity.Debug,
      List("slot", "prev", "mempoolHash", "mempoolSlot")
    ),
    "Forge.Loop.ForgedBlock" ->
      ("TraceForgedBlock", Severity.Info, List("slot", "block", "blockNo", "blockPrev")),
    "Forge.Loop.DidntAdoptBlock" -> ("TraceDidntAdoptBlock", Severity.Error, List("slot")),
    "Forge.Loop.AdoptedBlock" ->
      ("TraceAdoptedBlock", Severity.Info, List("slot", "blockHash", "blockSize")),
    "Resources" -> (
      "ResourceStats",
      Severity.Info,
      List("Alloc", "CentiBlkIO", "CentiCpu", "CentiGC", "CentiMut", "FsRd", "FsWr", "GcsMajor") ++
        List("GcsMinor", "Heap", "Live", "NetRd", "NetWr", "RSS", "Threads")
    ),
    "ChainDB.AddBlockEvent.AddedToCurrentChain" ->
      ("AddedToCurrentChain", Severity.Notice, List("newtip", "newSuffixSelectView")),
    "ChainDB.AddBlockEvent.SwitchedToAFork" -> (
      "TraceAddBlockEvent.SwitchedToAFork",
      Severity.Notice,
      List("newtip", "newSuffixSelectView", "oldSuffixSelectView", "reason")
    ),
    "ChainDB.AddBlockEvent.AddBlockValidation.AppliedBlockTotals" -> (
      "AppliedBlockTotals",
      Severity.Info,
      List("block", "txs", "txsBytes", "txsExUnitsMem", "txsExUnitsSteps")
    ),
    "ChainSync.Client.DownloadedHeader" ->
      ("DownloadedHeader", Severity.Info, List("peer", "block", "blockNo", "slot")),
    "BlockFetch.Client.SendFetchRequest" ->
      ("SendFetchRequest", Severity.Info, List("peer", "head", "length")),
    "BlockFetch.Client.CompletedBlockFetch" ->
      ("CompletedBlockFetch", Severity.Info, List("peer", "delay", "size", "block")),
    "ChainSync.ServerHeader.Update" -> (
      "ChainSyncServer.Update",
      Severity.Info,
      List("peer", "tip", "addBlock", "blockingRead", "risingEdge")
    ),
    "BlockFetch.Server.SendBlock" -> ("BlockFetchServer", Severity.Info, List("peer", "block")),
    "Shutdown.ArmedAt" -> ("ShutdownArmedAt", Severity.Warning, List("limit")),
    "Shutdown.Requesting" -> ("RequestingShutdown", Severity.Warning, List("reason")),
    "Mempool.AddedTx" -> ("TraceMempoolAddedTx", Severity.Info, List("tx", "mempoolSize")),
    "Mempool.RejectedTx" -> ("TraceMempoolRejectedTx", Severity.Info, List("tx", "mempoolSize")),
    "Mempool.RemoveTxs" -> ("TraceMempoolRemoveTxs", Severity.Info, List("txs", "mempoolSize")),
    "TxSubmission.TxInbound.Collected" ->
      ("TraceTxSubmissionCollected", Severity.Debug, List("peer", "count")),
    "TxSubmission.TxInbound.Processed" ->
      ("TraceTxSubmissionProcessed", Severity.Debug, List("peer", "accepted", "rejected")),
    "ChainDB.LedgerEvent.Snapshot.TookSnapshot" ->
      ("TookSnapshot", Severity.Info, List("snapshot", "tip", "enclosedTime")),
    "LedgerMetrics" ->
      ("LedgerMetrics", Severity.Info, List("slot", "utxoSize", "delegMapSize", "chainDensity")),
    "Net.Mux.Counters.Remote" -> ("Mux.TraceRemoteCounters", Severity.Info, muxCountersFields),
    "Net.Mux.Counters.Local" -> ("Mux.TraceLocalCounters", Severity.Info, muxCountersFields),
    "LeiosFetch.Client.BlockArrived" -> ("BlockArrived", Severity.Debug, leiosArrivalFields),
    "LeiosFetch.Client.BlockTxSources" -> (
      "BlockTxSources",
      Severity.Info,
      List("slot", "ebHash", "localFills", "mempool", "remaining", "txCache")
    ),
    "LeiosFetch.Client.TxsArrived" -> ("TxsArrived", Severity.Debug, leiosArrivalFields),
    "LeiosFetch.Client.BlockAcquired" ->
      ("BlockAcquired", Severity.Info, List("slot", "ebHash", "age")),
    "LeiosFetch.Client.BlockTxsAcquired" ->
      ("BlockTxsAcquired", Severity.Info, List("slot", "ebHash", "age")),
    "LeiosFetch.Client.ClosureSummary" -> (
      "ClosureSummary",
      Severity.Info,
      List("slot", "ebHash", "closureBytes", "localBytes", "uniqueNetworkBytes") ++
        List("uniqueNetworkTransactions", "missingAtBodyBytes", "completedByForge")
    ),
    "LeiosFetch.Client.HedgeOpened" ->
      ("HedgeOpened", Severity.Info, leiosRequestFields :+ "cause"),
    "LeiosFetch.Client.PenaltyCharged" -> (
      "PenaltyCharged",
      Severity.Info,
      leiosRequestFields ++ List("eventAt", "savedBefore", "effectiveBefore", "savedAfter")
    )
  )

  /** The fields of `Net.Mux.Counters` (ouroboros-network f4bf3dd0 `tracing/Network/Mux/Tracing.hs`
    * 667-692).
    */
  private lazy val muxCountersFields = List(
    "writeTimeouts",
    "writeErrors",
    "readTimeouts",
    "overruns",
    "protocolErrors",
    "readErrors",
    "peerClosed",
    "otherErrors",
    "miniProtocolFailures",
    "miniProtocolFailuresByProtocol",
    "bytesSent",
    "bytesSentByProtocol",
    "bytesReceived",
    "bytesReceivedByProtocol"
  )

  /** The fields of an answer to a LeiosFetch client, and those of a request the fetch policy judged
    * (ouroboros-consensus ee9649b0 `tracing/Ouroboros/Consensus/Tracing/LeiosFetch.hs:47-79,
    * 212-214, 464-468`).
    */
  private lazy val leiosArrivalFields =
    List("peer", "slot", "ebHash", "invalidBytes", "evictedBytes", "goodBytes", "extraBytes")
  private lazy val leiosRequestFields =
    List("peer", "invocation", "slot", "ebHash", "ordinal", "job", "payloadBytes")

  /** The other fields some lines of a namespace have: a roll-back served in place of a block, a
    * switch whose reason the order of the two tips does not give, and an endorser block's sources
    * where the transaction cache did not take its body in.
    */
  private val variants: Map[String, List[String]] = Map(
    "ChainSync.ServerHeader.Update" ->
      List("peer", "tip", "rollBackTo", "blockingRead", "risingEdge"),
    "ChainDB.AddBlockEvent.SwitchedToAFork" ->
      List("newtip", "newSuffixSelectView", "oldSuffixSelectView"),
    "LeiosFetch.Client.BlockTxSources" ->
      List("slot", "ebHash", "localFills", "mempool", "remaining")
  )

  test("a mirrored kind writes the reference's kind, severity and fields under its namespace") {
    logged.map { lines =>
      val mirrored = lines.flatMap(line =>
        ReferenceName.of(line.kind) match
          case ReferenceName.Mirrored(namespace, kind) => Some((namespace, kind, line))
          case ReferenceName.Own                       => None
      )
      assertEquals(mirrored.map(_._1).toSet, reference.keySet)
      mirrored.foreach { (namespace, kind, line) =>
        val (referenceKind, severity, fields) = reference(namespace)
        assertEquals(kind, referenceKind, namespace)
        // the kind's usual severity and the one the line is written with
        assertEquals((line.kind.severity, line.severity), (severity, severity), namespace)
        val written = line.fields.map(_._1)
        if !variants.get(namespace).contains(written) then assertEquals(written, fields, namespace)
      }
    }
  }

  test("a kind of Scarab's own is written under Scarab's namespace, never one of the reference's") {
    EventKind.values.foreach { kind =>
      ReferenceName.of(kind) match
        case ReferenceName.Own =>
          assertEquals(ReferenceName.namespace(kind), s"Scarab.${kind.namespace}")
        case ReferenceName.Mirrored(namespace, _) =>
          assert(!namespace.startsWith("Scarab."), namespace)
    }
  }

  test("the golden has a line of every kind of event") {
    logged.map(lines => assertEquals(lines.map(_.kind).toSet, EventKind.values.toSet))
  }

  private inline def cases[T](using m: Mirror.SumOf[T]): Int =
    constValue[Tuple.Size[m.MirroredElemLabels]]

  test("the samples hold every case of every event type") {
    def covered[T](samples: List[T], count: Int)(using m: Mirror.SumOf[T]) =
      assertEquals(samples.map(m.ordinal).toSet, (0 until count).toSet, samples)
    covered(follower, cases[FollowerEvent])
    covered(switchReasons, cases[ReasonForSwitch])
    covered(diffusion, cases[DiffusionEvent])
    covered(storage, cases[StorageEvent])
    covered(connection, cases[ConnectionEvent])
    covered(mempool, cases[MempoolEvent])
    covered(forge, cases[ForgeEvent])
    covered(forgeTraces, cases[xyz.kd5ujc.scarab.node.forge.ForgeTrace])
    covered(leiosForge, cases[xyz.kd5ujc.scarab.node.forge.LeiosForgeTrace])
    covered(inbound, cases[InboundEvent])
    covered(localServer, cases[xyz.kd5ujc.scarab.network.LocalServer.Trace])
    covered(remoteServer, cases[xyz.kd5ujc.scarab.network.BearerServer.Trace])
    covered(peerSelection, cases[Trace[SocketAddress[Host]]])
    covered(gsmEvents.map(_._2), cases[Gsm.Event])
    covered(ledgerPeers, cases[LedgerPeersTrace])
    covered(localRoots, cases[LocalRootsTrace])
    covered(leiosNotify, cases[xyz.kd5ujc.scarab.node.LeiosNotifyEvent])
    covered(
      leiosFetch,
      cases[xyz.kd5ujc.scarab.consensus.leios.fetch.FetchEvent[
        xyz.kd5ujc.scarab.node.LeiosPeerLifetimeId[xyz.kd5ujc.scarab.node.LeiosPeer]
      ]]
    )
    covered(
      leiosFetch.collect {
        case xyz.kd5ujc.scarab.consensus.leios.fetch.FetchEvent.Policy(_, _, routine) => routine
      },
      cases[xyz.kd5ujc.scarab.consensus.leios.fetch.FetchRoutine]
    )
    covered(genesis, cases[xyz.kd5ujc.scarab.node.GenesisTrace])
    covered(
      genesis.collect { case xyz.kd5ujc.scarab.node.GenesisTrace.Csj(_, event) => event },
      cases[xyz.kd5ujc.scarab.network.selection.ChainSyncJumping.Event[
        xyz.kd5ujc.scarab.node.PeerOrder
      ]]
    )
    covered(
      leios,
      cases[xyz.kd5ujc.scarab.node.LeiosKernelEvent[xyz.kd5ujc.scarab.node.LeiosVoter.Invalid]]
    )
  }

  test(
    "a transaction LEDGER refuses in an endorser block is the block's refusal, with its position"
  ) {
    import xyz.kd5ujc.scarab.consensus.leios.LeiosNotVotedReason
    import xyz.kd5ujc.scarab.ledger.era.Mismatch
    import xyz.kd5ujc.scarab.ledger.era.rules.DijkstraLedgerPredFailure
    import xyz.kd5ujc.scarab.ledger.state.{Coin, Dijkstra}
    import xyz.kd5ujc.scarab.node.{EbRefusal, LeiosKernelEvent, LeiosVoter}
    import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
    import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
    val point = EbPoint(Word64.fromUnsigned(4200L), EbHash.fromBytes(Bytes(Vector.fill(32)(7))))
    val failure = DijkstraLedgerPredFailure.DijkstraTreasuryValueMismatch[Dijkstra](
      Mismatch(Coin(1), Coin(2))
    )
    val event: LeiosKernelEvent[LeiosVoter.Invalid] =
      LeiosKernelEvent.NotVoted(
        point,
        LeiosNotVotedReason.EbInvalid(EbRefusal.TxInvalid(3, cats.data.NonEmptyChain.one(failure)))
      )
    val line = summon[Traced[LeiosKernelEvent[LeiosVoter.Invalid]]].line(event)
    // `EbInvalid (InvalidEndorserBlock (EndorsedTxInvalid ix err))`, ouroboros-consensus a65b396b
    // `Leios/Voting.hs:446`, `Shelley/Leios.hs:252, 271`
    assert(
      Render
        .json(line, at)
        .contains(
          s""""reason":"EbInvalid (InvalidEndorserBlock (transaction 3 does not apply: $failure))""""
        ),
      Render.json(line, at)
    )
  }

  test("a claim the certificate precheck does not record is traced with why (issue 1589)") {
    import xyz.kd5ujc.scarab.consensus.leios.LeiosValidClaims
    import xyz.kd5ujc.scarab.crypto.bls.{RbHash, VerificationError}
    import xyz.kd5ujc.scarab.node.LeiosClaimCheck
    val hash = Bytes(Vector.fill(32)(5))
    val rbBytes = Bytes(Vector.fill(32)(6))
    def json(outcome: LeiosClaimCheck.Unrecorded): String =
      Render.json(
        summon[Traced[NodeEvent]].line(NodeEvent.LeiosClaimNotRecorded(BigInt(77), hash, outcome)),
        at
      )
    RbHash.fromBytes(rbBytes) match
      case None => fail("a 32-byte hash is a ranking block hash")
      case Some(rb) =>
        val rejected = json(
          LeiosClaimCheck.Outcome.Decided(
            LeiosValidClaims.Verdict.Rejected(
              LeiosValidClaims.Rejection.InvalidCertificate(rb, VerificationError.InvalidSignature)
            )
          )
        )
        assert(rejected.contains("\"event\":\"leiosClaimNotRecorded\""), rejected)
        assert(rejected.contains("\"blockSlot\":77"), rejected)
        assert(rejected.contains("\"outcome\":\"rejected\""), rejected)
        assert(
          rejected.contains(s"\"detail\":\"InvalidCertificate ${rbBytes.hex} InvalidSignature\""),
          rejected
        )
    val nothing = json(
      LeiosClaimCheck.Outcome.Decided(
        LeiosValidClaims.Verdict.Rejected(LeiosValidClaims.Rejection.NothingCertifiable)
      )
    )
    assert(nothing.contains("\"detail\":\"NothingCertifiable\""), nothing)
    val unknown = json(LeiosClaimCheck.Outcome.PredecessorUnknown)
    assert(unknown.contains("\"outcome\":\"predecessorUnknown\""), unknown)
    val held = json(LeiosClaimCheck.Outcome.Decided(LeiosValidClaims.Verdict.AlreadyEstablished))
    assert(held.contains("\"outcome\":\"alreadyEstablished\""), held)
  }

  test("the JSON line is the event, the time and the fields, as JsonLog wrote it") {
    val line = summon[Traced[NodeEvent]].line(NodeEvent.SlowFetch(300L))
    assertEquals(
      Render.json(line, at),
      """{"event":"slowFetch","at":"2026-10-16T12:00:00Z","millis":300}"""
    )
    assertEquals(line.kind.namespace, "Chain.SlowFetch")
  }

  test("stateDumpNotWritten renders both Write and Dumper failures") {
    val hash = Bytes.wrap(Array.fill(32)(0xab.toByte))
    val writeLine = summon[Traced[NodeEvent]].line(
      NodeEvent.StateDumpNotWritten(
        BigInt(4200),
        hash,
        BigInt(3),
        xyz.kd5ujc.scarab.node.StateDump.Failure.Write(
          Path.of("dump/000000004200-abab.json"),
          java.nio.file
            .FileSystemException("dump/000000004200-abab.json", null, "No space left on device")
        )
      )
    )
    val writeJson = Render.json(writeLine, at)
    assert(writeJson.contains("\"event\":\"stateDumpNotWritten\""), writeJson)
    assert(writeJson.contains("\"file\":\"dump/000000004200-abab.json\""), writeJson)
    assert(writeJson.contains("No space left on device"), writeJson)

    val dumperLine = summon[Traced[NodeEvent]].line(
      NodeEvent.StateDumpNotWritten(
        BigInt(4200),
        hash,
        BigInt(3),
        xyz.kd5ujc.scarab.node.StateDump.Failure.Dumper(new IllegalStateException("dumper bug"))
      )
    )
    val dumperJson = Render.json(dumperLine, at)
    assert(dumperJson.contains("\"event\":\"stateDumpNotWritten\""), dumperJson)
    assert(!dumperJson.contains("\"file\""), dumperJson)
    assert(dumperJson.contains("IllegalStateException: dumper bug"), dumperJson)
  }
