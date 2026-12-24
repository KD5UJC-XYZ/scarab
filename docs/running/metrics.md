<!-- SPDX-License-Identifier: Apache-2.0 -->
# Metrics

Part of [Running the node and the devnet scenarios](../running.md).

## Metrics

The node exports its measurements in the Prometheus text format (version 0.0.4), for a Prometheus and Grafana stack
to watch a long sync or a pool (roadmap J3, [#47](https://github.com/KD5UJC-XYZ/scarab/issues/47); the logging
slice is J3a, #92).

**Where.** `GET /metrics` on the query server (`--query-port`, loopback only, `127.0.0.1:7071` by default), and,
with `--metrics-listen <host>:<port>`, on a listener of its own that serves `/metrics` and nothing else. The
query server also serves the whole ledger state at `/state`, so do not bind it beyond loopback; bind the metrics
listener instead. For a scraper in a sibling container (the monitoring stack) start the node with

```sh
follow ... --metrics-listen 0.0.0.0:12798
```

and scrape `http://<node container>:12798/metrics`. 12798 is the port the Haskell node's Prometheus
backend conventionally uses (`PrometheusSimple ... 12798`); the listener is off unless the flag is given. A
Prometheus job:

```yaml
scrape_configs:
  - job_name: scarab
    scrape_interval: 15s
    static_configs:
      - targets: ['scarab-node:12798']
```

The listener starts at the beginning of `follow`, before the database is opened, so a start that replays many
stored blocks is on the dashboard while it replays (the Haskell node starts its metrics and tracing before it opens
the ChainDB too). What a scrape reads from a part of the node that does not exist yet (the chain tip, the mempool,
the connection table, the forger) is absent from the output, not zero: `cardano_node_metrics_blockNum_int` and the
others appear when the replay is over. During the start read `scarab_node_phase{phase}` (one series is 1:
`Restoring`, `Replaying`, `Following`), the target `scarab_replay_target_block` / `scarab_replay_target_slot` (the
immutable tip, where the replay ends; absent when the store holds no block), the progress `scarab_replay_block` /
`scarab_replay_slot` (the last block reported, every progress interval) and `scarab_replay_blocks` /
`scarab_replay_seconds`. Progress is `scarab_replay_block / scarab_replay_target_block`. The Haskell node reports the
replay as ChainDB traces (`ChainDB.ReplayBlock.LedgerReplay`, with the slot replayed and the target) and has no
Prometheus metric for it, so these names are ours. `--query-port` still starts after the replay.

A scrape is cheap (it reads the chain tip, the mempool, the connection table and the JVM; about 150 series on a
follower) and may be as frequent as once a second. The `devnet.py` scenarios start the follower with
`--metrics-listen 127.0.0.1:12798` (inside the devnet's network namespace).

**Names.** The measurements the Haskell node also makes carry its names, in the form its new tracing writes with
`PrometheusSimple suffix`: `cardano_node_metrics_<name>_int` for an integer gauge, `_real` for a floating point
one, `_counter` for a counter. They were taken from a running cardano-node 11.1.3 (the reference image): started
as a relay and as a forging pool on the devnet with `"TraceOptions": {"": {"backends": ["Stdout MachineFormat",
"PrometheusSimple suffix 127.0.0.1 12798"]}}`, scraped at `:12798/metrics`. The names the table marks "scraped
from 11.1.3" were in that output; the ones marked "not scraped" are in the binary's metric table but the run had
no mempool traffic or lost slot battle to make them appear. The rest is ours: `scarab_*` for what is specific
to this node, `jvm_*` and `process_*` (the names of the Prometheus JVM client) in place of the Haskell node's
`RTS_*`, `rts_gc_*`, `Mem_*` and `Stat_*`, which describe the GHC runtime. Our counters end in `_total`, a
duration is in seconds, a size in bytes. Every metric has `# HELP` and `# TYPE` (the Haskell node writes no
`# HELP`); an info series is written as a gauge of value 1 (the 0.0.4 format has no `info` type).

A counter that restarts from zero is a restart of the process: use `rate()` and `increase()`. Counters with
labels appear on their first event (a label combination that never happened has no series); counters without
labels and histograms exist from the start at zero.

**How it is built** (`node/src/main/scala/xyz/kd5ujc/scarab/node/metrics/`). `Metrics[F]` is an algebra with
`inc`, `advance` (a counter whose total is known elsewhere; it only moves up), `set` and `observe`, given through
`using`; the interpreter keeps the registry in a `Ref` and `Exposition.render` writes a snapshot. A metric is a
`CounterDef[L]`, `GaugeDef[L]` or `HistogramDef[L]` with a label type `L` (`Unit`, an enum, a pair): the
`Catalogue` is the closed list, a metric or label name that the format does not allow does not compile, and a
label is a member of an enum (`Era`, `BlockRule`, ...), so the number of series is bounded by the type.
Every part of the node reports what it does as a value of a closed event type; `EventMetrics` is the one place
where those events become measurements, and `EventSink.alongside` runs it beside the JSON log (the log is
unchanged). What is read when asked for, not when it happens (the chain tip, the mempool, the connection table,
the forger's and scheduling statistics, the JVM), is read by `Collectors` at each scrape. `MeteredRules` wraps
the block rules to time them and to count a refusal by rule family.

Meanings and units worth knowing before building a dashboard:

- `scarab_validation_errors_total{rule}`: `rule` is the family of the rule that refused a block (`byron`,
  `structure`, `decode`, `envelope`, `ledger`, `tpraos`, `praos`: the `rule` field of the `error` event). A block
  from a peer that the rules refuse stops the node (an `error` event, exit status 1), so on a follower the series
  is non-zero only for the instant before it exits; it also counts a block this node forged and then refused
  itself, which does not stop it.
- `scarab_blocks_applied_total{era}` counts blocks applied to the chain since the start (the `extended` events,
  replay of stored blocks excluded); `scarab_block_apply_seconds` is the time of the block rules for each of
  them (buckets from 0.5 ms to 16.4 s, doubling), so the rate of applied blocks is
  `rate(scarab_blocks_applied_total[1m])` and the mean time to apply is
  `rate(scarab_block_apply_seconds_sum[5m]) / rate(scarab_block_apply_seconds_count[5m])`.
- A block's way in, in the order it is measured. `scarab_blockfetch_block_delay_seconds` is read when BlockFetch
  hands the block over, before it is checked (the session's block handler in `Peer.scala`), from the start of the
  block's slot; `scarab_block_arrival_delay_seconds` and `scarab_block_adoption_delay_seconds` are read by the
  measured block rules, when the block reaches them and when they return. The three leave out a block more than ten
  minutes after its slot, so a catch-up observes none. `scarab_block_process_seconds` runs from the block
  reaching the rules to the follower's `extended` event of its commit, after the block is written to the store and
  the new chain is published; it is not limited to the tip, and blocks committed together (a catch-up's batch)
  share the commit, so each of them but the last also waits for the rules of the later ones. A block the rules
  did not see since the start (a stored block replayed) has no observation.
- `scarab_header_verify_seconds{work}` has one observation per check of a header's signatures, and every peer
  that announces a header has it checked. `work="Verified"` is a check that began with no operational
  certificate verdict kept or being computed for the header and no other check of it under way, so it verified
  the signatures; `work="Reused"` one that found the verdict, or began while it was being computed or while
  another check of the header was under way, and waited for that check or found its verdict. Where it is observed: for each header of a ChainSync batch of several, around the verification ahead of
  the header rules (`VerificationCache.warmHeaders`); for a header that arrives alone or after a rollback in its
  batch, around the header rules (`HeaderGate`). The real work per block is
  `rate(scarab_header_verify_seconds_sum{work="Verified"}[5m]) / rate(scarab_blocks_applied_total[5m])`, and
  the checks per block that verified again `rate(scarab_header_verify_seconds_count{work="Verified"}[5m])`
  over the same rate. Of two peers' checks of a header that begin at the same instant, one is `Verified` and the
  other `Reused`, which waits for the first's verification. The rules of a batch verified ahead run untimed afterwards
  and find the verdicts. A header left to its block's validation (`scarab_headers_unchecked_total`) is verified
  inside `scarab_block_apply_seconds`, not here.
- `scarab_connections_opened{opener}` counts each node-to-node connection once, by the side that opened it
  (`Peer`: accepted; `Us`: dialled), from its negotiation until it starts to close; a connection the peer opened
  that this node also uses outbound is one connection of `Peer`. The by-use gauges
  (`cardano_node_metrics_connectionManager_inboundConns_int` and the others) keep the reference's meaning, in
  which a duplex connection counts in both directions.
- Sync progress: `cardano_node_metrics_slotNum_int / scarab_peer_tip_slot`, or in blocks
  `cardano_node_metrics_blockNum_int / scarab_peer_tip_block` (the tip the peer last announced).
- `scarab_era{era}` is 1 for the era of the tip and 0 for the other six.
- `scarab_immutable_blocks` is what the immutable store held at the start plus the blocks that became
  immutable since; `scarab_volatile_blocks` is at most `k`.
- `scarab_ledger_utxo_entries`, `_accounts` and `_pools` are as of the start of the last epoch (they change once
  per epoch, not per block) and are the `utxo`, `accounts` and `pools` of the `ledgerEpoch` log line.
- `scarab_snapshots_migrated_total` counts files rewritten from an older storage format when the database was
  opened; `scarab_snapshot_last_write_seconds` and `_bytes` describe the last snapshot written.
- `scarab_scheduling_*` and `scarab_cpu_*` are the whole-run measurements of `GET /scheduling` (roadmap D8): a
  timer that fires late means the node's threads were starved.
- `scarab_pq_shim_calls_total{operation}` and `scarab_pq_jvm_calls_total{operation}` count the same work under
  the same `operation` values, one family for each implementation (`--pq-crypto`), so a dashboard shows them side
  by side by `operation`; only the JVM has `vrf_output`, and only the library has the operations the JVM does not
  implement (`public_key`, `sign`, `kes_sign_at`, `kes_key_generate` and `vrf_setup`). The library times its own calls
  (`scarab_pq_shim_seconds_total`); the JVM's are counted only, since most are made by the block rules, which
  read no clock. The time of the same work under either is `scarab_header_verify_seconds` for a header's
  verifications and `scarab_forge_block_seconds` for a block producer's leadership check and signature.
- `scarab_txsubmission_served_bytes_total` counts the bytes of the transactions in every `MsgReplyTxs` this
  node has sent, as the transactions are held (each one's CBOR, without the reply's framing). The same figure
  per peer is in `GET /connections`: `sessions[].active.txBytesServed` for the running hot session (over the
  connection `sessions[].active.connection`) and `sessions[].lifetime.txBytesServed` over all of that peer's
  sessions; the counter is the sum of the latter. The network layer cardano-node 11.1.3 links has no
  metric for the transaction bytes it serves: the `txSubmission.*` counters of ouroboros-network
  `c45735a5` (`ouroboros-network/tracing/Ouroboros/Network/Tracing/TxSubmission.hs` 95-111) count what
  the receiving side requests and receives, so the name is ours.
- `cardano_node_metrics_peerSelection_churn<Action>_duration_real` are twelve gauges, one for each step of a churn
  round: the seconds the last step of that kind took to meet its targets, set as the reference sets them on
  `TraceChurnAction` (`ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs`
  385-388, ouroboros-network `c45735a5`), in seconds as precise as the clock. `<Action>` is the reference's
  `ChurnAction` constructor (`DecreasedActivePeers`, `IncreasedKnownBigLedgerPeers`, ...) written straight after
  `churn`, as that code builds the name; the reference's own metric documentation of them (`metricsDocFor`,
  649-656) shows a dot there and only the six decreases, but a running cardano-node 11.1.3 exports the names
  without it. A step that times out (`TraceChurnTimeout`) sets nothing, so a gauge is absent until its step first
  meets its targets and keeps that duration through later timeouts; `scarab_peer_selection_churn_steps_total{step,result}` counts both
  outcomes. The reference writes a `_real` series without a `# TYPE` line (trace-dispatcher keeps it as a label);
  ours are gauges, as `density_real` is.
- `cardano_node_metrics_peerSelection_churn_hot_*` and `cardano_node_metrics_peerSelection_churn_bigLedger_*` are
  nine gauges each, set under the 11.2 build from each hot demotion of peers that are not local roots and of big ledger
  peers, as 11.2.4 sets them on `TraceDemoteHotPeers` and `TraceDemoteHotBigLedgerPeers` (`asMetrics` 397-400 and
  `hotDemotionMetrics` 771-866 of `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs`,
  ouroboros-network `f4bf3dd0`): from the scores the pick ranked the peers by, a peer without one counting as 0.
  Every decision sets all nine, a statistic with no value as -1, and the per-mille values are rounded half to even,
  as the reference's `round`. They appear from the first decision. The names follow the reference backend's rule for
  an `IntM` (`_int`, the dots as underscores), as the mux gauges' scraped names do; no run has scraped these.
- `jvm_gc_collection_seconds_total` is the time the JVM reports for each collector (a counter, in seconds, as
  precise as the JVM's own millisecond count); `jvm_memory_bytes_max{area="nonheap"}` is -1 when the JVM sets no
  limit.

**Label values.** Each label is a member of a closed set, so a dashboard can list them: `era` is `Byron`,
`Shelley`, `Allegra`, `Mary`, `Alonzo`, `Babbage` or `Conway`; `rule` is `byron`, `structure`, `decode`, `envelope`,
`ledger`, `tpraos` or `praos`; `state` (of a connection) is one of the reference connection manager's states, `ReservedOutbound`,
`Unnegotiated`, `OutboundUni`, `OutboundDup`, `OutboundIdle`, `InboundIdle`, `Inbound`, `Duplex`, `Terminating`
or `Terminated` (`ConnectionManager/State.hs`, ouroboros-network `c45735a5`); `event` is, for `scarab_connection_events_total`, `Opened`, `Changed`, `Refused`, `Closed` or `Pruned`, and for
`scarab_inbound_events_total`, `Accepted`, `Duplex`, `Unidirectional`, `Closed` or `Refused`; `reason` is, for `scarab_mempool_rejected_total`, `Malformed`,
`AlreadyHeld`, `Ledger`, `Full`, `WrongEra`, `NoLedger`, `InputDefect`, `RulesDefect`, `TooSlow`, `TimedOut` or `NoVerdict` (no verdict on a Dijkstra transaction), and for `scarab_forge_skipped_total`, `SlotIsImmutable`,
`BlockFromFuture`, `NoLedgerView` or `Other`; `kind` (snapshots) is `Skipped`, `Failed` or `Refused`; `over_ms` is
`50` or `100`; `opener` is `Peer` or `Us`; `work` is `Verified` or `Reused`; `area` is `heap` or `nonheap`; `gc` is the name the JVM gives the collector (`G1 Young
Generation`, `G1 Old Generation`, `G1 Concurrent GC`); `version`, `scala_version` and `git_commit` of
`scarab_build_info` are the build's (`git_commit` is `unknown` when the build could not read `.git`). The series
of an enum label that never happened are absent, except `scarab_era` (written for every era after the first block),
`scarab_connections`, `scarab_connections_opened` and, on a node that forges, `scarab_forge_skipped_total`, which are written for every member.

**Differences in meaning from the Haskell node's metrics of the same name.**

- `cardano_node_metrics_density_real`: both are a number of blocks per slot over the volatile chain. Ours is
  the blocks of the volatile chain over the slots from its anchor (the immutable tip) to the tip; the Haskell
  node computes it over the fragment of its ChainDB (`fragmentChainDensity`, cardano-node
  `Cardano/Node/Tracing/Tracers/ChainDB.hs`; the formula is from the source as remembered, not read line by
  line in this work, and the two agree in magnitude on the devnet).
- `cardano_node_metrics_connectionManager_{inbound,outbound,duplex}Conns_int` count the connections of our
  connection manager as the reference's `connectionStateToCounters` does (`ConnectionManager/Core.hs:173-212`,
  ouroboros-network `c45735a5`): by what each connection is used for now, so one both sides use counts as inbound
  and as outbound, a reservation counts in neither, and one in time-wait counts only as terminating.
- The forger's series mean what the reference's do: the `Forge_*_counter` counters count the forging loop's
  traces of the same name (cardano-node 11.1.3 `Tracers/Consensus.hs` 1507-1538), and `blocksForged_int`,
  `nodeIsLeader_int`, `nodeCannotForge_int` and `slotsMissed_int` are the reference's `ForgingStats`
  (`Tracers/ForgingStats.hs`), written as it writes them, at the start of each slot, with its count of missed
  slots (at a slot the pool does not lead after a gap, the slot less the last slot led or not led, one more than
  the slots in the gap). The KES gauges are written after each update of the forge state (`Forge.StateInfo`,
  `Tracers/KESInfo.hs` 110-120), and a failed update writes the certificate's window and zero for the current
  and remaining periods; `scarab_opcert_counter` is written when forging starts and after every reload that installs
  credentials, and `forging_enabled_int` with each `blockForgingUpdate` (at start, and at a reload that enables
  or disables forging), as the reference writes it (`Tracers/Startup.hs` 301-307).
- `cardano_node_metrics_txsProcessedNum_counter`: ours counts the transactions added to the mempool; the
  reference counts those its mempool removes after a change of the ledger (`TraceMempoolRemoveTxs`, cardano-node
  11.1.3 `Tracers/Consensus.hs` 1149-1152). This is a gap, tracked in [#1037](https://github.com/KD5UJC-XYZ/scarab/issues/1037).

**Not exported** (cardano-node 11.1.3 has them; each one's meaning at the pin is in [#1037](https://github.com/KD5UJC-XYZ/scarab/issues/1037), roadmap J3e):
`cardano_node_metrics_served_block_counter`, `served_header_counter`, `ChainSync_HeadersServed_counter` and
`served_block_latest_int` (what the node served to peers; the `sessions` of `GET /connections` count the headers
our hot sessions received, not those served), `utxoSize_int` and `delegMapSize_int` (see
`scarab_ledger_utxo_entries` for the UTxO set, once per epoch), `blockReplayProgress_real`, `txsSyncDuration_int`
and `txsSyncDurationTotal_counter`, `GSM_state_int` (see `scarab_gsm_state`),
`connectionManager_fullDuplexConns_int` and `connectionManager_unidirectionalConns_int`, the
`localInboundGovernor_*_int` gauges of the node-to-client side, the `submissions_*_counter` counters of the
transaction-submission server, `tipBlock`, `basicInfo`, `cardano_build_info` and the `cardano_version_*` and
`haskell_compiler_*` gauges (see `scarab_build_info`), and the `blockfetchclient_*` series (see
`scarab_blockfetch_seconds`). These need an event Scarab does not have: the seventeen `txSubmission_*_int`
gauges, among them the wait counters `txIdBlockingWaitMs`, `txPipelineWaitMs` and `txSubmissionWaitMs`, which
the reference exports only with `TxSubmissionLogicVersion: TxSubmissionLogicV2` (with the default V1 logic it
never emits them); Scarab implements the V1 logic. Also the `rpc_request_*_counter`
counters (no gRPC server) and the Peras object-diffusion series. Not applicable: the GHC runtime's `RTS_*`,
`rts_gc_*`, `Mem_*` and `Stat_*`, and `Forge_adoption_thread_died_counter`, whose trace cannot happen here (the
forged block is adopted in the forging fiber itself). The Leios build's reference also exports the
`peerSelection_churn_hot_*` and `peerSelection_churn_bigLedger_*` gauges, which Scarab exports under the 11.2 build
only, until its Leios network catches up ([#1573](https://github.com/KD5UJC-XYZ/scarab/issues/1573)).

The full list follows, in the order of the catalogue
(`node/src/main/scala/xyz/kd5ujc/scarab/node/metrics/Catalogue.scala`); `DocsSuite` fails when this
section and the catalogue differ.

### The chain

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `cardano_node_metrics_blockNum_int` | gauge |  | Block number of the tip of the chain. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_slotNum_int` | gauge |  | Slot number of the tip of the chain. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_epoch_int` | gauge |  | Epoch of the tip of the chain. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_slotInEpoch_int` | gauge |  | Slot of the tip of the chain within its epoch. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_density_real` | gauge |  | Chain density of the volatile chain: its blocks per slot, from its anchor (the immutable tip) to the tip. | same name; scraped from 11.1.3 (see "Differences in meaning") |
| `cardano_node_metrics_forks_counter` | counter |  | Switches to another fork (a rollback of at least one block) since the start. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_node_start_time_int` | gauge |  | Start of the node, in seconds since the epoch of 1970. | same name; scraped from 11.1.3 |
| `scarab_build_info` | gauge | `version`, `scala_version`, `git_commit` | The build that is running (always 1). | `cardano_node_metrics_cardano_build_info` (an info series there) |
| `scarab_era` | gauge | `era` | 1 for the era of the tip of the chain, 0 for the others. | none |
| `scarab_blocks_applied_total` | counter | `era` | Blocks applied to the chain since the start, by era (replay of the stored blocks excluded). | none |
| `scarab_block_apply_seconds` | histogram |  | Time to validate a block and apply it to the ledger state. | none |
| `scarab_header_bytes` | histogram | `fields`, `certificate` | Size of the header of a block applied, of the Shelley family, by the number of fields of its body and by how it shows its operational certificate's authority. | none |
| `scarab_block_body_bytes` | histogram |  | Size of the body of a block applied, of the Shelley family, as its header states it. | none |
| `scarab_block_bytes` | histogram |  | Size of a block applied, as it was received. | none |
| `scarab_block_arrival_delay_seconds` | histogram |  | Time from the start of a block's slot to the block reaching validation, for a block applied within ten minutes of its slot (a block of a catch-up is not observed). | none |
| `scarab_block_adoption_delay_seconds` | histogram |  | Time from the start of a block's slot to the block being applied to the ledger state, for a block applied within ten minutes of its slot (a block of a catch-up is not observed). | none |
| `scarab_blockfetch_block_delay_seconds` | histogram |  | Time from the start of a block's slot to BlockFetch delivering the block, read as the block arrives and before it is checked, for a block delivered within ten minutes of its slot (a block of a catch-up is not observed). | the Haskell node's `blockfetchclient_blockdelay` is a gauge of the last block's delay; Dingo's `dingo_blockfetch_block_delay_seconds` has the same bounds to 300 s |
| `scarab_block_process_seconds` | histogram |  | Time from a block reaching validation to the block being committed: the block rules, the write of the block to the store and the publication of the new chain. Blocks committed together share the commit, so an earlier block of the batch waits for the rules of the later ones. | none |
| `scarab_pq_shim_calls_total` | counter | `operation` | Calls of the post-quantum library since the start, by operation, as the library counts them (only on a network whose genesis enables pqCrypto). | none |
| `scarab_pq_shim_seconds_total` | counter | `operation` | Time spent inside the post-quantum library since the start, by operation, as the library measures it, without the copying of arguments on the JVM's side of a call. | none |
| `scarab_pq_jvm_calls_total` | counter | `operation` | Calls of the JVM's post-quantum cryptography since the start, by operation, named as the library's operation of the same work (only on a network whose genesis enables pqCrypto, with `--pq-crypto jvm`): the verifications, and a JVM block producer's VRF key, whose `vrf_output` is an output computed without its proof, which the library has not, and its KES key (`kes_key_root` for a key read from its file, `kes_key_sign`, `kes_key_update` for each period it evolves). They are not timed (see the meanings above). | none |
| `scarab_validation_errors_total` | counter | `rule` | Blocks the rules refused, by rule family. | none |
| `scarab_peer_tip_slot` | gauge |  | Slot of the tip of the peer's chain, as the peer last announced it. | none |
| `scarab_peer_tip_block` | gauge |  | Block number of the tip of the peer's chain, as the peer last announced it. | none |
| `scarab_peer_reconnects_total` | counter |  | Times the connection to the peer was lost and opened again. | none |
| `scarab_txsubmission_served_bytes_total` | counter |  | Bytes of the transactions this node sent to peers in TxSubmission2 replies. | none (see "Meanings") |
| `scarab_block_no_verdict_total` | counter |  | Blocks the node has no verdict on: its own implementation could not judge them (issue 567). | none |
| `scarab_block_no_verdict_retries_total` | counter |  | Attempts to judge again a block the node had no verdict on, for a cause that can pass (issue 693). | none |
| `scarab_follower_stalls_total` | counter |  | Times the follower went the stall-minutes without extending its chain while a peer announced a longer one. | none |
| `scarab_follower_stalled` | gauge |  | 1 while the follower is stalled (see scarab_follower_stalls_total), else 0. | none |
| `scarab_rollbacks_total` | counter |  | Rollbacks of the chain. | none |
| `scarab_rollback_depth_blocks` | histogram |  | Blocks rolled back at a time. | none |
| `scarab_volatile_blocks` | gauge |  | Blocks in the volatile chain (at most k). | none |
| `scarab_immutable_blocks` | gauge |  | Blocks in the immutable chain: those found at the start and those that became immutable since. | none |
| `scarab_ledger_utxo_entries` | gauge |  | Entries of the UTxO set, as of the start of the last epoch (updated once per epoch). | none |
| `scarab_ledger_accounts` | gauge |  | Registered stake credentials, as of the start of the last epoch. | none |
| `scarab_ledger_pools` | gauge |  | Registered stake pools, as of the start of the last epoch. | none |

### The mempool

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `cardano_node_metrics_txsInMempool_int` | gauge |  | Transactions in the mempool. | same name; in the 11.1.3 binary, not scraped (no traffic in the run) |
| `cardano_node_metrics_mempoolBytes_int` | gauge |  | Size of the transactions in the mempool, in bytes. | same name; in the 11.1.3 binary, not scraped (no traffic in the run) |
| `scarab_mempool_tx_bytes` | histogram |  | Size of a transaction added to the mempool. | none |
| `cardano_node_metrics_txsProcessedNum_counter` | counter |  | Transactions added to the mempool since the start. | same name; in the 11.1.3 binary, not scraped (no traffic in the run) |
| `scarab_mempool_rejected_total` | counter | `reason` | Transactions the mempool refused, by reason. A local client's transaction that its decoder refuses, or that a decoder throws on, never reaches the mempool and is not counted here: its connection ends, as the reference's codec ends it, and the log's `inbound` line with `state` `closed` gives the decoder's reason ([logging](logging.md)). | none (a trace message only) |
| `cardano_node_metrics_txsMempoolTimeoutSoft_counter` | counter |  | Transactions that soft timed out in mempool: refused as too slow (`MempoolTxTooSlow`, `scarab_mempool_rejected_total{reason="TooSlow"}`), a local client's Conway transaction cut off by the hard limit included. | same name and meaning: the rejections traced with `MempoolRejectedByTimeoutSoft` (cardano-node 11.1.3 `Tracers/Consensus.hs` 1055-1067, 1141-1148); in the 11.1.3 binary, not scraped (no traffic in the run) |
| `cardano_node_metrics_txsMempoolTimeoutHard_counter` | counter |  | Transactions that hard timed out in mempool: the validations the hard limit cut off where the submitter's connection ends (`reason="TimedOut"`). | same name and meaning: the mini-protocols that ended with `ExnMempoolTimeout`, counted from the multiplexer's trace (ouroboros-network `c45735a5` `framework/tracing/Network/Mux/Tracing.hs` 345-360, 451-460); in the 11.1.3 binary, not scraped |
| `scarab_mempool_dropped_total` | counter |  | Held transactions dropped because the new tip no longer admits them. | none (a trace message only) |
| `scarab_mempool_adopted_total` | counter |  | Held transactions that appeared in a block of our chain. | none |
| `scarab_mempool_removed_total` | counter |  | Transactions removed from the mempool on request although they still apply (a forged block that our own chain refused). | none |

### Forging (only on a node started with `--forge`)

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `cardano_node_metrics_Forge_about_to_lead_counter` | counter |  | Slots the forger handled, led or not (TraceStartLeadershipCheck, whose line every slot the forger handles logs). | same name; scraped from 11.1.3, which counts every slot its forging thread runs |
| `cardano_node_metrics_Forge_slot_is_immutable_counter` | counter |  | Slots given up because the immutable tip is in the slot or a later one (TraceSlotIsImmutable). | same name; from the binary's trace name `Forge.slot-is-immutable` (`Tracers/Consensus.hs` 1509-1510), not scraped |
| `cardano_node_metrics_Forge_block_from_future_counter` | counter |  | Slots given up because the tip of the chain is in a later slot (TraceBlockFromFuture). | same name; from the binary's trace name `Forge.block-from-future` (`Tracers/Consensus.hs` 1511-1512), not scraped |
| `cardano_node_metrics_Forge_could_not_forge_counter` | counter |  | Slots given up for the ledger view or a leader slot that could not be forged (TraceNoLedgerState, TraceNoLedgerView, TraceNodeCannotForge). | same name; from the binary's trace name `Forge.could-not-forge` (`Tracers/Consensus.hs` 1513-1521), not scraped |
| `cardano_node_metrics_Forge_node_is_leader_counter` | counter |  | Slots the pool led and could forge in (TraceNodeIsLeader). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_Forge_node_not_leader_counter` | counter |  | Slots the pool did not lead (TraceNodeNotLeader). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_Forge_forged_counter` | counter |  | Blocks forged (TraceForgedBlock). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_Forge_adopted_counter` | counter |  | Forged blocks that became the tip of our chain (TraceAdoptedBlock). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_Forge_forged_invalid_counter` | counter |  | Forged blocks our own rules refused (TraceForgedInvalidBlock). | same name; from the binary's trace name `Forge.forged-invalid` (`Tracers/Consensus.hs` 1533-1534), not scraped |
| `cardano_node_metrics_Forge_didnt_adopt_counter` | counter |  | Forged blocks, not refused by our rules, that did not become the tip of our chain (TraceDidntAdoptBlock). | same name; from the binary's trace name `Forge.didnt-adopt`, not scraped (no such event in the run) |
| `cardano_node_metrics_Forge_StateUpdateError_int` | gauge |  | The slot of the last failed update of the forge state (TraceForgeStateUpdateError). | same name; from the binary's `IntM "Forge.StateUpdateError"` (`Tracers/Consensus.hs` 1487-1488), not scraped |
| `cardano_node_metrics_blocksForged_int` | gauge |  | Blocks forged since the start, as of the start of the current slot (ForgingStats). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_nodeIsLeader_int` | gauge |  | Slots the pool led and could forge in since the start, as of the start of the current slot (ForgingStats). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_nodeCannotForge_int` | gauge |  | Slots the pool led but could not forge in since the start (TraceNodeCannotForge), as of the start of the current slot (ForgingStats). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_slotsMissed_int` | gauge |  | Slots missed since the start, as the reference's ForgingStats counts them at each slot the pool does not lead. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_forgedSlotLast_int` | gauge |  | Slot of the last block forged. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_forging_enabled_int` | gauge |  | 1 while the node forges, 0 when it has no credentials, was started as non-producing, a reload found a credential file absent, or a SIGHUP arrived during start-up (the reference's BlockForgingUpdate). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_currentKESPeriod_int` | gauge |  | The KES key's period after the last update of the forge state; 0 after a failed update. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_remainingKESPeriods_int` | gauge |  | KES periods left before the operational certificate expires, after the last update of the forge state; 0 after a failed update. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_operationalCertificateStartKESPeriod_int` | gauge |  | The first KES period of the operational certificate. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_operationalCertificateExpiryKESPeriod_int` | gauge |  | The KES period at which the operational certificate expires. | same name; scraped from 11.1.3 |
| `scarab_opcert_counter` | gauge |  | The issue counter of the operational certificate in use. | none |
| `scarab_kes_reloads_total` | counter | `outcome` | Reloads of the KES key and operational certificate (SIGHUP), by outcome. | none |
| `scarab_kes_persist_failures_total` | counter |  | Evolved KES keys that could not be written back to the key file. | none |
| `scarab_forge_skipped_total` | counter | `reason` | Slots the forger gave up before the leader check, by reason. | none (the first two reasons are also `Forge.slot-is-immutable` and `Forge.block-from-future`; `NoLedgerView` is one of the causes the reference counts as `Forge.could-not-forge`) |
| `scarab_forge_replaced_total` | counter |  | Forged blocks adopted and later replaced on our chain by another block at their height. | none |
| `scarab_forge_failed_total` | counter |  | Slots given up for a reason of Scarab's own, which the reference does not have (forgeFailed). | none |
| `scarab_forge_defects_total` | counter |  | Blocks built that failed a check only a bug of ours can fail; the slot ended without a block (forgeDefect). | none |
| `scarab_forge_led_slots_passed_total` | counter |  | Slots the leader schedule leads that the slot driver passed over with no attempt, still busy with an earlier slot when the slot after began (ledSlotPassed). | none: the reference counts such a slot only among `slotsMissed` |
| `scarab_forge_adoption_seconds` | histogram |  | Time from the start of the slot to the adoption of the block forged in it. | none |
| `scarab_forge_block_seconds` | histogram |  | Time from the start of a slot's leadership check to the block of the slot being built and signed: the check, the mempool snapshot, the body, the KES evolution if one is due and the header's signature. | none |
| `scarab_forge_scheduled_leader_slots` | gauge | `epoch` | The epoch's potential leader slots in the leader schedule, as far as it is computed (`epoch`: `current`, the epoch the clock is in, or `next`); a slot battle can still lose one, and a fork can change the schedule. Absent while the epoch has no schedule. | none: the reference does not publish its schedule |
| `scarab_forge_expected_leader_slots` | gauge | `epoch` | The epoch's expected leader slots for the pool's stake, `slots × (1 - (1 - f)^σ)`, σ the pool's share of the distribution that elects the epoch's leaders: for comparison, computed in floating point and never used for a decision. It is the whole epoch's, also where the schedule covers only part of it (`scarab_forge_schedule_complete`). | none |
| `scarab_forge_next_leader_slot` | gauge |  | The first slot from the current one that the leader schedule leads; absent when there is none. | none |
| `scarab_forge_schedule_complete` | gauge | `epoch` | 1 once the epoch's leader schedule reaches the epoch's last slot, else 0. The schedule covers the epoch from its first slot or, for an epoch computed after it began (the node started, forging was switched on, or a new VRF key or a fork changed its inputs, during it) or a computation that fell behind the clock, from the clock's slot where its computation started or resumed, without the slots before: a computation that resumes at the clock's slot drops the range it had. `scarab_forge_scheduled_leader_slots` counts the led slots of that range, as far as it is computed; `scarab_forge_expected_leader_slots` is the whole epoch's. | none |

The four `scarab_forge_*` schedule gauges publish the pool's leader schedule ([#1101](https://github.com/KD5UJC-XYZ/scarab/issues/1101),
an approved Deviation: the reference keeps it to itself), and so does the `leaderSchedule` log line
([logging](logging.md)). Whoever can read the node's `/metrics` or its log learns in advance the slots in which the
pool will lead, and so when to attack it or its relays. Exposing `/metrics` beyond the operator's own monitoring is
the operator's choice; a node whose metrics are public publishes its schedule.

### Peers and connections

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `cardano_node_metrics_connectionManager_inboundConns_int` | gauge |  | Connections in inbound use, whoever opened them: an accepted one not yet negotiated, `InboundIdle`, `Inbound` and `Duplex` (`connectionStateToCounters`). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_connectionManager_outboundConns_int` | gauge |  | Connections in outbound use, whoever opened them: a dialled one not yet negotiated, `OutboundUni`, `OutboundDup`, `OutboundIdle` and `Duplex`; a reservation counts in neither. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_connectionManager_duplexConns_int` | gauge |  | Connections that negotiated duplex, in use or idle (`OutboundDup`, `Duplex`, and a duplex `InboundIdle`, `Inbound` or `OutboundIdle`). | same name; scraped from 11.1.3 |
| `cardano_node_metrics_inboundGovernor_idle_int` | gauge |  | Connections the inbound governor tracks on which the peer runs none of our responders, with the protocol idle timer armed (`RemoteIdle`): accepted ones and duplex ones we dialled. | same name; `inboundGovernor_*` scraped from 11.1.3, the name from `asMetrics` (`Ouroboros/Network/Tracing/InboundGovernor.hs` 36-49, ouroboros-network `c45735a5`) |
| `cardano_node_metrics_inboundGovernor_cold_int` | gauge |  | Tracked connections the peer left idle past the timeout, kept because our outbound side uses them (`RemoteCold`). | same name; as `inboundGovernor_idle_int` |
| `cardano_node_metrics_inboundGovernor_warm_int` | gauge |  | Tracked connections on which the peer runs our responders, none of them hot (`RemoteWarm`: KeepAlive, PeerSharing). | same name; as `inboundGovernor_idle_int` |
| `cardano_node_metrics_inboundGovernor_hot_int` | gauge |  | Tracked connections on which the peer runs a hot responder of ours (`RemoteHot`: ChainSync, BlockFetch, TxSubmission2). | same name; as `inboundGovernor_idle_int` |
| `cardano_node_metrics_mux_peerClosed_int` | gauge |  | Node-to-node muxes (11.2 build only) dropped because the peer closed the connection while a mini-protocol was running, after a second given to each to finish, as the reference's bearer gives. Nothing is counted before the handshake agrees. A reset or a broken pipe counts as a read or write error instead: the JVM reports no errno to tell them apart. | same name; scraped from 11.2.4 (`asMetrics`, `ouroboros-network/tracing/Network/Mux/Tracing.hs` 711-732, ouroboros-network `f4bf3dd0`); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_mux_egress_writeTimeouts_int` | gauge |  | Node-to-node muxes dropped because the peer took nothing within the SDU timeout. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_writeErrors_int` | gauge |  | Node-to-node muxes dropped because a write failed otherwise than by the peer closing. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_readTimeouts_int` | gauge |  | Node-to-node muxes dropped because an SDU did not arrive in full within the SDU timeout. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_overruns_int` | gauge |  | Node-to-node muxes dropped because the peer exceeded a mini-protocol's ingress limit. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_protocolErrors_int` | gauge |  | Node-to-node muxes dropped for undecodable SDUs, unknown mini-protocols, or data the mux cannot take. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_readErrors_int` | gauge |  | Node-to-node muxes dropped because a read failed otherwise than by the peer closing. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_otherErrors_int` | gauge |  | Node-to-node muxes dropped because the muxer or the demuxer failed in a way not listed. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_int` | gauge |  | Node-to-node muxes dropped because a mini-protocol failed on its own: a protocol violation or a timeout of its own. The reference also counts here the peer an invalid block or header ends; Scarab does not yet. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_2_initiator_int` | gauge |  | The same, of our initiator of ChainSync; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_2_responder_int` | gauge |  | The same, of our responder of ChainSync; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_3_initiator_int` | gauge |  | The same, of our initiator of BlockFetch; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_3_responder_int` | gauge |  | The same, of our responder of BlockFetch; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_4_initiator_int` | gauge |  | The same, of our initiator of TxSubmission2; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_4_responder_int` | gauge |  | The same, of our responder of TxSubmission2; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_8_initiator_int` | gauge |  | The same, of our initiator of KeepAlive; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_8_responder_int` | gauge |  | The same, of our responder of KeepAlive; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_10_initiator_int` | gauge |  | The same, of our initiator of PeerSharing; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_miniProtocols_failures_10_responder_int` | gauge |  | The same, of our responder of PeerSharing; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_int` | gauge |  | Bytes written by the node-to-node muxes, SDU headers included, the handshake's not, counted once the handshake agrees. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_2_initiator_int` | gauge |  | The same, of our initiator of ChainSync; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_2_responder_int` | gauge |  | The same, of our responder of ChainSync; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_3_initiator_int` | gauge |  | The same, of our initiator of BlockFetch; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_3_responder_int` | gauge |  | The same, of our responder of BlockFetch; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_4_initiator_int` | gauge |  | The same, of our initiator of TxSubmission2; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_4_responder_int` | gauge |  | The same, of our responder of TxSubmission2; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_8_initiator_int` | gauge |  | The same, of our initiator of KeepAlive; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_8_responder_int` | gauge |  | The same, of our responder of KeepAlive; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_10_initiator_int` | gauge |  | The same, of our initiator of PeerSharing; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_egress_bytes_10_responder_int` | gauge |  | The same, of our responder of PeerSharing; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_int` | gauge |  | Bytes read by the node-to-node muxes, SDU headers included, the handshake's not, counted once the handshake agrees. An SDU over its mini-protocol's ingress limit is not counted. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_2_initiator_int` | gauge |  | The same, of our initiator of ChainSync; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_2_responder_int` | gauge |  | The same, of our responder of ChainSync; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_3_initiator_int` | gauge |  | The same, of our initiator of BlockFetch; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_3_responder_int` | gauge |  | The same, of our responder of BlockFetch; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_4_initiator_int` | gauge |  | The same, of our initiator of TxSubmission2; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_4_responder_int` | gauge |  | The same, of our responder of TxSubmission2; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_8_initiator_int` | gauge |  | The same, of our initiator of KeepAlive; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_8_responder_int` | gauge |  | The same, of our responder of KeepAlive; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_10_initiator_int` | gauge |  | The same, of our initiator of PeerSharing; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_mux_ingress_bytes_10_responder_int` | gauge |  | The same, of our responder of PeerSharing; written once it is not zero. | same name; as `mux_peerClosed_int` |
| `cardano_node_metrics_localMux_peerClosed_int` | gauge |  | Node-to-client muxes dropped because the client closed the connection while a mini-protocol was running. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_writeTimeouts_int` | gauge |  | Node-to-client muxes dropped because the client took nothing within the SDU timeout. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_writeErrors_int` | gauge |  | Node-to-client muxes dropped because a write failed otherwise than by the client closing. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_readTimeouts_int` | gauge |  | Node-to-client muxes dropped because an SDU did not arrive in full within the SDU timeout. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_overruns_int` | gauge |  | Node-to-client muxes dropped because the client exceeded a mini-protocol's ingress limit. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_protocolErrors_int` | gauge |  | Node-to-client muxes dropped for undecodable SDUs, unknown mini-protocols, or data the mux cannot take. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_readErrors_int` | gauge |  | Node-to-client muxes dropped because a read failed otherwise than by the client closing. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_otherErrors_int` | gauge |  | Node-to-client muxes dropped because the muxer or the demuxer failed in a way not listed. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_miniProtocols_failures_int` | gauge |  | Node-to-client muxes dropped because a mini-protocol failed on its own. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_miniProtocols_failures_5_responder_int` | gauge |  | The same, of LocalChainSync; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_miniProtocols_failures_6_responder_int` | gauge |  | The same, of LocalTxSubmission; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_miniProtocols_failures_7_responder_int` | gauge |  | The same, of LocalStateQuery; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_miniProtocols_failures_9_responder_int` | gauge |  | The same, of LocalTxMonitor; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_bytes_int` | gauge |  | Bytes written by the node-to-client muxes, SDU headers included, the handshake's not, counted once the handshake agrees. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_bytes_5_responder_int` | gauge |  | The same, of LocalChainSync; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_bytes_6_responder_int` | gauge |  | The same, of LocalTxSubmission; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_bytes_7_responder_int` | gauge |  | The same, of LocalStateQuery; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_egress_bytes_9_responder_int` | gauge |  | The same, of LocalTxMonitor; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_bytes_int` | gauge |  | Bytes read by the node-to-client muxes, SDU headers included, the handshake's not, counted once the handshake agrees. An SDU over its mini-protocol's ingress limit is not counted. Only with `--local-socket`. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_bytes_5_responder_int` | gauge |  | The same, of LocalChainSync; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_bytes_6_responder_int` | gauge |  | The same, of LocalTxSubmission; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_bytes_7_responder_int` | gauge |  | The same, of LocalStateQuery; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `cardano_node_metrics_localMux_ingress_bytes_9_responder_int` | gauge |  | The same, of LocalTxMonitor; written once it is not zero. | same name; as `mux_peerClosed_int`, the reference's `localMux` side |
| `scarab_connections` | gauge | `state` | Connections the connection manager knows, by state. | none |
| `scarab_connections_opened` | gauge | `opener` | Negotiated node-to-node connections by the side that opened them, each connection counted once whichever sides use it. | Dingo's `cardano_node_metrics_connectionManager_incomingConns` and `outgoingConns` count by the same side |
| `scarab_connection_events_total` | counter | `event` | What the connection manager did. | none |
| `scarab_inbound_events_total` | counter | `event` | What the inbound governor did on accepted connections. | none |
| `scarab_chainsync_rounds_total` | counter |  | Pipelined ChainSync rounds. | none |
| `scarab_chainsync_headers_total` | counter |  | Headers (and rollbacks) received over ChainSync. | none |
| `scarab_chainsync_round_seconds` | histogram |  | Time of a pipelined ChainSync round, from the first request to the last reply. | none |
| `scarab_blockfetch_seconds` | histogram |  | Time to fetch a block on its own, from the request to the block. | none |
| `scarab_headers_validated_total` | counter |  | Headers that passed every header rule before their block was fetched. | none |
| `scarab_header_verify_seconds` | histogram | `work` | Time of one check of a header's operational certificate, KES signature and VRF proof, by the work it did: verified when, as the check began, the header's operational certificate verdict was neither kept nor being computed and no other check of the header was under way, so the check verified the signatures; reused when the verdict was kept, so the check found the verdicts, or being computed, or another check of the header was under way, which this one waited for or found the verdicts of. Observed for each header of a batch of several, verified ahead of the header rules (the VRF proof of a header of another epoch than the batch's first is left to the rules), and for a header that arrives alone, as at the tip, or after a rollback in its batch: for that one this is the time the header rules took, those verifications included. Every peer that announces a header has it checked, so a block has one observation per announcing peer. | none |
| `scarab_headers_unchecked_total` | counter |  | Headers left to the validation of their block. | none |
| `scarab_headers_waited_total` | counter |  | Headers that waited for the chain to advance before they could be checked. | none |

### Peer selection (G1)

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `scarab_peer_selection_transitions_total` | counter | `transition` | What the peer governor did to peers, and what became of it. | none |
| `scarab_peer_selection_targets` | gauge | `target` | The targets the peer governor works towards, for the ordinary peers and for the big ledger peers. | none |
| `scarab_peer_selection_peers` | gauge | `origin` | The known peers by where they came from: a local root, a public root, a bootstrap peer, the ledger, a big ledger pool, or no longer a root. | none |
| `scarab_ledger_peers_pools` | gauge | `map` | The pools of the ledger-peers worker's stake maps: the ordinary map, and the big ledger peers' (the first 90% of the stake). | none |
| `scarab_peer_selection_backoff_seconds` | histogram |  | The wait before a peer whose promotion failed is tried again. | none |
| `scarab_peer_selection_churn_rounds_total` | counter |  | Rounds of the churn governor begun (`TraceChurnMode`). | none |
| `scarab_peer_selection_churn_steps_total` | counter | `step`, `result` | Steps of the churn governor's rounds, by step and by whether the node met the targets or the step timed out. | none |
| `scarab_peer_selection_churn_wait_seconds` | gauge |  | How long the churn governor sleeps before its next round, as last decided. | none |
| `scarab_peer_selection_peer_metrics_board_size` | gauge | `board` | Slots held by the peer metrics boards (at most 180 each): the headers and the blocks whose first arrival is recorded. | none |
| `scarab_peer_selection_sensitive` | gauge |  | 1 while the node uses only trusted peers because its ledger is too old and bootstrap peers are configured, else 0. | none |
| `scarab_outbound_connections_trusted` | gauge |  | 1 while the node is connected only to peers it trusts (the Honest Availability Assumption of the Genesis State Machine), else 0. | none |
| `scarab_gsm_state` | gauge | `state` | 1 for the state of the Genesis State Machine, 0 for the others. | none |
| `scarab_fetch_mode` | gauge | `mode` | 1 for the fetch mode the node is in, 0 for the other. | none |
| `cardano_node_metrics_peerSelection_Cold_int` | gauge |  | Number of cold peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_Warm_int` | gauge |  | Number of warm peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_Hot_int` | gauge |  | Number of hot peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ColdBigLedgerPeers_int` | gauge |  | Number of cold big ledger peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmBigLedgerPeers_int` | gauge |  | Number of warm big ledger peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_HotBigLedgerPeers_int` | gauge |  | Number of hot big ledger peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmLocalRoots_int` | gauge |  | Deprecated; as the reference computes it: the active local roots. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_HotLocalRoots_int` | gauge |  | Deprecated; as the reference computes it: the local roots established beyond the active. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_RootPeers_int` | gauge |  | Number of root peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_KnownPeers_int` | gauge |  | Number of known peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ColdPeersPromotions_int` | gauge |  | Number of cold peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_EstablishedPeers_int` | gauge |  | Number of established peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmPeersDemotions_int` | gauge |  | Number of warm peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmPeersPromotions_int` | gauge |  | Number of warm peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActivePeers_int` | gauge |  | Number of active peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActivePeersDemotions_int` | gauge |  | Number of active peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_KnownBigLedgerPeers_int` | gauge |  | Number of known big ledger peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ColdBigLedgerPeersPromotions_int` | gauge |  | Number of cold big ledger peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_EstablishedBigLedgerPeers_int` | gauge |  | Number of established big ledger peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmBigLedgerPeersDemotions_int` | gauge |  | Number of warm big ledger peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmBigLedgerPeersPromotions_int` | gauge |  | Number of warm big ledger peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveBigLedgerPeers_int` | gauge |  | Number of active big ledger peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveBigLedgerPeersDemotions_int` | gauge |  | Number of active big ledger peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_KnownLocalRootPeers_int` | gauge |  | Number of known local root peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_EstablishedLocalRootPeers_int` | gauge |  | Number of established local root peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmLocalRootPeersPromotions_int` | gauge |  | Number of warm local root peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveLocalRootPeers_int` | gauge |  | Number of active local root peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveLocalRootPeersDemotions_int` | gauge |  | Number of active local root peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_KnownNonRootPeers_int` | gauge |  | Number of known peers that are not roots. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ColdNonRootPeersPromotions_int` | gauge |  | Number of cold non-root peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_EstablishedNonRootPeers_int` | gauge |  | Number of established non-root peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmNonRootPeersDemotions_int` | gauge |  | Number of warm non-root peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmNonRootPeersPromotions_int` | gauge |  | Number of warm non-root peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveNonRootPeers_int` | gauge |  | Number of active non-root peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveNonRootPeersDemotions_int` | gauge |  | Number of active non-root peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_KnownBootstrapPeers_int` | gauge |  | Number of known bootstrap peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ColdBootstrapPeersPromotions_int` | gauge |  | Number of cold bootstrap peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_EstablishedBootstrapPeers_int` | gauge |  | Number of established bootstrap peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmBootstrapPeersDemotions_int` | gauge |  | Number of warm bootstrap peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_WarmBootstrapPeersPromotions_int` | gauge |  | Number of warm bootstrap peers being promoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveBootstrapPeers_int` | gauge |  | Number of active bootstrap peers. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_ActiveBootstrapPeersDemotions_int` | gauge |  | Number of active bootstrap peers being demoted. | same name; in the source of 11.1.3, not scraped |
| `cardano_node_metrics_peerSelection_churnDecreasedActiveBigLedgerPeers_duration_real` | gauge |  | Seconds the last churn step that decreased the active big ledger peers took to meet its target. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_peerSelection_churnIncreasedActiveBigLedgerPeers_duration_real` | gauge |  | Seconds the last churn step that increased the active big ledger peers took to meet its target. | same name; in the source of 11.1.3, not scraped (the step timed out in the run) |
| `cardano_node_metrics_peerSelection_churnDecreasedEstablishedBigLedgerPeers_duration_real` | gauge |  | Seconds the last churn step that decreased the established big ledger peers took to meet its target. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_peerSelection_churnDecreasedKnownBigLedgerPeers_duration_real` | gauge |  | Seconds the last churn step that decreased the known big ledger peers took to meet its target. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_peerSelection_churnIncreasedKnownBigLedgerPeers_duration_real` | gauge |  | Seconds the last churn step that increased the known big ledger peers took to meet its target. | same name; in the source of 11.1.3, not scraped (the step timed out in the run) |
| `cardano_node_metrics_peerSelection_churnIncreasedEstablishedBigLedgerPeers_duration_real` | gauge |  | Seconds the last churn step that increased the established big ledger peers took to meet its target. | same name; in the source of 11.1.3, not scraped (the step timed out in the run) |
| `cardano_node_metrics_peerSelection_churnDecreasedActivePeers_duration_real` | gauge |  | Seconds the last churn step that decreased the active peers took to meet its target. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_peerSelection_churnIncreasedActivePeers_duration_real` | gauge |  | Seconds the last churn step that increased the active peers took to meet its target. | same name; in the source of 11.1.3, not scraped (the step timed out in the run) |
| `cardano_node_metrics_peerSelection_churnDecreasedEstablishedPeers_duration_real` | gauge |  | Seconds the last churn step that decreased the established peers took to meet its target. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_peerSelection_churnDecreasedKnownPeers_duration_real` | gauge |  | Seconds the last churn step that decreased the known peers took to meet its target. | same name; scraped from 11.1.3 |
| `cardano_node_metrics_peerSelection_churnIncreasedKnownPeers_duration_real` | gauge |  | Seconds the last churn step that increased the known peers took to meet its target. | same name; in the source of 11.1.3, not scraped (the step timed out in the run) |
| `cardano_node_metrics_peerSelection_churnIncreasedEstablishedPeers_duration_real` | gauge |  | Seconds the last churn step that increased the established peers took to meet its target. | same name; in the source of 11.1.3, not scraped (the step timed out in the run) |
| `cardano_node_metrics_peerSelection_churn_hot_demotedTopScore_int` | gauge |  | Highest demotion score among the hot peers demoted to warm; the score a peer had to beat to stay hot; -1 when no peer was demoted. Set on each hot demotion above the active target, not the local roots' (11.2 build only). | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_retainedBottomScore_int` | gauge |  | Lowest demotion score among the hot peers which stayed hot; -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_retainedMedianScore_int` | gauge |  | Median demotion score among the hot peers which stayed hot (the lower one of an even count); -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_retainedTopScore_int` | gauge |  | Highest demotion score among the hot peers which stayed hot; the incumbent an attacker would have to out-score; -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_zeroScorers_int` | gauge |  | Number of hot peers without any demotion score. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_scoreSum_int` | gauge |  | Sum of the demotion scores of all hot peers. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_eligiblePeers_int` | gauge |  | Number of hot peers which were available to demote. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_retainedGiniPermille_int` | gauge |  | Gini coefficient, in per-mille, of the demotion scores of the hot peers which stayed hot; 0 when they are all equal, -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_hot_topDSharePermille_int` | gauge |  | Share, in per-mille, of all demotion scores held by as many of the strongest hot peers as were demoted; -1 when no peer was demoted or no peer had a score. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_demotedTopScore_int` | gauge |  | Highest demotion score among the hot big ledger peers demoted to warm; the score a peer had to beat to stay hot; -1 when no peer was demoted. Set on each hot demotion of big ledger peers (11.2 build only). | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_retainedBottomScore_int` | gauge |  | Lowest demotion score among the hot big ledger peers which stayed hot; -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_retainedMedianScore_int` | gauge |  | Median demotion score among the hot big ledger peers which stayed hot (the lower one of an even count); -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_retainedTopScore_int` | gauge |  | Highest demotion score among the hot big ledger peers which stayed hot; the incumbent an attacker would have to out-score; -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_zeroScorers_int` | gauge |  | Number of hot big ledger peers without any demotion score. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_scoreSum_int` | gauge |  | Sum of the demotion scores of all hot big ledger peers. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_eligiblePeers_int` | gauge |  | Number of hot big ledger peers which were available to demote. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_retainedGiniPermille_int` | gauge |  | Gini coefficient, in per-mille, of the demotion scores of the hot big ledger peers which stayed hot; 0 when they are all equal, -1 when none stayed hot. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |
| `cardano_node_metrics_peerSelection_churn_bigLedger_topDSharePermille_int` | gauge |  | Share, in per-mille, of all demotion scores held by as many of the strongest hot big ledger peers as were demoted; -1 when no peer was demoted or no peer had a score. | same name; in the source of 11.2.4 (`hotDemotionMetrics`, `ouroboros-network/tracing/Ouroboros/Network/Tracing/PeerSelection/Governor/TracePeerSelection.hs` 771-866, ouroboros-network `f4bf3dd0`), not scraped (no hot demotion in the run); not exported by the 11.1 or Leios builds |

### Storage

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `scarab_snapshots_written_total` | counter |  | Ledger snapshots written. | none |
| `scarab_snapshots_restored_total` | counter |  | Ledger snapshots the node started from. | none |
| `scarab_snapshots_migrated_total` | counter |  | Files rewritten from an older storage format when the database was opened. | none |
| `scarab_snapshot_problems_total` | counter | `kind` | Snapshots skipped, not written, refused by the format or restored without a checkpoint binding, by kind. | none |
| `scarab_snapshot_last_write_seconds` | gauge |  | Duration of the last snapshot written. | none |
| `scarab_snapshot_last_bytes` | gauge |  | Size of the last snapshot written, in bytes. | none |
| `scarab_received_blocks` | gauge |  | Received blocks in the index of the received-block log (bodies on disk). | none |
| `scarab_received_cache_blocks` | gauge |  | Received bodies held in memory in front of the received-block log. | none |
| `scarab_received_cache_bytes` | gauge |  | Bytes of the received bodies held in memory, never more than the bound. | none |
| `scarab_received_cache_limit_bytes` | gauge |  | The bound of the received-body cache, in bytes. | none |
| `scarab_received_cache_evictions_total` | counter |  | Received bodies that left the cache for its bound (they stay readable from the log). | none |
| `scarab_received_reads_total` | counter |  | Received bodies read back from the received-block log. | none |
| `scarab_received_unreadable_total` | counter |  | Received-block records that failed their checksum when read back, and were dropped. | none |
| `scarab_utxo_warm_entries` | gauge |  | UTxO entries the warm tier in front of the store holds (`--utxo-warm-mb`; absent without a tier). | none |
| `scarab_utxo_warm_bytes` | gauge | `population` | Bytes charged to the warm tier's entries (encoding and per-entry overhead), by population (`Young`: written and not read since; `Read`: read). | none |
| `scarab_utxo_warm_limit_bytes` | gauge |  | The warm tier's budget, in bytes (`--utxo-warm-mb`). | none |
| `scarab_utxo_warm_served_total` | counter |  | UTxO reads the warm tier answered without reading the store. | none |
| `scarab_utxo_warm_missed_total` | counter |  | UTxO reads of keys the warm tier did not hold, read from the store. | none |
| `scarab_utxo_warm_evictions_total` | counter | `population` | Entries that left the warm tier for its budget, by population (they stay in the store). | none |
| `scarab_utxo_warm_refused_total` | counter |  | Entries read from the store that the warm tier did not take, as the store changed under the read. | none |
| `scarab_utxo_read_ahead_served_total` | counter |  | UTxO entries the block path took from what was read ahead of it. | none |
| `scarab_utxo_read_ahead_stale_total` | counter |  | UTxO entries read ahead and dropped, as read before the trim point of the state that asked. | none |
| `scarab_plutus_ahead_hit_total` | counter |  | Plutus scripts the block rules evaluated whose result was evaluated ahead of the selection worker. | none |
| `scarab_plutus_ahead_miss_total` | counter |  | Plutus scripts the block rules evaluated with no result kept ahead for their script and budget. | none |
| `scarab_plutus_ahead_stale_total` | counter |  | Plutus scripts the block rules evaluated whose script and budget were evaluated ahead under another request. | none |
| `scarab_plutus_ahead_evaluated_total` | counter |  | Plutus scripts of queued blocks evaluated ahead of the selection worker and kept. | none |
| `scarab_plutus_ahead_skipped_total` | counter |  | Transactions with redeemers of queued blocks whose scripts were not evaluated ahead of the selection worker. | none |
| `scarab_plutus_ahead_not_kept_total` | counter | `reason` | Plutus scripts of queued blocks not kept ahead of the selection worker, by reason: not started as the worker reached their block (`Abandoned`), the bounds full (`Full`), no verdict (`Unanswered`), a failure holding a term of the machine (`Retaining`). | none |
| `scarab_plutus_ahead_blocks_unspeculated_total` | counter | `reason` | Queued blocks whose scripts were not speculated ahead of the selection worker, by reason: the speculator's queue full (`Dropped`), not a block of the tip's era with scripts to speculate (`Unread`), the speculation failed (`Failed`). | none |
| `scarab_plutus_ahead_collection_offered_total` | counter |  | Lookups of the block rules for a transaction's script collection that found one made ahead of the selection worker, which they take where it is their own. | none |
| `scarab_plutus_ahead_collection_miss_total` | counter |  | Lookups of the block rules for a transaction's script collection that found none made ahead of the selection worker. | none |
| `scarab_plutus_ahead_collection_scripts_total` | counter |  | Plutus scripts the block rules evaluated with the request a collection made ahead of the selection worker handed them, the collection being their own. | none |
| `scarab_plutus_ahead_hit_by_request_total` | counter |  | Plutus scripts the block rules evaluated whose result they found by the request itself, which a collection made ahead of the selection worker handed them. | none |
| `scarab_plutus_ahead_collected_total` | counter |  | Collections of the scripts of queued blocks' transactions kept ahead of the selection worker. | none |
| `scarab_plutus_ahead_collections_full_total` | counter |  | Collections of the scripts of queued blocks' transactions not kept ahead of the selection worker, the bounds full. | none |
| `scarab_plutus_ahead_reached_total` | counter | `stage` | Blocks the selection worker reached, by where the speculation of their scripts was: in the speculator's queue (`Queued`), being read and collected (`Preparing`), its scripts being evaluated or waiting to be (`Evaluating`), done (`Done`), never asked for or gone (`Unasked`). | none |
| `scarab_preverify_ahead_hit_total` | counter |  | Blocks the selection worker prepared whose signature checks were made ahead of it, while queued. | none |
| `scarab_preverify_ahead_joined_total` | counter |  | Blocks the selection worker prepared while their signature checks were being made ahead of it. | none |
| `scarab_preverify_ahead_miss_total` | counter |  | Blocks the selection worker prepared whose signature checks were not made ahead of it. | none |
| `scarab_preverify_skipped_total` | counter |  | Blocks the selection worker prepared without asking for their signature checks, the verification cache holding every verdict of them. | none |
| `scarab_block_pool_bodies` | gauge |  | Received bodies the block pool holds in memory (with a received log, only until their admission is processed). | none |
| `scarab_block_pool_body_bytes` | gauge |  | Bytes of the received bodies the block pool holds in memory. | none |
| `scarab_replay_blocks` | gauge |  | Stored blocks applied again at the start (so far, then in total). | none |
| `scarab_replay_seconds` | gauge |  | Time spent applying the stored blocks again at the start. | none |
| `scarab_node_phase` | gauge | `phase` | 1 for the phase the start has reached (Restoring, Replaying, Following), 0 for the others. | none |
| `scarab_replay_target_block` | gauge |  | Block number of the immutable tip, where the replay of the stored blocks ends. | none |
| `scarab_replay_target_slot` | gauge |  | Slot of the immutable tip, where the replay of the stored blocks ends. | none |
| `scarab_replay_block` | gauge |  | Block number of the last stored block reported as applied again (every progress interval). | none |
| `scarab_replay_slot` | gauge |  | Slot of the last stored block reported as applied again (every progress interval). | none |

### Scheduling (D8)

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `scarab_scheduling_timer_samples_total` | counter |  | Timer samples taken by the scheduling monitor. | none |
| `scarab_scheduling_timer_lateness_max_seconds` | gauge |  | The latest a timer fired beyond its due time, since the start. | none |
| `scarab_scheduling_timers_late_total` | counter | `over_ms` | Timers that fired more than `over` milliseconds late. | none |
| `scarab_cpu_steps_total` | counter |  | CPU-bound steps run on the follower's pool. | none |
| `scarab_cpu_longest_step_seconds` | gauge |  | The longest CPU-bound step, since the start. | none |

### The JVM and the process

| Metric | Type | Labels | Meaning | cardano-node 11.1.3 |
|---|---|---|---|---|
| `jvm_memory_bytes_used` | gauge | `area` | Memory in use, by area. | `cardano_node_metrics_RTS_gcLiveBytes_int` (GHC) |
| `jvm_memory_bytes_committed` | gauge | `area` | Memory committed by the JVM, by area. | none |
| `jvm_memory_bytes_max` | gauge | `area` | Most memory the JVM may use, by area (-1 when unlimited). | none |
| `jvm_gc_collections_total` | counter | `gc` | Garbage collections, by collector. | `cardano_node_metrics_RTS_gcMajorNum_int` (GHC) |
| `jvm_gc_collection_seconds_total` | counter | `gc` | Time spent in garbage collection (approximate, as the JVM reports it), by collector. | none |
| `jvm_threads_current` | gauge |  | Live threads. | none |
| `jvm_classes_loaded` | gauge |  | Classes currently loaded. | none |
| `process_cpu_seconds_total` | counter |  | CPU time of the process (user and system), in seconds. | `cardano_node_metrics_Stat_cputicks_int` |
| `process_resident_memory_bytes` | gauge |  | Resident memory of the process, in bytes. | `cardano_node_metrics_Mem_resident_int` |
| `process_open_fds` | gauge |  | Open file descriptors. | none |
| `process_start_time_seconds` | gauge |  | Start of the process, in seconds since the epoch of 1970. | `cardano_node_metrics_node_start_time_int`, and `basicInfo` |
