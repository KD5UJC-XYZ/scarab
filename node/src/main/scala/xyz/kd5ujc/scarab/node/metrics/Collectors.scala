// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import cats.Monad
import cats.effect.{Ref, Sync}
import cats.mtl.Stateful
import cats.syntax.all.*
import java.lang.management.ManagementFactory
import scala.jdk.CollectionConverters.*
import scala.util.Try
import xyz.kd5ujc.scarab.consensus.{SchedulingStats, VolatileChain}
import xyz.kd5ujc.scarab.crypto.pq.PqShim
import xyz.kd5ujc.scarab.crypto.pq.jvm.JvmOperation
import xyz.kd5ujc.scarab.ledger.EpochGeometry
import xyz.kd5ujc.scarab.network.{ConnectionManager, InboundGovernorCounters}
import xyz.kd5ujc.scarab.network.selection.PeerMetrics
import xyz.kd5ujc.scarab.node.{
  BlockPool,
  OutboundPeers,
  ReadAheadStore,
  ScriptsAhead,
  VerifyAhead,
  WarmUtxoStore
}
import xyz.kd5ujc.scarab.node.forge.{ForgeStats, Forger}
import xyz.kd5ujc.scarab.node.mempool.Mempool
import xyz.kd5ujc.scarab.storage.ReceivedBlocks

/** What is measured when it is asked for, not when it happens: the state that already lives
  * somewhere (the chain, the mempool, the connection table, the forger's counters, the JVM). Each
  * collector reads its source and writes the metrics; a scrape runs them all, then renders. They
  * stay consistent with the events by construction: the same source answers `/tip`, `/connections`,
  * `/scheduling` and `/forging`.
  */
object Collectors:
  /** The collectors a scrape runs. The endpoint is up before the sources exist (the stores are
    * still being opened and replayed), so a collector is added when its source is: until then its
    * gauges are absent, which is not the same as zero. A collector that fails leaves its gauges as
    * they were and does not fail the scrape.
    */
  final class Registry[F[_]: Sync] private (ready: Ref[F, Vector[F[Unit]]]):
    def add(collector: F[Unit]): F[Unit] = ready.update(_ :+ collector.handleError(_ => ()))

    /** Run what is registered so far, then write the registry in the text format. */
    def scrape(using metrics: Metrics[F]): F[String] =
      ready.get.flatMap(collectors => metrics.scrape(collectors.toList))

  object Registry:
    def create[F[_]: Sync]: F[Registry[F]] =
      Ref.of[F, Vector[F[Unit]]](Vector.empty).map(new Registry(_))

  /** The tip of the chain, as the node sees it now. `geometryOf` is the epoch geometry a state
    * knows (the one of the genesis files, refined once the chain has entered Shelley, which is what
    * `EpochGeometry.resolved` gives).
    */
  def chain[F[_]: Monad, S](geometryOf: S => EpochGeometry)(using
      state: Stateful[F, VolatileChain[S]],
      metrics: Metrics[F]
  ): F[Unit] =
    import Catalogue.*
    state.get.flatMap { volatile =>
      val geometry = geometryOf(volatile.state)
      val tip = volatile.tipRef
      val slot = tip.fold(BigInt(0))(_.slot)
      val epochNo = geometry.epochOf(slot)
      // the blocks of the volatile chain per slot, from its anchor (the immutable tip) to the tip
      val anchor =
        volatile.anchor.block.map(_.slot).orElse(volatile.blocks.headOption.map(_._1.slot))
      val chainDensity = (anchor, tip) match
        case (Some(from), Some(to)) if to.slot > from =>
          volatile.blocks.size.toDouble / (to.slot - from).toDouble
        case _ => 0.0
      metrics.set(blockNum, tip.fold(0.0)(_.blockNo.toDouble)) *>
        metrics.set(slotNum, slot.toDouble) *>
        metrics.set(epoch, epochNo.toDouble) *>
        metrics.set(slotInEpoch, (slot - geometry.firstSlot(epochNo)).toDouble) *>
        metrics.set(density, chainDensity) *>
        metrics.set(volatileBlocks, volatile.blocks.size.toDouble)
    }

  def mempool[F[_]: Monad](mempool: Mempool[F])(using
      metrics: Metrics[F]
  ): F[Unit] =
    import Catalogue.*
    mempool.snapshot.flatMap(s =>
      metrics.set(txsInMempool, s.entries.size.toDouble) *>
        metrics.set(mempoolBytes, s.reportedBytes.toDouble)
    )

  /** The received-block index: what it holds in memory, and what its body cache has done. */
  def received[F[_]: Monad](blocks: ReceivedBlocks[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    blocks.residency.flatMap(r =>
      metrics.set(receivedBlocks, r.blocks.toDouble) *>
        metrics.set(receivedCacheBlocks, r.cachedBlocks.toDouble) *>
        metrics.set(receivedCacheBytes, r.cachedBytes.toDouble) *>
        metrics.set(receivedCacheLimit, r.limitBytes.toDouble) *>
        metrics.advance(receivedEvictions, r.evictions.toDouble) *>
        metrics.advance(receivedReads, r.reads.toDouble) *>
        metrics.advance(receivedUnreadable, r.unreadable.toDouble)
    )

  /** The UTxO store's reads: what the read-ahead served and dropped, and the warm tier's entries,
    * bytes and counts where the store has one (#1484).
    */
  def utxoReads[F[_]: Monad](reads: ReadAheadStore[F], warm: Option[WarmUtxoStore[F]])(using
      metrics: Metrics[F]
  ): F[Unit] =
    import Catalogue.*
    reads.buffered.get.flatMap(b =>
      metrics.advance(utxoReadAheadServed, b.served.toDouble) *>
        metrics.advance(utxoReadAheadStale, b.stale.toDouble)
    ) *> warm.traverse_(_.stats.flatMap { s =>
      metrics.set(utxoWarmEntries, s.entries.toDouble) *>
        metrics.set(utxoWarmBytes, WarmPopulationLabel.Young, s.youngBytes.toDouble) *>
        metrics.set(utxoWarmBytes, WarmPopulationLabel.Read, s.readBytes.toDouble) *>
        metrics.set(utxoWarmLimit, s.budget.toDouble) *>
        metrics.advance(utxoWarmServed, s.served.toDouble) *>
        metrics.advance(utxoWarmMissed, s.missed.toDouble) *>
        metrics.advance(utxoWarmEvictions, WarmPopulationLabel.Young, s.evictedYoung.toDouble) *>
        metrics.advance(utxoWarmEvictions, WarmPopulationLabel.Read, s.evictedRead.toDouble) *>
        metrics.advance(utxoWarmRefused, s.refused.toDouble)
    })

  /** How the selection worker found the signature checks of the blocks it prepared: made ahead of
    * it, being made, or not; and of how many it asked for none, the cache holding them (#1499).
    */
  def verifyAhead[F[_]: Monad](ahead: VerifyAhead[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    ahead.counts.flatMap(c =>
      metrics.advance(preverifyAheadHit, c.hit.toDouble) *>
        metrics.advance(preverifyAheadJoined, c.joined.toDouble) *>
        metrics.advance(preverifyAheadMiss, c.miss.toDouble) *>
        metrics.advance(preverifySkipped, c.skipped.toDouble)
    )

  /** How the rules found their Plutus scripts and their transactions' collections against those
    * made ahead of the worker, and what the speculator did ([[ScriptsAhead]]).
    */
  def scriptsAhead[F[_]: Sync](ahead: ScriptsAhead[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    (
      Sync[F].delay((ahead.results.counts, ahead.results.collectionCounts)),
      ahead.tallied
    ).flatMapN { case ((found, collections), t) =>
      metrics.advance(plutusAheadHit, found.hit.toDouble) *>
        metrics.advance(plutusAheadMiss, found.miss.toDouble) *>
        metrics.advance(plutusAheadStale, found.stale.toDouble) *>
        metrics.advance(plutusAheadEvaluated, t.evaluated.toDouble) *>
        metrics.advance(plutusAheadSkipped, t.skipped.toDouble) *>
        metrics.advance(plutusAheadNotKept, AheadLabel.Abandoned, t.abandoned.toDouble) *>
        metrics.advance(plutusAheadNotKept, AheadLabel.Full, t.full.toDouble) *>
        metrics.advance(plutusAheadNotKept, AheadLabel.Unanswered, t.unanswered.toDouble) *>
        metrics.advance(plutusAheadNotKept, AheadLabel.Retaining, t.retaining.toDouble) *>
        metrics.advance(plutusAheadBlocks, AheadBlockLabel.Dropped, t.dropped.toDouble) *>
        metrics.advance(plutusAheadBlocks, AheadBlockLabel.Unread, t.unread.toDouble) *>
        metrics.advance(plutusAheadBlocks, AheadBlockLabel.Failed, t.failed.toDouble) *>
        metrics.advance(plutusAheadCollectionOffered, collections.offered.toDouble) *>
        metrics.advance(plutusAheadCollectionMiss, collections.missed.toDouble) *>
        metrics.advance(plutusAheadCollectionScripts, collections.handed.toDouble) *>
        metrics.advance(plutusAheadHitByRequest, collections.byRequest.toDouble) *>
        metrics.advance(plutusAheadCollected, t.collected.toDouble) *>
        metrics.advance(plutusAheadCollectionsFull, t.collectedFull.toDouble) *>
        metrics.advance(plutusAheadReached, AheadStageLabel.Queued, t.reached.queued.toDouble) *>
        metrics.advance(
          plutusAheadReached,
          AheadStageLabel.Preparing,
          t.reached.preparing.toDouble
        ) *>
        metrics.advance(
          plutusAheadReached,
          AheadStageLabel.Evaluating,
          t.reached.evaluating.toDouble
        ) *>
        metrics.advance(plutusAheadReached, AheadStageLabel.Done, t.reached.done.toDouble) *>
        metrics.advance(plutusAheadReached, AheadStageLabel.Unasked, t.reached.unasked.toDouble)
    }

  /** The bodies the block pool holds in memory. */
  def pool[F[_]: Monad](pool: BlockPool[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    pool.residency.flatMap(r =>
      metrics.set(poolBodies, r.bodies.toDouble) *> metrics.set(poolBodyBytes, r.bytes.toDouble)
    )

  /** The peer metrics boards: how many slots each holds. */
  def peerMetrics[F[_]: Monad, A](board: Ref[F, PeerMetrics[A]])(using
      metrics: Metrics[F]
  ): F[Unit] =
    import Catalogue.*
    board.get.map(_.sizes).flatMap { (headers, blocks) =>
      metrics.set(peerMetricsBoard, MetricsBoardLabel.Headers, headers.toDouble) *>
        metrics.set(peerMetricsBoard, MetricsBoardLabel.Blocks, blocks.toDouble)
    }

  /** The bytes of the transactions served over TxSubmission2, summed over the hot sessions of every
    * peer since the start (the totals of `GET /connections` 's `sessions`).
    */
  def txSubmissionServed[F[_]: Monad](sessions: F[Vector[OutboundPeers.SessionTotals]])(using
      metrics: Metrics[F]
  ): F[Unit] =
    sessions.flatMap(totals =>
      metrics.advance(
        Catalogue.txSubmissionServedBytes,
        totals.foldLeft(0L)(_ + _.txBytesServed).toDouble
      )
    )

  /** The connection table: the three counts the Haskell node's connection manager reports, the
    * connections by state, and the inbound governor's counts of the peers' remote states.
    */
  def connections[F[_]: Monad](manager: ConnectionManager[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    manager.snapshot.flatMap { s =>
      val byState =
        s.connections.groupMapReduce((_, state) => ConnectionStateLabel.of(state))(_ => 1)(_ + _)
      metrics.set(inboundConns, s.counters.inbound.toDouble) *>
        metrics.set(outboundConns, s.counters.outbound.toDouble) *>
        metrics.set(duplexConns, s.counters.duplex.toDouble) *>
        OpenerLabel.values.toList.traverse_(label =>
          metrics.set(
            connectionsByOpener,
            label,
            s.listed.count(l => OpenerLabel.counted(l.state, l.origin).contains(label)).toDouble
          )
        ) *>
        ConnectionStateLabel.values.toList.traverse_(label =>
          metrics.set(connectionsByState, label, byState.getOrElse(label, 0).toDouble)
        )
    } *> manager.remoteStates.flatMap { states =>
      val remote = InboundGovernorCounters.of(states.values)
      metrics.set(inboundGovernorIdle, remote.idle.toDouble) *>
        metrics.set(inboundGovernorCold, remote.cold.toDouble) *>
        metrics.set(inboundGovernorWarm, remote.warm.toDouble) *>
        metrics.set(inboundGovernorHot, remote.hot.toDouble)
    }

  /** The whole-run scheduling measurements (D8), as `/scheduling` serves them. */
  def scheduling[F[_]: Monad](stats: SchedulingStats[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    stats.total.flatMap { r =>
      metrics.advance(timerSamples, r.samples.toDouble) *>
        metrics.set(timerLatenessMax, r.maxTimerLatenessMs / 1000.0) *>
        metrics.advance(timersLate, LatenessLabel.Over50Ms, r.timersLateOver50.toDouble) *>
        metrics.advance(timersLate, LatenessLabel.Over100Ms, r.timersLateOver100.toDouble) *>
        metrics.advance(cpuSteps, r.stepCount.toDouble) *>
        metrics.set(cpuLongestStep, r.longest.fold(0.0)(_._2.maxMs / 1000.0))
    }

  /** The forger's counters for the whole run (the same ones `/forging` serves), and the reference's
    * `ForgingStats` gauges as of the start of the current slot.
    */
  def forging[F[_]: Monad](stats: ForgeStats[F])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    (stats.total, stats.forgingStats).tupled.flatMap { (t, f) =>
      val skipped = t.skipped.map((reason, n) => SkipLabel.of(reason) -> n)
      metrics.advance(forgeAboutToLead, t.slotsChecked.toDouble) *>
        metrics.advance(forgeSlotIsImmutable, t.slotIsImmutable.toDouble) *>
        metrics.advance(forgeBlockFromFuture, t.blockFromFuture.toDouble) *>
        metrics.advance(forgeCouldNotForge, (t.noLedgerView + t.cannotForge).toDouble) *>
        metrics.advance(forgeForgedInvalid, t.forgedInvalid.toDouble) *>
        metrics.advance(forgeNodeIsLeader, t.leaderSlots.toDouble) *>
        metrics.advance(forgeNodeNotLeader, t.notLeader.toDouble) *>
        metrics.advance(forgeForged, t.forged.toDouble) *>
        metrics.advance(forgeAdopted, t.adopted.toDouble) *>
        metrics.advance(forgeDidntAdopt, t.didntAdopt.toDouble) *>
        metrics.advance(forgeReplaced, t.replaced.toDouble) *>
        metrics.advance(forgeFailed, t.failed.toDouble) *>
        metrics.advance(forgeDefects, t.defects.toDouble) *>
        metrics.advance(forgeLedSlotsPassed, t.ledSlotsPassed.toDouble) *>
        metrics.set(blocksForged, f.blocksForged.toDouble) *>
        metrics.set(nodeIsLeader, f.nodeIsLeader.toDouble) *>
        metrics.set(nodeCannotForge, f.nodeCannotForge.toDouble) *>
        metrics.set(slotsMissed, f.slotsMissed.toDouble) *>
        SkipLabel.values.toList.traverse_(label =>
          metrics.advance(forgeSkipped, label, skipped.getOrElse(label, 0L).toDouble)
        )
    }

  /** The post-quantum library's own count of its calls and of the time they took, by operation. A
    * reading that fails leaves the counters as they were.
    */
  def pqShim[F[_]: Monad](
      stats: F[Either[PqShim.Failure, Vector[PqShim.CallStats]]]
  )(using metrics: Metrics[F]): F[Unit] =
    stats.flatMap(_.traverse_(_.traverse_ { s =>
      metrics.advance(Catalogue.pqShimCalls, s.operation, s.calls.toDouble) *>
        metrics.advance(Catalogue.pqShimSeconds, s.operation, s.nanos / 1e9)
    }))

  /** The calls of the JVM's post-quantum cryptography by operation, under the operation names of
    * the library's ([[pqShim]]).
    */
  def pqJvm[F[_]: Monad](
      stats: F[Vector[(JvmOperation, Long)]]
  )(using metrics: Metrics[F]): F[Unit] =
    stats.flatMap(
      _.traverse_((op, calls) => metrics.advance(Catalogue.pqJvmCalls, op, calls.toDouble))
    )

  /** The leader schedule (#1101, decision 7): of the epoch the clock is in and of the next, the led
    * slots found so far, the expected number and whether it is complete, each absent while that
    * epoch has no schedule; and the next led slot, absent when there is none.
    */
  def schedule[F[_]: Monad](view: F[Forger.ScheduleView])(using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    def epoch(label: ScheduleEpochLabel, gauge: Option[Forger.ScheduleGauge]): F[Unit] =
      gauge.fold(
        metrics.clear(forgeScheduledLeaderSlots, label) *>
          metrics.clear(forgeExpectedLeaderSlots, label) *>
          metrics.clear(forgeScheduleComplete, label)
      )(g =>
        metrics.set(forgeScheduledLeaderSlots, label, g.led.toDouble) *>
          metrics.set(forgeExpectedLeaderSlots, label, g.expected) *>
          metrics.set(forgeScheduleComplete, label, if g.complete then 1.0 else 0.0)
      )
    view.flatMap { v =>
      epoch(ScheduleEpochLabel.Current, v.current) *> epoch(ScheduleEpochLabel.Next, v.next) *>
        v.nextLeader.fold(metrics.clear(forgeNextLeaderSlot))(s =>
          metrics.set(forgeNextLeaderSlot, s.toDouble)
        )
    }

  /** The JVM and the process, after the Prometheus JVM client's names. */
  def jvm[F[_]: Sync](using metrics: Metrics[F]): F[Unit] =
    import Catalogue.*
    Sync[F].blocking(Jvm.sample).flatMap { s =>
      metrics.set(jvmMemoryUsed, AreaLabel.Heap, s.heap.getUsed.toDouble) *>
        metrics.set(jvmMemoryUsed, AreaLabel.NonHeap, s.nonHeap.getUsed.toDouble) *>
        metrics.set(jvmMemoryCommitted, AreaLabel.Heap, s.heap.getCommitted.toDouble) *>
        metrics.set(jvmMemoryCommitted, AreaLabel.NonHeap, s.nonHeap.getCommitted.toDouble) *>
        metrics.set(jvmMemoryMax, AreaLabel.Heap, s.heap.getMax.toDouble) *>
        metrics.set(jvmMemoryMax, AreaLabel.NonHeap, s.nonHeap.getMax.toDouble) *>
        s.collectors.traverse_((name, count, millis) =>
          metrics.advance(jvmGcCollections, name, count.toDouble) *>
            metrics.advance(jvmGcSeconds, name, millis / 1000.0)
        ) *>
        metrics.set(jvmThreads, s.threads.toDouble) *>
        metrics.set(jvmClasses, s.classes.toDouble) *>
        metrics.advance(processCpuSeconds, s.cpuNanos / 1e9) *>
        s.residentBytes.traverse_(metrics.set(processResident, _)) *>
        s.openFds.traverse_(metrics.set(processOpenFds, _)) *>
        metrics.set(processStart, s.startMillis / 1000.0) *>
        metrics.set(nodeStartTime, (s.startMillis / 1000).toDouble)
    }

/** One reading of the JVM's management beans and of `/proc`. */
private[metrics] object Jvm:
  /** @param collectors
    *   Name, collections, milliseconds spent.
    */
  final case class Sample(
      heap: java.lang.management.MemoryUsage,
      nonHeap: java.lang.management.MemoryUsage,
      collectors: List[(String, Long, Long)],
      threads: Int,
      classes: Int,
      cpuNanos: Long,
      residentBytes: Option[Double],
      openFds: Option[Double],
      startMillis: Long
  )

  def sample: Sample =
    val memory = ManagementFactory.getMemoryMXBean
    val os = ManagementFactory.getOperatingSystemMXBean
    Sample(
      memory.getHeapMemoryUsage,
      memory.getNonHeapMemoryUsage,
      ManagementFactory.getGarbageCollectorMXBeans.asScala.toList
        .map(g => (g.getName, g.getCollectionCount.max(0L), g.getCollectionTime.max(0L))),
      ManagementFactory.getThreadMXBean.getThreadCount,
      ManagementFactory.getClassLoadingMXBean.getLoadedClassCount,
      os match
        case s: com.sun.management.OperatingSystemMXBean => s.getProcessCpuTime.max(0L)
        case _                                           => 0L
      ,
      residentBytes,
      os match
        case u: com.sun.management.UnixOperatingSystemMXBean =>
          Some(u.getOpenFileDescriptorCount.toDouble)
        case _ => None
      ,
      ManagementFactory.getRuntimeMXBean.getStartTime
    )

  /** `VmRSS` of `/proc/self/status`, in bytes; none where there is no such file. */
  private def residentBytes: Option[Double] =
    // a missing or unreadable file is "not available here", not a failure of the scrape
    Try(java.nio.file.Files.readAllLines(java.nio.file.Path.of("/proc/self/status"))).toOption
      .flatMap(
        _.asScala
          .collectFirst { case line if line.startsWith("VmRSS:") => line }
          .flatMap(_.split("\\s+").lift(1))
          .flatMap(_.toLongOption)
          .map(_ * 1024.0)
      )
