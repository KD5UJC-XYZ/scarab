<!-- SPDX-License-Identifier: Apache-2.0 -->
# Leios voting on Musashi Dojo

Part of [Performance](../performance.md).

## 74. Vote-time endorser block validation on Musashi Dojo W49

On December 6–8, 2026, two pools on the public Musashi Dojo testnet recorded successful validation of the same endorser blocks (EBs). For the 857 matched EBs with at least 1,500 transactions in the closure, the median elapsed time was **80.7 ms on Scarab and 147.5 ms on the Haskell reference pool**. Scarab took less time on every one of those pairs. For the 363 closures with at most 255 transactions, the reference pool had the lower median, **23.1 ms against 26.5 ms**. The workload mix matters when quoting a single number from the dashboard.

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

The [six-panel data](../data/musashi-eb-validation-w49-panels.csv) give the counts in every 5 ms bin, including empty bins, and the UTC coverage of each panel. Each curve sums to 100% within its panel. The top row uses the 1,426 primary pairs. The [1 ms counts by closure size](../data/musashi-eb-validation-w49.csv) also include the earlier supplementary sample, labelled separately. In that file omitted bins have zero observations on both nodes. All bins include their lower bound and exclude their upper bound.

In 356 of the 363 small closures, both nodes reported reapplying every transaction. In this subset the medians were 26.8 ms on Scarab and 24.1 ms on the reference pool. The traces distinguish a full application from a reapplication. They do not identify which earlier check warmed a cache, which transactions used scripts, or how much CPU work each node did before its timer started. The size bands describe the workload seen here. They are not implementation thresholds.

### Comparing the December 8 traffic windows

The bottom row uses 625 EBs from three selected windows. Some also appear in the top row. Each timing difference below is computed on the same EB before taking the median.

- **14:27–16:00 UTC.** The median closure contained 75 transactions. Both pools reapplied every transaction on 207 of 209 EBs. Their durations were within 5 ms on 109 pairs. The median paired difference favored the reference by 4.5 ms.
- **16:00–18:00 UTC.** The median closure contained 1,533 transactions. Scarab recorded a shorter validation duration on all 350 EBs. The median paired difference was 62.3 ms, and it was 47.7 ms on the 56 EBs where both pools reapplied every transaction.
- **18:10–18:43 UTC.** The median closure contained 239.5 transactions. Both pools reapplied every transaction on all 66 EBs. The reference recorded a shorter validation duration on 55 of the 66 EBs. Across all 66, the median paired difference favored the reference by 9.2 ms.

For the traffic comparison, the reference relay retained bodies for 116, 173 and 36 matched EBs in the three windows, respectively. Sampling up to five evenly spaced transaction positions per available closure found redeemers in 564 of 572 sampled transactions in the first window and 170 of 180 in the last. In the middle window 864 of 865 sampled transactions were 1,301-byte transfers with one input, one output, one key witness, no mint and no redeemer. These samples describe the traffic. They do not measure script execution during the timed interval.

**Compare another node.** The [December 8 per-EB measurements](../data/musashi-eb-validation-w49-traffic.csv) contain the slot, full hash, timings in milliseconds and full-validation counts for both pools. Join your successful voting traces on `(eb_slot, eb_hash)` using the trace fields below. Select the window by EB slot time, with inclusive starts and exclusive ends. In panel order the slot intervals are [484020, 489600), [489600, 496800) and [497400, 499380). Convert your duration from seconds to milliseconds and compare only the EBs observed on both sides. Blank traffic-sample fields indicate an unavailable body.

### What the timers measure

Both pools ran on the same host. The measured builds were Scarab `5f1d7d1cb` and `cardano-node-testnet:rc-2026w49` (cardano-node `2d43d1c5`, ouroboros-consensus `d6856cd1`). The running containers each had a six-CPU quota and a 16 GiB memory limit. These are observations from a live shared host.

Scarab starts its monotonic timer before calling the voter's validation function, which checks the announcing tip and obtains the data for validation. The reference looks up the body, closure and ledger state first, then starts its monotonic timer around `validateEndorserBlock`. Both emit the timed event when validation succeeds, before waiting for the voting window. Attempts that stop or fail before emitting the event are excluded. A successful validation counts even if the round later becomes stale or the pool never casts a vote. The measurements alone cannot establish a cause for the timing differences or show whether a vote reached the network by its deadline. [Scarab timer](https://github.com/KD5UJC-XYZ/scarab/blob/5f1d7d1cb03590d1500a7fe8f2413157639579e5/node/src/main/scala/xyz/kd5ujc/scarab/node/LeiosVotingRun.scala#L396-L406) · [Reference timer](https://github.com/IntersectMBO/ouroboros-consensus/blob/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Voting.hs#L423-L447)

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
