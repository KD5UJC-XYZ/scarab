// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import xyz.kd5ujc.scarab.ledger.TestGeometry
import cats.effect.{IO, Ref}
import cats.mtl.Handle
import cats.syntax.all.*
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRules, SchedulingStats, VolatileChain}
import xyz.kd5ujc.scarab.ledger.{
  BlockFailure,
  BlockRule,
  EpochGeometry,
  Fixtures,
  Header,
  NodeError,
  ValidationError
}
import xyz.kd5ujc.scarab.node.{OutboundPeers, RefStateful}
import xyz.kd5ujc.scarab.node.forge.ForgeStats

/** The collectors read the sources that already hold the state, and the wrapped rules count what
  * passes through them.
  */
class CollectorsSuite extends CatsEffectSuite:
  private val geometry =
    EpochGeometry(
      java.time.Instant.EPOCH,
      1000,
      epochLength = TestGeometry.slots(100),
      securityParam = TestGeometry.k(3),
      activeSlotsCoeff = TestGeometry.f("0.5")
    )

  private def counter[L](s: Snapshot, d: CounterDef[L], l: L): Option[Double] =
    s.families
      .get(d.name)
      .collect { case f: Family.Counter => f.series.get(d.labels.values(l)) }
      .flatten
  private def gauge[L](s: Snapshot, d: GaugeDef[L], l: L): Option[Double] =
    s.families
      .get(d.name)
      .collect { case f: Family.Gauge => f.series.get(d.labels.values(l)) }
      .flatten

  private val registry = Metrics.create[IO](Catalogue.all)

  test("the chain collector reads the tip, the epoch, the slot in it and the density") {
    // five blocks at slots 1 to 5 on a chain that keeps three: the anchor is the second block
    val headers = Fixtures.chain(5)
    val grown = headers.foldLeft(VolatileChain[Int](3, Anchor(None, 0), Vector.empty)) { (c, h) =>
      c.extend(h, 0).fold(e => fail(e.toString), _._1)
    }
    for
      metrics <- registry
      ref <- Ref.of[IO, VolatileChain[Int]](grown)
      s <- {
        given Metrics[IO] = metrics
        given cats.mtl.Stateful[IO, VolatileChain[Int]] = RefStateful(ref)
        Collectors.chain[IO, Int](_ => geometry) *> metrics.snapshot
      }
    yield
      assertEquals(gauge(s, Catalogue.blockNum, ()), Some(4.0))
      assertEquals(gauge(s, Catalogue.slotNum, ()), Some(5.0))
      assertEquals(gauge(s, Catalogue.epoch, ()), Some(0.0))
      assertEquals(gauge(s, Catalogue.slotInEpoch, ()), Some(5.0))
      assertEquals(gauge(s, Catalogue.volatileBlocks, ()), Some(3.0))
      // three blocks over the three slots from the anchor (slot 2) to the tip (slot 5)
      assertEquals(gauge(s, Catalogue.density, ()), Some(1.0))
  }

  test("an empty chain is at zero") {
    for
      metrics <- registry
      ref <- Ref.of[IO, VolatileChain[Int]](VolatileChain[Int](3, Anchor(None, 0), Vector.empty))
      s <- {
        given Metrics[IO] = metrics
        given cats.mtl.Stateful[IO, VolatileChain[Int]] = RefStateful(ref)
        Collectors.chain[IO, Int](_ => geometry) *> metrics.snapshot
      }
    yield
      assertEquals(gauge(s, Catalogue.blockNum, ()), Some(0.0))
      assertEquals(gauge(s, Catalogue.density, ()), Some(0.0))
  }

  test("the served-bytes collector sums the peers' totals and never moves down") {
    def totals(bytes: Long*) =
      IO.pure(bytes.toVector.map(b => OutboundPeers.SessionTotals(txBytesServed = b)))
    for
      metrics <- registry
      before <- metrics.snapshot
      s <- {
        given Metrics[IO] = metrics
        Collectors.txSubmissionServed(totals(100L, 23L)) *> metrics.snapshot
      }
      again <- {
        given Metrics[IO] = metrics
        Collectors.txSubmissionServed(totals(100L)) *> metrics.snapshot
      }
    yield
      assertEquals(counter(before, Catalogue.txSubmissionServedBytes, ()), Some(0.0))
      assertEquals(counter(s, Catalogue.txSubmissionServedBytes, ()), Some(123.0))
      assertEquals(counter(again, Catalogue.txSubmissionServedBytes, ()), Some(123.0))
  }

  test("the scheduling collector reports the totals of the run, and again changes nothing") {
    for
      metrics <- registry
      stats <- SchedulingStats.create[IO]
      _ <- stats.timer(10) *> stats.timer(60) *> stats.timer(120)
      _ <- stats.step("a", 300000000L) *> stats.step("b", 50000000L)
      s <- {
        given Metrics[IO] = metrics
        Collectors.scheduling(stats) *> Collectors.scheduling(stats) *> metrics.snapshot
      }
    yield
      assertEquals(counter(s, Catalogue.timerSamples, ()), Some(3.0))
      assertEquals(counter(s, Catalogue.timersLate, LatenessLabel.Over50Ms), Some(2.0))
      assertEquals(counter(s, Catalogue.timersLate, LatenessLabel.Over100Ms), Some(1.0))
      assertEquals(gauge(s, Catalogue.timerLatenessMax, ()), Some(0.12))
      assertEquals(counter(s, Catalogue.cpuSteps, ()), Some(2.0))
      assertEquals(gauge(s, Catalogue.cpuLongestStep, ()), Some(0.3))
  }

  test(
    "the forging collector gives the counters of the loop's traces under the reference's names"
  ) {
    import xyz.kd5ujc.scarab.node.forge.{CannotForge, ForgeTrace, OutsideForecastRange}
    val origin = xyz.kd5ujc.scarab.protocol.ChainSync.Point.Origin
    val hash = xyz.kd5ujc.scarab.codec.Bytes(Vector(1))
    val traces = List(
      ForgeTrace.StartLeadershipCheck(10),
      ForgeTrace.NodeNotLeader(10),
      ForgeTrace.StartLeadershipCheck(11),
      ForgeTrace.NodeIsLeader(11),
      ForgeTrace.ForgedBlock(11, origin, hash, 0, None),
      ForgeTrace.AdoptedBlock(11, hash, 100, Vector.empty),
      ForgeTrace.StartLeadershipCheck(12),
      ForgeTrace.NodeCannotForge(12, CannotForge.KeyNotUsableYet(0, 1)),
      ForgeTrace.StartLeadershipCheck(13),
      ForgeTrace.SlotIsImmutable(13, origin, 0),
      ForgeTrace.StartLeadershipCheck(14),
      ForgeTrace.BlockFromFuture(14, 15),
      ForgeTrace.StartLeadershipCheck(15),
      ForgeTrace.NoLedgerView(15, OutsideForecastRange(None, 15, 15)),
      ForgeTrace.StartLeadershipCheck(16),
      ForgeTrace.NodeIsLeader(16),
      ForgeTrace.ForgedBlock(16, origin, hash, 1, Some(hash)),
      ForgeTrace.DidntAdoptBlock(16, hash),
      ForgeTrace.StartLeadershipCheck(18),
      ForgeTrace.NodeNotLeader(18),
      ForgeTrace.StartLeadershipCheck(19)
    )
    for
      metrics <- registry
      stats <- ForgeStats.create[IO]
      _ <- traces.traverse_(stats.record(0, _))
      _ <- stats.replaced(0) *> stats.failed(0)
      s <- {
        given Metrics[IO] = metrics
        Collectors.forging(stats) *> metrics.snapshot
      }
    yield
      assertEquals(counter(s, Catalogue.forgeAboutToLead, ()), Some(9.0))
      assertEquals(counter(s, Catalogue.forgeSlotIsImmutable, ()), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeBlockFromFuture, ()), Some(1.0))
      // NoLedgerView and NodeCannotForge, as `Forge.could-not-forge` counts them
      assertEquals(counter(s, Catalogue.forgeCouldNotForge, ()), Some(2.0))
      assertEquals(counter(s, Catalogue.forgeForgedInvalid, ()), Some(0.0))
      assertEquals(counter(s, Catalogue.forgeNodeIsLeader, ()), Some(2.0))
      assertEquals(counter(s, Catalogue.forgeNodeNotLeader, ()), Some(2.0))
      assertEquals(counter(s, Catalogue.forgeForged, ()), Some(2.0))
      assertEquals(counter(s, Catalogue.forgeAdopted, ()), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeDidntAdopt, ()), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeReplaced, ()), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeFailed, ()), Some(1.0))
      // ForgingStats as of the start of slot 19: the not-led slot 18 after the leader slot 16
      // counts 18 - 16 = 2 missed
      assertEquals(gauge(s, Catalogue.nodeCannotForge, ()), Some(1.0))
      assertEquals(gauge(s, Catalogue.nodeIsLeader, ()), Some(2.0))
      assertEquals(gauge(s, Catalogue.blocksForged, ()), Some(2.0))
      assertEquals(gauge(s, Catalogue.slotsMissed, ()), Some(2.0))
      assertEquals(counter(s, Catalogue.forgeSkipped, SkipLabel.NoLedgerView), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeSkipped, SkipLabel.SlotIsImmutable), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeSkipped, SkipLabel.BlockFromFuture), Some(1.0))
      assertEquals(counter(s, Catalogue.forgeSkipped, SkipLabel.Other), Some(0.0))
  }

  test("the schedule collector sets each epoch's gauges, and clears them when there is none") {
    import xyz.kd5ujc.scarab.node.forge.Forger.{ScheduleGauge, ScheduleView}
    def gauges(s: Snapshot, label: ScheduleEpochLabel) =
      (
        gauge(s, Catalogue.forgeScheduledLeaderSlots, label),
        gauge(s, Catalogue.forgeExpectedLeaderSlots, label),
        gauge(s, Catalogue.forgeScheduleComplete, label)
      )
    for
      metrics <- registry
      both <- {
        given Metrics[IO] = metrics
        Collectors.schedule(
          IO.pure(
            ScheduleView(
              Some(ScheduleGauge(12, 11.5, true)),
              Some(ScheduleGauge(3, 11.5, false)),
              Some(BigInt(4207))
            )
          )
        ) *> metrics.snapshot
      }
      none <- {
        given Metrics[IO] = metrics
        Collectors.schedule(
          IO.pure(ScheduleView(Some(ScheduleGauge(12, 11.5, true)), None, None))
        ) *>
          metrics.snapshot
      }
    yield
      assertEquals(gauges(both, ScheduleEpochLabel.Current), (Some(12.0), Some(11.5), Some(1.0)))
      assertEquals(gauges(both, ScheduleEpochLabel.Next), (Some(3.0), Some(11.5), Some(0.0)))
      assertEquals(gauge(both, Catalogue.forgeNextLeaderSlot, ()), Some(4207.0))
      // an epoch with no schedule, and no led slot ahead: absent, not stale
      assertEquals(gauges(none, ScheduleEpochLabel.Current), (Some(12.0), Some(11.5), Some(1.0)))
      assertEquals(gauges(none, ScheduleEpochLabel.Next), (None, None, None))
      assertEquals(gauge(none, Catalogue.forgeNextLeaderSlot, ()), None)
  }

  test("the JVM collector reads the memory, the threads and the process") {
    for
      metrics <- registry
      s <- {
        given Metrics[IO] = metrics
        Collectors.jvm[IO] *> metrics.snapshot
      }
    yield
      assert(gauge(s, Catalogue.jvmMemoryUsed, AreaLabel.Heap).exists(_ > 0))
      assert(gauge(s, Catalogue.jvmThreads, ()).exists(_ > 0))
      assert(gauge(s, Catalogue.processStart, ()).exists(_ > 1e9))
      assert(counter(s, Catalogue.processCpuSeconds, ()).exists(_ >= 0))
  }

  test("a scrape runs the collectors and renders text that is well formed") {
    for
      metrics <- registry
      text <- metrics.scrape(
        List(metrics.set(Catalogue.blockNum, 7.0), metrics.inc(Catalogue.rollbacks))
      )
    yield
      val parsed = TextFormat.parse(text).fold(e => fail(e.toString), identity)
      assert(
        parsed.samples.exists(s => s.name == "cardano_node_metrics_blockNum_int" && s.value == 7.0)
      )
      assert(parsed.samples.exists(s => s.name == "scarab_rollbacks_total" && s.value == 1.0))
  }

  // ---- the rules, measured

  private val header = Fixtures.header(1, 1, None)

  private def accepted: BlockRules[IO, Int] = BlockRules.from((state, _, _) => IO.pure(state + 1))
  private def refusing(failure: BlockFailure): BlockRules[IO, Int] =
    BlockRules.from((_, header, _) =>
      cats.mtl.Raise[IO, ValidationError].raise(ValidationError(header.point, failure))
    )

  private def withHandle[A](program: Handle[IO, NodeError] ?=> IO[A]): IO[Either[NodeError, A]] =
    Handle.allow[NodeError](program.map(_.asRight[NodeError])).rescue(e => IO.pure(e.asLeft[A]))

  test("measured rules pass the new state through and observe how long it took") {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      for
        result <- withHandle {
          val metered = MeteredRules[IO, Int](accepted)
          metered(0, header, Bytes.empty)
        }
        s <- metrics.snapshot
      yield
        assertEquals(result, Right(1))
        s.families(Catalogue.blockApplySeconds.name) match
          case h: Family.Histogram => assertEquals(h.series(Nil).count, 1L)
          case other               => fail(s"not a histogram: $other")
        assertEquals(counter(s, Catalogue.validationErrors, BlockRule.Structure), None)
    }
  }

  private def observed[L](s: Snapshot, d: HistogramDef[L], l: L): Option[(Long, Double)] =
    s.families
      .get(d.name)
      .collect { case f: Family.Histogram =>
        f.series.get(d.labels.values(l)).map(h => (h.count, h.sum))
      }
      .flatten

  private def shaped(head: Int): Header.Shelley = header match
    case h: Header.Shelley =>
      h.copy(
        raw = Bytes(Vector(0x82.toByte, head.toByte) ++ Vector.fill(98)(0.toByte)),
        bodySize = 7
      )
    case other => fail(s"not a Shelley header: $other")

  test("measured rules observe the sizes of an applied block by the form of its header") {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      val metered = MeteredRules[IO, Int](accepted)
      for
        result <- withHandle {
          metered(0, shaped(0x8c), Bytes(Vector.fill(300)(1.toByte))) *>
            metered(1, shaped(0x8a), Bytes(Vector.fill(200)(1.toByte)))
        }
        s <- metrics.snapshot
      yield
        assertEquals(result, Right(2))
        assertEquals(
          observed(s, Catalogue.headerBytes, (HeaderFieldsLabel.Twelve, CertificateLabel.Signed)),
          Some((1L, 100.0))
        )
        assertEquals(
          observed(s, Catalogue.headerBytes, (HeaderFieldsLabel.Ten, CertificateLabel.Signed)),
          Some((1L, 100.0))
        )
        assertEquals(observed(s, Catalogue.blockBodyBytes, ()), Some((2L, 14.0)))
        assertEquals(observed(s, Catalogue.blockBytes, ()), Some((2L, 500.0)))
        assertEquals(observed(s, Catalogue.blockArrivalDelay, ()).map(_._1), Some(0L))
    }
  }

  test("measured rules observe no size for a block the rules refuse") {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      for
        _ <- withHandle {
          MeteredRules[IO, Int](refusing(BlockFailure.BodyCommitment))(0, shaped(0x8c), Bytes.empty)
        }
        s <- metrics.snapshot
      yield assertEquals(observed(s, Catalogue.blockBytes, ()).map(_._1), Some(0L))
    }
  }

  test("measured rules observe the delays of a block near its slot and none of a catch-up") {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      for
        now <- IO.realTimeInstant
        // slot 1 began two seconds ago, every other slot an hour ago
        metered = MeteredRules[IO, Int](
          accepted,
          Some((_, slot) => if slot == 1 then now.minusSeconds(2) else now.minusSeconds(3600))
        )
        result <- withHandle {
          metered(0, header, Bytes.empty) *> metered(1, Fixtures.header(2, 2, None), Bytes.empty)
        }
        s <- metrics.snapshot
      yield
        assertEquals(result, Right(2))
        val arrival = observed(s, Catalogue.blockArrivalDelay, ())
        val adoption = observed(s, Catalogue.blockAdoptionDelay, ())
        assertEquals(arrival.map(_._1), Some(1L))
        assertEquals(adoption.map(_._1), Some(1L))
        assert(arrival.exists(_._2 >= 2.0), s"arrival $arrival")
        assert(adoption.zip(arrival).exists((a, b) => a._2 >= b._2), s"$adoption before $arrival")
    }
  }

  test("the post-quantum library's collector advances the calls and the time of each operation") {
    import xyz.kd5ujc.scarab.crypto.pq.PqShim
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      def reading(calls: Long, nanos: Long) = IO.pure(
        Vector(PqShim.CallStats(PqShim.Operation.VrfVerify, calls, nanos)).asRight[PqShim.Failure]
      )
      for
        _ <- Collectors.pqShim(reading(2, 8_000_000L))
        _ <- Collectors.pqShim(IO.pure(PqShim.Failure.Panicked.asLeft))
        _ <- Collectors.pqShim(reading(3, 12_500_000L))
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.pqShimCalls, PqShim.Operation.VrfVerify), Some(3.0))
        assertEquals(counter(s, Catalogue.pqShimSeconds, PqShim.Operation.VrfVerify), Some(0.0125))
        assertEquals(counter(s, Catalogue.pqShimCalls, PqShim.Operation.VrfProve), None)
    }
  }

  test(
    "the JVM's post-quantum collector advances the calls of each operation, by the library's names"
  ) {
    import xyz.kd5ujc.scarab.crypto.pq.jvm.JvmOperation
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      def reading(outputs: Long, proofs: Long) = IO.pure(
        Vector(JvmOperation.VrfOutput -> outputs, JvmOperation.VrfProve -> proofs)
      )
      for
        _ <- Collectors.pqJvm(reading(40, 1))
        _ <- Collectors.pqJvm(reading(90, 2))
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.pqJvmCalls, JvmOperation.VrfOutput), Some(90.0))
        assertEquals(counter(s, Catalogue.pqJvmCalls, JvmOperation.VrfProve), Some(2.0))
        assertEquals(counter(s, Catalogue.pqJvmCalls, JvmOperation.VrfVerify), None)
        // the library's operation of the same work has the same label value
        assertEquals(
          summon[LabelValue[JvmOperation]].render(JvmOperation.VrfProve),
          summon[LabelValue[xyz.kd5ujc.scarab.crypto.pq.PqShim.Operation]]
            .render(xyz.kd5ujc.scarab.crypto.pq.PqShim.Operation.VrfProve)
        )
    }
  }

  test("measured rules count a refusal under its rule family and raise the same error") {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      for
        result <- withHandle {
          val metered = MeteredRules[IO, Int](refusing(BlockFailure.BodyCommitment))
          metered(0, header, Bytes.empty)
        }
        s <- metrics.snapshot
      yield
        assertEquals(result, Left(ValidationError(header.point, BlockFailure.BodyCommitment)))
        assertEquals(counter(s, Catalogue.validationErrors, BlockRule.Structure), Some(1.0))
        assertEquals(counter(s, Catalogue.validationErrors, BlockRule.Ledger), None)
    }
  }

  test(
    "measured rules count no refusal for a block they have no verdict on, and raise the same error"
  ) {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      val noVerdict = xyz.kd5ujc.scarab.node.ForgedRetention.noVerdict(header)
      for
        result <- withHandle {
          val metered = MeteredRules[IO, Int](
            BlockRules.from((_, _, _) => cats.mtl.Raise[IO, ValidationError].raise(noVerdict))
          )
          metered(0, header, Bytes.empty)
        }
        s <- metrics.snapshot
      yield
        assertEquals(result, Left(noVerdict))
        assertEquals(counter(s, Catalogue.validationErrors, BlockRule.Ledger), None)
    }
  }

  // `TrInboundGovernorCounters`'s metrics (`Ouroboros/Network/Tracing/InboundGovernor.hs` 36-49,
  // ouroboros-network `c45735a5`): the tracked connections by remote state
  test("the connections collector exports the inbound governor's counts of the remote states") {
    import com.comcast.ip4s.{IpAddress, Ipv4Address, SocketAddress, port}
    import xyz.kd5ujc.scarab.network.{ConnectionError, ConnectionManager, RemoteSt}
    val states = Vector.fill(1)(RemoteSt.Cold) ++ Vector.fill(2)(RemoteSt.Idle) ++
      Vector.fill(3)(RemoteSt.Warm) ++ Vector.fill(4)(RemoteSt.Hot)
    for
      metrics <- registry
      manager <- ConnectionManager.create[IO]()
      s <- Handle
        .allow[ConnectionError](
          states.zipWithIndex
            .traverse { (state, i) =>
              val remote =
                SocketAddress[IpAddress](Ipv4Address.fromLong(0x0a000001L + i), port"3001")
              manager.include(remote, None).evalTap(_.updateRemoteState(state))
            }
            .use { _ =>
              given Metrics[IO] = metrics
              Collectors.connections(manager) *> metrics.snapshot
            }
        )
        .rescue(e => IO.raiseError(new AssertionError(e.message)))
    yield
      assertEquals(gauge(s, Catalogue.inboundGovernorCold, ()), Some(1.0))
      assertEquals(gauge(s, Catalogue.inboundGovernorIdle, ()), Some(2.0))
      assertEquals(gauge(s, Catalogue.inboundGovernorWarm, ()), Some(3.0))
      assertEquals(gauge(s, Catalogue.inboundGovernorHot, ()), Some(4.0))
      // the ten accepted connections have agreed no version yet: none is counted by opener
      assertEquals(gauge(s, Catalogue.connectionsByOpener, OpenerLabel.Peer), Some(0.0))
      assertEquals(gauge(s, Catalogue.connectionsByOpener, OpenerLabel.Us), Some(0.0))
  }

  test("a connection is counted by its opener once negotiated and until it is closed") {
    import xyz.kd5ujc.scarab.protocol.ConnectionState
    import xyz.kd5ujc.scarab.protocol.ConnectionState.{DataFlow, Provenance, TimeoutExpired}
    val counted = List[ConnectionState](
      ConnectionState.OutboundUni,
      ConnectionState.OutboundDup(TimeoutExpired.Ticking),
      ConnectionState.OutboundIdle(DataFlow.Duplex),
      ConnectionState.InboundIdle(DataFlow.Duplex),
      ConnectionState.Inbound(DataFlow.Duplex),
      ConnectionState.Duplex
    )
    val uncounted = List[ConnectionState](
      ConnectionState.ReservedOutbound,
      ConnectionState.Unnegotiated(Provenance.Inbound),
      ConnectionState.Unnegotiated(Provenance.Outbound),
      ConnectionState.Terminating,
      ConnectionState.Terminated
    )
    // the opener is the entry's origin, never the direction its state names
    counted.foreach { state =>
      assertEquals(OpenerLabel.counted(state, Provenance.Inbound), Some(OpenerLabel.Peer), state)
      assertEquals(OpenerLabel.counted(state, Provenance.Outbound), Some(OpenerLabel.Us), state)
    }
    uncounted.foreach { state =>
      assertEquals(OpenerLabel.counted(state, Provenance.Inbound), None, state)
      assertEquals(OpenerLabel.counted(state, Provenance.Outbound), None, state)
    }
  }

  test("measured rules tell the block's hash before the rules run, whatever they answer") {
    registry.flatMap { metrics =>
      given Metrics[IO] = metrics
      for
        told <- Ref.of[IO, Vector[String]](Vector.empty)
        ran = BlockRules.from[IO, Int]((state, _, _) => told.update(_ :+ "rules").as(state + 1))
        reached = (hash: Bytes) => told.update(_ :+ hash.hex)
        _ <- withHandle(MeteredRules[IO, Int](ran, reached = Some(reached))(0, header, Bytes.empty))
        _ <- withHandle(
          MeteredRules[IO, Int](
            refusing(BlockFailure.BodyCommitment),
            reached = Some(reached)
          )(0, header, Bytes.empty)
        )
        order <- told.get
      yield assertEquals(order, Vector(header.hash.hex, "rules", header.hash.hex))
    }
  }
