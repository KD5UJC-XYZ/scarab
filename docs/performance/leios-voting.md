<!-- SPDX-License-Identifier: Apache-2.0 -->
# Leios voting on Musashi Dojo

Part of [Performance](../performance.md).

## 74. Vote-time endorser block validation on Musashi Dojo W49

On December 6–8, 2026, two pools on the public Musashi Dojo testnet recorded successful validation of the same endorser blocks (EBs). For the 857 matched EBs with at least 1,500 transactions in the closure, the median elapsed time was **80.7 ms on Scarab and 147.5 ms on the Haskell reference pool**. Scarab took less time on every one of those pairs. For the 363 closures with at most 255 transactions, the reference pool had the lower median, **23.1 ms against 26.5 ms**. The workload mix matters when quoting a single number from the dashboard. So does what the timers cover: they measure the elapsed time of vote-time validation, not the work each node did ([What the timers measure](#what-the-timers-measure)).

### Comparing like blocks

The primary sample pairs one successful validation on each node by EB slot and full 32-byte hash. Each row below uses exactly the same EBs for both nodes. Closure size counts all transactions the node applied in full or reapplied from an earlier validation. Both nodes reported the same total on every pair. Percentiles use the original durations with linear interpolation. The last column counts individual pairs in which Scarab recorded the shorter duration.

<!-- register:table perf-80.t1 -->
| Closure transactions | EBs | Scarab p50 (ms) | Reference p50 (ms) | Scarab p95 (ms) | Reference p95 (ms) | Scarab shorter |
|---|---:|---:|---:|---:|---:|---:|
| 1–255 | 363 | 26.5 | 23.1 | 72.3 | 64.8 | 99/363 |
| 256–1,499 | 206 | 58.9 | 79.7 | 95.5 | 147.2 | 201/206 |
| 1,500+ | 857 | 80.7 | 147.5 | 109.6 | 192.4 | 857/857 |
| All sizes | 1,426 | 71.9 | 130.7 | 105.9 | 186.0 | 1,157/1,426 |
<!-- /register -->

![Six elapsed-time histograms. The top row compares closure sizes. The bottom row shows a December 8 near-overlap, a sustained Scarab lead and a reference-pool lead.](../assets/musashi-eb-validation-w49.png)

All six histograms use the successful event’s native monotonic duration. The [comparison using the same trace events](#timing-between-the-same-trace-events) checks how sensitive the result is to where each node starts that timer.

The [six-panel data](../data/musashi-eb-validation-w49-panels.csv) give the counts in every 5 ms bin, including empty bins, and the UTC coverage of each panel. Each curve sums to 100% within its panel. The top row uses the 1,426 primary pairs. The [1 ms counts by closure size](../data/musashi-eb-validation-w49.csv) also include the earlier supplementary sample, labelled separately. In that file omitted bins have zero observations on both nodes. All bins include their lower bound and exclude their upper bound.

In 356 of the 363 small closures, both nodes reported reapplying every transaction. In this subset the medians were 26.8 ms on Scarab and 24.1 ms on the reference pool. The traces distinguish a full application from a reapplication. They do not identify which earlier check warmed a cache, which transactions used scripts, or how much CPU work each node did before its timer started. The size bands describe the workload seen here. They are not implementation thresholds.

### Comparing the December 8 traffic windows

The bottom row uses 625 EBs from three selected windows. Some also appear in the top row. Each timing difference below is computed on the same EB before taking the median.

- **14:27–16:00 UTC.** The median closure contained 75 transactions. Both pools reapplied every transaction on 207 of 209 EBs. Their durations were within 5 ms on 109 pairs. The median paired difference favored the reference by 4.5 ms.
- **16:00–18:00 UTC.** The median closure contained 1,533 transactions. Scarab recorded a shorter validation duration on all 350 EBs, with a median paired difference of 62.3 ms. That includes the 56 EBs where both pools reapplied every transaction, on which the median paired difference was 47.7 ms.
- **18:10–18:43 UTC.** The median closure contained 239.5 transactions. Both pools reapplied every transaction on all 66 EBs. The reference recorded a shorter validation duration on 55 of the 66 EBs. Across all 66, the median paired difference favored the reference by 9.2 ms.

For the traffic comparison, the reference relay retained bodies for 116, 173 and 36 matched EBs in the three windows, respectively. Sampling up to five evenly spaced transaction positions per available closure found redeemers in 564 of 572 sampled transactions in the first window and 170 of 180 in the last. In the middle window 864 of 865 sampled transactions were 1,301-byte transfers with one input, one output, one key witness, no mint and no redeemer. These samples describe the traffic. They do not measure script execution during the timed interval.

**Compare another node.** The [December 8 per-EB measurements](../data/musashi-eb-validation-w49-traffic.csv) contain the slot, full hash, timings in milliseconds and full-validation counts for both pools. Join your successful voting traces on `(eb_slot, eb_hash)` using the trace fields below. Select the window by EB slot time, with inclusive starts and exclusive ends. In panel order the slot intervals are [484020, 489600), [489600, 496800) and [497400, 499380). Convert your duration from seconds to milliseconds and compare only the EBs observed on both sides. Blank traffic-sample fields indicate an unavailable body.

### What the timers measure

Both pools ran on the same host. The measured builds were Scarab `5f1d7d1cb` and `cardano-node-testnet:rc-2026w49` (cardano-node `2d43d1c5`, ouroboros-consensus `d6856cd1`). The running containers each had a six-CPU quota and a 16 GiB memory limit. These are observations from a live shared host.

In Scarab `5f1d7d1cb`, the monotonic timer started before the call to the voter's validation function, which checked the announcing tip and obtained the data for validation. The reference looks up the body, closure and ledger state first, then starts its monotonic timer around `validateEndorserBlock`. Both emit the timed event when validation succeeds, before waiting for the voting window. Attempts that stop or fail before emitting the event are excluded. A successful validation counts even if the round later becomes stale or the pool never casts a vote. The measurements alone cannot establish a cause for the timing differences or show whether a vote reached the network by its deadline. Builds that include #1732 start the timer behind Scarab's `duration` field where the reference does, after the reads, and no longer tick the announcing block's state (#1677). Their `duration` values are therefore not directly comparable with the Scarab durations on this page. [Scarab timer](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosVotingRun.scala#L396-L406) · [Reference timer](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Voting.hs#L423-L447)

These durations are the elapsed time of a successful vote-time validation, not the work each node did for the block, and the measured Scarab build's also includes its tip check and data reads. A voting Scarab node, as the measured pool was, pre-validates in the background the closure transactions it fetches from a peer whose inputs are already on the chain (`LeiosPrevalidation`, an Improvement, #79). Its check reapplies a transaction for which it finds a validation tag when it reads its cache, and a tag that lands after that read is not used. The traces do not show which path supplied a tag: prevalidation, the mempool, the node's own forge or an earlier closure check. In the 16:00–18:00 window Scarab applied a mean of 208 transactions per EB in full inside its timer, and the reference pool 446 (medians 55 and 353.5). Inside its timer Scarab also uses an early cache lookup to choose the witness signatures it verifies in parallel before it applies the transactions in order. Neither duration is CPU time. Scarab's shorter duration also held where both pools reapplied every transaction ([the 16:00–18:00 window](#comparing-the-december-8-traffic-windows)), which these traces do not explain. Quote a comparison of these durations as vote-time elapsed time, together with this caveat.

### Timing between the same trace events

Both W49 voters answer the same protocol question: does this EB’s ordered transaction closure validate against the ledger state of its announcing block? Each emits a validation-start event before looking up the body and a success event after accepting the closure, before waiting to vote. These events give operators comparable start and end points even though the native timers start at different stages. [Scarab voting path](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosVotingRun.scala#L396-L410) · [Reference voting path](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Voting.hs#L391-L406)

To repeat the comparison on another pool:

1. Group Scarab’s `leiosEbValidating` and `leiosEbValidated`, or the reference voter’s `Leios.Voting.EbValidating` and `Leios.Voting.EbValidated`, by EB slot and full hash. Keep keys with exactly one start and one success per node in the retained traces. Exclude missing or repeated events instead of guessing which attempt a success belongs to.
2. On **each node separately**, subtract the start record’s `at` timestamp from the success record’s `at` timestamp and express the interval in milliseconds. Keep the success record’s monotonic `duration` (seconds × 1,000) alongside it. The timestamp interval includes trace and scheduling overhead and can be affected by a local wall-clock adjustment. Computing within each node avoids a dependency on clock synchronization between machines.
3. Match the nodes by slot and full hash, checking that both report the same closure transaction count. For each EB and either timing method, subtract Scarab’s interval from the reference interval. Take the median **of those paired differences**. A positive value means Scarab recorded the shorter interval.

The [per-EB durations for both timing methods](../data/musashi-eb-validation-w49-boundaries.csv) cover the 1,006 previously measured EBs for which both start and success events were recovered on both nodes from the December 6–7 archives and December 8 journal. Both columns below use exactly the same EBs in each row. The size bands partition the 1,006 pairs. The traffic windows revisit some of those pairs.

<!-- register:table perf-80.t3 -->
| Matched EBs | Pairs | Native median difference (ms) | Start-to-success median difference (ms) |
|---|---:|---:|---:|
| 1–255 transactions | 184 | −1.2 | +0.4 |
| 256–1,499 transactions | 184 | +20.4 | +21.5 |
| 1,500+ transactions | 638 | +63.6 | +66.2 |
| Dec 8, 16:00–18:00 UTC | 104 | +63.3 | +65.5 |
| Dec 8, 18:10–18:43 UTC | 66 | −9.2 | −7.7 |
<!-- /register -->

The large-closure result holds across both timing definitions. The small-closure median changes direction and stays within 1.2 ms of zero. For the 16:00–18:00 UTC claim, the native timer favored Scarab on 350 of 350 EBs. Both start events were recovered for 104 of those EBs, and Scarab recorded a shorter interval on all 104 under either definition. All 66 late-window EBs had complete events. The reference recorded a shorter interval on 55 using the native timers and on 50 using event timestamps. The 14:27–16:00 window had no pairs with all four events in this extraction.

**What this establishes.** Aligning the events compares elapsed time for the same successful voter operation. It does not show identical work inside the interval, acceptance or rejection on other inputs, or which pool was ready first in wall-clock time. To test functional equivalence directly, replay identical EB bytes against the same announcing block and ledger state, first with empty validation caches and then with the same individual transactions marked as validated. Compare acceptance and resulting ledger effects on valid closures. For a rejection, compare the failure stage and reason, and the first failing transaction index when the failure identifies one. For example, a missing reference discovered at finalization can reject the closure without identifying a failed transaction. Then compare timings. This live study did not run that controlled replay.

### Source coverage and reproduction

1. Select Scarab's `event=leiosEbValidated` and the reference pool's `Leios.Voting.EbValidated` trace. In the Scarab payload read `ebSlot`, `ebHash`, `duration`, `applied` and `reapplied`. In the reference payload read `data.slot`, `data.ebHash`, `data.duration`, `data.validated` and `data.reapplied`. Both durations are seconds. The reference kernel's similarly named event lacks the timed voting trace's duration.
2. Use the December 6–7 container archives and the December 8 journal through 18:10 UTC. The first and last matched primary events in the archival period were December 6 at 17:22 and December 7 at 01:29 UTC. In the journal they were December 8 at 14:03 and 18:07 UTC. The intervening interval lacks paired raw coverage in this extraction. Across the inputs, 1,429 distinct slot-and-hash keys occur on both nodes. Excluding three keys with repeated validation leaves **1,426 unique pairs**. Eight keys occurred only in the Scarab input and 696 only in the reference input.
3. For each pair, sum the two transaction counts on each side, check that the sums agree, and assign the size band shown above. For a 1 ms bin, take the floor of the decimal duration in seconds multiplied by 1,000. Count each side independently. The published CSV contains aggregate counts. The raw node traces are not published.
4. For the supplementary sample, use retained Scarab vote summaries from the same build before December 6 at 17:22 UTC. Each summary kept a slot, the first 16 hexadecimal characters of the hash, the recorded duration and both transaction counts. Match a single summary to a single reference timed event at the same slot and prefix, require an equal transaction total, and exclude full-trace pairs. No slot-and-prefix key mapped to multiple full hashes in the input. On all 1,434 overlapping Scarab keys with a summary and full trace, at least one event agreed exactly on duration and both counts. The supplementary pairs spanned 12:01–17:21 UTC on December 6. Their completion timestamps on the two nodes differed by less than four seconds.

The supplementary sample adds **694 distinct EBs**. The primary table and both rows of the figure use only full-hash pairs. The 1 ms CSV identifies the primary sample as `full` and this earlier sample as `summary`. The earlier observations show the same size-dependent pattern.

<!-- register:table perf-80.t2 -->
| Closure transactions | EBs | Scarab p50 (ms) | Reference p50 (ms) | Scarab p95 (ms) | Reference p95 (ms) | Scarab shorter |
|---|---:|---:|---:|---:|---:|---:|
| 1–255 | 129 | 14.0 | 13.1 | 36.2 | 38.8 | 40/129 |
| 256–1,499 | 46 | 62.1 | 100.1 | 87.0 | 145.9 | 44/46 |
| 1,500+ | 519 | 80.6 | 148.2 | 106.9 | 191.7 | 519/519 |
| All sizes | 694 | 76.8 | 141.1 | 104.4 | 186.5 | 603/694 |
<!-- /register -->

## 75. Vote-time EB validation by closure size on Musashi Dojo W49, December 10

On December 10, 2026, from 14:00 to 19:17 UTC, the two pools of [section 74](#74-vote-time-endorser-block-validation-on-musashi-dojo-w49) recorded successful validation of **761 matched EBs**. They ran the same builds, on the same host, with the same limits. Traffic alternated between two kinds of closure: up to 255 transactions, nearly all of them script transactions of about 9.6 KB, and 800 to 1,534 transactions, most of them transfers of about 1.3 KB. Another 19 closures held 290 to 744 transactions. On the 421 small closures the reference pool's median was **53.3 ms against Scarab's 74.3 ms**. On the 191 closures of 1,500 or more transactions Scarab's was **84.3 ms against 149.5 ms**. Both pools reached the same outcome on every matched EB. A replay of identical closures on an identical ledger state ([Replaying identical closures](#replaying-identical-closures)) reproduces both orderings outside the live pools. A profile of Scarab's check on a script closure shows that reading spent outputs and hashing their reference scripts on every reapplication take a large share of its time. The reference was not profiled, so this does not show how much of that work the reference avoids. The durations are elapsed vote-time validation, with the caveats of [What the timers measure](#what-the-timers-measure).

### Matched EBs by closure size

The pairs are formed as in section 74: one successful validation on each node, keyed by EB slot and full hash, with both nodes reporting the same closure size. They come from the host's journal, which held these records from 14:00:42 UTC on; the containers' own logs held less. Keys where neither node validated (33) or a node succeeded twice (1) are excluded. The paired differences subtract Scarab's duration from the reference's for each EB before taking the median, so a positive value means Scarab took less time. The start-to-success column uses the trace timestamps of [Timing between the same trace events](#timing-between-the-same-trace-events) on the pairs where all four events were recovered.

<!-- register:table perf-81.t1 -->
| Closure transactions | EBs | Scarab p50 (ms) | Reference p50 (ms) | Scarab p95 (ms) | Reference p95 (ms) | Scarab shorter | Native median difference (ms) | Start-to-success median difference (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 1–255 | 421 | 74.3 | 53.3 | 130.3 | 101.8 | 23/421 | −18.9 | −17.4 (420) |
| 256–1,499 | 149 | 96.3 | 142.7 | 148.9 | 200.1 | 140/149 | +42.3 | +44.0 (149) |
| 1,500+ | 191 | 84.3 | 149.5 | 120.5 | 189.4 | 191/191 | +59.4 | +61.8 (190) |
| All sizes | 761 | 83.5 | 92.1 | 130.3 | 174.2 | 354/761 | −2.2 | −0.7 (759) |
<!-- /register -->

![Two elapsed-time histograms for December 10. With up to 255 transactions per EB the reference pool's distribution sits lower; with 800 or more Scarab's sits lower.](../assets/musashi-eb-validation-w49-by-size.png)

![Timeline for December 10, 14:00 to 19:17 UTC: mempool size, each EB's validation time on both pools, and each EB's closure size. Scarab's validation time is higher while the closures are small script transactions and lower while they are large transfer closures.](../assets/musashi-eb-validation-w49-timeline.png)

Against section 74 the small-closure gap is wider: a median paired difference of −18.9 ms, against −1.2 ms on the 184 small-closure pairs of December 6–8 there. Both pools took longer on December 10's small closures than on those of section 74, and the reference less so. The closures differ between the days in more than size (number of inputs, scripts and redeemers rise together with bytes), so the change is not attributed to either node. The relay retained the bodies of 425 of the 761 matched closures. On those, the median closure of up to 255 transactions held 9,583 bytes per transaction, and the median closure of 1,500 or more held 1,301. Of 47 transactions sampled from the small closures, 44 carried redeemers; the 16 sampled from the large closures carried none.

**Compare another node.** The [December 10 per-EB measurements](../data/musashi-eb-validation-w49-dec10.csv) give, for each matched EB, the slot and full hash, the closure size and (where the body was retained) its bytes. They also give the full and reapplied counts on each node and both durations in milliseconds under both timing methods. Three further columns split Scarab's native duration ([Inside Scarab's timer](#inside-scarabs-timer)). Two give each node's time from validation success to Scarab's scheduled vote, and the last two give each node's outcome. Scarab's outcome is joined through the announcing block hash its votes carry. A blank field is a value the retained records do not give.

### Inside Scarab's timer

The measured pool also emitted a debug trace before each transaction it applied (`leiosEbTxApplying`, which rc-2026w51's `leiosEbTxValidated`, written after each, has replaced). That trace splits Scarab's native duration into the work before the first transaction, the transactions in order, and the work after the last one. The reference emits no comparable trace at its default severity, so only its total is shown.

![Left: median milliseconds before the first transaction and in the transaction loop for Scarab, and the reference pool's total, for both closure sizes. Right: milliseconds per transaction per EB, on a logarithmic scale against closure size.](../assets/musashi-eb-validation-w49-scarab-timer.png)

- **Before the first transaction:** a median of 20.2 ms on closures of up to 255 transactions, and 35.4 ms on 800 or more. In the measured build this covers the tip check, the store reads and the tick of the announcing state, which the reference does not perform. It also covers decoding the references and the whole closure, hashing every stored transaction, the announcement checks, the cache lookups, and gathering the spent outputs in parallel with warming the witness checks. [The tick](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosVoter.scala#L159-L196) · [Scarab's check](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosClosureCheck.scala#L520-L632)
- **The transactions in order:** a median of 51.7 ms and 51.2 ms. Each step asks whether to go on, emits the debug trace, and applies or reapplies one transaction on a blocking thread.
- **After the last transaction:** under 1 ms.

The reference decodes the EB and its closure, reads the closure's ledger entries, starts the re-builder and adds each transaction in order, then finalizes. A transaction with a validation tag goes in already validated. All of that falls inside its timer. [Reference validation](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Leios.hs#L185-L271)

Where both pools reapplied every transaction:

- **419 closures of up to 255 transactions.** Medians per transaction: 1.09 ms in all for Scarab, of which 0.31 ms before the first transaction and 0.76 ms in the loop. The reference, 0.76 ms for its whole timer.
- **66 closures of 800 or more.** Medians of 95.3 ms against 141.0 ms, which is 68 µs against 99 µs per transaction. Scarab's loop accounts for 42 µs.

On the large closures Scarab also applied fewer transactions in full inside its timer: 74,766 against 126,507 over the 321 EBs. Some of each closure was applied in full on 181 EBs for Scarab and 241 for the reference. On the small closures both pools reapplied every transaction of almost every EB.

### Outcomes and timing of the vote

Over the 24 hours to 19:17 UTC Scarab's logs held an outcome for 2,968 EBs. Scarab's votes are joined to their EBs through the announcing block hash. The reference's outcome was the same on 2,961. On 4 EBs Scarab did not vote (superseded) and the reference did. On 3 the reference left no record. None of the 4 is explained by validation time, and their cause is not established. On the 761 matched EBs both pools voted on 696, both declined 54 as superseded, and both declined 11 whose announcing block was no longer the tip.

Validation finished a median 2.39 s (Scarab) and 2.40 s (reference) before Scarab's scheduled vote, with 5th percentiles of 1.43 s and 1.35 s, on 760 matched EBs. The tens of milliseconds between the pools' durations did not decide any vote in this window.

### Replaying identical closures

The live timers cover different work on a shared host. To compare only the ledger work, real Musashi closures were replayed on the same ledger state in both implementations.

- **Input.** The input is a reference ledger snapshot of the relay's pool and real closures announced after it. The transactions are those the relay stored for each EB. The benchmark builds the EB's references from them, and those were checked to hash to the EB hash.
  - The transfer closures spend only outputs in the snapshot or made earlier in the same closure. They are checked at the slot after the snapshot.
  - The script closures spend outputs of later EBs and ranking blocks too. Before timing, the snapshot's UTxO was completed with those outputs (106 and 343), taken from their producing transactions. They are checked at their own slot. No other part of the state differs from the snapshot.
- **Scarab.** Scarab ran its closure benchmark at `5f1d7d1cb` (`ClosureBench`, #1462) with local additions: an export of the EB's references for the reference harness, and options that add the script closures' missing outputs and set their slot. Every transaction was marked as validated before, as live both pools reapplied every transaction of almost every small closure (on the large ones, of 66 of 321). The timed span is the closure check of the voter. It starts at the tick of the announcing state, which the reference does not perform, and covers decoding, hashing, the announcement checks and the transactions in order. The spent outputs come from memory in their stored form and are read into Dijkstra's types inside the span, as live. The step that asks whether to go on returns at once.
- **Reference.** The reference ran a harness on cardano-ledger `7e72138b`, the ledger of `rc-2026w49`, on the state the benchmark exported. It decodes the spent outputs before timing, so unlike Scarab's span its span holds no reading of outputs; how long the live reference takes to read its ledger tables depends on its storage backend and is not measured here. Its timed span decodes the EB and the closure, starts the re-builder, adds every transaction with its validation tag as the reference voter does, and finalizes.
- **Setup.** Both ran in containers of six CPUs and 16 GiB on another machine than the live pools, one at a time. Each was timed as the median of the second half of its runs.

<!-- register:table perf-81.t2 -->
| EB slot | Transactions | Closure | Scarab replay p50 (ms) | Reference replay p50 (ms) | Live Scarab (ms, applied in full) | Live reference (ms, applied in full) |
|---:|---:|---|---:|---:|---:|---:|
| 665280 | 1,524 | transfers | 40.5 | 89.8 | 121.6 (200) | 173.7 (300) |
| 665935 | 1,533 | transfers | 37.4 | 91.9 | 66.5 (0) | 164.0 (1,250) |
| 669633 | 1,533 | transfers | 38.4 | 95.9 | 115.1 (32) | 169.7 (18) |
| 674099 | 134 | script | 114.2 | 62.0 | 128.6 (0) | 83.1 (0) |
| 674130 | 150 | script | 106.7 | 65.8 | 134.5 (0) | 99.4 (0) |
<!-- /register -->

On the transfer closures the replay keeps the live ordering: Scarab's check takes 37–41 ms against the reference's 90–96 ms, for the same closure on the same state. Both replays take less time than the live pools did, by 29–81 ms for Scarab and 72–84 ms for the reference. The replays ran on another machine, reapplied every transaction, and leave out the store reads, the tip check, the step that asks whether to go on, the debug trace and the contention of a running node. A sampling profile of Scarab's check on EB 665935 (Java Flight Recorder, 1 ms, 800 runs) puts 71% of its samples in the transactions in order. Decoding the closure takes 13%, hashing the stored transactions 8%, gathering the spent outputs 4% and decoding the references 1%. Within the transactions, the rules' interpreter, UTxO lookups, byte comparisons and Blake2b hashing lead. On the script closures the replay keeps the live ordering too, reversed: Scarab's check takes 107–114 ms against the reference's 62–66 ms. A profile of Scarab's check on EB 674099 (1,500 runs) puts 90% of its samples in the transactions in order, and the split inside the loop differs from the transfer closure's:

- **Reading spent outputs.** 27% of the loop reads spent outputs from their stored form into Dijkstra's types, against 4% on the transfer closure. Most of it is the node's own read of each transaction's spent outputs, which runs twice per transaction: once for the batch's reference-script size and once for the re-build. Each read also hashes the reference scripts of the outputs it reads. [Reads](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/PoolLedger.scala#L601-L618) · [their use per transaction](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosClosureCheck.scala#L379-L386) · [the hash on reading](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraTxOut.scala#L150-L162)
- **Hashing reference scripts again.** 16% of the loop hashes the same reference scripts again inside the rules, where they collect the scripts a transaction provides. The transfer closure has none.
- **Script evaluation.** Evaluating scripts takes 2% of the loop, as expected when every transaction is reapplied.

Together these put roughly 40 of Scarab's 114 ms in reading outputs and hashing scripts, a figure of the same size as the 52 ms between the two replays. This is approximate: shares of samples are not exact shares of the median. It does not locate the gap. The reference was not profiled, and its span holds no reading of outputs, which the harness did before timing. So it shows where Scarab's time goes, not how much of that work the reference avoids. Builds that include #1747 read the outputs once per transaction and keep a stored script's hash with it (#1380): in later runs of the EB 674099 replay, on the build before these changes and on the build with both, the check's median went from 101.5 ms to 85.0 ms; those runs are not the table's.

With the cardano-node executable's runtime options (`-A16m -qg1 -qb1 -N2`, threaded) the reference harness took 104–114 ms on the transfer closures and 75–79 ms on the script closures. The table quotes its faster default runtime.

### Where the two designs differ

These are differences in the code at the measured revisions. The measurements above show where the two pools' times differ; they do not single out a cause.

1. **What the timer covers.** In `5f1d7d1cb` Scarab's timer also covers the tip check and the store reads, which the reference does before starting its own, and the tick of the announcing state, which the reference at `d6856cd1` does not perform at all. That adds to Scarab's duration on every EB; builds that include #1732 start the timer where the reference does.
2. **Work before the first transaction.** Scarab decodes the whole closure into Dijkstra's types, hashes every stored transaction, gathers the spent outputs and warms the witness checks before it applies the first transaction. The reference decodes each transaction eagerly as well, then reads its ledger entries. On small script closures Scarab's work before the loop alone was about 0.3 ms per transaction live, close to half the reference's whole cost per transaction.
3. **The cost of one reapplication.** On transfers Scarab reapplies a transaction for less than the reference does: live 68 µs for its whole timer (42 µs in its loop) against 99 µs for the reference's whole timer, and in the replay 37 ms against 92 ms for 1,533 transactions. On script transactions its loop cost about the reference's whole cost. The replay reproduces the script-closure gap without the store, the tip check or the debug trace. Scarab's profile shows a large share of its time in reading each transaction's spent outputs twice and hashing their reference scripts three times; with the reference unprofiled, it does not show how much of the gap that is ([Replaying identical closures](#replaying-identical-closures)).
4. **Which transactions arrive validated.** Scarab pre-validates in the background the closure transactions it fetches whose inputs are on the chain (`LeiosPrevalidation`, #79), and reads its cache some tens of milliseconds into its check. A tag that lands by then is used. On the large closures this left Scarab fewer transactions to apply in full, and the reference more.
5. **Each step of the loop.** Scarab asks whether to go on, emits its debug trace and moves to a blocking thread for every transaction. The reference reads a transactional variable, and its per-transaction trace is filtered by severity. The replay removes the first two from Scarab's span. On transfers the live loop took 42 µs per transaction and the replay's loop about 17 µs (71% of a 24 µs check). The difference, about 25 µs, suggests what they and the node's other work add; it is not a bound, as the replay ran on another machine.

Raw run artifacts (journal extracts, profiles and ledger snapshots) are not published. The reference harness ([`scripts/oracle/leios-testnet/bench/`](../../scripts/oracle/leios-testnet/bench/README.md)) and the benchmark's additions (`ClosureBench --export`, which writes the EB's references, and its `--extra` and `--slot` options, which add a closure's missing outputs and set its slot) are in the repository from #1747 on.

## 76. Vote-time EB validation on Musashi Dojo W49 after changes to Scarab's check, December 11

On December 11, 2026, from 09:58 to 17:43 UTC, the two pools of [section 74](#74-vote-time-endorser-block-validation-on-musashi-dojo-w49) recorded successful validation of **1,066 matched EBs**. The reference pool ran the build of section 75. Scarab's pool ran `d7247561a`, which changes three things in the vote-time check ([What changed in Scarab's check](#what-changed-in-scarabs-check)). Where both pools reapplied every transaction of a script closure, Scarab's check now costs about what the reference's does: **90.6 µs per closure KB against 90.2**, from trace event to trace event, where on December 10 it cost 110.6 against 82.7. The reference's figure rose mostly with the mix: December 11 had more very small script closures, and closures of 20 to 99 transactions cost it about the same on both days. Nearly all of Scarab's change is in its transaction loop. On closures of 800 or more transactions, all reapplied, Scarab took **55.2 µs per transaction against 92.5** (December 10: 68.2 against 100.7). The two pools reached the same outcome on 1,063 of the 1,066 EBs; on the other three, Scarab adopted the next ranking block before the reference pool did, and the vote fell between the two adoptions, or on one less than 1 ms after the reference pool's ([Outcomes and timing of the vote](#outcomes-and-timing-of-the-vote-1)). The traffic differed from December 10's (its script closures were smaller), and from this build on Scarab's own duration starts later ([What the timers measure](#what-the-timers-measure)), so the figures compared across the two days are the ones that both builds measure alike ([Against December 10](#against-december-10)).

### What changed in Scarab's check

The measured build ran from 23:14 UTC on December 10. Against `5f1d7d1cb`, the build of sections 74 and 75, three changes touch the vote-time check. None moves work out of the transaction loop: two remove work the loop did twice, and one changes where Scarab's timer starts.

1. **Each transaction's spent outputs are read once (#1380).** To re-build a closure the check needs, for every transaction, the size of the reference scripts of its spent outputs and the re-built state. Each was computed from its own reading of the stored outputs into Dijkstra's types, and each reading hashed the reference scripts it found. One reading now gives both. In section 75's profile of a script closure, reading spent outputs took 27% of the loop, most of it these two readings. [One reading for both](https://github.com/KD5UJC-XYZ/scarab/blob/d7247561a8af8162462eeee5ed90a4a78b377bed/node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/PoolLedger.scala#L744-L765) · [its use per transaction](https://github.com/KD5UJC-XYZ/scarab/blob/d7247561a8af8162462eeee5ed90a4a78b377bed/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosClosureCheck.scala#L384)
2. **A Dijkstra Plutus script keeps its hash (#1380).** The rules hashed each reference script again where they collect the scripts a transaction provides, 16% of the loop in the same profile. A Plutus script now computes its hash once and keeps it, as Dijkstra's native scripts already did. [The kept hash](https://github.com/KD5UJC-XYZ/scarab/blob/d7247561a8af8162462eeee5ed90a4a78b377bed/ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraScript.scala#L53-L58) · [given to the rules](https://github.com/KD5UJC-XYZ/scarab/blob/d7247561a8af8162462eeee5ed90a4a78b377bed/ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/era/dijkstra/DijkstraScript.scala#L139-L143)
3. **The timer starts where the reference's does (#1732, #1677).** The voter reads the EB's body and closure before its tip check, and times the check alone. It no longer ticks the announcing block's state, which the reference does not do. This changes what Scarab's `duration` covers, and removes the tick. [The voter's validation](https://github.com/KD5UJC-XYZ/scarab/blob/d7247561a8af8162462eeee5ed90a4a78b377bed/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosVoter.scala#L103-L135)

The first two are Optimisations under [REF-6](../design-rules.md#ref-6): nothing observable changes. On EB 674099, the script closure that section 75 replays, the replayed check went from 101.5 ms to 94.6 ms with the first and to 85.0 ms with both. The live pool ran both together, so the measurements here do not separate them.

### Matched EBs by closure size

The pairs are formed as in section 75, from the host's journal, which held these records from 09:58 UTC. The build's earlier hours were no longer in it. Keys where neither node validated (27), where a node succeeded twice (3) or where only Scarab validated (1) are excluded. A positive difference means Scarab took less time.

<!-- register:table perf-82.t1 -->
| Closure transactions | EBs | Scarab p50 (ms) | Reference p50 (ms) | Scarab p95 (ms) | Reference p95 (ms) | Scarab shorter | Native median difference (ms) | Start-to-success median difference (ms) |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| 1–255 | 506 | 13.8 | 12.9 | 40.6 | 44.6 | 166/506 | −0.7 | +0.0 (506) |
| 256–1,499 | 153 | 76.4 | 134.9 | 106.5 | 183.2 | 153/153 | +55.0 | +55.0 (152) |
| 1,500+ | 407 | 76.4 | 143.1 | 101.0 | 186.9 | 407/407 | +64.8 | +64.7 (407) |
| All sizes | 1,066 | 56.6 | 98.2 | 96.7 | 176.7 | 726/1,066 | +33.3 | +33.0 (1,065) |
<!-- /register -->

![Timeline for December 11, 09:58 to 17:43 UTC: each EB's time from start to success on both pools, and each EB's closure size. In the two phases of closures of about 1,500 transactions Scarab takes about 80 ms and the reference about 145 ms; in the phases of small closures the two run together.](../assets/musashi-eb-validation-w49-dec11-timeline.png)

Scarab's native duration starts after the reads from this build on, so its native column is not comparable with section 75's. The start-to-success column is: both builds emit their first and last trace events at the same points. The closures of up to 255 transactions held a median of 27 transactions and 6,582 bytes per transaction (309 of the 506 bodies retained). Of 63 transactions sampled from them, 41 carried redeemers. The larger closures held transfers of about 1.3 KB per transaction (35 sampled, none with redeemers), as on December 10. On the 545 closures of 800 or more transactions Scarab applied 111,364 transactions in full inside its timer and the reference 216,157. Some of each closure was applied in full on 325 EBs for Scarab and 411 for the reference.

**Compare another node.** The [December 11 per-EB measurements](../data/musashi-eb-validation-w49-dec11.csv) have the columns of [December 10's](../data/musashi-eb-validation-w49-dec10.csv). Scarab's `scarab_ms` there is the duration of the measured build.

### Against December 10

The comparison takes the EBs where both pools reapplied every transaction, and sets each figure against the closure's size. Scarab's figures come from its trace events: from the start of validation to the first transaction, from the first transaction to the last, and from start to success. Both builds emit those events at the same points, so the spans have the same end points on both days. The work inside them differs by the changes above: the loop reads outputs once and keeps script hashes, and the tick before it is gone. The reference's figure is its start-to-success span. Script closures are those whose retained body averaged at least 5 KB per transaction. Each cell is a median over the EBs of the row.

<!-- register:table perf-82.t2 -->
| Closures, all reapplied | Day | EBs | Median transactions | Median bytes per transaction (bodies retained) | Scarab before the first transaction | Scarab transactions in order | Scarab start to success | Reference start to success |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| Script, µs per KB | December 10 | 259 | 75 | 9,587 (259) | 31.7 | 77.0 | 110.6 | 82.7 |
| Script, µs per KB | December 11 | 204 | 26 | 8,147 (204) | 32.7 | 54.1 | 90.6 | 90.2 |
| 800+ transactions, µs per transaction | December 10 | 66 | 1,500 | 1,345 (30) | 24.8 | 42.1 | 68.2 | 100.7 |
| 800+ transactions, µs per transaction | December 11 | 118 | 1,519 | 1,307 (62) | 19.5 | 35.4 | 55.2 | 92.5 |
<!-- /register -->

![Script closures, all reapplied, time from start to success against closure size on December 10 and December 11, with a least-squares line for each pool. On December 10 Scarab's line lies above the reference's; on December 11 the two clouds overlap.](../assets/musashi-eb-validation-w49-dec11-script-before-after.png)

![Medians inside Scarab's span on December 10 and December 11, for script closures per KB and for closures of 800 or more transactions per transaction: the work before the first transaction and the transactions in order, against the reference's start to success. On script closures only the transactions in order shrink, from 77 to 54 µs per KB.](../assets/musashi-eb-validation-w49-dec11-inside-scarab.png)

- **Script closures.** Scarab's loop went from 77.0 to 54.1 µs per KB, 30% less, and its work before the first transaction stayed at about 32 µs per KB. The reference went from 82.7 to 90.2 µs per KB. The December 11 script closures were smaller (a median of 26 transactions against 75) and their transactions slightly smaller. Within either day bytes, transactions and inputs rise together, so the unit of the cost is not established. Taken by closure size ([below](#script-closures-by-size)), the reference's figure moved by 3% or less between 20 and 99 transactions, and Scarab's fell by 18 to 29% at every size (the row of 100 or more transactions holds 2 EBs on December 11). Section 75's replay of one script closure, on identical input, went from 101.5 to 85.0 ms for the whole check with both changes. On the 93 script closures of at least 30 transactions the start-to-success medians were 30.5 ms for Scarab and 32.5 ms for the reference, Scarab taking less time on 54.
- **Closures of 800 or more transactions.** Scarab's loop went from 42.1 to 35.4 µs per transaction, and its work before the first transaction from 24.8 to 19.5. These transfers have no reference scripts, so the second change does nothing for them. The reference went from 100.7 to 92.5 µs per transaction, so part of Scarab's change may be the traffic or the host.
- **Closures of at most 5 transactions.** Start to success took a median of 2.02 ms on Scarab and 2.28 ms on the reference (57 EBs), against 4.11 and 2.90 ms on December 10 (17 EBs).

#### Script closures by size

The script closures of the comparison, grouped by transactions per EB. Each cell gives December 10 / December 11. The figures are medians in µs per closure KB, from start to success unless the column says otherwise. The reference's own timer is its `duration`; the time outside it is the median of its start-to-success span less its `duration`. The last column is the median share of the reference's span during which Scarab's span was also running.

<!-- register:table perf-82.t3 -->
| Closure transactions | EBs | Scarab | Reference | Reference's own timer | Reference outside its timer (ms) | Share of the reference's span overlapped by Scarab's |
|---|---:|---:|---:|---:|---:|---:|
| 1–19 | 25 / 78 | 132.7 / 109.2 | 87.9 / 102.8 | 74.4 / 80.7 | 0.93 / 0.84 | 0.24 / 0.00 |
| 20–49 | 54 / 90 | 122.9 / 87.1 | 81.9 / 84.2 | 77.7 / 79.7 | 1.06 / 0.91 | 0.80 / 0.39 |
| 50–99 | 99 / 34 | 111.6 / 82.6 | 86.4 / 87.7 | 83.0 / 85.4 | 1.41 / 1.11 | 0.95 / 0.68 |
| 100–255 | 81 / 2 | 103.3 / 84.3 | 79.9 / 87.2 | 77.5 / 85.7 | 1.73 / 1.48 | 0.96 / 0.91 |
<!-- /register -->

Between 20 and 99 transactions the reference's figures moved by 3% or less, on its own timer and from start to success. Under 20 transactions both rose, its own timer by 8% and start to success by 17%. Its time outside the timer stayed near 0.9 ms there, so the rise is not a longer fixed cost; December 11's closures in that row were smaller (a median of 75 KB against 100), and any fixed part of the work weighs more per KB on a smaller closure. December 11 had more of these closures: 78 of 204 under 20 transactions, against 25 of 259. Over all script closures the reference's own timer moved from 79.2 to 80.9 µs per KB. The two pools share a host. Scarab's spans were shorter on December 11, so they overlapped less of the reference's, and the reference's figures did not fall as the overlap fell. As a comparison of two days with different traffic, the table gives no sign of an effect of the overlap on the reference, and cannot rule one out.

### Outcomes and timing of the vote

Of the 1,066 matched EBs, both pools voted on 977, both declined 67 as superseded and both declined 19 whose announcing block was no longer the tip. Scarab's votes are joined to their EBs through the announcing block hash, which the reference's vote record also carries. On 3 EBs the outcomes differ. In each, the next ranking block came 1 or 2 slots after the EB, and Scarab adopted it before the reference pool did. The table gives each node's adoption of that block in milliseconds from Scarab's scheduled vote, negative before it. The relay is the reference node that both pools take as their local root. The times and the reasons are those of the nodes' own traces: Scarab's `extended`, `leiosVoteScheduled` and `leiosNotVoted`, whose reason names the slot given here, and the reference nodes' `AddedToCurrentChain`, `Voted` and `NotVoted`.

<!-- register:table perf-82.t4 -->
| EB slot | Next block's slot | Scarab's scheduled vote (UTC) | Scarab adopted (ms) | Reference pool adopted (ms) | Relay adopted (ms) | Scarab | Reference pool |
|---:|---:|---|---:|---:|---:|---|---|
| 750065 | 750067 | 16:21:08.000 | −405 | −0.5 | +6.2 | Superseded (slot 750068) | TipDoesNotAnnounce |
| 750715 | 750716 | 16:31:58.000 | −1,316 | +374.5 | +368.1 | Superseded (slot 750717) | voted |
| 753200 | 753202 | 17:13:23.000 | −702 | +117.1 | +111.3 | Superseded (slot 753203) | voted |
<!-- /register -->

At its vote each pool declines if its selected chain has moved on from the EB's announcing block. On EBs 750715 and 753200 the vote fell between the two adoptions: Scarab had moved on and declined, and the reference pool, whose tip still announced the EB, voted. On EB 750065 the reference pool adopted the next block less than 1 ms before the vote, and both declined, with different reasons. Scarab's reason is that it had moved on to the election of a later slot (`Superseded`, with the slot it names in the table); the reference's is that its tip no longer announced the EB. That is the only difference in reasons: on the 86 matched EBs both declined, they gave the same reason each time, 67 times `Superseded` and 19 times that the tip no longer announced the EB. So the split more likely comes from that timing than from a difference in structure between the two voters; the voter's structure is tracked in #1677. Scarab had finished validating 1.8 to 2.2 s before the vote on all three, so validation time plays no part.

The relay adopted each block within 7 ms of the reference pool, so the reference pool's later adoption does not come from its path through the relay. Why both reference nodes adopted these blocks 0.4 to 1.7 s after Scarab is not established. All three EBs held closures of 1,398 to 1,533 transactions. Leads of this size are rare: over the 24 hours to about 18:10 UTC, about 4,100 blocks, Scarab's adoption time less the reference pool's had a median of −2 ms, with 10th and 90th percentiles of −61 ms and +29 ms. These come from the comparison's Prometheus histograms, which are not published, and their buckets limit the precision of the percentiles. Section 75 saw none among its matched EBs, and 4 among the 2,968 EBs of its 24-hour window where Scarab declined as superseded and the reference voted. Those were not re-examined: the retained records do not reach them.

Validation finished a median 2.38 s (Scarab) and 2.35 s (reference) before Scarab's scheduled vote, with 5th percentiles of 1.29 s and 1.19 s, on 1,065 matched EBs.

Raw run artifacts (journal extracts and ledger database reads) are not published.
