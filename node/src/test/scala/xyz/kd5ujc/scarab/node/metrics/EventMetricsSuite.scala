// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import cats.effect.IO
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, FollowerEvent}
import xyz.kd5ujc.scarab.network.{ConnectionEnd, ConnectionEvent}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.selection.{Churn, ChurnMode, FetchMode}
import xyz.kd5ujc.scarab.node.{HeaderGate, HeaderWork, InboundEvent, Output, Peer}
import xyz.kd5ujc.scarab.network.LocalTxMonitorServer.TxMeasure
import xyz.kd5ujc.scarab.node.forge.{
  BlockForgingState,
  ForgeEvent,
  ForgeTrace,
  KesEvolutionError,
  KesInfo
}
import xyz.kd5ujc.scarab.node.mempool.{MempoolEvent, MempoolEvents, Rejection, TxOrigin}
import xyz.kd5ujc.scarab.protocol.{ChainSync, ConnectionState, Era}
import xyz.kd5ujc.scarab.storage.{ImmutableStore, StorageEvent}

/** Each event becomes the measurements the documentation lists for it. */
class EventMetricsSuite extends CatsEffectSuite:
  private val hash = Bytes.fromHex("ab" * 32).fold(e => fail(e.toString), identity)
  private def block(no: Int): BlockRef = BlockRef(BigInt(no) * 10, hash, BigInt(no))
  private def tip(slot: Int, no: Int): ChainSync.Tip =
    ChainSync.Tip(
      ChainSync.Point.Block(ChainSync.UInt64.saturating(slot), hash),
      ChainSync.UInt64.saturating(no)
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
  private def observations[L](s: Snapshot, d: HistogramDef[L], l: L): Option[Long] =
    s.families
      .get(d.name)
      .collect { case f: Family.Histogram => f.series.get(d.labels.values(l)).map(_.count) }
      .flatten

  private val fixture =
    for
      metrics <- Metrics.create[IO](Catalogue.all)
      measured <- EventMetrics.create[IO](HotDemotionGauges.Rule.Unexported)(using summon, metrics)
    yield (metrics, measured)

  test("an applied block counts under its era, sets the era gauge and the peer's tip") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.follower.emit(
          FollowerEvent.Extended(block(1), 0, Some(tip(5000, 400)), Era.Babbage)
        )
        _ <- em.follower.emit(FollowerEvent.Extended(block(2), 0, Some(tip(5010, 401)), Era.Conway))
        // no peer has announced a tip: the gauges keep the last one announced
        _ <- em.follower.emit(FollowerEvent.Extended(block(3), 0, None, Era.Conway))
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.blocksApplied, Era.Babbage), Some(1.0))
        assertEquals(counter(s, Catalogue.blocksApplied, Era.Conway), Some(2.0))
        assertEquals(gauge(s, Catalogue.currentEra, Era.Conway), Some(1.0))
        assertEquals(gauge(s, Catalogue.currentEra, Era.Babbage), Some(0.0))
        assertEquals(gauge(s, Catalogue.peerTipSlot, ()), Some(5010.0))
        assertEquals(gauge(s, Catalogue.peerTipBlock, ()), Some(401.0))
    }
  }

  test(
    "the start moves restoring, replaying, following; the replay gauges follow the storage events"
  ) {
    fixture.flatMap { (metrics, em) =>
      def phases(s: Snapshot) =
        PhaseLabel.values.toList.map(p => p -> gauge(s, Catalogue.nodePhase, p)).toMap
      for
        s0 <- metrics.snapshot
        _ <- em.storage.emit(StorageEvent.ReplayStarted(None, Some(block(900))))
        s1 <- metrics.snapshot
        _ <- em.storage.emit(StorageEvent.ReplayProgress(block(300), 300L, 4000L))
        s2 <- metrics.snapshot
        _ <- em.storage.emit(StorageEvent.ReplayFinished(Some(block(900)), 900L, 9000L))
        _ <- em.phase(PhaseLabel.Following)
        s3 <- metrics.snapshot
      yield
        // before the first event: restoring, and no replay gauge (absent, not zero)
        assertEquals(phases(s0)(PhaseLabel.Restoring), Some(1.0))
        assertEquals(gauge(s0, Catalogue.replayTargetBlock, ()), None)
        assertEquals(gauge(s0, Catalogue.replayBlock, ()), None)
        assertEquals(phases(s1)(PhaseLabel.Replaying), Some(1.0))
        assertEquals(phases(s1)(PhaseLabel.Restoring), Some(0.0))
        assertEquals(gauge(s1, Catalogue.replayTargetBlock, ()), Some(900.0))
        assertEquals(gauge(s1, Catalogue.replayTargetSlot, ()), Some(9000.0))
        assertEquals(gauge(s1, Catalogue.replayBlock, ()), None)
        assertEquals(gauge(s2, Catalogue.replayBlock, ()), Some(300.0))
        assertEquals(gauge(s2, Catalogue.replaySlot, ()), Some(3000.0))
        assertEquals(gauge(s2, Catalogue.replayedBlocks, ()), Some(300.0))
        assertEquals(gauge(s3, Catalogue.replayBlock, ()), Some(900.0))
        assertEquals(phases(s3)(PhaseLabel.Following), Some(1.0))
        assertEquals(phases(s3)(PhaseLabel.Replaying), Some(0.0))
    }
  }

  test("a forged block is timed from its slot's leadership check, by the times the forger gave") {
    fixture.flatMap { (metrics, em) =>
      val at = java.time.Instant.parse("2026-12-19T00:00:00Z")
      def forged(slot: Int) =
        ForgeEvent.Loop(
          ForgeTrace.ForgedBlock(BigInt(slot), ChainSync.Point.Origin, hash, BigInt(1), None)
        )
      def sum(s: Snapshot) = s.families
        .get(Catalogue.forgeBlockSeconds.name)
        .collect { case f: Family.Histogram =>
          f.series.get(Nil).map(h => (h.count, h.sum))
        }
        .flatten
      for
        _ <- em.forge.emitAt(at, ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(BigInt(7))))
        // a block of another slot than the check's is not timed
        _ <- em.forge.emitAt(at.plusMillis(900), forged(6))
        _ <- em.forge.emitAt(at.plusMillis(250), forged(7))
        s <- metrics.snapshot
      yield assertEquals(sum(s), Some((1L, 0.25)))
    }
  }

  test("a transaction added to the mempool is observed with its size") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.mempool.emit(MempoolEvent.Added(hash, 3849, 1, 3849L, TxOrigin.LocalClient))
        s <- metrics.snapshot
      yield assertEquals(observations(s, Catalogue.mempoolTxBytes, ()), Some(1L))
    }
  }

  test("a rollback counts as a fork and its depth is observed") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.follower.emit(
          FollowerEvent.RolledBack(ChainSync.Point.Origin, ChainSync.Point.Origin, 3)
        )
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.forks, ()), Some(1.0))
        assertEquals(counter(s, Catalogue.rollbacks, ()), Some(1.0))
        assertEquals(observations(s, Catalogue.rollbackDepth, ()), Some(1L))
    }
  }

  test("the immutable blocks start from what the store holds and grow with each block moved") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.storage.emit(
          StorageEvent.ImmutableOpened(ImmutableStore.OpenReport(None, 100L, 1, 0, 0L))
        )
        _ <- em.follower.emit(FollowerEvent.Immutable(block(1)))
        _ <- em.follower.emit(FollowerEvent.Immutable(block(2)))
        s <- metrics.snapshot
      yield assertEquals(gauge(s, Catalogue.immutableBlocks, ()), Some(102.0))
    }
  }

  test("the forge state gives the KES gauges as the reference's StateInfo does") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.forge.emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.EnabledBlockForging))
        _ <- em.forge.emit(ForgeEvent.Started(hash, hash, 10, 62, 2, 12))
        started <- metrics.snapshot
        _ <- em.forge.emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging))
        disabled <- metrics.snapshot
        _ <- em.forge.emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.EnabledBlockForging))
        _ <- em.forge.emit(ForgeEvent.BlockForgingUpdate(BlockForgingState.NotEffective))
        notEffective <- metrics.snapshot
        _ <- em.forge.emit(ForgeEvent.StateInfo(KesInfo(10, 72, 5)))
        s <- metrics.snapshot
      yield
        assertEquals(gauge(started, Catalogue.forgingEnabled, ()), Some(1.0))
        // `forging_enabled` follows `BlockForgingUpdate` (cardano-node 11.1.3 Startup.hs 301-307)
        assertEquals(gauge(disabled, Catalogue.forgingEnabled, ()), Some(0.0))
        assertEquals(gauge(notEffective, Catalogue.forgingEnabled, ()), Some(0.0))
        assertEquals(gauge(started, Catalogue.opCertCounter, ()), Some(2.0))
        // nothing of the key until the forge state is first updated in a slot
        assertEquals(gauge(started, Catalogue.currentKesPeriod, ()), None)
        assertEquals(gauge(s, Catalogue.opCertStartKesPeriod, ()), Some(10.0))
        assertEquals(gauge(s, Catalogue.opCertExpiryKesPeriod, ()), Some(72.0))
        assertEquals(gauge(s, Catalogue.currentKesPeriod, ()), Some(15.0))
        assertEquals(gauge(s, Catalogue.remainingKesPeriods, ()), Some(57.0))
    }
  }

  test("a failed forge state update zeroes the current and remaining KES periods") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.forge.emit(ForgeEvent.StateInfo(KesInfo(10, 72, 61)))
        _ <- em.forge.emit(
          ForgeEvent.Loop(
            ForgeTrace.ForgeStateUpdateError(
              7200,
              KesEvolutionError.CouldNotEvolve(KesInfo(10, 72, 61), 72)
            )
          )
        )
        s <- metrics.snapshot
      yield
        assertEquals(gauge(s, Catalogue.opCertStartKesPeriod, ()), Some(10.0))
        assertEquals(gauge(s, Catalogue.opCertExpiryKesPeriod, ()), Some(72.0))
        assertEquals(gauge(s, Catalogue.forgeStateUpdateError, ()), Some(7200.0))
        assertEquals(gauge(s, Catalogue.currentKesPeriod, ()), Some(0.0))
        assertEquals(gauge(s, Catalogue.remainingKesPeriods, ()), Some(0.0))
    }
  }

  test("mempool rejections are counted by reason, additions as processed transactions") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.mempool.emit(MempoolEvent.Added(hash, 100, 1, 100L, TxOrigin.LocalClient))
        _ <- em.mempool.emit(
          MempoolEvent.Rejected(
            None,
            Rejection.Malformed(
              xyz.kd5ujc.scarab.ledger.TransactionDecodeProblem
                .Syntax(xyz.kd5ujc.scarab.codec.Cbor.Error.UnexpectedEnd)
            ),
            1,
            100L,
            TxOrigin.UnaddressedPeer
          )
        )
        _ <- em.mempool.emit(
          MempoolEvent.Rejected(
            Some(hash),
            Rejection.Full(TxMeasure(10, 0, 0, 0), TxMeasure(5, 0, 0, 0)),
            1,
            100L,
            TxOrigin.UnaddressedPeer
          )
        )
        _ <- em.mempool.emit(
          MempoolEvent.Rejected(
            Some(hash),
            Rejection.Full(TxMeasure(10, 0, 0, 0), TxMeasure(5, 0, 0, 0)),
            1,
            100L,
            TxOrigin.UnaddressedPeer
          )
        )
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.txsProcessed, ()), Some(1.0))
        assertEquals(counter(s, Catalogue.mempoolRejected, RejectionLabel.Malformed), Some(1.0))
        assertEquals(counter(s, Catalogue.mempoolRejected, RejectionLabel.Full), Some(2.0))
    }
  }

  test("a transaction removed on request is counted once") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.mempool.emit(MempoolEvent.Removed(hash))
        s <- metrics.snapshot
      yield assertEquals(counter(s, Catalogue.mempoolRemoved, ()), Some(1.0))
    }
  }

  test("a snapshot written is counted with its duration and size") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.storage.emit(StorageEvent.SnapshotWritten("a", Some(block(1)), 2048L, 1500L))
        _ <- em.storage.emit(
          StorageEvent.SnapshotFailed(
            xyz.kd5ujc.scarab.storage.SnapshotFailure.Defect(new java.io.IOException("disk"))
          )
        )
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.snapshotsWritten, ()), Some(1.0))
        assertEquals(gauge(s, Catalogue.snapshotWriteSeconds, ()), Some(1.5))
        assertEquals(gauge(s, Catalogue.snapshotBytes, ()), Some(2048.0))
        assertEquals(counter(s, Catalogue.snapshotProblems, SnapshotProblemLabel.Failed), Some(1.0))
    }
  }

  test("connection and inbound events are counted by kind") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.connection.emit(ConnectionEvent.Opened("a", ConnectionState.Provenance.Outbound))
        _ <- em.connection.emit(
          ConnectionEvent.Closed(
            "a",
            ConnectionState.Provenance.Outbound,
            ConnectionEnd.Released
          )
        )
        _ <- em.connection.emit(ConnectionEvent.Pruned(Vector("a"), 1, 2))
        _ <- em.inbound.emit("b", InboundEvent.Duplex)
        _ <- em.inbound.emit("b", InboundEvent.Duplex)
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.connectionEvents, ConnectionEventLabel.Opened), Some(1.0))
        assertEquals(counter(s, Catalogue.connectionEvents, ConnectionEventLabel.Closed), Some(1.0))
        assertEquals(counter(s, Catalogue.connectionEvents, ConnectionEventLabel.Pruned), Some(1.0))
        assertEquals(counter(s, Catalogue.inboundEvents, InboundEventLabel.Duplex), Some(2.0))
    }
  }

  test("what a peer session measured, and the header counts added by the batches of any session") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.peer(Peer.Observation.Round(128, 120, 250L))
        _ <- em.peer(Peer.Observation.Fetched(40L))
        _ <- em.headers(HeaderGate.Counts(100, 5, 1))
        _ <- em.headers(HeaderGate.Counts(20, 0, 0))
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.chainSyncRounds, ()), Some(1.0))
        assertEquals(counter(s, Catalogue.chainSyncHeaders, ()), Some(120.0))
        assertEquals(observations(s, Catalogue.blockFetchSeconds, ()), Some(1L))
        assertEquals(counter(s, Catalogue.headersValidated, ()), Some(120.0))
        assertEquals(counter(s, Catalogue.headersUnchecked, ()), Some(5.0))
        assertEquals(counter(s, Catalogue.headersWaited, ()), Some(1.0))
    }
  }

  test("a header check is observed under the work it did") {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.headerVerified(HeaderWork.Verified, 4.millis)
        _ <- em.headerVerified(HeaderWork.Reused, 10.micros)
        _ <- em.headerVerified(HeaderWork.Reused, 12.micros)
        s <- metrics.snapshot
      yield
        assertEquals(
          observations(s, Catalogue.headerVerifySeconds, HeaderWorkLabel.Verified),
          Some(1L)
        )
        assertEquals(
          observations(s, Catalogue.headerVerifySeconds, HeaderWorkLabel.Reused),
          Some(2L)
        )
    }
  }

  test("a delivered block's delay from its slot is observed, a catch-up's and an early one's not") {
    val slot = java.time.Instant.parse("2026-12-20T00:00:00Z")
    def delivered(after: java.time.Duration): IO[Option[(Long, Double)]] =
      fixture.flatMap { (metrics, em) =>
        em.blockDelivered(slot, slot.plus(after)) *> metrics.snapshot.map(s =>
          s.families.get(Catalogue.blockFetchDelay.name).collect { case f: Family.Histogram =>
            f.series.get(Nil).fold((0L, 0.0))(h => (h.count, h.sum))
          }
        )
      }
    for
      near <- delivered(java.time.Duration.ofMillis(750))
      limit <- delivered(MeteredRules.CatchUp)
      late <- delivered(MeteredRules.CatchUp.plusMillis(1))
      early <- delivered(java.time.Duration.ofMillis(-1))
    yield
      assertEquals(near, Some((1L, 0.75)))
      assertEquals(limit.map(_._1), Some(1L))
      assertEquals(late.map(_._1), Some(0L))
      assertEquals(early.map(_._1), Some(0L))
  }

  test("the delivery delay's buckets hold Dingo's bounds, so shares at 1, 3 and 5 s pair") {
    // dingo 6153434 `ouroboros/blockfetch_block_delay.go` 23-25
    val dingo = Vector(0.1, 0.25, 0.5, 1, 2, 3, 5, 7.5, 10, 15, 20, 30, 45, 60, 90, 120, 300)
    assertEquals(dingo.filterNot(Catalogue.blockFetchDelay.buckets.bounds.contains), Vector.empty)
  }

  test("a block is timed from reaching validation to its commit, once, and only if it reached it") {
    val other = Bytes.fromHex("cd" * 32).fold(e => fail(e.toString), identity)
    fixture.flatMap { (metrics, em) =>
      def process = metrics.snapshot.map(s =>
        s.families.get(Catalogue.blockProcessSeconds.name).collect { case f: Family.Histogram =>
          f.series.get(Nil).fold((0L, 0.0))(h => (h.count, h.sum))
        }
      )
      for
        _ <- em.blockBegan(hash)
        _ <- em.follower.emit(FollowerEvent.Extended(block(1), 0, None, Era.Conway))
        once <- process
        // the same block announced as applied again has no start left
        _ <- em.follower.emit(FollowerEvent.Extended(block(1), 0, None, Era.Conway))
        // a block that never reached the measured rules
        _ <- em.follower.emit(
          FollowerEvent.Extended(BlockRef(BigInt(20), other, BigInt(2)), 0, None, Era.Conway)
        )
        after <- process
      yield
        assertEquals(once.map(_._1), Some(1L))
        assert(once.exists(_._2 >= 0.0), once.toString)
        assertEquals(after, once)
    }
  }

  test("the starts of blocks never committed are bounded, and a start entered again is kept") {
    import EventMetrics.Processing
    def named(n: Int): Bytes = Bytes(Vector.tabulate(32)(i => ((n >> (8 * (i % 4))) & 0xff).toByte))
    val filled =
      (0 to Processing.Limit).foldLeft(Processing.empty)((p, n) => p.began(named(n), n.nanos))
    // one more than the limit entered: the oldest is gone, the others stay
    assertEquals(filled.times.size, Processing.Limit)
    assertEquals(filled.committed(named(0))._2, None)
    assertEquals(filled.committed(named(1))._2, Some(1.nanos))
    // entered again, a start outlives the place of its first entry
    val again = (2 to Processing.Limit).foldLeft(
      Processing.empty.began(named(0), 1.nanos).began(named(0), 2.nanos)
    )((p, n) => p.began(named(n), n.nanos))
    assertEquals(again.committed(named(0))._2, Some(2.nanos))
    // a committed block's start is taken
    assertEquals(filled.committed(named(1))._1.committed(named(1))._2, None)
  }

  test("rolling replies count headers without inventing batch rounds or latencies") {
    fixture.flatMap { (metrics, em) =>
      for
        before <- metrics.snapshot
        _ <- em.peer(Peer.Observation.HeaderReceived)
        _ <- em.peer(Peer.Observation.HeaderReceived)
        rolling <- metrics.snapshot
        _ <- em.peer(Peer.Observation.Round(8, 7, 250L))
        combined <- metrics.snapshot
      yield
        assertEquals(counter(rolling, Catalogue.chainSyncHeaders, ()), Some(2.0))
        assertEquals(
          counter(rolling, Catalogue.chainSyncRounds, ()),
          counter(before, Catalogue.chainSyncRounds, ())
        )
        assertEquals(
          observations(rolling, Catalogue.chainSyncRoundSeconds, ()),
          observations(before, Catalogue.chainSyncRoundSeconds, ())
        )
        assertEquals(counter(combined, Catalogue.chainSyncHeaders, ()), Some(9.0))
        assertEquals(counter(combined, Catalogue.chainSyncRounds, ()), Some(1.0))
        assertEquals(observations(combined, Catalogue.chainSyncRoundSeconds, ()), Some(1L))
    }
  }

  test(
    "the churn governor's rounds and steps are counted, the sleep is a gauge, observations are free"
  ) {
    fixture.flatMap { (metrics, em) =>
      for
        _ <- em.peerSelection(Output.Churned(Churn.Trace.Mode(ChurnMode.Praos(FetchMode.Deadline))))
        _ <- em.peerSelection(
          Output.Churned(Churn.Trace.Action(Churn.Step.DecreaseActive, 2.seconds, -4))
        )
        _ <- em.peerSelection(
          Output.Churned(Churn.Trace.Timeout(Churn.Step.IncreaseKnown, 80.seconds, 0))
        )
        _ <- em.peerSelection(Output.Churned(Churn.Trace.Wait(3400.seconds)))
        _ <- em.peer(Peer.Observation.HeadersArrived(Vector(1L, 2L), 1.second))
        _ <- em.peer(Peer.Observation.BlocksArrived(Vector(1L -> 100L), 1.second))
        s <- metrics.snapshot
      yield
        assertEquals(counter(s, Catalogue.churnRounds, ()), Some(1.0))
        assertEquals(
          counter(s, Catalogue.churnSteps, (Churn.Step.DecreaseActive, ChurnResultLabel.Reached)),
          Some(1.0)
        )
        assertEquals(
          counter(s, Catalogue.churnSteps, (Churn.Step.IncreaseKnown, ChurnResultLabel.TimedOut)),
          Some(1.0)
        )
        assertEquals(gauge(s, Catalogue.churnWaitSeconds, ()), Some(3400.0))
    }
  }

  test(
    "a churn step that meets its targets sets its own duration gauge, in seconds; a timeout sets none"
  ) {
    fixture.flatMap { (metrics, em) =>
      def churned(t: Churn.Trace) = em.peerSelection(Output.Churned(t))
      for
        _ <- churned(Churn.Trace.Action(Churn.Step.DecreaseActive, 2500.millis, -4))
        _ <- churned(Churn.Trace.Action(Churn.Step.IncreaseKnownBig, 1234567.nanos, 3))
        _ <- churned(Churn.Trace.Timeout(Churn.Step.IncreaseKnown, 80.seconds, 0))
        first <- metrics.snapshot
        _ <- churned(Churn.Trace.Action(Churn.Step.DecreaseActive, 750.millis, -1))
        _ <- churned(Churn.Trace.Timeout(Churn.Step.DecreaseActive, 300.seconds, 0))
        last <- metrics.snapshot
      yield
        assertEquals(
          gauge(first, Catalogue.churnDuration(Churn.Step.DecreaseActive), ()),
          Some(2.5),
          "the duration of the step that met its target"
        )
        assertEquals(
          gauge(first, Catalogue.churnDuration(Churn.Step.IncreaseKnownBig), ()),
          Some(0.001234567),
          "the duration is not truncated to milliseconds"
        )
        assertEquals(
          gauge(first, Catalogue.churnDuration(Churn.Step.IncreaseKnown), ()),
          None,
          "a step that only timed out has no series"
        )
        val others = Churn.Step.values.toList
          .filterNot(Set(Churn.Step.DecreaseActive, Churn.Step.IncreaseKnownBig))
          .filter(step => gauge(first, Catalogue.churnDuration(step), ()).isDefined)
        assertEquals(others, Nil, "no other step's gauge is set")
        assertEquals(
          gauge(last, Catalogue.churnDuration(Churn.Step.DecreaseActive), ()),
          Some(0.75),
          "the last step that met its target, not the timeout after it"
        )
    }
  }

  test("each churn step has the reference's gauge name: the action's constructor after `churn`") {
    val reference = Map(
      Churn.Step.DecreaseActiveBig -> "DecreasedActiveBigLedgerPeers",
      Churn.Step.IncreaseActiveBig -> "IncreasedActiveBigLedgerPeers",
      Churn.Step.DecreaseEstablishedBig -> "DecreasedEstablishedBigLedgerPeers",
      Churn.Step.DecreaseKnownBig -> "DecreasedKnownBigLedgerPeers",
      Churn.Step.IncreaseKnownBig -> "IncreasedKnownBigLedgerPeers",
      Churn.Step.IncreaseEstablishedBig -> "IncreasedEstablishedBigLedgerPeers",
      Churn.Step.DecreaseActive -> "DecreasedActivePeers",
      Churn.Step.IncreaseActive -> "IncreasedActivePeers",
      Churn.Step.DecreaseEstablished -> "DecreasedEstablishedPeers",
      Churn.Step.DecreaseKnown -> "DecreasedKnownPeers",
      Churn.Step.IncreaseKnown -> "IncreasedKnownPeers",
      Churn.Step.IncreaseEstablished -> "IncreasedEstablishedPeers"
    )
    Churn.Step.values.foreach { step =>
      assertEquals(
        Some(Catalogue.churnDuration(step).name.value),
        reference
          .get(step)
          .map(action => s"cardano_node_metrics_peerSelection_churn${action}_duration_real"),
        step.toString
      )
    }
    assertEquals(Catalogue.churnDurations.map(_.name).distinct.size, Churn.Step.values.size)
  }

  test("two sinks of one trait both receive every event, the first before the second") {
    import EventSink.alongside
    for
      log <- cats.effect.Ref.of[IO, List[String]](Nil)
      sink = summon[EventSink[MempoolEvents, MempoolEvent]]
      one = sink.of[IO](_ => log.update(_ :+ "first"))
      two = sink.of[IO](_ => log.update(_ :+ "second"))
      _ <- one.alongside(two).emit(MempoolEvent.Adopted(hash))
      seen <- log.get
    yield assertEquals(seen, List("first", "second"))
  }
