// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

/** Where the lines of a kind go in the reference's machine format (`--log-* cardano`, #1742; ADR
  * 0014's amendment of 2026-12-10): the namespace its line carries as `ns`, and the `kind` its
  * `data` starts with.
  *
  * A kind is [[ReferenceName.Mirrored]] only when its line is the reference's trace of that name:
  * the reference's severity, and every field the reference's `forMachine` writes, with the same
  * name and meaning (fields of Scarab's own may follow). Every other kind is [[ReferenceName.Own]]
  * and is written under `Scarab.<Area>.<Kind>`, so a tool that reads the reference's namespaces
  * never takes one of Scarab's lines for a reference trace. A kind moves from `Own` to `Mirrored`
  * when its line is aligned with the reference's (#1742's checklist).
  */
enum ReferenceName:
  /** The reference's trace: `namespace` (`Forge.Loop.StartLeadershipCheck`) and the `kind` of its
    * `data` (`TraceStartLeadershipCheck`).
    */
  case Mirrored(namespace: String, kind: String)

  /** Scarab's own line, or one not aligned with the reference's yet. */
  case Own

object ReferenceName:
  /** The reference's name of `kind` 's lines, every kind named (TYP-6), so that a new kind does not
    * compile until it is placed.
    */
  def of(kind: EventKind): ReferenceName = kind match
    // The forging loop, cardano-node's `Forge.Loop` tracer: `TraceForgeEvent`'s cases, each
    // under its constructor's name without `Trace`, with `kind` the constructor's name
    // (ouroboros-consensus d6856cd1 `tracing/Ouroboros/Consensus/Tracing/Consensus.hs` 1501-1675,
    // severities 1928-1952).
    case EventKind.StartLeadershipCheck | EventKind.SlotIsImmutable | EventKind.BlockFromFuture |
        EventKind.BlockContext | EventKind.LedgerState | EventKind.NoLedgerView |
        EventKind.LedgerView | EventKind.ForgeStateUpdateError | EventKind.NodeCannotForge |
        EventKind.NodeNotLeader | EventKind.NodeIsLeader | EventKind.ForgeTickedLedgerState |
        EventKind.ForgingMempoolSnapshot | EventKind.ForgedBlock | EventKind.DidntAdoptBlock |
        EventKind.AdoptedBlock =>
      forgeLoop(kind)
    // A block's way through the node ([[DiffusionLines]]): the tracers of ChainSync, BlockFetch and
    // the ChainDB, whose `kind` s are not all the namespace's last part (ouroboros-consensus
    // d6856cd1 `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs` 735-785).
    case EventKind.ResourceStats => Mirrored("Resources", "ResourceStats")
    case EventKind.AddedToCurrentChain =>
      Mirrored("ChainDB.AddBlockEvent.AddedToCurrentChain", "AddedToCurrentChain")
    case EventKind.SwitchedToAFork =>
      Mirrored("ChainDB.AddBlockEvent.SwitchedToAFork", "TraceAddBlockEvent.SwitchedToAFork")
    // ouroboros-consensus ee9649b0 `tracing/Ouroboros/Consensus/Tracing/ChainDB.hs:1587-1615`
    case EventKind.AppliedBlockTotals =>
      Mirrored(
        "ChainDB.AddBlockEvent.AddBlockValidation.AppliedBlockTotals",
        "AppliedBlockTotals"
      )
    case EventKind.DownloadedHeader =>
      Mirrored("ChainSync.Client.DownloadedHeader", "DownloadedHeader")
    case EventKind.SendFetchRequest =>
      Mirrored("BlockFetch.Client.SendFetchRequest", "SendFetchRequest")
    case EventKind.CompletedBlockFetch =>
      Mirrored("BlockFetch.Client.CompletedBlockFetch", "CompletedBlockFetch")
    case EventKind.ServerHeaderUpdate =>
      Mirrored("ChainSync.ServerHeader.Update", "ChainSyncServer.Update")
    case EventKind.SendBlock => Mirrored("BlockFetch.Server.SendBlock", "BlockFetchServer")
    // `ShutdownTrace`, under cardano-node's `Shutdown` tracer (cardano-node 11.1.3,
    // `Cardano/Node/Tracing/Tracers/Shutdown.hs` 36-41 and 53-62)
    case EventKind.ShutdownArmedAt    => Mirrored("Shutdown.ArmedAt", "ShutdownArmedAt")
    case EventKind.RequestingShutdown => Mirrored("Shutdown.Requesting", "RequestingShutdown")
    case EventKind.TookSnapshot =>
      Mirrored("ChainDB.LedgerEvent.Snapshot.TookSnapshot", "TookSnapshot")
    case EventKind.LedgerMetrics => Mirrored("LedgerMetrics", "LedgerMetrics")
    // the node-wide mux counters (ouroboros-network f4bf3dd0 `tracing/Network/Mux/Tracing.hs`
    // 735-736, under cardano-node 11.2.4's `Net.Mux.Counters` tracer)
    case EventKind.MuxCountersRemote =>
      Mirrored("Net.Mux.Counters.Remote", "Mux.TraceRemoteCounters")
    case EventKind.MuxCountersLocal => Mirrored("Net.Mux.Counters.Local", "Mux.TraceLocalCounters")
    // The mempool ([[MempoolLines]]) and the inbound side of transaction submission.
    case EventKind.AddedTx    => Mirrored("Mempool.AddedTx", "TraceMempoolAddedTx")
    case EventKind.RejectedTx => Mirrored("Mempool.RejectedTx", "TraceMempoolRejectedTx")
    case EventKind.RemoveTxs  => Mirrored("Mempool.RemoveTxs", "TraceMempoolRemoveTxs")
    case EventKind.TxSubmissionCollected =>
      Mirrored("TxSubmission.TxInbound.Collected", "TraceTxSubmissionCollected")
    case EventKind.TxSubmissionProcessed =>
      Mirrored("TxSubmission.TxInbound.Processed", "TraceTxSubmissionProcessed")
    // The LeiosFetch clients ([[LeiosFetchLines]]).
    case EventKind.LeiosBlockArrived =>
      Mirrored("LeiosFetch.Client.BlockArrived", "BlockArrived")
    case EventKind.LeiosBlockTxSources =>
      Mirrored("LeiosFetch.Client.BlockTxSources", "BlockTxSources")
    case EventKind.LeiosTxsArrived =>
      Mirrored("LeiosFetch.Client.TxsArrived", "TxsArrived")
    case EventKind.LeiosBlockAcquired =>
      Mirrored("LeiosFetch.Client.BlockAcquired", "BlockAcquired")
    case EventKind.LeiosBlockTxsAcquired =>
      Mirrored("LeiosFetch.Client.BlockTxsAcquired", "BlockTxsAcquired")
    case EventKind.LeiosClosureSummary =>
      Mirrored("LeiosFetch.Client.ClosureSummary", "ClosureSummary")
    case EventKind.LeiosHedgeOpened =>
      Mirrored("LeiosFetch.Client.HedgeOpened", "HedgeOpened")
    case EventKind.LeiosPenaltyCharged =>
      Mirrored("LeiosFetch.Client.PenaltyCharged", "PenaltyCharged")
    case EventKind.Started | EventKind.Blst | EventKind.PlutusCrypto | EventKind.PlutusVm |
        EventKind.PraosSyncUntrusted | EventKind.ReferenceBuild | EventKind.UnstableReferenceBuild |
        EventKind.JitWorkaroundMissing | EventKind.OfficialConfiguration |
        EventKind.ConfigKeysIgnored | EventKind.Listening |
        EventKind.CreateSystemdSocketForSnocketPath | EventKind.CreatedLocalSocket |
        EventKind.ConfiguringLocalSocket | EventKind.InsecureLocalSocketPermissions |
        EventKind.InsecureLocalSocketDirectory | EventKind.ConfiguredLocalSocket |
        EventKind.ListeningLocalSocket | EventKind.LocalSocketUp | EventKind.RunLocalServer |
        EventKind.DiffusionErrored | EventKind.Memory | EventKind.CpuStarvation |
        EventKind.LogLinesDropped | EventKind.StateDump | EventKind.StateDumpRefused |
        EventKind.StateDumpNotWritten | EventKind.PlutusCaseNotWritten |
        EventKind.VerificationCache | EventKind.Error | EventKind.SocketConfigError |
        EventKind.NetworkConfigUpdateInfo | EventKind.NetworkConfigUpdateWarning | EventKind.Fatal |
        EventKind.Finished | EventKind.Connected | EventKind.Extended | EventKind.RolledBack |
        EventKind.Epoch | EventKind.EraTransition | EventKind.EpochValidated |
        EventKind.Reconnecting | EventKind.BlockNoVerdict | EventKind.BlockNoVerdictRetry |
        EventKind.Stalled | EventKind.StallState | EventKind.StallDump | EventKind.StallExit |
        EventKind.HeadersChecked | EventKind.ChainSyncRounds | EventKind.SlowFetch |
        EventKind.LeiosNotifyAnnouncement | EventKind.LeiosNotifyOffer |
        EventKind.LeiosVoteAcquired | EventKind.LeiosCertified | EventKind.TraceGDDEvent |
        EventKind.BecomingObjector | EventKind.BlockedOnJump | EventKind.InitializedAsDynamo |
        EventKind.NoLongerDynamo | EventKind.NoLongerObjector | EventKind.SentJumpInstruction |
        EventKind.RotatedDynamo | EventKind.PeerStarvedUs | EventKind.LedgerEpoch |
        EventKind.Connection | EventKind.Inbound | EventKind.ServerStarted |
        EventKind.AcceptConnection | EventKind.AcceptError | EventKind.ServerStopped |
        EventKind.ServerError | EventKind.RemoteAcceptError | EventKind.RemoteServerStopped |
        EventKind.RemoteServerError | EventKind.PeerSelectionTargets |
        EventKind.PeerSelectionRoots | EventKind.PeerSelectionPromote |
        EventKind.PeerSelectionDemote | EventKind.PeerSelectionSource |
        EventKind.PeerSelectionForget | EventKind.PeerSelectionSensitive |
        EventKind.PeerSelectionCounters | EventKind.PeerSelectionChurn | EventKind.LedgerPeers |
        EventKind.LocalRoots | EventKind.OutboundConnections | EventKind.GsmTransition |
        EventKind.FetchModeChanged | EventKind.MempoolAdded | EventKind.MempoolRejected |
        EventKind.MempoolWaiting | EventKind.MempoolDropped | EventKind.MempoolAdopted |
        EventKind.MempoolRemoved | EventKind.MempoolSynced | EventKind.ForgeStarted |
        EventKind.BlockForgingUpdate | EventKind.ForgedInvalidBlock |
        EventKind.StartTimeInTheFuture | EventKind.CurrentSlotUnknown |
        EventKind.SystemClockMovedBack | EventKind.StateInfo | EventKind.Forged |
        EventKind.DebugStateInOlderLayout | EventKind.Adopted | EventKind.Lost | EventKind.NotKept |
        EventKind.AdoptionPending | EventKind.KesEvolved | EventKind.KesReloaded |
        EventKind.KesReloadRefused | EventKind.KesPersistFailed | EventKind.KesFileAbsent |
        EventKind.KesWrittenByRename | EventKind.KesKeyAhead | EventKind.KeyFileGroupAccess |
        EventKind.ForgeFailed | EventKind.ForgeDefect | EventKind.ForgeEpoch |
        EventKind.LeaderSchedule | EventKind.ForgeDiscarded | EventKind.FormatMigrated |
        EventKind.ImmutableOpened | EventKind.VolatileOpened | EventKind.ReceivedOpened |
        EventKind.ReceivedTruncated | EventKind.ReceivedInvalidFileNames |
        EventKind.ReceivedBlockAlreadyHere | EventKind.ScheduledGC | EventKind.PerformedGC |
        EventKind.ImmutableIncomplete | EventKind.ChainSelStarvationEvent |
        EventKind.ReceivedBlockDiscarded | EventKind.VolatileResumed | EventKind.NetworkRecorded |
        EventKind.SnapshotSkipped | EventKind.SnapshotDeleted | EventKind.SnapshotNotDeleted |
        EventKind.CheckpointNotDeleted | EventKind.SnapshotRestored | EventKind.SnapshotUnbound |
        EventKind.SnapshotWritten | EventKind.SnapshotFailed | EventKind.SnapshotRefused |
        EventKind.ReplayStarted | EventKind.ReplayProgress | EventKind.ReplayFinished |
        EventKind.ShutdownSnapshot | EventKind.LeiosKernelMsg | EventKind.LeiosVoteScheduled |
        EventKind.LeiosEbValidated | EventKind.LeiosTxsPrevalidated |
        EventKind.LeiosPrevalidationSkipped | EventKind.LeiosVoted | EventKind.LeiosNotVoted |
        EventKind.LeiosWindowOpenAtStart | EventKind.StartSlotSkipped | EventKind.LeiosValidClaim |
        EventKind.ForgotLeiosCertBlocks | EventKind.ReadmittedForgottenBlock |
        EventKind.LeiosBlockForged | EventKind.LeiosBlockAnnounced | EventKind.LeiosBlockCertified |
        EventKind.LeiosCertifiedAndAnnounced | EventKind.Slf4j | EventKind.LeiosAdaptiveEb |
        EventKind.LeiosVoteArrivedTooLate | EventKind.LeiosAggregationFailed |
        EventKind.GetSnapshotFor | EventKind.ForgePrepared | EventKind.ForgePreparedPartial |
        EventKind.ForgeUnprepared | EventKind.ForgeNoLeiosCert | EventKind.LeiosEbValidating |
        EventKind.LeiosEbTxValidated | EventKind.LeiosClaimNotRecorded | EventKind.NoEndorserBlock |
        EventKind.EndorserBlockNotApplicable | EventKind.EndorserBlockCutShort =>
      Own

  private def forgeLoop(kind: EventKind): ReferenceName =
    Mirrored(s"Forge.Loop.$kind", s"Trace$kind")

  /** The `ns` of a line of `kind` in the reference's format. */
  def namespace(kind: EventKind): String = of(kind) match
    case Mirrored(namespace, _) => namespace
    case Own                    => s"Scarab.${kind.namespace}"
