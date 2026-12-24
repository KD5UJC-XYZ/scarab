// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.metrics

import cats.effect.{Ref, Sync}
import cats.syntax.all.*
import java.time.{Duration, Instant}
import scala.collection.immutable.Queue
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, FollowerEvent, FollowerEvents}
import xyz.kd5ujc.scarab.network.{ConnectionEvent, ConnectionEvents}
import xyz.kd5ujc.scarab.network.selection.{
  Churn,
  FetchMode,
  Gsm,
  LedgerStateJudgement,
  OutboundConnectionsState,
  Temperature,
  Trace
}
import xyz.kd5ujc.scarab.node.{
  HeaderGate,
  HeaderWork,
  InboundEvent,
  InboundEvents,
  LedgerPeersTrace,
  Output,
  Peer,
  PeerNetwork,
  StallWatchdog
}
import xyz.kd5ujc.scarab.node.forge.{
  BlockForgingState,
  ForgeEvent,
  ForgeEvents,
  ForgeTrace,
  KesInfo
}
import xyz.kd5ujc.scarab.node.mempool.{MempoolEvent, MempoolEvents, Rejection}
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era}
import xyz.kd5ujc.scarab.storage.{StorageEvent, StorageEvents}

/** The node's events as measurements. Every part of the node already reports what it does as a
  * value of a closed event type; this is the one place where those values become metrics, so the
  * call sites know nothing of them (the JSON log listens to the same events, see [[EventSink]]).
  *
  * It keeps the one fact an event does not carry on its own: how many blocks the immutable chain
  * holds.
  */
final class EventMetrics[F[_]: Sync] private (
    immutableCount: Ref[F, Long],
    leadershipCheck: Ref[F, Option[(BigInt, Instant)]],
    processing: Ref[F, EventMetrics.Processing],
    demotions: HotDemotionGauges.Rule
)(using metrics: Metrics[F]):
  import Catalogue.*

  private def number(n: BigInt): Double = n.toDouble

  private def flag(on: Boolean): Double = if on then 1.0 else 0.0

  private def slot(point: ChainSync.Point): Double = point match
    case ChainSync.Point.Origin         => 0.0
    case ChainSync.Point.Block(slot, _) => number(slot.value)

  val follower: FollowerEvents[F] = new FollowerEvents[F]:
    def emit(event: FollowerEvent): F[Unit] = event match
      case FollowerEvent.Extended(block, _, tip, era) =>
        (Sync[F].monotonic, processing.modify(_.committed(block.hash))).flatMapN((now, began) =>
          began.traverse_(at => metrics.observe(blockProcessSeconds, (now - at).toNanos / 1e9))
        ) *> metrics.inc(blocksApplied, era) *>
          Era.values.toList.traverse_(e =>
            metrics.set(currentEra, e, if e == era then 1.0 else 0.0)
          ) *>
          tip.traverse_(t =>
            metrics.set(peerTipSlot, slot(t.point)) *>
              metrics.set(peerTipBlock, number(t.blockNo.value))
          )
      case FollowerEvent.RolledBack(_, _, depth) =>
        metrics.inc(rollbacks) *> metrics.inc(forks) *> metrics.observe(
          rollbackDepth,
          depth.toDouble
        )
      case FollowerEvent.Immutable(_) =>
        immutableCount
          .updateAndGet(_ + 1)
          .flatMap(n => metrics.set(immutableBlocks, n.toDouble))
      case FollowerEvent.LedgerEpoch(_, utxo, accounts, pools, _, _, _, _) =>
        metrics.set(ledgerUtxo, utxo.toDouble) *>
          metrics.set(ledgerAccounts, accounts.toDouble) *>
          metrics.set(ledgerPools, pools.toDouble)
      case FollowerEvent.Reconnecting(_, _) => metrics.inc(peerReconnects)
      // a block is counted once, at its first attempt; its retries have a counter of their own
      case FollowerEvent.NoVerdict(_, _, attempt, _) =>
        metrics.inc(blockNoVerdict).whenA(attempt == 1)
      case FollowerEvent.NoVerdictRetried(_, _) => metrics.inc(blockNoVerdictRetries)
      case FollowerEvent.Connected(_) | FollowerEvent.EpochEntered(_, _) |
          FollowerEvent.EraEntered(_, _, _, _) | FollowerEvent.EpochValidated(_, _, _, _, _) |
          FollowerEvent.ByronEpochValidated(_, _, _, _, _) |
          FollowerEvent.AddedToCurrentChain(_, _) | FollowerEvent.SwitchedToAFork(_, _, _, _) =>
        Sync[F].unit

  val forge: ForgeEvents[F] = new ForgeEvents[F]:
    /** The KES gauges of the reference's `Forge.StateInfo` (cardano-node 11.1.3
      * `Tracers/KESInfo.hs` 110-120) and of its `TraceForgeStateUpdateError`, which writes the slot
      * (`Forge.StateUpdateError`), the key's window and zero for the current and remaining periods
      * (`Tracers/Consensus.hs` 1487-1504).
      */
    private def kes(info: KesInfo, current: BigInt, remaining: BigInt): F[Unit] =
      metrics.set(opCertStartKesPeriod, number(info.start)) *>
        metrics.set(opCertExpiryKesPeriod, number(info.end)) *>
        metrics.set(currentKesPeriod, number(current)) *>
        metrics.set(remainingKesPeriods, number(remaining))

    /** The time from a slot's leadership check to its forged block, both as the forger timed them.
      */
    override def emitAt(at: Instant, event: ForgeEvent): F[Unit] =
      (event match
        case ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(slot)) =>
          leadershipCheck.set(Some(slot -> at))
        case ForgeEvent.Loop(ForgeTrace.ForgedBlock(slot, _, _, _, _)) =>
          leadershipCheck.get.flatMap(_.filter(_._1 == slot).traverse_ { (_, began) =>
            metrics.observe(forgeBlockSeconds, Duration.between(began, at).toNanos / 1e9)
          })
        case _ => Sync[F].unit
      ) *> emit(event)

    def emit(event: ForgeEvent): F[Unit] = event match
      // `forging_enabled` of the reference's `BlockForgingUpdate` (cardano-node 11.1.3
      // `Tracers/Startup.hs` 301-307)
      case ForgeEvent.BlockForgingUpdate(state) =>
        val enabled: Double = if state == BlockForgingState.EnabledBlockForging then 1.0 else 0.0
        metrics.set(forgingEnabled, enabled)
      case ForgeEvent.Started(_, _, _, _, counter, _) =>
        metrics.set(opCertCounter, number(counter))
      case ForgeEvent.KesReloaded(counter, _, _, _) =>
        metrics.set(opCertCounter, number(counter)) *> metrics.inc(kesReloads, ReloadLabel.Reloaded)
      case ForgeEvent.KesReloadRefused(_)    => metrics.inc(kesReloads, ReloadLabel.Refused)
      case ForgeEvent.KesPersistFailed(_, _) => metrics.inc(kesPersistFailures)
      case ForgeEvent.StateInfo(info)        => kes(info, info.period, info.remaining)
      case ForgeEvent.Loop(ForgeTrace.ForgeStateUpdateError(slot, error)) =>
        metrics.set(forgeStateUpdateError, number(slot)) *> kes(error.info, 0, 0)
      case ForgeEvent.Loop(ForgeTrace.ForgedBlock(slot, _, _, _, _)) =>
        metrics.set(forgedSlotLast, number(slot))
      case ForgeEvent.Adopted(_, latency) =>
        latency.traverse_(ms => metrics.observe(forgeAdoptionSeconds, ms / 1000.0))
      case ForgeEvent.Loop(_) | ForgeEvent.Clock(_) | ForgeEvent.Leios(_) |
          ForgeEvent.Forged(_, _, _, _, _, _, _, _, _, _, _, _) | ForgeEvent.KesEvolved(_, _) |
          ForgeEvent.Lost(_, _, _) | ForgeEvent.NotKept(_, _, _) | ForgeEvent.Failed(_, _) |
          ForgeEvent.Defect(_, _, _) | ForgeEvent.EpochSummary(_, _) |
          ForgeEvent.KeyFileGroupAccess(_, _) | ForgeEvent.Scheduled(_, _, _, _) |
          ForgeEvent.Discarded(_, _, _) | ForgeEvent.KesFileAbsent(_, _) |
          ForgeEvent.KesWrittenByRename(_) | ForgeEvent.KesKeyAhead(_, _) |
          ForgeEvent.LedSlotPassed(_) =>
        // counted from the forger's own statistics at every scrape ([[Collectors.forging]])
        Sync[F].unit

  val mempool: MempoolEvents[F] = new MempoolEvents[F]:
    def emit(event: MempoolEvent): F[Unit] = event match
      case MempoolEvent.Added(_, size, _, _, _) =>
        metrics.inc(txsProcessed) *> metrics.observe(mempoolTxBytes, size.toDouble)
      case MempoolEvent.Rejected(_, reason, _, _, _) =>
        metrics.inc(mempoolRejected, RejectionLabel.of(reason)) *> (reason match
          // `txsMempoolTimeoutSoft` counts the rejections traced as `MempoolRejectedByTimeoutSoft`
          // (cardano-node 11.1.3 `Tracers/Consensus.hs` 1055-1067, 1141-1148), and
          // `txsMempoolTimeoutHard` the connections an `ExnMempoolTimeout` ended (ouroboros-network
          // c45735a5 `framework/tracing/Network/Mux/Tracing.hs` 345-360, 451-460)
          case Rejection.TooSlow(_, _, _) => metrics.inc(txsMempoolTimeoutSoft)
          case Rejection.TimedOut(_)      => metrics.inc(txsMempoolTimeoutHard)
          case Rejection.Malformed(_) | Rejection.AlreadyHeld(_) | Rejection.Ledger(_) |
              Rejection.Full(_, _) | Rejection.WrongEra(_, _) | Rejection.NoLedger(_) |
              Rejection.InputDefect(_) | Rejection.RulesDefect(_) |
              Rejection.DijkstraRefused(_, _) | Rejection.DijkstraUnjudged(_, _) |
              Rejection.ConwayRefused(_, _) | Rejection.ConwayUnjudged(_, _) |
              Rejection.EarlierRefused(_, _) | Rejection.EarlierUnjudged(_, _) =>
            Sync[F].unit)
      case MempoolEvent.Waiting(_, _, _)        => Sync[F].unit
      case MempoolEvent.WaitingForTime(_, _, _) => Sync[F].unit
      case MempoolEvent.Dropped(_, _, _)        => metrics.inc(mempoolDropped)
      case MempoolEvent.Adopted(_)              => metrics.inc(mempoolAdopted)
      case MempoolEvent.Removed(_)              => metrics.inc(mempoolRemoved)
      case MempoolEvent.Synced(_, _, _)         => Sync[F].unit
      case MempoolEvent.Invalidated(_, _, _)    => Sync[F].unit
      case _: MempoolEvent.GetSnapshotFor       => Sync[F].unit

  /** The phase of the start, as the one-hot gauge [[nodePhase]]: the storage events move it from
    * restoring to replaying, the node itself says when it is following.
    */
  def phase(current: PhaseLabel): F[Unit] =
    PhaseLabel.values.toList.traverse_(p =>
      metrics.set(nodePhase, p, if p == current then 1.0 else 0.0)
    )

  private def replayReached(at: Option[BlockRef], count: Long, millis: Long): F[Unit] =
    metrics.set(replayedBlocks, count.toDouble) *>
      metrics.set(replaySeconds, millis / 1000.0) *>
      at.traverse_(b =>
        metrics.set(replayBlock, number(b.blockNo)) *> metrics.set(replaySlot, number(b.slot))
      )

  val storage: StorageEvents[F] = new StorageEvents[F]:
    def emit(event: StorageEvent): F[Unit] = event match
      case StorageEvent.FormatMigrated(m) => metrics.inc(snapshotsMigrated, (), m.count.toDouble)
      case StorageEvent.ImmutableOpened(r) =>
        immutableCount.set(r.blocks) *> metrics.set(immutableBlocks, r.blocks.toDouble)
      case StorageEvent.SnapshotSkipped(_, _) =>
        metrics.inc(snapshotProblems, SnapshotProblemLabel.Skipped)
      case StorageEvent.SnapshotRestored(_, _) => metrics.inc(snapshotsRestored)
      case StorageEvent.SnapshotUnbound(_, _) =>
        metrics.inc(snapshotProblems, SnapshotProblemLabel.Unbound)
      case StorageEvent.SnapshotStarted(_) => Sync[F].unit
      case StorageEvent.SnapshotWritten(_, _, bytes, millis) =>
        metrics.inc(snapshotsWritten) *>
          metrics.set(snapshotWriteSeconds, millis / 1000.0) *>
          metrics.set(snapshotBytes, bytes.toDouble)
      case StorageEvent.SnapshotFailed(_) =>
        metrics.inc(snapshotProblems, SnapshotProblemLabel.Failed)
      case StorageEvent.SnapshotRefused(_, _, _) =>
        metrics.inc(snapshotProblems, SnapshotProblemLabel.Refused)
      case StorageEvent.ReplayStarted(_, target) =>
        phase(PhaseLabel.Replaying) *> target.traverse_(t =>
          metrics.set(replayTargetBlock, number(t.blockNo)) *>
            metrics.set(replayTargetSlot, number(t.slot))
        )
      case StorageEvent.ReplayProgress(at, replayed, millis) =>
        replayReached(Some(at), replayed, millis)
      case StorageEvent.ReplayFinished(at, replayed, millis) =>
        replayReached(at, replayed, millis)
      case StorageEvent.NetworkRecorded(_, _, _) | StorageEvent.VolatileOpened(_) |
          StorageEvent.ReceivedOpened(_) | StorageEvent.ReceivedTruncated(_) |
          StorageEvent.ReceivedInvalidFileNames(_) | StorageEvent.ReceivedBlockAlreadyHere(_) |
          StorageEvent.ReceivedReadmittedForgottenBlock(_) | StorageEvent.ScheduledGC(_, _) |
          StorageEvent.PerformedGC(_) | StorageEvent.ImmutableIncomplete(_) |
          StorageEvent.VolatileResumed(_, _, _) | StorageEvent.ShutdownSnapshot(_, _) |
          StorageEvent.SnapshotDeleted(_) | StorageEvent.SnapshotNotDeleted(_, _) |
          StorageEvent.CheckpointNotDeleted(_, _) =>
        Sync[F].unit

  val connection: ConnectionEvents[F] = new ConnectionEvents[F]:
    def emit(event: ConnectionEvent): F[Unit] =
      def count(label: ConnectionEventLabel) = metrics.inc(connectionEvents, label)
      event match
        case ConnectionEvent.Opened(_, _)     => count(ConnectionEventLabel.Opened)
        case ConnectionEvent.Changed(_, _, _) => count(ConnectionEventLabel.Changed)
        case ConnectionEvent.Refused(_)       => count(ConnectionEventLabel.Refused)
        case ConnectionEvent.Closed(_, _, _)  => count(ConnectionEventLabel.Closed)
        case ConnectionEvent.Pruned(_, _, _)  => count(ConnectionEventLabel.Pruned)
        case ConnectionEvent.AcceptRateLimited(_, _) | ConnectionEvent.AcceptHardLimit(_) |
            ConnectionEvent.AcceptResumed(_) =>
          Sync[F].unit

  val inbound: InboundEvents[F] = new InboundEvents[F]:
    def emit(remote: String, event: InboundEvent): F[Unit] = metrics.inc(
      inboundEvents,
      event match
        case InboundEvent.Accepted       => InboundEventLabel.Accepted
        case InboundEvent.Duplex         => InboundEventLabel.Duplex
        case InboundEvent.Unidirectional => InboundEventLabel.Unidirectional
        case InboundEvent.Closed(_)      => InboundEventLabel.Closed
        case InboundEvent.Refused(_)     => InboundEventLabel.Refused
    )

  /** What the peer governor tells: its decisions as counts, its counters as the gauges of the
    * reference, the outbound connections state.
    */
  def peerSelection(out: Output[PeerNetwork.Addr]): F[Unit] = out match
    case Output.EstablishmentFailed(_, _) => Sync[F].unit
    case Output.LocalRoots(_)             => Sync[F].unit
    case Output.Counted(c) =>
      peerSelectionGauges.traverse_((gauge, of) => metrics.set(gauge, of(c).toDouble)) *>
        c.byOrigin.toList.traverse_((origin, n) => metrics.set(peerOrigins, origin, n.toDouble))
    case Output.LedgerPeers(trace) =>
      trace match
        case LedgerPeersTrace.Refreshed(_, ordinary, big, _) =>
          metrics.set(ledgerPeerPools, LedgerMapLabel.Ordinary, ordinary.toDouble) *>
            metrics.set(ledgerPeerPools, LedgerMapLabel.Big, big.toDouble)
        case _ => Sync[F].unit
    case Output.Connections(state) =>
      val trusted = state == OutboundConnectionsState.TrustedStateWithExternalPeers
      metrics.set(outboundTrusted, flag(trusted))
    case Output.Churned(trace) =>
      trace match
        case Churn.Trace.Mode(_) => metrics.inc(churnRounds)
        case Churn.Trace.Action(step, took, _) =>
          metrics.inc(churnSteps, (step, ChurnResultLabel.Reached)) *>
            metrics.set(churnDuration(step), took.toNanos / 1e9)
        case Churn.Trace.Timeout(step, _, _) =>
          metrics.inc(churnSteps, (step, ChurnResultLabel.TimedOut))
        case Churn.Trace.Wait(delay) => metrics.set(churnWaitSeconds, delay.toMillis / 1000.0)
    case Output.Traced(trace) =>
      def count(label: PeerTransitionLabel, by: Int = 1): F[Unit] =
        metrics.inc(peerTransitions, label, by.toDouble).whenA(by > 0)
      trace match
        case Trace.TargetsChanged(t) =>
          metrics.set(peerTargets, TargetLabel.Root, t.root.toDouble) *>
            metrics.set(peerTargets, TargetLabel.Known, t.known.toDouble) *>
            metrics.set(peerTargets, TargetLabel.Established, t.established.toDouble) *>
            metrics.set(peerTargets, TargetLabel.Active, t.active.toDouble) *>
            metrics.set(peerTargets, TargetLabel.KnownBigLedger, t.knownBig.toDouble) *>
            metrics.set(peerTargets, TargetLabel.EstablishedBigLedger, t.establishedBig.toDouble) *>
            metrics.set(peerTargets, TargetLabel.ActiveBigLedger, t.activeBig.toDouble)
        case Trace.PromoteDone(Temperature.Warm, _, _, _) => count(PeerTransitionLabel.PromotedWarm)
        case Trace.PromoteDone(_, _, _, _)                => count(PeerTransitionLabel.PromotedHot)
        case Trace.DemoteDone(Temperature.Hot, _, _)      => count(PeerTransitionLabel.DemotedHot)
        case Trace.DemoteDone(_, _, _)                    => count(PeerTransitionLabel.DemotedCold)
        case Trace.PromoteFailed(_, _, _, retryIn, _) =>
          count(PeerTransitionLabel.PromoteFailed) *>
            retryIn.traverse_(d => metrics.observe(peerBackoffSeconds, d.toMillis / 1000.0))
        case Trace.DemoteFailed(_, _, _) => count(PeerTransitionLabel.DemoteFailed)
        // The ordinary job/monitor outcome counts the transition; this retains its typed cause.
        case Trace.PeerActionFailed(_, _, _) => Sync[F].unit
        case Trace.DemoteAsynchronous(_, _, failure, _, _, _) =>
          count(
            if failure.isDefined then PeerTransitionLabel.Lost else PeerTransitionLabel.DemotedHot
          )
        case Trace.ForgetCold(_, _, peers)      => count(PeerTransitionLabel.Forgotten, peers.size)
        case Trace.Forgotten(peers)             => count(PeerTransitionLabel.Forgotten, peers.size)
        case Trace.ForgetBigLedger(_, _, peers) => count(PeerTransitionLabel.Forgotten, peers.size)
        case Trace.JudgementChanged(j) =>
          metrics.set(peerSensitive, flag(j == LedgerStateJudgement.TooOld))
        case Trace.Demote(Temperature.Hot, picked, false, _, _, scores) =>
          demoted(HotDemotionGauges.hot, picked, scores)
        case Trace.DemoteBigLedger(Temperature.Hot, picked, _, _, scores) =>
          demoted(HotDemotionGauges.bigLedger, picked, scores)
        case _ => Sync[F].unit

  /** The gauges of a hot demotion decision, under a build whose network sets them: the decisions of
    * `TraceDemoteHotPeers` (not the local roots', which have no scores) and of
    * `TraceDemoteHotBigLedgerPeers`.
    */
  private def demoted(
      family: HotDemotionGauges.Family,
      picked: List[PeerNetwork.Addr],
      scores: Map[PeerNetwork.Addr, Option[Long]]
  ): F[Unit] = demotions match
    case HotDemotionGauges.Rule.Unexported => Sync[F].unit
    case HotDemotionGauges.Rule.Exported =>
      family.values(picked.toSet, scores).traverse_((gauge, n) => metrics.set(gauge, n.toDouble))

  /** A step of the Genesis State Machine: which state it is in now. */
  def gsm(phase: Gsm.Phase): F[Unit] =
    GsmStateLabel.values.toList.traverse_(label =>
      metrics.set(gsmState, label, if label.ordinal == phase.ordinal then 1.0 else 0.0)
    )

  def fetchMode(mode: FetchMode): F[Unit] =
    FetchModeLabel.values.toList.traverse_(label =>
      metrics.set(fetchModeGauge, label, if label.ordinal == mode.ordinal then 1.0 else 0.0)
    )

  /** What a peer session measured of its peer. */
  def peer(observation: Peer.Observation): F[Unit] = observation match
    case Peer.Observation.Round(_, received, millis) =>
      metrics.inc(chainSyncRounds) *>
        metrics.inc(chainSyncHeaders, (), received.toDouble) *>
        metrics.observe(chainSyncRoundSeconds, millis / 1000.0)
    case Peer.Observation.HeaderReceived => metrics.inc(chainSyncHeaders)
    case Peer.Observation.Fetched(millis) =>
      metrics.observe(blockFetchSeconds, millis / 1000.0)
    case Peer.Observation.Announced(_) | Peer.Observation.Intersected(_) => Sync[F].unit
    case Peer.Observation.HeadersArrived(_, _) | Peer.Observation.BlocksArrived(_, _) |
        Peer.Observation.HeaderDownloaded(_, _, _) | Peer.Observation.FetchRequested(_, _, _, _) |
        Peer.Observation.BlockDownloaded(_, _, _) =>
      Sync[F].unit

  /** The stall watchdog's report ([[xyz.kd5ujc.scarab.node.StallWatchdog]]). */
  def stall(change: StallWatchdog.Change): F[Unit] = change match
    case StallWatchdog.Change.Began(_, _, _) =>
      metrics.inc(followerStalls) *> metrics.set(followerStalled, 1.0)
    case StallWatchdog.Change.Ended            => metrics.set(followerStalled, 0.0)
    case StallWatchdog.Change.ExitDue(_, _, _) => Sync[F].unit

  /** What a batch of headers added to the header-first counts (the sessions count from zero each,
    * so the totals are the sums of the additions).
    */
  def headers(added: HeaderGate.Counts): F[Unit] =
    metrics.inc(headersValidated, (), added.validated.toDouble) *>
      metrics.inc(headersUnchecked, (), added.unchecked.toDouble) *>
      metrics.inc(headersWaited, (), added.waited.toDouble)

  /** One header's signatures were checked ahead of the rules in `took`
    * ([[xyz.kd5ujc.scarab.node.VerificationCache.warmHeaders]]), or the rules took `took` over a
    * header that came alone ([[xyz.kd5ujc.scarab.node.HeaderCheck.Ahead]]); `work` is what the
    * check did.
    */
  def headerVerified(work: HeaderWork, took: FiniteDuration): F[Unit] =
    metrics.observe(headerVerifySeconds, HeaderWorkLabel.of(work), took.toNanos / 1e9)

  /** BlockFetch delivered a block at `arrived` whose slot began at `slotBegan`: the delay between
    * them, unless the block belongs to a catch-up ([[MeteredRules.CatchUp]]).
    */
  def blockDelivered(slotBegan: Instant, arrived: Instant): F[Unit] =
    val delay = Duration.between(slotBegan, arrived)
    metrics
      .observe(blockFetchDelay, delay.toNanos / 1e9)
      .whenA(!delay.isNegative && delay.compareTo(MeteredRules.CatchUp) <= 0)

  /** The block `hash` reached validation now ([[MeteredRules]]). */
  def blockBegan(hash: Bytes): F[Unit] =
    Sync[F].monotonic.flatMap(now => processing.update(_.began(hash, now)))

object EventMetrics:
  /** When the blocks being validated reached validation, on the monotonic clock, until their commit
    * takes them. A block that is never committed (refused, or of a candidate not adopted) leaves
    * its entry behind, so the oldest go once more than [[Processing.Limit]] were entered since. A
    * block validated again starts again.
    */
  private[metrics] final case class Processing(
      times: Map[Bytes, FiniteDuration],
      order: Queue[(Bytes, FiniteDuration)]
  ):
    def began(hash: Bytes, at: FiniteDuration): Processing =
      val added = Processing(times.updated(hash, at), order.enqueue(hash -> at))
      if added.order.sizeIs <= Processing.Limit then added
      else
        val ((oldest, entered), rest) = added.order.dequeue
        // an entry that was taken, or entered again since, is not this place's to remove
        Processing(
          if added.times.get(oldest).contains(entered) then added.times - oldest else added.times,
          rest
        )

    def committed(hash: Bytes): (Processing, Option[FiniteDuration]) =
      (copy(times = times - hash), times.get(hash))

  private[metrics] object Processing:
    val Limit = 4096
    val empty: Processing = Processing(Map.empty, Queue.empty)

  /** @param demotions
    *   Whether the build's network sets the gauges of a hot demotion
    *   ([[HotDemotionGauges.Rule.of]]).
    */
  def create[F[_]: Sync](demotions: HotDemotionGauges.Rule)(using Metrics[F]): F[EventMetrics[F]] =
    (
      Ref.of[F, Long](0L),
      Ref.of[F, Option[(BigInt, Instant)]](None),
      Ref.of[F, Processing](Processing.empty)
    ).mapN(new EventMetrics(_, _, _, demotions))
      .flatTap(_.phase(PhaseLabel.Restoring))
