<!-- SPDX-License-Identifier: Apache-2.0 -->
# Relay and mempool

Part of the [compatibility matrix](../compatibility.md); the register entry is `relay-and-mempool` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: pure `MempoolState`, TxSubmission2 both roles, typed rejections; in every era from Shelley to Conway the pool holds the transactions of the era of its ledger, the tip's state ticked to the slot after it, and TxSubmission2 carries the hard-fork combinator's `GenTx` and `GenTxId` of every Shelley-based era under the era's index, each transaction read by its era's decoders; a peer's transaction of another era is taken as a local client's is, as the selected reference build does (#934; `EraMempoolSuite`). From Shelley to Babbage, as in Conway, the pool judges a transaction by its era's rules on its era's types (the era's `ApplyTx`, LEDGER at the root; #85): read by the era's decoders, measured by the era's first measure, applied again on a new tip as the selected build's consensus applies it, brought into a later era by the era types' translations (11.1) or the era's decoders (11.2, Leios), and refused with the era's `ApplyTxError`, written from the era failures as the reference writes them (a wrong network's bootstrap addresses written again and counted once, in Conway too; an Alonzo output of lovelace only with its address written again; Babbage's measure over its execution units in the reference's nesting; an Alonzo V1 missing input without the context's translation failure; a sum past 64 bits whole; `LedgerFailureCborSuite`); against the flat pool it replaced, the same verdicts, ledger states and refusal bytes on every pre-Conway case of the refusal corpus and on crafted admissions and revalidations (`EarlierMempoolDifferentialSuite`, `EraMempoolSuite`). A Conway transaction kept across a rollback into Babbage keeps its ticket's reference-script charge, as the reference's does. A Byron `GenTx` or `GenTxId` from a peer ends the connection. The reference decodes both: it takes a Byron `GenTxId` as any other id, compared by its hash whatever the era (`AcrossEras.hs:167-181`, ouroboros-consensus `82ecba32`), for its lookups and requests, and refuses a Byron `GenTx`, the transaction, with the era mismatch

## Evidence

unit/property (held transactions always apply in order, byte accounting, tickets; the measure refusals `MaxTxSizeUTxO`, `ExUnitsTooBigUTxO` and `ConwayTxRefScriptsSizeTooBig` before the ledger rules, and each component of the capacity vector as the binding one); devnet `relay` (203/203 transactions via the Scala mempool into pool blocks) and `pool`

The Stage 6c cases in `EraMempoolSuite` send a recorded Dijkstra transaction through each production
TxSubmission2 decoder and check its body ID. Witness key 8 distinguishes release 11.1 from 11.2 and
Leios. Native `cardano-cli dijkstra transaction txid` runs on 11.1.3, 11.2.1 and Leios
(`b004fe0c`) supply the witness and auxiliary metadata verdicts. For a metadata byte string with one chunk
that is itself chunked, 11.1.3 returns the original body ID and the two newer readers refuse it.
The unknown auxiliary key and competing body-error cases are native refusals on all three builds.
The suite also checks ticket identity when a transaction leaves and re-enters the mempool.

## Explicitly unchecked or unconfirmed

Release-build Dijkstra coverage here exercises the wire codec. The reference relay scenario exercises a
Conway ledger. Standalone decoding has a bounded input view and can report a different refusal from the
live mux for an oversized queued batch. [Issue #934](https://github.com/KD5UJC-XYZ/scarab/issues/934)


full successor-slot ticking includes epoch transitions, pending rewards, treasury and adopted parameters (H4/#40); ordered rollback revalidation matches the native current-entry policy, with no automatic block-transaction resurrection and no persistent seen-ID suppression of later re-offers; admission waits for room as the reference does (two FIFO lines, local clients ahead of peers, cancelable; tests `MempoolBackpressureSuite`, [IN-82](../implementer-notes.md)), per-client mempool admission fairness beyond that remains roadmap G5-F1; network resource bounds are recorded in [G5](../design/network-limits.md)

## Validation time limits

The mempool times the validation of a new transaction and applies the reference's three limits, `MempoolTimeoutSoft`,
`MempoolTimeoutHard` and `MempoolTimeoutCapacity` ([configuration](../running/configuration.md); defaults 1 s, 1.5 s
and 5 s, on by default as cardano-node 11.1.3 passes them, `Node/Run.hs` 388-392), as `doAddTx` and `pureTryAddTx` do
(ouroboros-consensus `82ecba32` `Mempool/Update.hs` 205-451; the same at `808e4005`, 207-454):

- **What is timed:** `Clock[F].monotonic` around the second measure, the capacity in all its components, the capacity
  of time and the ledger rules, scheduling and collection included; not the wait in line, the state lock, the first
  measure or the read of the UTxO entries.
- **Soft:** a validation that finished after strictly longer than the soft limit is refused, whatever its result and
  whoever submitted it, where the era of the pool's ledger has an error for it: only Conway's (`mkMempoolApplyTxError`,
  `shelley` `Shelley/Eras.hs` 169-220; none from Shelley to Babbage, and none in Dijkstra), and under the `12.0` build
  Dijkstra's too, its `MempoolFailure` of the same text (ouroboros-consensus `ea09ca5b`, `Shelley/Eras.hs` 322-323). The
  refusal in Conway is
  `ConwayMempoolFailure` with the reference's text, `MempoolTxTooSlow (<duration>) <txid>`: the duration as Haskell
  shows a `DiffTime` (`1.234567891s`) and the id as the hard-fork combinator shows the submitted transaction's
  (`HardForkGenTxId {getHardForkGenTxId = S (S (... (Z (WrapGenTxId {unwrapGenTxId = txid: TxId {unTxId = SafeHash
  "<hex>"}}))...))}`). A peer's refused transaction ends nothing.
- **Hard:** the validation runs under `Sync.interruptible`; at the limit its cancellation is requested by interrupting
  its thread, and it completes cooperatively: the evaluator the mempool is given
  ([`ScarabEvaluator.interruptible`](../../plutus/src/main/scala/xyz/kd5ujc/scarab/plutus/ScarabEvaluator.scala)) polls
  for the interrupt once every 200 counted steps of the machine, and decoding, weighing, building a script's context
  and a single builtin call are not interrupted mid-way, so the cut-off returns once the validation reaches its next
  poll or its end. A local client's Conway transaction is then refused as above, and under the `12.0` build its
  Dijkstra transaction too (ouroboros-consensus `ea09ca5b`, `Mempool/Update.hs` 283-292), the connection staying open;
  otherwise (a peer's, or in an era without such an error) the submitter's connection ends, as `ExnMempoolTimeout`, which no rethrow policy names, ends the
  reference's, and the node goes on. The limit is taken as the reference's runtime takes it: floored to
  microseconds and narrowed to 64 bits (io-classes 1.8.0.1 `MonadTimer/SI.hs` 43-49, 262), negative being none and
  zero a cut-off before the validation starts; a limit past 292 years is not distinguished from none.
- **Capacity:** each held transaction records how long its validation took, which revalidation keeps; while the held
  transactions took longer than the capacity together, a new transaction waits for the pool to change (one
  transaction can take them past it), after the second measure and the room in every component and before the rules.
  This is the wait of `11.1` and `11.2` (`Mempool/Update.hs` 423-426 at `82ecba32`, 426-429 at `808e4005`) and of the
  Leios build at rc-2026w49 (426-429 at `d6856cd1`, its node passing the timeouts as the releases do, cardano-node
  `2d43d1c5` `Node/Run.hs` 413-416); rc-2026w44's had none at admission (433-438 at `2416493b`).
- **No verdict:** a validation the rules or the evaluator give no verdict on (`RulesDefect`, `LedgerFailure.Unavailable`
  or `Unverifiable`) keeps its cause and its handling (the submitter's connection ends) however long it took: in the
  reference the exception escapes `timeout` and never meets the soft limit.
- **Order of the early refusals:** in Conway a duplicate of a held transaction is refused first among the rules, where
  the reference's MEMPOOL rule refuses it, so it waits for room and for time as any other transaction. A transaction
  that does not reach the ledger's era is refused where the selected build refuses it: under `11.2` and the Leios
  build in its first measure, at once (`HardFork/Combinator/Mempool.hs` 357-362 at `808e4005`); under `11.1` it
  measures nothing, waits as any other and is refused by the rules in the timed step (371-376, 416-421 and 501-506 at
  `82ecba32`), so it can be refused as too slow, naming the era it came in.
- **Reporting:** a refusal is a `mempoolRejected` line with reason `TooSlow` or `TimedOut`, a wait for time a
  `mempoolWaiting` line; `cardano_node_metrics_txsMempoolTimeoutSoft_counter` and `..._txsMempoolTimeoutHard_counter`
  count them as the reference's do ([metrics](../running/metrics.md)).
- **Evidence:** `MempoolTimeoutsSuite` (the soft boundary from either source, a late refusal of the rules, the reply's
  bytes and text, a cut-off per source and era, the capacity's wait and release under every build,
  durations kept through revalidation, and the audit's G2 `hashToGroup` loop cut off at the hard limit through the
  node's own timing with the pool left empty, a no-verdict failure past the soft limit, a duplicate's and an era
  mismatch's place under each build);
  `MempoolMeasureSuite` and `MempoolBackpressureSuite` (a duplicate waits for room); `ConfigSuite` (all, none, `null`,
  some, values aeson refuses, the microsecond floor); `CekStopSuite` and `InterruptibleEvaluatorSuite` (an
  evaluation's verdict and budget unchanged until it is stopped: on the 945 programs of the 1,009 conformance cases of
  plutus 1.71.0.0, the other 64 being the reference's parse refusals, which the suite checks are refused, and on the
  boundary corpus).
- **Not checked:** a capture of the reference's refusal text (the text was read from the derived `Show` instances,
  not executed); the duration in it is each node's own measurement, so it never compares exactly (the
  [campaign's Q7](../design/differential-campaign.md#10-risks-and-open-questions)). How far past the hard limit a
  validation runs before it stops: GHC delivers the reference's `timeout` at the computation's next allocation,
  Scarab's at the validation's next poll, so a long builtin call or context construction finishes first.
- **Gaps:** under `11.1`, a transaction of an era whose transactions the pool does not take (Byron, whose payload is
  read whole but whose id is not derived, and Dijkstra) has no id the pool can show, so where the reference refuses it
  as too slow, Scarab refuses it with the era mismatch, or ends a local client's connection when the hard limit cuts it
  off. This shows when the era check of such a submission takes longer than the soft limit: rare, but possible at the
  default limits, as when a pause of the runtime falls in it.
- **Forging snapshots on the Leios build.** The forger takes the pool's transactions once for each
  block, as ouroboros-consensus `ee9649b0` does (`Mempool/Query.hs:38-188`): it applies them again in ticket
  order on the ledger of the slot, also when the pool is already at that tip and slot, in steps of 100. The
  snapshot ends when no transaction is left, when the ranking block and its endorser block are full, or
  when the time limit is reached. The clock is read before each step, so a step in progress completes, and the
  forger then has the prefix reached. A transaction that no longer applies takes no room and stays in the pool. At
  the pool's own tip the inputs are the values the pool has read already; at another tip each step reads its
  own from the store.
  The limit is the time left until the slot for a block prepared ahead of it, none if the slot has begun, and
  100 ms for a block forged without preparation, which announces no endorser block and so ends once the
  ranking block is full (`NodeKernel/Forge.hs:336-345, 728-753`). `MempoolTimeoutCapacity` no longer enters it. The debug event
  `Mempool.GetSnapshotFor` gives the limit, slot, tip, duration, steps and outcome (`Tracing/Consensus.hs:1258-1267`).
  A Shelley through Babbage snapshot reads its inputs from the store at every tip. Where it would hold an
  output of a later era than the slot's, the block takes the release builds' selection instead, an approved
  Deviation in the [decisions register](../decisions/reference-fidelity.md).
  It takes that selection too if the store has moved past the block's predecessor, which needs the chain to gain more
  than `k` blocks between choosing the predecessor and reading the store. The reference cannot meet this: its forker
  holds the predecessor's state from the start (`NodeKernel/Forge.hs:303-310`).
  The release builds apply every held transaction again with no time limit, as their consensus does.
  `SnapshotForSuite` runs the five cases of the reference's `Test/Consensus/Mempool/Query.hs` and its
  `unit_preparingFillsBlockThenEb`, and the edges of the capacities and the limit; `MempoolStoreSuite` checks the
  three builds and the event. The reference also derives gauges and counters from the event. Scarab writes it
  in the debug log only.
- **Prepared forging on the Leios build.** After processing a known slot, the node looks one slot
  ahead, or not at all where `PreparedForging` is false (true by default; cardano-node `644be620`
  `Configuration/POM.hs:451, 877-878`, `Run.hs:439-442`; ouroboros-consensus `ee9649b0`
  `NodeKernel/Forge.hs:109-114, 175-177`). For a led slot it prepares
  once, on the tip of that moment: if another tip is the block's predecessor at the slot, the block is forged
  without the preparation (`NodeKernel/Forge.hs:281-305, 755-772` at `ee9649b0`; rc-2026w49 started over). If preparing
  runs past the slot, the block is still forged for it, late, before any later slot is looked at
  (`NodeKernel/Forge.hs:125-127, 165-173`). Under every build, credentials that a reload installs sign no slot
  before the one they came into force in: a reload ends the reference's forging thread, and the one it starts begins
  at the current slot (`NodeKernel.hs:836-844`, `NodeKernel/Forge.hs:150-161` at `ee9649b0`), or at the next slot
  its clock can know. The reference may then forge that current slot again where Scarab has given it up, because the
  VRF key changed or the reload came between signing and handing over
  ([#1811](https://github.com/KD5UJC-XYZ/scarab/issues/1811)). The preparation takes one forging
  snapshot: a transaction that arrives later waits for another block, where rc-2026w49 kept taking them in until the
  slot. Slot onset ends the application of a closure. Preparation is used when the target slot, predecessor and
  installed credentials still match. A transaction that a selection prepared ahead of the slot has no
  verdict on leaves the pool once the attempt counts, under the approved withdrawal of
  [ADR 0017](../adr/0017-fibers-end-with-values.md#amendment-2026-10-28-no-verdict-on-our-own-block-or-the-forgers-tick-and-a-provider-failing-on-a-header),
  by its admission ticket in every era, so that one removed and admitted again since keeps its place.
  The earlier eras' selection at the slot's onset and the unprepared selections still withdraw by id
  ([issue #1811](https://github.com/KD5UJC-XYZ/scarab/issues/1811#issuecomment-8019151985)).
  The reference's snapshot removes nothing from the pool. `PreparedWithdrawalSuite` checks the withdrawals of the
  Conway and the Dijkstra preparations. The forger's use of a prepared selection's withdrawal has no
  test of its own yet
  ([issue #1573](https://github.com/KD5UJC-XYZ/scarab/issues/1573#issuecomment-7605889224)). A
  Dijkstra preparation reads the vote state's certificate once, on the tip it prepares on, before it
  takes in transactions. A certificate assembled after that read
  does not start the preparation over, so a block forged from a preparation that found none certifies
  nothing: the reference's preparation keeps the certificate it read and its forge uses it with no second lookup. A prepared certifying block can announce
  another EB with transactions validated after applying its certified closure. Where the closure is
  not held or does not apply, the block is an ordinary one, which certifies nothing. Where the slot
  begins before the closure is applied, the block carries the certificate with zero transactions and
  announces no EB (ouroboros-consensus `ee9649b0` `NodeKernel/Forge.hs:651-674`).
  A slot with no matching preparation gets an ordinary Dijkstra block of the pool's transactions: it reads no
  certificate, certifies nothing and announces no EB, whatever certificate and closure the node holds
  (ouroboros-consensus `ee9649b0` `NodeKernel/Forge.hs:288-357`; rc-2026w49's still certified). Release builds keep
  their existing forging path. See
  ouroboros-consensus `ee9649b0`, `NodeKernel/Forge.hs:222-357, 636-753`. `ScheduledForgerSuite` exercises lookahead, tip replacement, a
  preparation that runs past its slot, changes of the credentials meanwhile and the time each snapshot gets. `DijkstraCertifySuite` checks that a block forged at its slot without a preparation
  carries the pool's transaction, no certificate and no EB, where the node holds a certificate for its
  parent and the closure.
- **Loaded W49 comparison, 2026-12-08 (#1689).** The default `leios-regimes` run used one Scarab
  pool and four Haskell pools running cardano-node `2d43d1c5`. The [reference chain manifest](../../fixtures/dijkstra-devnet-w49/manifest.json) identifies the pinned image.
  The run submitted 997 padded transactions in 466 seconds with zero submission rejections.
  The original judge grouped epochs 1–3 and 4–5. The final W49 ledger seats the late wave
  at epoch 5. The original overflow totals also subtracted raw transaction lengths from measured
  mempool bytes. The retained summaries cannot establish corrected overflow counts or a verdict.
  Across the second group Scarab and the reference producers announced four and eleven EBs. All four
  reference nodes acquired both body and closure, voted and assembled a certificate for each of
  Scarab's four immutable-chain announcements (slots 4019, 4056, 4158 and 4173). Scarab traced
  36 fully prepared blocks and one partially prepared block across the run, including Conway.
  All five producers recorded 15 adaptive samples with a minimum scale of one. The first
  Scarab announcement in this run came in epoch 5. To reproduce,
  run the sbt task `node / runtimeClasspathFile` in the Docker build and run `scripts/devnet.py --name
  <name> leios-regimes`. The frozen Scarab `Forger.class` SHA-256 was
  `768cc77db692bb912e39a4f4d2d2c467e6f39e38e642912c39d759a7f45902d6`.
  A second run with slot-specific EB offer limits submitted 810 transactions in 452 seconds, with zero
  rejections. The same limitations apply to its original quorum windows and overflow counts.
  The reference producers announced nine EBs and
  Scarab announced one at slot 4046 (`ac9fbc352f6e9edc9bb0f786cbd531f0d6533319e78b76d5c4ff18f894cd74d8`).
  Each of the four reference nodes fetched its body and transactions, voted for it and observed its
  certification. The frozen Scarab `Forger.class` SHA-256
  was `1c235cac02a85af5d7619bd2ff269e5ed01dd97f875339543f90a579e4e78984`.
- **Cancellation:** a cancellation during the validation leaves the pool as it was; once a transaction is held, its
  state, the pool's version and the `mempoolAdded` event are separate steps, as before.

## Differences decided on 2026-11-14 (#956)

- A transaction id named twice in one `MsgRequestTxs` ends the connection (`TxSubmissionPolicy.bodies`). The TxSubmission2 outbound side of ouroboros-network `c45735a5`, which cardano-node 11.1.3 links, sends the transaction, while it is still in the mempool, once for each time the request names it. An approved deviation that follows ouroboros-network pull request [#5435](https://github.com/IntersectMBO/ouroboros-network/pull/5435) ([decisions](../decisions.md#networking-and-local-clients), [ADR 0008](../adr/0008-networking-mirrors-ouroboros-network.md#amendment-2026-11-14-the-re-pins-deviations-decided)).

## Synchronisation with the chain

The pool is validated again at a new tip from a watcher of its own (`MempoolSync`), as the reference's mempool is from
the watcher `openMempool` forks on the ledger tip (`forkSyncStateOnTipPointChange`, ouroboros-consensus `82ecba32` and
`808e4005`, `Mempool/Init.hs` 47-82; no module of `Storage/ChainDB/Impl` names the mempool). The follower's commit only
publishes the chain and never waits for the pool. The watcher looks once at start and then whenever the tip is not the
one it saw last, taking the latest (`runWatcher` and `blockUntilChanged`, `Util/STM.hs` 47-56 and 132-152), and the
pool reads the chain again once its state lock is held, as `implSyncWithLedger` reads the ledger in the step that
takes the pool's state (`82ecba32` `Mempool/Update.hs` 558-625): a revalidation that waited behind an admission applies
the chain as it is then, and none runs when the pool is at the tip. Its failure stops the node, as the reference's
linked thread does. Admissions stay serial under the state lock, as in the reference. Scarab's own logging of the
transactions that left the pool in a block (`mempoolAdopted`) reads the blocks the pool was not revalidated past from
the chain's volatile window; one in a block that is no longer volatile is reported with its reason (`mempoolDropped`),
as the reference reports every removed transaction (`TraceMempoolRemoveTxs`). Tests: `MempoolSyncSuite` (a
transaction holding the pool's lock holds back no commit, forged block's adoption, GSM comparison or state-query
acquire, and the pool catches up at the chain's tip once it lets go; a revalidation that waited never applies a tip
the chain has left, and the admitted transaction stays; the look at start and the coalescing; failures; a ScalaCheck
model of the blocks not seen). Unchecked: the reference's revalidation at `808e4005` runs off its state lock with a
bounded residual under it (`Mempool/Update.hs` 514-692); Scarab's revalidation holds the state lock throughout, as
`82ecba32` does (`Mempool/Update.hs` 544-625).
