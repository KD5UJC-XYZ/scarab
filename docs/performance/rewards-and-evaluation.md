<!-- SPDX-License-Identifier: Apache-2.0 -->
# Rewards, parallel Plutus and script decoding

Part of [Performance](../performance.md). The tables and listings are copied from the register [`docs/data/performance-log.json`](../data/performance-log.json) by `scripts/render_performance.py`.

## Bounded parallel Plutus after ordered preparation (D2, 2026-10-18)

[ADR 0018](../adr/0018-parallel-plutus-after-ordered-preparation.md) and the
[as-built design](../design/parallel-plutus.md) replace the earlier scope restriction on
cross-transaction Plutus evaluation. Ledger application remains ordered; only immutable evaluator
requests run concurrently. `--plutus-workers 1` retains the serial rules. The node default is
`min(4, availableProcessors)`, with at least one worker, shared across validation calls including
serial fast paths. The subsequent Preview acceptance for [#21](https://github.com/KD5UJC-XYZ/scarab/issues/21)
is complete and recorded in section 33.

**Dataset and binding.** A read-only capture of eight sealed preprod immutable chunks (6318–6325,
active chunk excluded) contains 7,674 blocks, 49,266 transactions and 32,324 redeemer-bearing
transactions, slots 136468829–136641596, blocks 5298878–5306551. Indexed CRCs, file SHA-256,
header BLAKE2b hashes, slots, block numbers and previous-header links were checked. Capture archive
SHA-256: `3a71ba315d3b17bd00e9f812113aa4a6d1748c506461fecd7a0d523c93618e7c`.
A larger initial capture failed with an I/O error on an older chunk; it produced no usable sample.
This window is the successful narrower capture, not a claim about the omitted data or a diagnosis
of that error.

The replay starts after snapshot slot 136511997/block 5300868/hash
`1f6f537bf2809a8bac92e4d64a9489fa97a5361afacdc0e70fe37a3bb8fe77e7`.
Snapshot file SHA-256: `4fc7424aa6439ef10727dd22425c198b51023fd0d6489c7cce83a9bb2ba36134`.
The snapshot checksum and decoded anchor were independently bound to the captured index/header;
its UTxO checkpoint is restored into a fresh scratch store. The remaining 5,683 blocks contain
43,061 transactions, 27,461 redeemer-bearing transactions across 3,875 blocks, 104,392 collected
requests and 104,388 reached evaluations. Two invalid-tag transactions stop four later scripts.
Only 225 blocks have UTxO dependencies; the graph also accounts for reference reads and
read-before-consume edges. No network sync, deployment or restart was needed.

**Prior evaluator-only experiment.** Every actual context was recorded during serial full-rule
replay, then bound back to its transaction's original body hash, slot and validity flag. Three
rotated rounds over the complete post-baseline window, keeping each transaction's first-failure
order and using dependency batches, gave median sums of per-block evaluator time:

<!-- register:table perf-30.t1 -->
| Concurrent transaction jobs | Evaluator time | Relative to 1 |
|---|---:|---:|
| 1 | 9.194 s | 1.00× |
| 2 | 6.326 s | 1.45× |
| 4 | 4.617 s | 1.99× |
| 8 | 3.798 s | 2.42× |
<!-- /register -->

All 329,532 transaction-result comparisons and 1,252,656 script-result comparisons matched,
including execution units, logs and typed failure payloads. These are prepared-request timings;
they exclude context construction and ledger application. A selected-heavy-block pilot gave larger
speedups and was not used for these claims. On this same post-baseline window, a structural
model weighted by declared execution-step budgets predicted 1.37×/1.47×/1.50× at 2/4/8 workers.
Those budgets are caps, not elapsed work; they were not used as scheduling weights.

**Environment and limits.** Linux x86-64, 24 logical host CPUs, about 139 GiB RAM; Docker JDK
21.0.11, Scala 3.3.8, sbt 1.10.7, Scalus 1.3.0. `scripts/sbtw` uses a 2 GiB maximum heap and
`-XX:ActiveProcessorCount=4`; eight jobs means eight admitted machines, not an eight-core JVM.
Shared-host measurements are not guaranteed throughput. The local, one-block recorder is the
performance-critical imperative exception: the earlier profile attributed 23% to the CEK workers
and the serial apply thread also held the remaining ledger work. A second complete rules pass would
repeat that work. The integrated comparison measures one preparation pass plus scheduling/landing,
rather than presenting the evaluator-only gain as a node gain.

**Integrated full-validation comparison.** Code `7ba8c7f3`, Docker JDK, the same capture and baseline
mounted read-only; `node/testOnly *PlutusReplaySuite` restored a fresh scratch store. Every block
first warmed the original pure serial interpreter, then each of three rounds rotated that interpreter
and 1/2/4/8-worker services within the block. This made 68,196 feature-versus-original complete mirror
state comparisons plus 17,049 repeated-original controls, all equal. The two invalid-tag transactions,
collateral effects, 104,388 reached script evaluations per pass, UTxO diffs, counters and non-UTxO
ledger/consensus state all matched. Total harness duration was 509.2 s; this includes repetitions,
comparisons, snapshot loading and store flushes and is not a throughput result.

Median sums of timed validation over the 5,683 blocks (three rounds):

<!-- register:table perf-30.t2 -->
| Interpreter / worker bound | Full validation | Round range | Speedup vs original serial |
|---|---:|---:|---:|
| Original serial | 34.649 s | 34.603–34.959 s | 1.00× |
| 1, exact serial rules with admission | 34.660 s | 34.647–34.922 s | 1.00× |
| 2 | 29.337 s | 29.327–29.757 s | 1.18× |
| 4 | 26.913 s | 26.895–27.050 s | 1.29× |
| 8 | 26.052 s | 26.045–26.235 s | 1.33× |
<!-- /register -->

Times include direct signature/header validation, HFC ticking, ordinary ledger rules, context
collection, worker admission/scheduling, ordered landing and store reads. File loading, result
comparison, context recording, snapshot loading and store flushes are outside the timed interval.
There is no ahead-of-rules verification cache or scheduling-statistics interpreter in this harness.
These are full block-validation timings on this window, not live follower throughput, network,
forging or whole-node latency measurements. Gains are smaller than the earlier evaluator-only result
because the remaining ledger work stays sequential. Eight workers improve only modestly over four
on this sample; the bounded default remains at most four. The final harness shared the host with
a private era-transition gate; condition order rotated within each block and round ranges are shown.
Pre-hardening replays are preserved separately and are not used for these numbers.

## 29. Reward-update shaping (#135)

**2026-10-19, baseline `7dfcded1` (merged #196), no runtime change.** The approximately 1.1 s
reward-update cost in section 10 was an older, loaded-host measurement. A fresh isolated profile
does not reproduce that absolute duration, but confirms that eager reward calculation concentrates
substantial work into one tick. The proposed incremental implementation and acceptance gates are
in [reward-pulser.md](../design/reward-pulser.md); #135 remains open.

**Inputs and method.** Read-only original Preview K1 snapshot files (the private K1
Preview sync's database, not published), sorted by filename; indices 1400, 1420 and 1449.
`LegacySnapshots.read` and `legacy.Mirroring.toMirror` load/convert each legacy snapshot, as the
boundary harness of section 16 does. Use the resulting `nes.es`, `nes.bprev`, epoch and Preview
globals to call the unchanged `Rewards.update`. Load, conversion, result hashing and Haskell
state encoding are outside timing. Each input warms update and trigger once, then runs 31
repetitions of update, ordinary tick, trigger tick and completed-state tick in that fixed order.

For the tick controls, clear only `nes.ru`: tick exactly at the start slot for the ordinary case
and at `start + 1` for the eager trigger. The completed-state control uses the snapshot's existing
completed update at `start + 2`. These are immutable, middle-epoch snapshot-derived workloads,
**not** replayed states immediately before the historical trigger block. No transaction bodies,
signature checks, complete block application or network work are measured. Legacy seeding and
the existing non-myopic gap remain; this is profiling, not a new Haskell-equivalence claim.

<!-- register:table perf-31.t1 -->
| Snapshot index / epoch | Accounts | Active stake credentials | Snapshot pools / block-producing pools | Reward accounts returned |
|---|---:|---:|---:|---:|
| 1400 / 1401 | 110,718 | 79,745 | 725 / 93 | 5,908 |
| 1420 / 1421 | 111,081 | 79,748 | 727 / 72 | 6,035 |
| 1449 / 1450 | 112,311 | 79,723 | 727 / 74 | 75,616 |
<!-- /register -->

Pool participation, stake distribution and the number of nonzero rewards matter; account count
alone does not explain these workloads' different costs. At `k = 432`, the reference formula
would choose **47 credentials per pulse** for all three. That is a work-item count, not a
measured pulse duration or a guarantee on the separate start/completion phases.

<!-- register:table perf-31.t2 -->
| Index | `Rewards.update` median / range (ms) | Trigger tick median / range (ms) | Ordinary tick median (ms) | Completed tick median (ms) |
|---|---:|---:|---:|---:|
| 1400 | 23.705 / 22.212–59.662 | 24.180 / 22.444–41.456 | 0.219 | 0.152 |
| 1420 | 25.525 / 22.727–44.033 | 25.614 / 22.874–42.534 | 0.221 | 0.162 |
| 1449 | 285.902 / 243.375–368.318 | 291.572 / 237.261–367.183 | 0.230 | 0.174 |
<!-- /register -->

The largest update's median current-thread CPU is 275.339 ms; the trigger's is 286.739 ms.
Its trigger/ordinary tick median ratio is about 1,270, **not a whole-block slowdown ratio**.
All 31 updates of each input produce the same encoded-state digest (93 stable outputs total).

**Setup and sampling.** Linux x86-64, WSL2 shared host, Docker `scarab-jdk:local`, JDK 21.0.11,
Scala 3.3.8, `--cpus 4 --memory 12g`, `-Xms3g -Xmx9g -XX:ActiveProcessorCount=4`, default G1,
network disabled, original database/config/cache mounted read-only. Image ID:
`sha256:c90140def52d2711644c85a81c9bf218ffbe5dc81003bfb866154c2da832af38`.
A separate reference devnet and other
sessions' sbt containers existed; host load before the run was approximately 2.8–3.4 on 24 logical
CPUs. The fixed condition order and limited warm-up mean these absolute times are diagnostic,
not an optimisation A/B or a universal latency estimate. An initial seven-repeat run of the same
recipe gave a largest update median 262.739 ms; the 31-repeat run above is the retained profile.

JFR `profile` settings with `stackdepth=256` yielded 4,315 execution/native samples overall;
383 retained a `ledger.rules.Rewards` frame. Of those, 168 included immutable `HashMap.get`,
159 had `Bytes.hashCode` as leaf, 146 included `Rational.apply`, and 92 included `BigInt.gcd`.
These overlapping, sampled stacks suggest pool lookup/hashing and rational normalisation as
targets for investigation. They do not attribute all elapsed time precisely: inlining can remove
the frame used by the filter, and loading, conversion and hashing appear elsewhere in the JFR.

**Reproduction and binding.** The private standalone test-side entry point is
`xyz.kd5ujc.scarab.node.differential.RewardProfile`; its source, exact Docker argument vector,
runner, class inventory, input/output log, analysis script and JFR are private run
artifacts, not published. Compile the standalone source against `node/Test/fullClasspath` from
the baseline, in the JDK image; invoke it with `<K1 db> <Preview genesis directory> 1400 1420 1449`.
Its algorithm is the load/convert and four timed calls described above, using `System.nanoTime`
and `ThreadMXBean.getCurrentThreadCpuTime`, then SHA-256 of
`HaskellState.encode(nes.copy(ru = Some(Complete(result))))` outside the timer. The profile used
an isolated copy of the previously gated #196 classes: all Scala source files match merged main
(`git diff 7dfcded1 38936f9b -- '*.scala'` is empty), and `Rewards.scala` SHA-256 is
`a5fb5ebea36fc908000e35bac89c9bd28b996dafec205f58ec049bf4ff6580bf`.

Input SHA-256, with exact snapshot names:

<!-- register:table perf-31.t3 -->
| Snapshot | SHA-256 |
|---|---|
| `snapshot-00000000000121083462-4605407.bin` | `79ce0874f6f8e1abb56a7d83e2ba49e5c0059ecd3bc07545fdaaa7d1d22b7172` |
| `snapshot-00000000000122811953-4664563.bin` | `745df2af04cdcacd4b17cc433e68c54e53bcb13c2e10377ac51ac7c93b3c9f38` |
| `snapshot-00000000000125318360-4756810.bin` | `5ce9ac8813202eb376c12f41f7d00d3c238c52458fb5eb6a77b5dfb364633545` |
<!-- /register -->

Artifact SHA-256:

<!-- register:table perf-31.t4 -->
| Artifact | SHA-256 |
|---|---|
| Standalone source `RewardProfile.scala` | `8c38916527bcb8a11dc8adba35de4f60588edb00decc3bde7ddc3deb0d4e58cc` |
| Baseline class inventory `class-manifest.json` | `a9ddd74851c5171075317d260fea4b7354a0e7d5fdf300f5784c854bc68e945f` |
| Exact invocation `command.json` | `f866809ddba0e3e235761409d26228ad522187932ba5ea2f5112383441062bc5` |
| Output `profile.log` | `66f6aaf22c46cbae2476ae381bce7e8fd8cad865561f3c3cdeb7fc089e2ac868` |
| Recording `rewards.jfr` | `994083d5f323fa3517aceccae49ac9a77e50d71e903e7016be3b73ad865d37ab` |
<!-- /register -->

The resulting-state digests for indices 1400/1420/1449 are respectively
`08da6612ee4a403ad358492b3ccde05199570ba1ff02d66d6c45978c8c63f2f2`,
`7f6cbc39c031526555749b0869aec8fd0cc3d11adc9983ac0fb193c338b0c9b5`, and
`a2912a1475bf177677e31589f4a9832116a5fe619706999851a8b7634ced936b`.


## 30. Incremental reward implementation (#135)

**Scope.** The [implemented machine](../design/reward-pulser.md) spreads member calculation over
reference-sized immutable prefixes. Two different measurements separate scheduling from ledger
admission: controlled API calls on the largest recorded Preview state, and authenticated replay
of the original blocks across the actual start/force/epoch boundaries. These are offline,
shared-host measurements, without a public-network sync.

The initial incremental candidate still allocated 18,942,352 bytes at normal completion to build
75,616 singleton reward sets and a replacement map. Nine warmed completion calls had a median
33.007 ms and maximum 46.676 ms. That measured work justified the pure `SingletonReward`
representation: each pulse stores a singleton set once, the recent map reuses it, and completion
widens the same covariant immutable map. The accumulated-entry CBOR remains one `Reward`; an
imported accumulated leader reward is accepted as the reference allows. No mutable cache,
second pulser or imperative exception was introduced.

**Controlled regular schedule.** The private `PulseProfile` loads the section 29 index 1449
state outside timing and calls `start`, every member pulse, and the final empty-source completion
call. It warms that whole sequence once per JVM and measures three subsequent sequences; three
rotated eager/pulsed pairs produce nine measured sequences per condition. The eager baseline is
main `7dfcded1`; the candidate runtime source is `bfcd4fd0`. The same Docker/JDK/heap/CPU settings
as section 29 apply. `ThreadMXBean` measures current-thread CPU and allocation; timings exclude
loading, encoding, digests, per-call sample bookkeeping and explicit GC. Each output's monetary
and attributed-reward digest must match after normalising only the existing non-myopic gap.
Explicit GC before and after each sequence measures the retained completed-result delta, rather
than node-wide peak memory. A separate untimed prefix probe samples retained heap while keeping
one current immutable state. Neither measures a full node's retained volatile rollback history.

Sources, exact Docker argument vectors, class/source inventories, hashes, stage samples and
analysis are private run artifacts, not published. The controlled-profile runtime binding is
`candidate-binding-singleton.json` (SHA-256
`c362e39ea9e4f2903b2830655902e6ad82e2b4c88506fe650863b4f8063ef55e`):
eight runtime source files and 10,783 compiled production files. The final edits were compiled
while uncommitted, then recorded by `bfcd4fd0`; generated build metadata can name the preceding
head. Independent source/class hashes bind the measured implementation.


This controlled profile is bound to the **pre-rebase, pre-import-validation** runtime above.
The paired block replay uses main `0b5dde8f` plus the subsequent typed refusal for invalid
imported relative stake; it has a separate binding. Final gate/rebase bindings are recorded
separately in the compatibility log. All nine largest-state output
digests agree with the baseline's `a2912a1475bf177677e31589f4a9832116a5fe619706999851a8b7634ced936b`.

<!-- register:table perf-32.t1 -->
| Controlled API condition | Wall median (ms) | Largest wall call (ms) | Current-thread CPU median (ms) | Allocation per sequence (MB) |
|---|---:|---:|---:|---:|
| Eager, one call | 265.582 | 335.810 | 264.547 | 332.297 |
| Start | 4.278 | 6.214 | 4.276 | 5.199 |
| Member pulse, 1,697 calls/sequence | 0.0717 | 0.269 | 133.884 summed across pulses | 249.234 summed across pulses |
| Normal completion | 15.990 | 19.299 | 16.011 | 8.066 |
| Pulsed, whole sequence | — | — | 154.660 | 262.500 |
<!-- /register -->

Stage medians are medians of the nine per-sequence values; the member wall median is the median
of each sequence's per-call median. CPU/allocation totals exclude instrumentation between calls.
The CPU ratio is 0.585 of eager and allocation 0.790, within the proposed total-CPU target. The
remaining completion reduction over all delivered rewards is linear, as in the reference. Its
15.99 ms median is real CPU work, not merely scheduler noise, and exceeded the original proposed
5 ms API completion target; the largest start call also exceeds 5 ms. On 2026-10-19 the owner
explicitly accepted this measured normal-completion result relative to the historical approximately
1.1-second reward update, superseding the proposed 5 ms API target. The separate whole-block tail
and total-CPU criteria remain; #135 has no remaining 5 ms follow-up requirement. This records an
explicit acceptance decision rather than silently changing reference timing or hiding the result.

A cheaper section 29 index 1400 control (79,745 captured credentials but only 5,908 rewarded
accounts) also completes the same 1,697-pulse schedule and reproduces its baseline digest. It is
a three-measured-sequence diagnostic pair, without the largest workload's three-pair rotation.
The regular completion calls are 1.57–1.82 ms; many zero member results avoid retained reward
allocation. This control demonstrates that captured credential count alone does not predict
completion cost.

The largest-state completed-result retained deltas are 9.984 MB eager and 10.061 MB pulsed (medians
of explicit-GC measurements). The untimed prefix probe observes incremental retained heap rising
from 0.112 MB at start through 2.566/5.094/7.619/10.123 MB after 425/850/1,275/1,697 pulses, then
10.144 MB after completion; eager completion in that separate probe retains 10.020 MB. These are
sampled deltas with one current reward state and the input snapshot retained. They are not an
upper bound on peak live heap, a volatile-history benchmark or a full-node soak result.

Private reproduction uses `PulseProfile.scala`, `run-micro-singleton.py` and
`run-micro-cheap.py`; the separate untimed probe is `RewardMemoryProfile.scala`/`run-memory.py`.
The input names and hashes are in section 29. `micro-singleton-summary.json` retains all rounds,
stage summaries and output-log hashes; exact Docker argument vectors are in
`micro-singleton-commands.json`. Host load was about 6.6 on 24 logical CPUs at timing start;
other sessions compiled on the shared WSL2 host, and no other owned timed benchmark ran
concurrently. Ordinary JVM JIT/GC and host scheduling remain sources of variation.


**Recorded block replay against main `0b5dde8f`.** The final comparison uses eager main `0b5dde8f` and
feature runtime `c8265de3`, including the imported-divisor guard. Both load the same checksummed
native V5 copy of the archived K1 snapshot at slot 125231955/block 4753556, paired with its
RocksDB checkpoint. Authentication checks original block CRCs, original-header hashes, slot/block
numbers and parent links. The native input retains the original anchor, gaps and observations;
its unmasked canonical NES SHA-256 is
`9488acde5daafe88bff31aecbb1a52ba1ffee4ff971eaf17df68b2bc41930049`. Full typed equality with
the archive requires only the documented normalization of empty pool-relay encodings; no reward
fields are masked in this input proof. The original archive is unchanged.

Three rotated pairs replay 4,971 original blocks per condition, from the authenticated anchor
through epoch 1451: 29,826 full block applications. All 42 paired full-ledger checkpoints and all
three paired whole-UTxO digests agree; 28 repeated eager ledger controls and two repeated eager
UTxO controls also agree. Canonical comparison completes captured pending rewards outside the
validation timer and masks only the named `NonMyopic` gap. The actual pulser prefix is retained
for subsequent validation; the comparison does not replace live state with the completed view.

<!-- register:table perf-32.t2 -->
| Final recorded replay measure | Eager main | Incremental |
|---|---:|---:|
| Start block, median | 349.320 ms | 18.361 ms |
| First pulse block, median | 2.559 ms | 3.867 ms |
| First block past force, median | 0.926 ms | 36.755 ms |
| Normal reward interval p99, range across pairs | — | 10.898–11.508 ms |
| Same-epoch ordinary control p99, range | — | 9.105–9.487 ms |
| Normal reward interval maximum, range | — | 22.578–24.370 ms |
| Same-epoch ordinary control maximum, range | — | 16.524–19.040 ms |
| Full-window validation, median | 15.228 s | 12.839 s |
| Full-window process CPU, median | 23.36 s | 20.66 s |
| Full-window allocation, range | 20.742–20.761 GB | 20.674–20.698 GB |
| Maximum sampled retained heap, range | 310.85–311.26 MB | 310.76–311.30 MB |
| Maximum observed heap, range | 3.114–3.221 GB | 2.962–3.078 GB |
<!-- /register -->

The candidate's normal-interval p99 is at most 1.243 times its matched ordinary control, and its
maximum at most 1.367 times: both satisfy the proposed 2 times full-block tail criterion. Whole-
window time ranges overlap, so the three pairs do not establish a firm throughput improvement.
Process allocation counters cover currently live threads; observed heap is not RSS. Explicit GC
at matched comparison checkpoints is outside validation timing and may affect later blocks.
Completing captured rewards for comparison also warms calculation methods outside the timer.

The epoch 1450 window has only 1,261 blocks between start and force, fewer than the 1,697 member
pulses plus start/completion required by this state. It therefore necessarily forces an unfinished
suffix. The 36.755 ms force block measures reference-required remaining work; it does not measure
natural completion. Natural completion is measured separately in the controlled API profile.
On 2026-10-19 the owner explicitly accepted processing on the order of tens of milliseconds,
including the measured start, normal completion and sparse-chain forced completion. No further
latency follow-up is required for this stage.

Exact commands, full block rows, input/checkpoint hashes, native conversion proof, dependency
jar/genesis hashes, copied runtime inventories and analysis are private run
artifacts, not published. `accepted-evidence.json` binds 163 artifacts (SHA-256
`06ed671670fd978ca25f9ada7d6b280ece133b81466ab3ecd5dfd81b287c5738`);
`benchmark-binding.json` SHA-256 is
`c5eef7c34fed4823a9e05bbea3fe3aadd3b9fa667076a991e4373e5b012bbcf1`.
The feature author's independent manifest of 8 reward sources, 452 main sources and 11,379 production files
is `candidate-binding-rebased.json` (a private run artifact, not published), SHA-256
`9e8b987d17d35b1e1a4b9df5677bca8c59ccbce874e9d2cf4d4ae49b4a6808d3`.
Final verification confirms all original inputs, copied classes and bound sources unchanged.

## 40. Flat script decoding: an imperative walker against a functional one

**2026-10-25, level 2.** FlatScan.decode reads the flat bytes of every Plutus script in every block. Until
this measurement it was a pure function outside and an imperative walker inside: the bit position in a `var`,
`ArrayDeque` stacks of tasks, terms and constants, a mutable field count, and `boundary`/`break` for the typed
failures. AGENTS.md admits that form only on a performance-critical path with measurements, so the same contract
was written without mutation and the two were timed. The functional form is now production code; the imperative
walker stays in the tests unchanged as `FlatScanImperative`, the baseline of the equivalence suite and of the
benchmark.

**The functional form.** Each reader (`bits`, `natural`, `word64`, `byteString`, the type tags, the `value`
entries) is a pure `@tailrec` function of the bit position that returns the value and the position after it, or
the failure. The term walk is a `@tailrec` loop whose parameters are its whole state: the position, what to do
next, the frames of the terms under construction, the scan facts and the ordinal of the next variable. A frame holds
the parts of its term already built and the frames below it, so a finished term always has a frame to go to or ends
the walk; no stack of values can run short, and nothing is popped that might not be there. Constant values (lists,
arrays, pairs) have their own loop of the same shape. The stack is on the heap, as
[ADR 0011](../adr/0011-stack-safety.md) asks: the four deep programs of `FlatScanDepthSuite` (a `data` constant of
16,000 levels, 100,000 nested `delay`s, an application spine of 50,000, a constant type of 5,000 nested lists)
decode on a 256 KiB stack.

**Equivalence.** `FlatScanImperativeSuite` compares the two whole, program and scan facts or failure, on a
1 GiB stack (equality of a deep term recurses): every fixture script `FlatDecodeParitySuite` reads (the upstream
conformance programs and sidecars, the costing, boundary, upstream-boundary and transaction script corpora, the
boundary probes) plus the flat decoding probes and the deep programs; every prefix of each script up to 512 bytes
and 512 evenly spaced prefixes of a longer one; and sixteen seeded single-bit changes of each. All are equal. The
suite fails if a deliberate change is made to the functional form's filler failure, its `constr` field count or its
variable ordinals (each tried once). The benchmark also compares every input it times before timing it.

**Harness.** No JMH (the build has no plugin); a timed loop in the style of `CastErasureBench`,
FlatScanBench (removed with the Scalus backend on 2026-11-15), with the current thread's
allocated bytes (`ThreadMXBean.getCurrentThreadAllocatedBytes`). Per workload: eight warm-up passes of each
variant of about 50 ms, then ten rounds of about 250 ms each in ABBA order, the same number of passes for both;
the reported figure of a JVM is the median of its ten rounds. Workloads:

- *real scripts*: the 74 distinct Plutus scripts (witness scripts and reference scripts of spent, referenced and
  collateral outputs) of the 45 recorded Preview and 4 preprod transactions in `fixtures/preview/plutus` and
  `fixtures/preprod/plutus`: 277,531 bytes, from 6 to 16,086 bytes, median 2,960; one pass decodes all of them;
- *largest real script*: the 16,086-byte one;
- *real scripts applied to each other*: the terms of the real scripts, largest first, applied to one another until
  the program passes 64,000 bytes (73,780 bytes), encoded by Scalus;
- the four deep programs above.

**Environment.** Euler, Intel Core Ultra 9 285K (24 cores, WSL2), shared with other build containers (load average
4.5 to 6.8, not pinned away from these CPUs). Docker image `scarab-jdk:local`
`sha256:c90140def52d2711644c85a81c9bf218ffbe5dc81003bfb866154c2da832af38`, Temurin 21.0.11+10, Scala 3.3.8;
`--cpuset-cpus=8-11 --memory=4g --network none`, `-Xms2g -Xmx2g -XX:+UseG1GC -XX:ActiveProcessorCount=4`. Classes
frozen from commit `a829737e2` (the functional form in the tests, production unchanged; built before a rebase that changed only `.gitleaks.toml`), one JVM at a time in the
order imperative-first, functional-first, functional-first, imperative-first.

<!-- register:table perf-46.t1 -->
| Workload | Imperative µs/op | Functional µs/op | MB/s imp. / func. | MB allocated/op imp. / func. | Time, median (per-JVM range) | Allocation |
|---|---:|---:|---:|---:|---:|---:|
| Real scripts (74, 277,531 B) | 8,155 | 8,456 | 34.0 / 32.8 | 25.04 / 34.64 | +3.7% (+2.0% to +7.8%) | 1.38× |
| Largest real script (16,086 B) | 300.6 | 289.8 | 53.5 / 55.5 | 1.050 / 1.286 | −3.6% (−8.2% to +0.8%) | 1.23× |
| Real scripts applied to each other (73,780 B) | 1,835 | 1,940 | 40.2 / 38.0 | 5.87 / 8.52 | +5.7% (+0.4% to +12.1%) | 1.45× |
| `data` constant, 16,000 levels (16,071 B) | 3,422 | 3,477 | 4.7 / 4.6 | 20.75 / 20.72 | +1.6% (0.0% to +4.4%) | 1.00× |
| 100,000 nested `delay`s (50,004 B) | 2,315 | 1,245 | 21.6 / 40.2 | 7.45 / 6.40 | −46.2% (−47.1% to −40.6%) | 0.86× |
| Application spine of 50,000 (50,004 B) | 1,740 | 1,896 | 28.8 / 26.4 | 5.45 / 7.60 | +9.0% (+4.8% to +24.9%) | 1.39× |
| Constant type of 5,000 nested lists (6,255 B) | 90.1 | 109.2 | 69.5 / 57.3 | 0.169 / 0.681 | +21.2% (−0.8% to +41.6%) | 4.04× |
<!-- /register -->

Times are the median of the four per-JVM medians; the range is the per-JVM ratio, functional over imperative, in
the same JVM. Real scripts per script: 110 µs imperative, 114 µs functional. Two more JVMs at the switched head
(`0a9484f0f`, production functional, baseline in the tests) gave real scripts +0.1% and +6.8%, 1.38× and 1.40×
allocation, and the other rows within the ranges above. The production walk at that commit is the measured one
token for token apart from comments and the `scan` wrapper (compared with comments stripped).

**What the numbers say.**

- On real scripts the functional form is within 8% in every JVM, 3.7% at the median; on the largest real script it
  is no slower. This host's run-to-run spread is of the same size.
- It allocates about 1.4 times as much on real scripts: about 35 MB per pass of 277 KB, against 25 MB. The extra
  is short-lived (a `Next` value per step, a frame per term read, a `Got` per variable-length read, list cells for
  type tags), and its collection cost is inside the measured time. Per byte of input the worst functional figure
  apart from `data` is the application spine at 152 B/B, against the imperative's worst of 149 B/B (the `delay`
  chain); `data` constants dominate both at about 1,290 B/B, all of it in the shared `PlutusData` decoder.
- The 4.04× of the nested list type is relative to a cheap baseline: 0.68 MB for 6 KB of type tags (109 B/B), below
  the real-script average. From protocol 11 the reference refuses a type header longer than 32 tags.
- Part of the time difference is algorithmic, not a matter of style: the functional `bits` checks the end of the
  input once per read, the imperative one once per bit. The 46% gain on the `delay` chain most likely comes from that
  and from the walk's shape (one frame per `delay`, against two tasks and a term stack entry), not from immutability.

Allocation of the functional form while it was written (sbt `runMain`, one JVM, not pinned, so only the allocation
ratios on real scripts are worth quoting): a plain version returning a fresh `Right` per read, frames in a `List`
and a tuple per variable allocated 1.70×; caching the 256 results of a read of up to eight bits and dropping the
tuple brought it to 1.55×; making each frame hold the frames below it (no list cell per frame) to 1.38×. A JFR
allocation profile of the second version put the list cells of the frames and the Next.Give values first.

**Recommendation and decision.** Switch, and keep the functional form: the time is within the 10–15% the owner set
for this choice on real scripts, and the allocation increase is moderate, short-lived and already paid for in the
measured time. The imperative exception of AGENTS.md is not justified for
this path. FlatScan.decode keeps its contract (`Decoded`, `FlatScan`, `ValueFault`, `Failure` unchanged); the
equivalence suite keeps the old walker as its reference so a later change to either is caught.

**To repeat.** In the JDK container: `bash scripts/sbtw "tools/runMain xyz.kd5ujc.scarab.bench.FlatScanBench
imperative 10"` (the first argument names the variant each workload starts with, the second the rounds). For the
figures above, export `ledger/Test/fullClasspath`, copy the class directories it names, and run the main class with
`java` in a fresh container with the flags above, once per order.

## 58. Builtins whose time grew past their cost

`BuiltinTimeMain` (`tools`) runs, through the production evaluation path, a loop that calls one builtin until a
transaction's budget (10^10 CPU, 14 x 10^6 memory) is spent. Every loop spends the same budget before and after the
change; what changed is how long the evaluator takes for it. The table gives the median of five runs after two
warm-up runs, on a shared 24-core x86-64 host (load average 4 to 9 from other work) in the JDK build container
(`--cpus 5`), the build at `3cad1f045` and then this change's, back to back. A loop of `sha2_256` is the baseline; a
builtin's loop that takes a few times as long is the evaluator's ordinary cost per step.

<!-- register:table perf-64.t1 -->
| Loop to a transaction's budget | before, ms | after, ms |
|---|---:|---:|
| `sha2_256`, 32 bytes (the baseline) | 11.3 | 10.8 |
| `addInteger` | 49.3 | 25.0 |
| `equalsData`, 8,000-entry map against `I 9` | 923.0 | 38.5 |
| `equalsData`, `I 9` against an 8,000-entry map | 904.7 | 6.6 |
| `equalsData`, 8,000-entry map against `Map []` | 969.5 | 5.8 |
| `equalsData`, 1,000-entry map against `I 9` | 111.2 | 4.5 |
| `equalsData`, 8,000-item list against `I 9` | 5.1 | 6.6 |
| `writeBits`, 4,096 bytes, no index | 52.5 | 8.5 |
| `writeBits`, 4,096 bytes, one index | 241.6 | 12.3 |
| `andByteString`, 8,192 bytes | 76.6 | 18.4 |
| `orByteString`, 8,192 bytes | 77.4 | 16.7 |
| `xorByteString`, 8,192 bytes | 97.9 | 16.2 |
| `complementByteString`, 8,192 bytes | 72.8 | 13.5 |
| `complementByteString`, 65,536 bytes | 114.9 | 20.1 |
| `replicateByte`, 8,192 bytes | 52.1 | 18.5 |
| `decodeUtf8`, 65,536 bytes | 59.4 | 29.6 |
| `insertCoin`, value of 1 x 3,000 | 117.0 | 8.2 |
| `insertCoin`, value of 1,400 x 1 | 1,680.2 | 8.0 |
| `bls12_381_G1_add` | 195.2 | 7.8 |
| `bls12_381_G1_neg` | 180.9 | 4.5 |
| `bls12_381_G2_add` | 197.6 | 7.3 |
| `bls12_381_G2_neg` | 339.5 | 4.2 |
| `bls12_381_G1_hashToGroup` | 105.7 | 93.9 |
| `bls12_381_G2_hashToGroup` | 1,209.9 | 333.2 |
| `verifyEcdsaSecp256k1Signature` | 118.1 | 17.1 |
| `verifySchnorrSecp256k1Signature` | 102.1 | 13.3 |
<!-- /register -->

What each fix changes, and why it needs the form it has:

- `equalsData` is `PlutusData`'s equality, `Tree.equal`. It compared two nodes' labels only after it had listed
  both nodes' children, for a map a new vector of all its keys and values; it now compares the labels and the child
  counts first and reads the children by index, through a view of a map's entries (`TreeFold.flatten`).
- `insertCoin` packed the whole value again and counted its sizes afresh; the value now keeps them, and `insertCoin`
  and `deleteCoin` change them as the reference does.
- The bitwise builtins built their results with the generic `Array.tabulate`, `map` and `fill`, which store each
  byte through a boxed, type-tested path; they now fill a new byte array in place before it is wrapped, the one
  imperative step these functions keep. `combine` is inline: through one shared call site, the loop of
  `xorByteString`, run after those of `andByteString` and `orByteString` in the same JVM, took three times as long
  (the whole set of loops at each build, ten minutes apart on the same host):

<!-- register:table perf-64.t3 -->
| 8,192 bytes, ms per loop | `andByteString` | `xorByteString` |
|---|---:|---:|
| `combine` a plain method (this change before its inline step, `b8df8252c`) | 19.2 | 59.2 |
| `combine` inline (this change) | 18.4 | 16.2 |
<!-- /register -->

- `decodeUtf8` read through a read-only buffer, which hides its array from the JDK's decoder.
- A BLS12-381 element was its compressed encoding, so `add` and `neg` decompressed their operands and compressed
  their results; an element now keeps jblst's point, as the reference keeps blst's.
- ECDSA and Schnorr verification computed over the generic curve of the named-curve table, in `BigInteger`;
  Bouncy Castle's own secp256k1 is fixed-width.

`bls12_381_G2_hashToGroup` is still far from its cost (167.6 million CPU a call). One call, in a loop of the same
call in one JVM:

<!-- register:table perf-64.t2 -->
| `bls12_381_G2_hashToGroup`, one call | µs |
|---|---:|
| Bouncy Castle's whole hash to the curve (before) | 20,005 |
| its hash to the field | 3.9 |
| its two maps to the curve | 4,319 |
| its multiplication by `h_eff` | 15,309 |
| this change: its hash to the field and maps, then `G2Cofactor` | 6,409 |
| blst's `hash_to` through jblst, the tag as a Java string (not used) | 127 |
<!-- /register -->

Three quarters of Bouncy Castle's hash was its multiplication by the 636-bit effective cofactor in affine
coordinates; `G2Cofactor` clears the cofactor by the endomorphism of RFC 9380 appendix G.3 in Jacobian coordinates.
The rest is Bouncy Castle's two maps to the curve, in `BigInteger` arithmetic. blst's `hash_to` through jblst
takes the tag as a Java string, which cannot carry every byte string a script may pass, so it is not used. Both hashes
call blst with the tag's bytes since 2026-12-30, and `G2Cofactor` is removed
([section 79](#79-validation-at-the-limits-each-builtin-at-a-transactions-and-a-blocks-budget-and-the-mempools-time-1403)).

**To repeat.** `BuiltinTimeMain` uses only what the build at `3cad1f045` has: copy its source into a checkout of
that commit for the "before" column. In the JDK container, at each build: `bash scripts/sbtw "tools/runMain
xyz.kd5ujc.scarab.uplc.BuiltinTimeMain 5"` (the rounds, then any shape names to run only those).

## 59. The program cache: what it saves, and the heap of a decoded program

The own evaluator keeps the program it decodes from each script (`ScarabEvaluator`, `BoundedCache`), so that a
script evaluated again is not decoded again. The interpreter is a pure function in `Id`, called from the pure ledger
rules, so the cache is one atomic cell holding an immutable least-recently-used map: a kept imperative site under
the performance exception of the design rules ([FUN-2](../design-rules.md#fun-2) (a)). It was bounded by 512 entries
and by 64 MiB of `ProgramWeight`, an estimate of the heap a decoded program holds that is never below it; since
section 71 the node's cache is bounded by a sixteenth of its heap and the weight follows the kind of each term.
`ProgramCacheHeapMain` (`tools`) measures what the cache saves, what a decoded program holds against its weight,
and what one interpreter keeps. Table 2 is for the build at `b71d5ec38`, and tables 1, 3 and 4 for the build at
`1dbc9b291`, before that commit's change to the weight of a `value`; both on a shared 24-core x86-64 host (load
average 8 to 12 from other work), in the JDK build container (`--cpus 5`), with `java -Xmx768m -XX:+UseG1GC`.

What the cache saves: decoding is about a sixth of decoding and evaluating, on a second round over the recorded
Leios testnet chain (`fixtures/reference/leios-testnet-chain-scripts`), whose 273 requests name 62 scripts.

<!-- register:table perf-65.t1 -->
| Recorded Leios testnet chain, 273 script requests naming 62 scripts | median, ms | total, ms |
|---|---:|---:|
| decoding the script (`deserialiseScript`) | 0.10 | 40.1 |
| decoding and evaluating it | 0.38 | 263.4 |
<!-- /register -->

What a decoded program holds: 40 distinct programs of each shape, the heap in use after full collections less that
before, divided by the programs held; their weight; and the median time to decode and to weigh one, on a second
round. A shape's script is 16,000 bytes (`AmplifyingScripts`, tests); the recorded scripts are those above. Every
shape holds less than its weight; `ProgramCacheSuite` checks each weight against these heaps.

<!-- register:table perf-65.t2 -->
| Shape (a 16,000-byte script) | heap, KiB | heap per script byte | weight, KiB | heap / weight | decode, ms | weigh, ms |
|---|---:|---:|---:|---:|---:|---:|
| a list of pairs of empty lists | 9,079 | 581.5 | 12,137 | 0.75 | 51.6 | 1.89 |
| a chain of `lam` | 1,249 | 80.0 | 1,998 | 0.63 | 0.8 | 0.23 |
| a list of empty lists | 3,289 | 210.6 | 4,496 | 0.73 | 27.0 | 0.83 |
| a list of a deep type, empty (protocol 10) | 199 | 12.8 | 399 | 0.50 | 4.2 | 0.06 |
| a chain of single-field `constr` (V3) | 784 | 50.3 | 1,069 | 0.73 | 1.4 | 0.19 |
| a deep `data` value | 870 | 55.8 | 1,862 | 0.47 | 3.3 | 0.31 |
| a list of `data` | 81 | 5.3 | 280 | 0.29 | 2.7 | 0.03 |
| a list of pairs of `data` | 262 | 17.1 | 749 | 0.35 | 1.9 | 0.07 |
| a list of empty values (V3, protocol 12) | 6,285 | 402.5 | 12,484 | 0.50 | 27.5 | 1.31 |
| the recorded Leios testnet scripts (2,148 bytes on average) | 92 | 43.9 | 136 | 0.67 | 0.3 | 0.09 |
<!-- /register -->

The weight's walk of the terms is written by hand, not with `Schemes.cata` ([STK-2](../design-rules.md#stk-2)'s
clause for a hot path): a program is weighed on every miss of the cache, and counting the terms alone with the fold
takes eight to seventeen times as long as weighing the whole program.

<!-- register:table perf-65.t3 -->
| Counting or weighing a program, median of five rounds | `Schemes.cata`, the terms only, ms | `ProgramWeight.of`, ms |
|---|---:|---:|
| a chain of `lam` | 4.613 | 0.284 |
| a chain of single-field `constr` | 5.323 | 0.313 |
| the recorded Leios testnet scripts | 0.512 | 0.065 |
<!-- /register -->

What one interpreter keeps of 512 distinct large programs: phase-1 well-formedness reuses a kept program and keeps
none of its own; evaluation keeps them within the weight bound. The heap held is after full collections, with the
interpreter reachable.

<!-- register:table perf-65.t4 -->
| 512 distinct 16,000-byte lists of pairs of empty lists, one interpreter | admitted or judged | programs kept | their weight, MiB | heap held, MiB |
|---|---:|---:|---:|---:|
| phase-1 well-formedness (`validate`) | 512 | 0 | 0 | 0 |
| evaluation (`evaluate`) | 512 | 5 | 57 | 50 |
<!-- /register -->

**To repeat.** In the JDK container, export the full classpath of the `tools` module through `scripts/sbtw` and
run, for each table,

```sh
java -Xmx768m -XX:+UseG1GC -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges \
  -cp <classpath> xyz.kd5ujc.scarab.plutus.ProgramCacheHeapMain <arguments>
```

with `leios` (table 1), `programs 40` (table 2), `fold 10` (table 3) and `cache 512` (table 4).

## 63. The evaluator's allocation per builtin application and per operand (#1411)

On the `uplc-turbo` scenario of node-diversity-conformance (3,997 mainnet scripts, site pin `62800627`), most of
the programs the evaluator missed were over the scenario's memory limit: the bytes the evaluating thread allocated
were more than twice the program's memory budget. An allocation profile of the whole corpus run (Java Flight
Recorder, `jdk.ObjectAllocationSample`, JDK 25, 3 CPUs, a 4 GB heap) gave where the bytes came from:

<!-- register:table perf-69.t1 -->
| Share of allocated bytes, before (`929f794a6`) | Source |
|---:|---|
| about 50% | objects made for each saturated builtin application: argument `Vector`s and their builders, list cells, `Right` and `Some`, `ExBudget` and `Costs$Last`, closures, `Prepared`, `Outcome.Success`, `Step.Next` |
| about 26% | `java.math.BigInteger` arithmetic of one program |
| about 17% | continuation frames, environment cells and closures of the machine |
<!-- /register -->

The change keeps the machine purely functional and its behaviour the same (`CekApplicationSuite` and
`CekRouteSuite` run the machine before the change against it): a saturated builtin application reads its arguments
as the machine holds them, a cost of one element is computed and spent as two longs, the application is evaluated
in the machine's loop, and an operand of one step is computed without a continuation frame.

Each row is one run of `scripts/conformance/run.py uplc-turbo` at its own settings (3 CPUs, 8 GB, a 4 GB heap) on
an idle laptop (Intel Core Ultra 5 135H under WSL2), scored by the scenario's rules; every program's budget is the
same in all four. The counts over the CPU limit move with the machine from run to run; the bytes do not depend on
its speed.

<!-- register:table perf-69.t2 -->
| `uplc-turbo`, 3,997 programs | Programs met | Over the memory limit | Over the CPU limit | Bytes per memory unit, median | 95th percentile | Bytes allocated | Median `cpu_us` |
|---|---:|---:|---:|---:|---:|---:|---:|
| before (`929f794a6`) | 3,625 | 366 | 11 | 1.685 | 2.296 | 6.20 GB | 108.4 |
| after, run 1 | 3,958 | 27 | 15 | 0.621 | 0.818 | 3.46 GB | 105.9 |
| after, run 2 | 3,966 | 27 | 6 | 0.621 | 0.818 | 3.46 GB | 106.2 |
| after, run 3 | 3,959 | 27 | 13 | 0.622 | 0.820 | 3.47 GB | 111.6 |
<!-- /register -->

Of the 27 programs still over the memory limit, an allocation profile of 26 attributes 25 to the field arithmetic
of the Ed25519 verification (`verifyEd25519Signature`), which makes an object for each operation, and one to
`BigInteger` arithmetic; the other program is at 2.002 times its budget and was not profiled.

## 68. uplc-turbo on GitHub-hosted runners: the score by CPU (#1411)

Each row is a run of `scripts/conformance/run.py uplc-turbo` at its own settings (3 CPUs, 8 GB, a 4 GB heap),
scored by the scenario's rules at the site's pin `62800627`, with one evaluator: `ae5ed2c2c`, and `1477fe052`,
`8e2701101` and `9989052bf` of the change that runs the scenario on GitHub-hosted runners, which change no Scala
(nor did `main` between them). A runner
(`ubuntu-24.04`) cannot be chosen by its CPU: each run is given one, and the CPU named is the one the tool's
container saw (`/proc/cpuinfo`). The runs are the **Conformance reports** workflow's; their artifacts expire with the
workflow's retention, and the laptop's are not published.

<!-- register:table perf-74.t1 -->
| Where | CPU | Scarab | Runs | Programs met, of 3,997 |
|---|---|---|---|---:|
| GitHub-hosted runner | Intel Xeon 6975P-C | `ae5ed2c2c` | 45682241083, 45684247173, 45685651691 | 3,995, 3,994, 3,995 |
| GitHub-hosted runner | Intel Xeon 6975P-C | `1477fe052` | 45690908941 | 3,992 |
| GitHub-hosted runner | Intel Xeon 6975P-C | `9989052bf` | 45701051392, 45702457985 | 3,995, 3,993 |
| GitHub-hosted runner | Intel Xeon Platinum 8370C | `8e2701101` | 45692610105 | 3,857 |
| a development laptop |  | `ae5ed2c2c` | three | 3,981, 3,986, 3,992 |
<!-- /register -->

One program (`8100C5F1…`) missed on memory and on CPU in every run. On the 6975P-C the other misses were one to four
programs on CPU alone, at 2.0 to 2.9 times their budget; on the 8370C, 139 programs on CPU alone, at 2.0 to 3.9
times, and its tool ran for 127 s against 87 s in run 45690908941. So the score depends on the runner's CPU more than on the run: uplc-turbo
is measured and published on one reference CPU, the 6975P-C (`TURBO_REFERENCE_CPU` in
`scripts/conformance/scenarios.py`).

## 70. The own evaluator's time per script, the scope check kept with the program (#1499)

Item 4 of [#1499](https://github.com/KD5UJC-XYZ/scarab/issues/1499) asks where the evaluator spends its time on
mainnet's scripts. On the probe's CPU profile (JFR, Babbage around block 8.9M) the scope check that
`mkTermToEvaluate` makes of the applied term (`Scope.check`) held 7.2% of the samples under the evaluator, and on a
uplc-turbo corpus of mainnet scripts 13.9%: it walked the whole script at every evaluation, a boxed level and a
tuple for each node, though the node keeps the decoded program. The check of a script applied to constants is the
check of the script alone, so the program keeps it (`Program.scope`), and the node's program cache keeps each
program with its check made; `ScopeAppliedSuite` and `EvaluatorPathsSuite` show the two equal. With it a script
takes 0.85 of the time on the recorded requests and 0.91 on the turbo corpus (table 1). The other changes the
profile pointed to were measured and not kept: none won on both corpora (table 2).

`EvaluatorSpeedMain` (`tools`) times what the interpreter runs on a cache hit,
`LedgerEval.evaluateScriptRestricting` on a decoded program and a made context, over two corpora: the 253 script
requests of the recorded Preview and preprod transactions (`RecordedRequests`; 158 of them from one transaction),
and the 3,997 programs of a uplc-turbo corpus (mainnet scripts applied to their arguments, archive SHA-256
`821af55e…`, not retained here), at the scenario's limits. `EvaluatorCompareMain` loads two builds into one JVM and
alternates their rounds, 200 timed pairs after 60 warm-up pairs on the recorded requests and 16 after 4 on the
turbo corpus. One JVM can favour the build it loads second, by up to 8% on the turbo corpus, so a comparison of
both orders runs each order in a JVM of its own, and the change is the square root of the ratio of the two medians
of the pairs' ratios; a row of table 2 marked "one" ran one order only and keeps that effect. A JVM's compiled code
still varies from run to run by about 5%. In every run the digests of the results (each request's verdict, error,
failure cause, budget and logs, in order) were equal between the builds. A round's time in table 1 is the median of
the runs' medians. A shared 24-core x86-64 host (load average 2 to 9 from other work), the JDK container with
`--cpus 2`, `java -Xms8g -Xmx8g`.

<!-- register:table perf-76.t1 -->
| Kept: the scope check made once per program, against `66e6e98e9` | Runs, both orders each | After / before, each run | Median | A round, before | A round, after | Per script, before | Per script, after |
|---|---:|---|---:|---:|---:|---:|---:|
| 253 recorded Preview and preprod requests | 4 | 0.837, 0.848, 0.852, 0.852 | 0.850 | 30.21 ms | 25.20 ms | 119 µs (8,375 a second) | 100 µs (10,040 a second) |
| 3,997 uplc-turbo mainnet programs | 5 | 0.912, 0.960, 0.897, 0.902, 0.949 | 0.912 | 1,390 ms | 1,251 ms | 348 µs (2,875 a second) | 313 µs (3,195 a second) |
<!-- /register -->

<!-- register:table perf-76.t2 -->
| Measured and not kept, against the build before it | Orders | Recorded requests | uplc-turbo programs |
|---|---|---:|---:|
| a builtin's tables indexed by a field holding its `ordinal` (each case of `DefaultFun` is a class of its own), and the arguments of an application counted once | both | 0.953, 0.976 | 1.066, 1.011, 1.018 |
| the step counted inside each case of the term's match (no `kindOf`), and `immediate`'s cases in order of frequency | one | 1.055 | 0.937 |
| the step counted inside each case alone | one | 1.050 | 1.040 |
| `immediate`'s cases in order of frequency alone | one | 0.996 | 0.992 |
| the held forms and the unapplied builtins in an `IArray` | one | 1.085 | 0.991 |
| the same build twice (the order's effect alone) | one | 0.986 |  |
<!-- /register -->

What the benchmark does not time, the program cache's lookup, was 2.3% of the probe's samples under the evaluator
(`BoundedCache`, a hash of the script's bytes at each evaluation), and decoding 0.5%; both are tracked under #1499.

## 71. The program cache against a cycle of 586 scripts: weight thrash from mainnet block 10,490,500 (#1529)

From about block 10,490,500 (epoch 493, protocol 8) the mainnet sync applied about one block a second, and
`scarab_block_apply_seconds` averaged 1.1 s; from about block 10,493,500 it ran at its usual speed again. Koios
places a burst there: 4,139 transactions, in blocks 10,490,603 to 10,492,231, each with about 194 stake-withdrawal
redeemers, which run 802,966 evaluations of 582 distinct scripts; a block of the burst runs about 450 to 600
evaluations, and the blocks just before and after it about 15. A 90-second flight recording of the sync put 11,806 of its 23,597
execution samples in decoding scripts (`LedgerEval.deserialiseScript` under `ScarabEvaluator`'s program cache), on
the rules' threads and on the speculator's alike, and about 1,400 more in weighing and scope-checking each new entry;
the machine itself took about 190.

The scripts of blocks 10,490,500 to 10,491,499, from Koios (`block_tx_info` and `script_info`), are 494,083
evaluations, about 494 a block, of 1,004 distinct scripts. 586 of them, V2 scripts of about 15.5 KiB (each about
3,000 applications of a builtin to an integer constant), make 483,462 of the evaluations: transactions with about
194 stake-withdrawal redeemers each run 194 of them, in three sets that rotate. A script is asked for again after
193 to 195 others (10th percentile), 388 to 398 (median) or about 592 (99th): that is the size a least-recently-used
cache must have for those hits. Each of these programs weighed 1,267 KiB by `ProgramWeight`, so the cache's 64 MiB
held about 50, and it was always the program evicted last that was asked for next: 1.0% of the evaluations found
their program (table 1, before). The 512 entries were too few as well. No script was refused (all 1,004 admitted),
and the speculator and the rules use the same interpreter, so neither refusals nor separate caches were the cause.

The change: the node's cache is bounded by a sixteenth of the maximum heap (as the warm tier of the UTxO set is,
`WarmUtxoStore.Budget.forHeap`), never less than 64 MiB, and by 4,096 entries, so that the weight is the bound that holds; a term is
weighed by its kind (24 to 48 bytes, the `Fix` node and its layer) where every term was 64; and decoding takes three
shortcuts that give the same values and refusals (`FlatShortcutsSuite`): a constant of a type that is not a list, an
array or a pair is read by its type's decoder without compiling a plan of the type (about half of the decoding), a
type of one tag is read without the list of its tags, and a builtin's availability is an index by its ordinal. The
reference compiles every type and reads every type's tags as a list; only the time differs, an Optimisation approved
for #1499 item 4.

`ProgramCacheTraceMain trace` (`tools`) gives the evaluations to one interpreter in the chain's order, each with a
budget too small to run the machine, so that what it times is the cache and its decodings; one thread, no
speculator. The development machine (24 cores, other work running), the JDK container with `--cpus 8`, `java -Xmx4g
-XX:+UseG1GC -XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges`; the heap of each row is the one the bound
is computed for, not the JVM's. One round each, from an empty cache.

<!-- register:table perf-77.t1 -->
| 494,083 evaluations of mainnet blocks 10,490,500 to 10,491,499 | Bound by weight | Hits | Programs kept at the end | Their weight | Per block, median | Mean | 90th percentile | Total |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| before (`abd3553a7`), any heap | 64 MiB, 512 entries | 1.0% | 51 | 63.1 MiB | 1,041.9 ms | 1,002.1 ms | 1,792.9 ms | 986.1 s |
| after, an interpreter not sized for a heap | 64 MiB | 1.0% | 63 | 63.7 MiB | 448.5 ms | 432.5 ms | 757.3 ms | 425.5 s |
| after, `-Xmx3g` | 192 MiB | 1.0% | 189 | 191.2 MiB | 451.3 ms | 405.5 ms | 685.6 ms | 399.0 s |
| after, `-Xmx6g` | 384 MiB | 44.8% | 381 | 383.9 MiB | 204.3 ms | 253.0 ms | 558.7 ms | 248.9 s |
| after, `-Xmx16g` (the mainnet probe's) | 1 GiB | 99.8% | 1,004 | 664.8 MiB | 1.45 ms | 5.09 ms | 4.63 ms | 5.0 s |
<!-- /register -->

`ProgramCacheTraceMain scripts` decodes each of the 1,004 scripts twice and times the second round; the heap is the
heap in use after full collections with every program held, less that before.

<!-- register:table perf-77.t2 -->
| The 1,004 scripts (15.5 KiB median) | Decode, median | 90th percentile | Mean | Weight of a 15.5 KiB program | Heap of all programs | Their weight | Heap / weight |
|---|---:|---:|---:|---:|---:|---:|---:|
| before (`abd3553a7`) | 1.62 ms | 4.35 ms | 2.07 ms | 1,267 KiB | 384.5 MiB | 825.4 MiB | 0.47 |
| after | 0.86 ms | 2.58 ms | 1.39 ms | 1,036 KiB | 384.5 MiB | 664.8 MiB | 0.58 |
<!-- /register -->

The node's heap sets what the cache can keep: at `-Xmx16g` the whole cycle fits (about 380 MiB of heap for the 1,004
programs), at `-Xmx6g` about two thirds of it and 45% of the evaluations hit, and below about 4 GiB none of the cycle
stays, as before, and only the faster decoding remains. A cache that kept a fixed part of a cycle larger than itself,
instead of evicting the next program asked for, would hit about in proportion to its size there (#1529).

**To repeat.** The inputs are the Koios answers for blocks 10,490,500 to 10,491,499 as three tab-separated files
(scripts, the trace of evaluations, the cost models of epoch 493); raw run artifacts are not published. In the JDK
container, `java <the flags above> -cp <tools classpath> xyz.kd5ujc.scarab.plutus.ProgramCacheTraceMain trace
scripts.tsv trace.tsv costmodels.tsv 8 1 [max heap MiB]`, and `... scripts scripts.tsv`.

## 72. multiplyInteger's product of large operands: pieces and a number-theoretic transform (#1475)

The profile of [#1475](https://github.com/KD5UJC-XYZ/scarab/issues/1475) found one program of the uplc-turbo corpus
(epoch 396, `8100C5F1…-0-D0E1E5DC…-v2.flat`) that computes 7^1,290,701 by squaring, 21 squarings and 12 products of
unequal sizes up to 56,617 64-bit words, in which `BigInteger.multiply` held 99.85% of the time and 99.98% of the
allocation. The JDK has no transform: Toom-Cook 3 is its highest algorithm, it cuts both operands by thirds of the
larger one, so a product of unequal sizes costs nearly the square of the larger, and each level allocates.
`Multiplication` (`uplc`, `builtin/core`) now chooses, by the operands' sizes alone, between `BigInteger.multiply`, which
every product whose smaller operand is below 40 words still takes, pieces of the larger operand of about the
smaller's size multiplied one by one (`Multiplication.byPieces`), and an exact number-theoretic transform over the
prime 29 · 2^57 + 1 with 16-bit coefficients (`NumberTheoreticTransform`), whose comment proves that no residue,
coefficient or carry overflows for any transform length up to 2^22, the most a plan may have. It is an Optimisation
([REF-6](../design-rules.md#ref-6)): the result, the budget, the logs and every failure are what they were.

Build `d290ff6eb` and the change on top of it, JDK 25 (Temurin 25.0.4.1) in the JDK image with `--cpus 3`, on a
developer laptop shared with other work (load average 4 to 30 from other JVMs during the runs), so times are
indicative and each comparison was interleaved: the variants of a table alternate rep by rep in one JVM (tables 1 to
5), or base and change alternate in fresh JVMs (tables 6 and 7). Allocation is the evaluating thread's
(`ThreadMXBean`) and does not depend on the load.

**Where each method wins.** A transform's time is that of its length, a power of two, whatever part of it the
product fills, so it is chosen only once the product fills enough of the length: more of it for a shorter length
(`Multiplication.fewestCoefficients`; table 1 for squares, table 2 for products of two values of comparable sizes,
whose ratios fall where the squares' do). Pieces are chosen for a product whose larger operand has at least three
times the smaller's bits (`PiecesRatio`); at twice, they are no faster than the JDK (table 3). An unequal product is
given to the transform instead only when its smaller operand has at least 2,000 words (`UnequalTransformBits`) and the
product fills three quarters of the transform's length: below either, the pieces are as fast or faster (table 3).

<!-- register:table perf-78.t1 -->
| Squares: transform / JDK time, by the transform's length and the part of it the product fills | 0.5 | 0.6 | 0.7 | 0.8 | 0.9 | 1.0 | The transform is chosen |
|---|---:|---:|---:|---:|---:|---:|---|
| 2^14 (2,048 words) | 1.77 | 1.42 | 1.79 | 1.51 | 1.15 | 1.00 | never |
| 2^15 (4,096 words) | 2.17 | 1.70 | 1.33 | 1.01 | 0.82 | 0.74 | from 28,000 coefficients (0.85) |
| 2^16 (8,192 words) | 1.49 | 1.18 | 0.92 | 0.77 | 0.68 | 0.60 | from 47,000 coefficients (0.72) |
| 2^17 (16,384 words) | 1.32 | 0.94 | 0.77 | 0.64 | 0.55 | 0.44 | from 79,000 coefficients (0.60) |
| 2^18 (32,768 words) | 0.99 | 0.81 | 0.66 | 0.49 | 0.42 | 0.36 | always |
| 2^19 (65,536 words) | 0.76 | 0.60 | 0.51 | 0.39 | 0.34 | 0.29 | always |
<!-- /register -->

<!-- register:table perf-78.t2 -->
| Products of two values of comparable sizes (words) | Length, fill | JDK | Transform | Transform / JDK |
|---|---|---:|---:|---:|
| 2,000 by 2,000 | 2^14, 0.98 | 4.10 ms | 3.61 ms | 0.88 |
| 2,000 by 3,000 | 2^15, 0.61 | 4.53 ms | 6.96 ms | 1.54 |
| 3,300 by 3,300 | 2^15, 0.81 | 7.53 ms | 7.05 ms | 0.94 |
| 3,300 by 4,950 | 2^16, 0.50 | 10.09 ms | 15.55 ms | 1.54 |
| 3,700 by 3,700 | 2^15, 0.90 | 8.36 ms | 7.03 ms | 0.84 |
| 3,700 by 5,550 | 2^16, 0.56 | 7.44 ms | 10.05 ms | 1.35 |
| 4,096 by 4,096 | 2^15, 1.00 | 8.04 ms | 5.81 ms | 0.72 |
| 4,096 by 6,144 | 2^16, 0.62 | 13.19 ms | 15.15 ms | 1.15 |
| 5,000 by 5,000 | 2^16, 0.61 | 12.20 ms | 14.42 ms | 1.18 |
| 5,000 by 7,500 | 2^16, 0.76 | 12.14 ms | 9.24 ms | 0.76 |
| 5,750 by 5,750 | 2^16, 0.70 | 9.27 ms | 9.66 ms | 1.04 |
| 5,750 by 8,625 | 2^16, 0.88 | 22.60 ms | 15.65 ms | 0.69 |
| 6,500 by 6,500 | 2^16, 0.79 | 19.79 ms | 15.74 ms | 0.80 |
| 6,500 by 9,750 | 2^16, 0.99 | 20.39 ms | 11.10 ms | 0.54 |
| 8,192 by 8,192 | 2^16, 1.00 | 23.92 ms | 15.15 ms | 0.63 |
| 8,192 by 12,288 | 2^17, 0.62 | 39.40 ms | 35.25 ms | 0.89 |
| 9,850 by 9,850 | 2^17, 0.60 | 35.52 ms | 32.00 ms | 0.90 |
| 9,850 by 14,775 | 2^17, 0.75 | 31.45 ms | 22.40 ms | 0.71 |
| 12,000 by 12,000 | 2^17, 0.73 | 38.54 ms | 28.51 ms | 0.74 |
| 12,000 by 18,000 | 2^17, 0.92 | 56.48 ms | 31.17 ms | 0.55 |
| 16,384 by 16,384 | 2^17, 1.00 | 67.69 ms | 35.31 ms | 0.52 |
| 16,384 by 24,576 | 2^18, 0.62 | 103.49 ms | 74.65 ms | 0.72 |
<!-- /register -->

<!-- register:table perf-78.t3 -->
| Unequal products, smaller by larger (words) | Transform length, fill | JDK | Pieces of the smaller's length | Pieces of twice it | Transform |
|---|---|---:|---:|---:|---:|
| 40 by 80 (2x) | 2^9, 0.94 | 0.05 ms | 0.09 ms | 0.07 ms | 0.19 ms |
| 40 by 120 (3x) | 2^10, 0.62 | 0.12 ms | 0.10 ms | 0.09 ms | 0.26 ms |
| 40 by 160 (4x) | 2^10, 0.78 | 0.16 ms | 0.15 ms | 0.13 ms | 0.27 ms |
| 40 by 320 (8x) | 2^11, 0.70 | 0.28 ms | 0.25 ms | 0.22 ms | 0.55 ms |
| 40 by 640 (16x) | 2^12, 0.66 | 0.91 ms | 0.52 ms | 0.47 ms | 1.15 ms |
| 40 by 1,280 (32x) | 2^13, 0.64 | 1.50 ms | 0.58 ms | 0.58 ms | 1.27 ms |
| 160 by 320 (2x) | 2^11, 0.94 | 0.07 ms | 0.07 ms | 0.08 ms | 0.22 ms |
| 160 by 480 (3x) | 2^12, 0.62 | 0.26 ms | 0.20 ms | 0.21 ms | 0.76 ms |
| 160 by 640 (4x) | 2^12, 0.78 | 0.32 ms | 0.25 ms | 0.29 ms | 0.72 ms |
| 160 by 1,280 (8x) | 2^13, 0.70 | 1.00 ms | 0.55 ms | 0.62 ms | 1.72 ms |
| 160 by 2,560 (16x) | 2^14, 0.66 | 2.11 ms | 1.05 ms | 1.19 ms | 3.44 ms |
| 160 by 5,120 (32x) | 2^15, 0.64 | 5.17 ms | 2.12 ms | 2.41 ms | 7.27 ms |
| 1,000 by 2,000 (2x) | 2^14, 0.73 | 2.26 ms | 2.06 ms | 2.30 ms | 3.48 ms |
| 1,000 by 3,000 (3x) | 2^14, 0.98 | 4.20 ms | 3.13 ms | 3.39 ms | 3.53 ms |
| 1,000 by 4,000 (4x) | 2^15, 0.61 | 6.48 ms | 4.21 ms | 4.69 ms | 7.37 ms |
| 1,000 by 8,000 (8x) | 2^16, 0.55 | 15.39 ms | 8.52 ms | 9.58 ms | 15.67 ms |
| 1,000 by 16,000 (16x) | 2^17, 0.52 | 33.43 ms | 17.52 ms | 19.44 ms | 34.96 ms |
| 1,000 by 32,000 (32x) | 2^18, 0.50 | 95.46 ms | 34.37 ms | 38.27 ms | 73.31 ms |
| 2,000 by 4,000 (2x) | 2^15, 0.73 | 6.99 ms | 5.85 ms | 7.08 ms | 7.31 ms |
| 2,000 by 6,000 (3x) | 2^15, 0.98 | 11.98 ms | 8.92 ms | 10.16 ms | 7.44 ms |
| 2,000 by 8,000 (4x) | 2^16, 0.61 | 18.18 ms | 11.92 ms | 14.47 ms | 15.50 ms |
| 2,000 by 16,000 (8x) | 2^17, 0.55 | 41.80 ms | 23.86 ms | 28.92 ms | 34.14 ms |
| 2,000 by 32,000 (16x) | 2^18, 0.52 | 105.13 ms | 49.42 ms | 60.04 ms | 75.98 ms |
| 2,000 by 64,000 (32x) | 2^19, 0.50 | 259.99 ms | 96.92 ms | 115.95 ms | 154.71 ms |
| 3,000 by 6,000 (2x) | 2^16, 0.55 | 12.60 ms | 11.60 ms | 12.73 ms | 16.55 ms |
| 3,000 by 9,000 (3x) | 2^16, 0.73 | 22.71 ms | 16.89 ms | 18.10 ms | 16.17 ms |
| 3,000 by 12,000 (4x) | 2^16, 0.92 | 33.00 ms | 21.32 ms | 23.71 ms | 15.40 ms |
| 3,000 by 24,000 (8x) | 2^17, 0.82 | 80.69 ms | 45.86 ms | 50.14 ms | 35.31 ms |
| 3,000 by 48,000 (16x) | 2^18, 0.78 | 175.41 ms | 92.31 ms | 101.34 ms | 74.97 ms |
| 3,000 by 96,000 (32x) | 2^19, 0.76 | 342.74 ms | 120.06 ms | 130.71 ms | 105.29 ms |
<!-- /register -->

**Why the transform works in place.** The same transform written without mutation, each stage a new immutable array
(an `IArray` made by `tabulate`) and the twiddle factors by `iterate`, gives the same products (scratch code, not kept) and
takes about ten times as long and allocates 66 to 76 times as much on the program's squares (table 4). The in-place form is a kept imperative site of
[FUN-2](../design-rules.md#fun-2) (a) for that reason: six definitions of `NumberTheoreticTransform`, each marked with
`@SuppressWarnings` for `Var` and `While`, on arrays one call makes and never hands out
([retained mutable state](mutable-state.md)).

<!-- register:table perf-78.t4 -->
| Square (words) | Without mutation: time | Allocated | In place: time | Allocated |
|---:|---:|---:|---:|---:|
| 5,750 | 58.7 ms | 121.0 MB | 6.0 ms | 1.84 MB |
| 22,998 | 229.7 ms | 534.5 MB | 23.5 ms | 7.37 MB |
| 45,996 | 486.0 ms | 1,119.5 MB | 49.8 ms | 14.74 MB |
<!-- /register -->

**The program.** Table 5 replays its 33 recorded products one by one; table 6 is `UplcTurboMain` (`tools`) on the
program alone, six rounds of each build in fresh JVMs, the scenario's method (one untimed run, fifty timed, the
thirty fastest kept). The budget (9,953,802,388 CPU, 990,092 memory) is the same in every run of both builds.

<!-- register:table perf-78.t5 -->
| The program's products (call) | Words | Method | BigInteger.multiply | Multiplication.product | Allocated before | Allocated after |
|---:|---|---|---:|---:|---:|---:|
| 15 | 1,438 squared | library | 0.66 ms | 0.66 ms | 1.74 MB | 1.74 MB |
| 16 | 2,875 squared | library | 1.81 ms | 1.81 ms | 4.79 MB | 4.79 MB |
| 17 | 5,750 squared | library | 5.40 ms | 5.43 ms | 17.46 MB | 17.46 MB |
| 18 | 11,499 squared | transform 2^17 | 15.39 ms | 11.87 ms | 44.94 MB | 3.69 MB |
| 19 | 22,998 squared | transform 2^18 | 41.15 ms | 24.69 ms | 119.04 MB | 7.37 MB |
| 20 | 45,996 squared | transform 2^19 | 117.95 ms | 52.28 ms | 326.65 MB | 14.74 MB |
| 21 | 45,996 by 1 | library | 0.07 ms | 0.04 ms | 0.37 MB | 0.37 MB |
| 22 | 5,750 by 45,996 | transform 2^18 | 95.18 ms | 35.23 ms | 292.95 MB | 9.74 MB |
| 23 | 2,875 by 51,746 | transform 2^18 | 88.92 ms | 35.43 ms | 259.97 MB | 9.79 MB |
| 24 | 1,438 by 54,620 | pieces | 87.09 ms | 34.43 ms | 243.94 MB | 112.31 MB |
| 25 | 360 by 56,058 | pieces | 61.69 ms | 18.94 ms | 169.01 MB | 64.07 MB |
| 26 | 180 by 56,417 | pieces | 54.21 ms | 12.09 ms | 143.61 MB | 36.84 MB |
| all 33 |  |  | 571.8 ms | 235.2 ms | 1,629.9 MB | 288.4 MB |
<!-- /register -->

<!-- register:table perf-78.t6 -->
| The program, UplcTurboMain | Each round (ms) | Median | Allocated, median |
|---|---|---:|---:|
| before (`d290ff6eb`) | 571, 567, 580, 580, 570, 575 | 573 ms | 1,630 MB |
| after | 237, 233, 233, 243, 239, 238 | 237 ms | 288 MB |
| after / before |  | 0.41 | 0.177 |
<!-- /register -->

The program takes 0.41 of the time and 0.18 of the allocation it did. Below call 15 every product takes the
library. One of them, the square of 45 words (call 10), took 2.0 µs through the JDK and 9 to 11 µs through
`Multiplication` in the replay's JVM, and 2.7 µs when the JIT compiles ten times sooner
(`-XX:CompileThresholdScaling=0.1`); in a loop of one size alone, from 39 to 180 words, the two take the same time.
It is a warm-up effect of the replay, which the corpus (table 7) does not show.

**The rest of the corpus.** The 3,996 other programs multiply small numbers, which take the library behind one test
of the operands' sizes. `UplcTurboMain` over them, three runs of each build alternating, against the noise between
runs of one build (table 7): every program's budget is the same in every run.

<!-- register:table perf-78.t7 -->
| The 3,996 other programs, per program | p5 | p25 | Median | p75 | p95 | Total |
|---|---:|---:|---:|---:|---:|---:|
| CPU time, after / before | 0.976 | 0.987 | 0.994 | 1.001 | 1.015 | 0.993 |
| CPU time, before / before (noise) | 0.964 | 0.984 | 0.994 | 1.004 | 1.030 | 0.993 |
| CPU time, after / after (noise) | 0.945 | 0.967 | 0.983 | 0.996 | 1.029 | 0.979 |
| allocation, after / before | 1.000 | 1.000 | 1.000 | 1.000 | 1.001 | 1.000 |
| allocation, before / before (noise) | 1.000 | 1.000 | 1.002 | 1.004 | 1.007 | 1.002 |
<!-- /register -->

Every percentile of the change's ratio lies within the spread of the base against itself, and the allocation is
unchanged.

**Equivalence.** Every program of the corpus and the one above was evaluated by both builds in four budget modes
(the scenario's limits, counting, and limits of half the CPU and half the memory the program spends), with each
result, failure, cause, budget and log digested: the two dumps are byte for byte the same. Each of the program's 33
products, and 7^1,290,701 computed by squaring with `Multiplication.product`, equal `BigInteger.multiply`'s and
`BigInteger.pow`'s (SHA-256 of the 3,623,456-bit result). Raw run artifacts are not published.

## 78. NDC uplc-conformance and uplc-turbo: Scarab uplc vs Scalus (#43)

**2026-12-15, Phase 3 evaluation (`--backend scarab|scalus` on `UplcConformanceMain` and `UplcTurboMain`).**
Quiet-host sequential side-by-side runs of the pinned node-diversity-conformance (`scripts/conformance/pins.json`)
`uplc-conformance` (1,064 vectors) and `uplc-turbo` (3,997 mainnet programs) scenarios comparing Scarab's own
`uplc` evaluator (`OwnBackend`) against unmodified upstream Scalus (`ScalusNdcBackend`) on both Maven Central
`1.5.0` and the pinned evaluation snapshot `1.5.0+339-86b3bfa6-SNAPSHOT`.

**Environment and method.** Linux x86-64 (WSL2), Intel Core Ultra 9 285K, quiet host; Docker `scarab-jdk:local`
(Temurin JDK 25.0.4.1, Scala 3.9.0), `--cpus 3 --memory 8g`, `-Xms4g -Xmx4g`, JIT workaround of #1521
(`-XX:+UnlockDiagnosticVMOptions -XX:-ReduceAllocationMerges`). `UplcTurboMain` runs the scenario's standard
protocol (1 untimed warm-up, 50 timed iterations keeping the 30 fastest): `UplcTurboMain.sample` measures elapsed
wall time per run with `System.nanoTime()` (reported in the NDC schema's `cpu_us` field) and per-thread allocation
with `ThreadMXBean.getCurrentThreadAllocatedBytes`. `ScalusNdcBackend` parses Flat and text inputs through Scalus's
own decoders and keeps Scarab's term-bridge conversion lazy inside the result thunk outside the timed loop (note
that Scalus `1.5.0`'s `evaluateDeBruijnedTerm` converts the CEK result back to a named term before returning, which
stays inside the timed call). Every report passed `scripts/conformance/schema.py` and `scripts/conformance/score.py`
with zero schema errors.

<!-- register:table perf-84.t1 -->
| Backend | uplc-conformance (1,064) | uplc-turbo passed limits (3,997) | Budget diffs vs Scarab | Total elapsed (ms) | Total allocated (GB) | Median mem/budget (B/u) |
|---|---:|---:|---:|---:|---:|---:|
| Scarab `uplc` (`OwnBackend`) | 1,063 / 1,064 (99.90%) | 3,996 / 3,997 (99.97%) | baseline | 543.28 | 1.907 | 0.541 |
| Scalus `1.5.0` (`ScalusNdcBackend`) | 1,059 / 1,064 (99.53%) | 3,991 / 3,997 (99.84%) | 0 | 652.47 | 3.014 | 0.431 |
| Scalus `1.5.0+339-86b3bfa6-SNAPSHOT` (`ScalusNdcBackend`) | 1,063 / 1,064 (99.90%) | 3,991 / 3,997 (99.84%) | 0 | 625.35 | 3.033 | 0.440 |
<!-- /register -->

**Conformance parity.** On `uplc-conformance`, `OwnBackend` and `ScalusNdcBackend` on `1.5.0+339-86b3bfa6-SNAPSHOT`
both pass 1,063 / 1,064 vectors (99.90%) with zero pairwise differences in verdict, printed term, or CPU/memory
budget; the sole shared mismatch is `term_constr_constr_07_v3` (expected parse/decode error, produced evaluation
failure). Scalus `1.5.0` passed 1,059 / 1,064 (99.53%), with the 4 extra failures being `constrdata_negative_tag_v3`,
`constrdata_tag_above_word64_v3`, and two 4,097-byte `writeBits` vectors (all resolved in the snapshot).

**Mainnet performance and outlier breakdown.** Across all 3,997 `uplc-turbo` programs, every backend produced 0
failures and 0 CPU/memory budget differences against Scarab. The total figures are dominated by a single large
integer squaring program (`8100C5F1…v2.flat`, analysed in section 72 / `perf-78`), where Scarab's NTT multiplier
uses 128.93 ms and 288.45 MB compared to Scalus's JDK `BigInteger.multiply` at 332.92 ms and 1,630.00 MB. Across
the other 3,996 mainnet programs, Scalus snapshot takes 29.4% less total elapsed time (`0.706×`) and allocates
13.3% less (`0.867×`) than Scarab, with median per-program ratios of `0.680×` elapsed time and `0.842×` allocation.

<!-- register:table perf-84.t2 -->
| Subset of uplc-turbo | Scarab elapsed (ms) | Scalus 1.5.0 elapsed (ms) | Scalus snapshot elapsed (ms) | Scarab alloc | Scalus 1.5.0 alloc | Scalus snapshot alloc |
|---|---:|---:|---:|---:|---:|---:|
| All 3,997 mainnet programs | 543.28 | 652.47 (1.201×) | 625.35 (1.151×) | 1.907 GB | 3.014 GB (1.581×) | 3.033 GB (1.591×) |
| Single large-multiply outlier (`8100C5F1…v2.flat`, perf-78) | 128.93 | 335.24 (2.600×) | 332.92 (2.582×) | 288.45 MB | 1,630.00 MB (5.651×) | 1,630.00 MB (5.651×) |
| Remaining 3,996 mainnet programs | 414.35 | 317.23 (0.766×) | 292.43 (0.706×) | 1.618 GB | 1.384 GB (0.855×) | 1.403 GB (0.867×) |
<!-- /register -->

<!-- register:table perf-84.t3 -->
| Per-program ratio across all 3,997 programs | p5 | p25 | Median (p50) | p75 | p95 |
|---|---:|---:|---:|---:|---:|
| Elapsed time: Scalus 1.5.0 / Scarab | 0.550 | 0.647 | 0.738 | 0.826 | 0.941 |
| Elapsed time: Scalus snapshot / Scarab | 0.523 | 0.601 | 0.680 | 0.757 | 0.855 |
| Allocation: Scalus 1.5.0 / Scarab | 0.664 | 0.751 | 0.828 | 0.921 | 0.974 |
| Allocation: Scalus snapshot / Scarab | 0.677 | 0.766 | 0.842 | 0.938 | 0.994 |
<!-- /register -->

**Memory limit misses.** All three backends pass 3,997 / 3,997 CPU limits. Scarab has 1 memory-limit miss
(`8100C5F1…v2.flat` alone). Scalus (`1.5.0` and snapshot) has 6 memory-limit misses: the same `8100C5F1…v2.flat`
outlier plus 5 very small-budget (`6,432–14,600` memory units) programs (`1248A29A…`, `1807907A…`, `57233C0F…`,
`795233A2…`, `D9753039…`) where Scalus's per-evaluation baseline allocation (`410–780 KB`) exceeds the proportional
memory threshold that Scarab clears (`<10 KB`). Raw run artifacts are not published.

## 79. Validation at the limits: each builtin at a transaction's and a block's budget, and the mempool's time (#1403)

**2026-12-28.** How long Scarab takes for scripts and transactions that a block may contain and that are as slow for it
as the limits allow. The costs a script declares were calibrated on the reference's libraries, so a builtin that is slow
only here is paid for as if it were fast. Four things were out of line: decoding large reference scripts, the division
builtins of Plutus V1 and V2 (at mainnet's prices of epoch 676), `bls12_381_G2_hashToGroup` and, less,
`bls12_381_G1_hashToGroup`. A valid transaction of 1,368 bytes took the mempool more than its soft limit of one second,
and beside block application on two CPUs mostly more than its hard limit, which ends the connection to the peer that
sent it. All four are changed since: "The decoder without the comparison", "Division on 64-bit limbs" and "Hashing to
the groups with blst's own functions" below have the figures before and after, and the last names what is slowest now.
Everything else in this section is from before those changes.

**Setup.** The build at `303d4c9d4` with the tools of this change. One shared 24-core x86-64 host (Intel Core Ultra 9
285K), load average 8 to 10, other work holding 5 to 6 CPUs when sampled between runs (about 3 for the runs on two
CPUs, load 6 to 10). Scarab in the JDK container (Temurin 25.0.4.1), `--cpus 6 --memory 16g`, with the node launcher's
options and `-Xms3g -Xmx3g` (`-XX:+UseG1GC -XX:MaxGCPauseMillis=20 -XX:+UnlockDiagnosticVMOptions
-XX:-ReduceAllocationMerges`). Unless a table says otherwise a figure is the median, with the least and the greatest in
brackets, of seven passes after two warm-up passes; one pass runs every program once, so the JIT compiles for the
mixture.

The limits are the ones the repository's other tools use: 10^10 CPU and 16.5 million memory units for a transaction, 2
x 10^10 and 72 million for a block, 16,384 bytes for a transaction, 200 KiB of reference scripts for a transaction and
1 MiB for a block, protocol 11. They are mainnet's at epoch 676, and its V1/V2 cost model of that epoch has the division
prices used here (85,848, 228,465 and 122). A unit of CPU is a price of about one picosecond, so a transaction's budget
is priced at 10 ms and a block's at 20 ms. That is a price, not a time the reference was seen to take.

The reference's times are measured: `deserialiseScript` and `evaluateScriptRestricting` of plutus-ledger-api 1.70.0.0,
built with GHC 9.10.3, on the same host and the same scripts (`scripts/oracle/plutus/timing`). It is not the official
node's binary. Both evaluators spent the same units on every program.

**Builtins.** For each builtin, programs over a range of operand sizes and shapes (504 in all) were run in shorter
passes first; table 4 gives the slowest found for each, table 1 those out of line. The program calls the builtin as
often as a transaction's budget allows and then succeeds.

<!-- register:table perf-85.t1 -->
| What spends the budget | One transaction, ms | The same programs under the reference's evaluator, ms | A block, scripts one after the other / on four threads, ms |
|---|---:|---:|---:|
| V2, at the V1/V2 prices: `modInteger`, 4,096 by 40 words | 419 (386–444) | 32.9 (32.7–36.8) | 818 / 410 |
| V2, at the V1/V2 prices: `quotientInteger`, 4,096 by 40 words | 399 (393–415) | 34.6 (31.9–38.6) | 787 / 403 |
| `bls12_381_G2_hashToGroup`, 1 byte | 377 (361–414) | 7.2 (6.8–7.8) | 781 / 383 |
| `bls12_381_G1_hashToGroup`, 1 byte | 102 (95.4–118) | 8.0 (7.6–8.8) | 195 / 105 |
| `decodeUtf8`, 16,384 three-byte characters | 64.6 (63.9–67.6) | 7.9 (7.6–9.2) | 157 / 68.8 |
| V3 `expModInteger`, 1 word, negative, modulo 4 words | 39.6 (38.6–43.7) | 8.4 (8.2–10.3) | 77.4 / 40.2 |
| V3 `remainderInteger`, 64 by 32 words | 33.0 (32.2–34.4) | 4.9 (4.5–5.5) | 64.8 / 32.8 |
| `sha2_256`, 32 bytes (the baseline) | 9.8 (8.9–11.0) | 6.5 (5.9–6.7) | 19.4 / 11.0 |
<!-- /register -->

A slot is one second, so a block of V2 divisions, or of hashes to G2, takes most of a slot when its scripts run
one after the other, and half of that on the node's four workers. Transactions that depend on each other
(`TxDependencies`) run one after the other, and whoever sends them can make them so.

- **V1/V2 division** (`divideInteger`, `quotientInteger`, `remainderInteger`, `modInteger`). The cost models of V1/V2
  and V3 at protocol 11 differ in these four builtins only (`builtinCostModelD.json`, `builtinCostModelE.json`, plutus
  `261766ad`): V3's price is quadratic in the operands, V1/V2's is 228,465 + 122 x the product of their sizes, except
  that `quotientInteger` and `remainderInteger` cost a flat 85,848 when the dividend has fewer words than the divisor. In
  a profile of six of these programs about 5,700 of 6,006 samples are inside `BigInteger`'s division on 32-bit limbs,
  about 1.2 ms for 4,096 by 40 words. At V3's price the same builtins take at most 33 ms. *Recommendation*, done since: a
  division of our own on 64-bit limbs beside `Multiplication` ([section
  72](#72-multiplyintegers-product-of-large-operands-pieces-and-a-number-theoretic-transform-1475)).
- **`bls12_381_G2_hashToGroup`**, 6.4 ms a call, and **`bls12_381_G1_hashToGroup`**, 0.5 ms: Bouncy Castle's maps to
  the curve in `BigInteger` arithmetic ([section 58](#58-builtins-whose-time-grew-past-their-cost)). *Recommendation*,
  done since: the first option of [#1215](https://github.com/KD5UJC-XYZ/scarab/issues/1215), blst's own functions with
  the tag as bytes.
- **`decodeUtf8`** of text that is not ASCII: by reading, the JDK's decoder and then a second walk that counts code
  points. *Recommendation*: none for now; a block of it is 0.16 s.
- **V3 division and `expModInteger`**: `BigInteger`'s division, and its `modPow`. *Recommendation*: none. The slowest
  divisions at V3's price are too short to gain from limbs, and `modPow` shares nothing with the division above.
- Every other builtin takes at most 24 ms for a transaction's budget and at most 52 ms for a block's. *Recommendation*:
  none.

Two cautions. The times of the smaller builtins depend on what else the JIT has compiled: in the shorter passes over
all 504 programs on the busier host, `findFirstSetBit` took 89 ms and `integerToByteString` 80 ms, against 19 and 22 ms
here, while the division and hashing rows of table 1 changed by less than a third. And the first timed pass can be far
slower than the later ones: 0.6 s for `complementByteString`, 0.2 s for `andByteString` and `orByteString` on 65,536
bytes. It is not the program's first run, since the program had run when its number of calls was found; why it is slow
is not established.

A program that drops its results holds under 1 MiB, one that holds them all at most 89 MiB, and a block of the latter
on four threads at most 333 MiB. The shapes were chosen for time, so another may hold more. Allocation is up to 690 MiB
for a transaction, nearly all of it short-lived; with `-Xmx512m`, eight of the programs (G2 hashing and a V2 division
among them) took about as long as with 3 GB (one warm-up pass and three passes, busier host).

**Whole transactions in the mempool.** `Mempool.add` with the node's timing and default limits (`MempoolTimeouts`: soft
1 s, hard 1.5 s), each transaction offered as a peer's to an empty pool with an empty program cache, 15 rounds after
three. "Counted" is the time held against the limits; "CPU" is the validating thread's; "waited" is the rest of the
time that thread spent in the validation, waiting for a CPU or for the collector (a difference of two clocks, so a
value just below zero is shown as 0). Beside blocks, the era's rules applied blocks that fill the block's units,
without a pause, on the node's CPU pool and script workers: 186 blocks in 40 s, in turn one of
`bls12_381_G2_hashToGroup` (median 420 ms) and one of machine steps (11 ms).

<!-- register:table perf-85.t2 -->
| A valid transaction | Bytes | Alone: counted time, ms | CPU, ms | Waited, ms | Too slow / cut off, of 15 | Beside blocks: counted time, ms | CPU, ms | Waited, ms | Too slow / cut off, of 15 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| a payment | 234 | 2.8 (2.2–4.9) | 2.3 (1.8–4.2) | 0.0 (0.0–0.1) | 0 / 0 | 2.7 (2.2–10.9) | 2.2 (1.8–3.4) | 0.0 (0.0–7.9) | 0 / 0 |
| 158 signatures | 16,059 | 18.3 (14.9–22.9) | 18.0 (14.4–22.0) | 0.0 (0.0–0.1) | 0 / 0 | 16.3 (13.6–22.0) | 15.8 (13.3–21.2) | 0.0 (0.0–1.4) | 0 / 0 |
| 430 inputs of one key | 16,029 | 5.9 (5.3–9.1) | 5.5 (4.9–8.5) | 0.0 (0.0–0.0) | 0 / 0 | 5.6 (4.6–7.8) | 5.1 (4.2–7.1) | 0.0 (0.0–0.0) | 0 / 0 |
| 390 outputs | 14,592 | 3.5 (2.7–5.8) | 3.0 (2.3–5.0) | 0.0 (0.0–0.0) | 0 / 0 | 3.1 (2.5–5.4) | 2.6 (2.1–4.7) | 0.0 (0.0–0.1) | 0 / 0 |
| 300 spends of one small script | 15,860 | 14.3 (11.7–22.5) | 13.6 (11.3–21.9) | 0.0 (0.0–0.1) | 0 / 0 | 13.8 (11.8–20.4) | 13.2 (11.4–17.9) | 0.0 (0.0–4.2) | 0 / 0 |
| 12 reference scripts of about 15,650 bytes | 1,276 | 683 (610–795) | 615 (554–743) | 50.0 (39.4–115) | 0 / 0 | 673 (611–729) | 613 (557–677) | 53.8 (40.6–67.8) | 0 / 0 |
| the same 12 and `bls12_381_G2_hashToGroup` | 1,368 | 1,067 (978–1,248) | 998 (933–1,153) | 85.2 (40.4–108) | 14 / 0 | 1,109 (984–1,224) | 1,033 (928–1,117) | 76.5 (38.0–147) | 12 / 0 |
| the machine's own steps (`chooseUnit`) | 484 | 10.7 (8.8–23.6) | 9.8 (8.2–20.8) | 0.0 (0.0–11.7) | 0 / 0 | 10.8 (8.5–30.9) | 9.9 (8.1–11.3) | 0.0 (0.0–21.4) | 0 / 0 |
| `bls12_381_G2_hashToGroup` | 427 | 420 (384–465) | 400 (379–450) | 13.6 (0.0–56.8) | 0 / 0 | 415 (366–456) | 397 (357–449) | 23.8 (6.5–36.4) | 0 / 0 |
| V2 `quotientInteger`, 4,096 by 40 words | 5,516 | 435 (417–465) | 437 (414–461) | 0.0 (0.0–6.6) | 0 / 0 | 440 (424–479) | 434 (423–466) | 4.6 (0.0–18.5) | 0 / 0 |
<!-- /register -->

Every transaction here is valid and is held when no limit applies. Signatures, inputs, outputs, many small scripts and
a full budget of machine steps have medians under 20 ms. The slow ones are slow in CPU time. The block load keeps about
two threads busy, which six CPUs carry without delaying the mempool. On two CPUs, the node's processors as it sees them
then being two, it does not (the same rounds; 176 blocks in 60 s, the hashing one of the pair 647 ms):

<!-- register:table perf-85.t5 -->
| The same on two CPUs | Alone: counted time, ms | CPU, ms | Waited, ms | Too slow / cut off, of 15 | Beside blocks: counted time, ms | CPU, ms | Waited, ms | Too slow / cut off, of 15 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| a payment | 2.3 (2.1–3.4) | 1.8 (1.6–2.8) | 0.0 (0.0–0.0) | 0 / 0 | 2.5 (1.9–38.4) | 2.1 (1.6–2.7) | 0.0 (0.0–35.2) | 0 / 0 |
| 158 signatures | 14.2 (13.7–20.8) | 13.9 (13.3–20.4) | 0.0 (0.0–0.1) | 0 / 0 | 15.6 (13.7–53.9) | 14.4 (13.3–18.2) | 0.0 (0.0–35.5) | 0 / 0 |
| 430 inputs of one key | 5.3 (4.8–8.1) | 4.8 (4.4–7.4) | 0.0 (0.0–0.0) | 0 / 0 | 6.1 (4.8–44.9) | 5.5 (4.4–6.3) | 0.0 (0.0–0.1) | 0 / 0 |
| 390 outputs | 2.7 (2.2–3.3) | 2.3 (1.9–2.8) | 0.0 (0.0–0.2) | 0 / 0 | 2.9 (2.0–5.9) | 2.5 (1.8–5.4) | 0.0 (0.0–0.2) | 0 / 0 |
| 300 spends of one small script | 12.5 (10.4–15.0) | 12.2 (10.0–14.5) | 0.0 (0.0–0.4) | 0 / 0 | 14.8 (9.9–69.8) | 13.0 (9.6–19.9) | 0.0 (0.0–53.2) | 0 / 0 |
| 12 reference scripts of about 15,650 bytes | 622 (595–658) | 485 (438–517) | 146 (125–166) | 0 / 0 | 1,071 (932–1,255) | 543 (450–640) | 527 (420–614) | 9 / 0 |
| the same 12 and `bls12_381_G2_hashToGroup` | 988 (931–1,021) | 819 (741–865) | 162 (144–205) | 5 / 0 | 1,547 (1,478–1,696) | 902 (846–1,033) | 651 (588–704) | 3 / 12 |
| the machine's own steps (`chooseUnit`) | 8.8 (7.6–28.9) | 8.3 (7.2–10.0) | 0.0 (0.0–19.6) | 0 / 0 | 10.8 (7.4–48.5) | 9.7 (7.1–10.7) | 0.0 (0.0–38.3) | 0 / 0 |
| `bls12_381_G2_hashToGroup` | 373 (363–399) | 358 (348–373) | 15.0 (7.1–30.9) | 0 / 0 | 599 (523–633) | 376 (341–400) | 212 (175–249) | 0 / 0 |
| V2 `quotientInteger`, 4,096 by 40 words | 416 (409–438) | 418 (406–436) | 0.9 (0.0–8.3) | 0 / 0 | 649 (597–697) | 428 (409–453) | 201 (176–249) | 0 / 0 |
<!-- /register -->

Even alone, the transaction with reference scripts and hashing is refused as too slow in 19 of 30 offers (14 of 15 on
six CPUs, 5 of 15 on two). Beside blocks on two CPUs its thread waits 0.65 s, and 12 of 15 offers are cut off by the
hard limit; the twelve scripts alone are too slow in 9 of 15. A validation the hard limit cuts off ends the connection
that sent the transaction, as in the reference (`MempoolTimeouts`), so here peers that relay a valid transaction would
be disconnected. That consequence was read in the code, not run.

**Reference scripts.** The twelve scripts drop a list of 25,000 pairs of pairs of empty lists and succeed; each
redeemer declares 200,000 CPU units. A transaction names them by reference, so it is 1,276 bytes. That transaction's
683 ms is 57 ms a script, which includes decoding, weighing for the cache, and running. The reference decodes and runs
a script of the same list, without the lambda that takes the context, in 2.4 (2.0–2.5) ms. In a profile of the mempool
runs, 2,542 of the 2,991 samples under the constant decoder were in `DefaultUni`'s equality: `Constant.List.of`
compares the type of each element with the list's, and a pair makes its type anew. The twelve scripts are 186,402 bytes
of the 204,800 a transaction may reference. A block near the limit of reference scripts, 928,966 bytes of 1,048,576,
which also spends its units on hashing to G2 (15 runs, no warm-up of its own):

<!-- register:table perf-85.t3 -->
| A block of five transactions: 60 distinct list scripts, one hashing script named twice, and the block's units | ms |
|---|---:|
| its scripts one after the other | 3,738 (3,561–4,171) |
| on the node's four workers | 1,475 (1,356–1,744) |
<!-- /register -->

Run one after the other, this is more than three slots. That is how a block runs whose transactions depend on each
other, or whose scripts declare fewer steps than `Phase2.payingSteps`, as sixty such scripts alone do. The reference's
whole block was not measured; the parts measured (60 decodings and two budgets of hashing) add up to about 0.16 s.
The program cache does not help against distinct scripts:
[section 59](#59-the-program-cache-what-it-saves-and-the-heap-of-a-decoded-program) gives 12 MiB of weight for a similar
script, and the cache holds a sixteenth of the heap.

**The decoder without the comparison.** The decoder reads each element by its list's element type, so the types agree by
construction. Its values now carry that as a Scala type (`Constant.Typed`), and it builds lists and arrays without
comparing types; it also chooses the form of a type's lists once for the type, a choice that compared the type with
`Data` for every list. `Constant.List.of` keeps the comparison for its other callers. The constants and refusals are the
same (`TypedConstantSuite`), so the costs are. Before and after ran in one session on the same host and settings (load 9
to 14), 15 rounds after three, the block 15 times:

<!-- register:table perf-85.t6 -->
| What is validated | Before, ms | Too slow / cut off, of 15 | After, ms | Too slow / cut off, of 15 |
|---|---:|---:|---:|---:|
| 12 reference scripts, six CPUs, alone | 619 (572–665) | 0 / 0 | 139 (121–166) | 0 / 0 |
| 12 reference scripts, six CPUs, beside blocks | 689 (596–817) | 0 / 0 | 143 (132–211) | 0 / 0 |
| 12 reference scripts, two CPUs, alone | 765 (663–945) | 0 / 0 | 259 (164–305) | 0 / 0 |
| 12 reference scripts, two CPUs, beside blocks | 1,095 (977–1,488) | 13 / 0 | 318 (215–426) | 0 / 0 |
| the same 12 and `bls12_381_G2_hashToGroup`, six CPUs, alone | 1,008 (954–1,149) | 8 / 0 | 493 (467–572) | 0 / 0 |
| the same 12 and `bls12_381_G2_hashToGroup`, six CPUs, beside blocks | 1,098 (1,030–1,184) | 15 / 0 | 543 (491–616) | 0 / 0 |
| the same 12 and `bls12_381_G2_hashToGroup`, two CPUs, alone | 1,099 (984–1,359) | 13 / 0 | 724 (595–771) | 0 / 0 |
| the same 12 and `bls12_381_G2_hashToGroup`, two CPUs, beside blocks | 1,664 (1,445–1,939) | 1 / 14 | 908 (771–1,079) | 3 / 0 |
| the same block of 60 list scripts, six CPUs, one after the other | 3,895 (3,685–4,626) | – | 1,643 (1,524–1,729) | – |
| the same block of 60 list scripts, six CPUs, on the workers | 1,649 (1,526–1,810) | – | 807 (750–986) | – |
| the same block of 60 list scripts, two CPUs, one after the other | 4,330 (4,044–4,592) | – | 2,272 (2,134–2,452) | – |
| the same block of 60 list scripts, two CPUs, on the workers | 2,775 (2,434–3,621) | – | 1,590 (1,505–1,791) | – |
<!-- /register -->

One script now takes about 12 ms where it took 52 (six CPUs, alone). Decoding alone, over two runs each of 40 distinct
scripts of 16,000 bytes (`ProgramCacheHeapMain programs 40`, the median program): a list of nested pairs of lists went
from 46.7 and 48.2 ms to 4.7 and 5.6, a list of empty lists from 21.8 and 26.0 to 3.3 and 3.8, a list of empty `value`s
(at protocol 12) from 20.3 and 22.7 to 5.7 and 6.2. The scripts of the recorded Leios testnet chain stayed at 0.3 ms. A type of thousands
of nested lists around an empty value, which only protocols before 11 admit, took 3.3 ms in both runs before,
3.7 and 3.4 after (a later session, load 8 to 12, with the form chosen at the first list read, not for every level of
the type).

The transaction with hashing is no longer too slow alone, nor beside blocks on six CPUs; beside blocks on two it is in 3
of 15 offers, for the hashing's time and the wait for a CPU, and none is cut off. In a profile of the mempool runs after
the change, 526 of the 966 samples in decoding and weighing are in `ProgramWeight`, nearly all in the match on a
constant's class, and no other single place has more than 149. *Recommendation*: the weight of a constant could be added
up as it is decoded; how much that saves is not established.

**Division on 64-bit limbs.** The four division builtins now divide by schoolbook on 64-bit limbs (`Division`) at the
sizes where that is faster for random operands, and with `BigInteger` everywhere else: an Optimisation, approved with the
costs given below. The operands' sizes choose, in 64-bit words, once the power of two they have in common is taken out,
the quotient's being the dividend's less the divisor's: a divisor of one word, of more than 32 bits, and a quotient of at
least 1,024; or a divisor of 2 to 128, a quotient of at least 96, and at least 3,072 for the two multiplied. A dividend
longer than 2^30 bits, its power of two included, stays with `BigInteger` whatever the rest.
`DivisionTimeMain` times one operation both ways on a grid of sizes. In the last run (load 8) limbs took 0.12 to 0.85 of
`BigInteger`'s time over the quotient and the remainder at the 80 sizes within the bounds, 0.28 at the median. In an
earlier run the median was 0.53: the ratios of long quotients vary from one JVM to the next with `BigInteger`'s time,
which at 4,040 by 40 words was 1.4 to 2.8 ms, and limbs' 0.31 to 0.42 ms. The highest ratios are at the bounds, which
leave out sizes where limbs were faster in one run and not in another. The conversion to limbs and back is most of what a
short divisor costs, by reading.

The whole-budget programs of the four builtins, 428 of them, more shapes than above, ran before and after in one session
on the same host and settings (load 6 to 8), five passes after two. The rows here have random operands:

<!-- register:table perf-85.t7 -->
| What spends the budget | One transaction before, ms | After, ms | A block, one after the other, before, ms | After, ms | Allocated by the transaction, before and after, MiB |
|---|---:|---:|---:|---:|---:|
| V2 `remainderInteger`, 4,096 by 40 words | 418 (380–469) | 116 (113–123) | 848 (769–937) | 253 (220–269) | 320, 50 |
| V2 `quotientInteger`, 4,096 by 40 words | 402 (372–432) | 117 (114–133) | 853 (770–964) | 252 (236–262) | 320, 71 |
| V2 `divideInteger`, 2,048 by 20 words | 393 (352–413) | 164 (153–219) | 770 (722–783) | 319 (303–330) | 79, 155 |
| V2 `divideInteger`, 2,048 by 8 words | 366 (364–404) | 178 (175–196) | 743 (727–793) | 396 (348–450) | 158, 312 |
| V2 `divideInteger`, 4,096 by 4 words | 368 (342–374) | 225 (195–253) | 721 (691–774) | 427 (393–501) | 234, 461 |
| V2 `remainderInteger`, 4,096 by 2 words | 395 (373–406) | 222 (212–235) | 772 (759–796) | 443 (423–511) | 246, 484 |
| V2 `remainderInteger`, 4,096 by 1 word | 392 (372–433) | 215 (188–243) | 765 (744–785) | 379 (370–467) | 332, 495 |
| V2 `modInteger`, 1,537 by 2 words (`BigInteger`) | 246 (212–270) | 235 (216–244) | 575 (550–645) | 602 (568–651) | 149, 149 |
| V2 `remainderInteger`, 1,537 by 2 words (`BigInteger`) | 224 (207–248) | 234 (226–291) | 575 (546–578) | 620 (597–659) | 149, 150 |
| V2 `modInteger`, 4,096 by 129 words (`BigInteger`) | 157 (139–184) | 159 (141–189) | 319 (276–353) | 327 (285–360) | 226, 226 |
| V2 `modInteger`, 1 by 1 word (`BigInteger`) | 3.1 (3.1–3.5) | 3.1 (3.0–3.5) | 6.7 (6.4–7.2) | 6.8 (6.5–8.5) | 13, 13 |
<!-- /register -->

For random operands the slowest transaction of this session went from 418 to 235 ms, and its slowest block, the scripts
one after the other, from 853 to 620 ms. What is slowest now is `BigInteger`'s own time just short of the bound, 1,537
by 2 words. V3's slowest random division, 64 by 32 words, stays at 32 ms or less. In the mempool (six CPUs, alone, 15
rounds after three) the transaction of `quotientInteger` 4,096 by 40 words went from 449 (412–497) to 134 (127–158) ms,
and that of `modInteger` 4,096 words by 1 from 395 (373–447) to 227 (202–280).

*What is slower.* A sender chooses the quotient, and no test of the operands' sizes tells what it is made of.
`BigInteger` skips the digits that are zero, does half the work for a digit whose upper half is zero, and by a divisor
of 80 or more of its 32-bit digits, 40 words whose top one has more than 32 bits, into a dividend at least 40 of them
longer, it divides by Burnikel and Ziegler's method, which short factors and factors of ones suit. Limbs skip a digit
where what is left has a top word under the divisor's, as at nearly every digit of zero, but pay the conversion. Every
other digit takes about the same time, whatever it is, and more where the divisor is added back:

- For one call at the corners of the bounds (`DivisionTimeMain patterns`) the worst ratio is 2.9, 0.7 to 2.1
  microseconds for 32 words into a quotient of 97 words, zeros but for the first. A divisor of 128 words that is a power
  of two, or for which every digit needs the divisor added back, takes up to 1.7 times as long; these two were not timed
  as whole budgets.

The whole budgets of 108 programs with such a quotient ran in a session of their own (2026-12-29, the same host and
settings, load 7 to 9), in four JVMs, after, before, before and after, five passes after two in each, so each figure is
the median of ten:

<!-- register:table perf-85.t8 -->
| What spends the budget | One transaction before, ms | After, ms | A block, one after the other, before, ms | After, ms | Allocated by the transaction, before and after, MiB |
|---|---:|---:|---:|---:|---:|
| V2 `divideInteger` by 128 words, a quotient of 2,048 words of ones | 63 (61–80) | 131 (123–136) | 127 (122–145) | 257 (242–276) | 246, 29 |
| V2 `divideInteger` by 64 words, a quotient of 2,048 words of ones | 105 (103–117) | 130 (127–141) | 212 (208–232) | 264 (251–288) | 250, 54 |
| V2 `modInteger` by 128 words, a quotient of 96 words of ones | 44 (40–55) | 64 (62–66) | 88 (81–108) | 129 (122–136) | 135, 29 |
| V2 `divideInteger` by 2 words, a quotient of 2,048 digits of 32 bits | 90 (87–101) | 103 (97–111) | 314 (309–334) | 351 (342–371) | 166, 330 |
| V2 `divideInteger` by 32 words, a quotient of 97 words, zeros but for two | 11 (11–11) | 20 (19–22) | 22 (21–23) | 39 (38–47) | 29, 85 |
| V2 `divideInteger` by 8 words, a quotient of 2,049 words, zeros but for two | 46 (44–47) | 53 (49–58) | 92 (89–97) | 106 (98–115) | 106, 309 |
| V2 `modInteger` by 2 words, a quotient of 2,048 digits of 32 bits | 147 (142–153) | 146 (141–156) | 310 (305–320) | 307 (297–322) | 194, 384 |
| V2 `divideInteger` by 8 words, a quotient of 2,048 digits of 32 bits | 181 (174–193) | 163 (151–175) | 361 (345–376) | 328 (301–343) | 153, 304 |
| V2 `modInteger` by 32 words, a quotient of 2,048 words of ones | 329 (316–359) | 125 (119–138) | 672 (619–710) | 250 (237–279) | 35, 69 |
| `modInteger` by 128 words, a quotient of 96 words of ones | 11 (9.3–12) | 15 (14–17) | 22 (19–24) | 30 (27–33) | 31, 7 |
| `modInteger` by 128 words, a quotient of 2,048 words of ones | 4.8 (4.7–6.1) | 8.4 (8.2–9.3) | 9.3 (9.1–11) | 17 (16–19) | 18, 4 |
<!-- /register -->

- 62 of the 108 are faster. The slowest took 329 ms before, and the slowest now, another one, takes 163.
- The most a transaction takes longer is 68 ms, and the worst ratio 2.1: a divisor of 128 words and a quotient of 2,048 words of
  ones at the V1/V2 prices, 63 to 131 ms, and 127 to 257 ms for a block. At V3's price the most is 5 ms.
- The times depend on the host's load: in a run left out here, whose load rose from 4
  to 12 between before and after, `modInteger` by 2 words with a quotient of 2,048 digits of 32 bits took 152 ms before
  and 212 after, where the table has 147 and 146.
- All of these stay under the 235 ms of the slowest transaction of random operands, which is lower than before.

*Memory.* By a divisor under those 80 digits a call allocates more than before, for the limbs and the bytes they are
converted through: about twice as much for random operands (132 KiB for 65 at 4,096 words by 1, `modInteger`), at most
3.9 times (8.8 KiB for 2.3, 32 words into a quotient of 97 words, zeros but for the first, `divideInteger`). By a longer
one, where `BigInteger` divides by Burnikel and Ziegler's method, it allocates less. A transaction's most is 495 MiB,
from 332 for the same program, all of it short-lived.

*Unchanged sizes.* Those that stay with `BigInteger` run the same code. In the session of the table some of them were up
to 1.2 times slower after the change, and in three more pairs of JVMs with a mix of shapes the same, `remainderInteger`
1,537 by 2 words 202 to 213 ms before and 241 to 256 after. By itself in a JVM, or with other unchanged sizes, that
program takes the same before and after, 220 to 257 ms. So it is not the choice of method that costs; that the JVM
compiles `BigInteger`'s loops better after running many long divisions through them is an inference.

The results are the same (`DivisionSuite`, the fuzz target `integer-division`), and so are the costs, which are charged
from the operands' sizes before the division.

**Hashing to the groups with blst's own functions.** 2026-12-30. Both builtins now call `blst_hash_to_g1` and
`blst_hash_to_g2` of the library jblst has loaded, with the tag as bytes (`HashToCurve`, [ADR
0025](../adr/0025-jblst.md)).

Before is Scarab's build at `18d43d75a`; both builds ran with this change's tools, on another host than the rest of this
section: a cloud machine with four virtual CPUs of an Intel Xeon at 2.1 GHz and little other work. Unchanged programs
take up to twice as long there as in the tables above, so compare the columns of these two tables with each other only.
JDK container, `--cpus 4 --memory 8g`, the JVM options above. For the builtins two JVMs of each build, seven passes
after two in each, so a figure is the median of 14:

<!-- register:table perf-85.t9 -->
| What spends the budget | One transaction before, ms | After, ms | A block, one after the other, before, ms | After, ms | Allocated by the transaction, before and after, MiB |
|---|---:|---:|---:|---:|---:|
| `bls12_381_G2_hashToGroup`, 1 byte | 672 (627–963) | 14 (13–20) | 1,312 (1,255–1,896) | 28 (26–37) | 690, under 1 |
| the same, a tag of 255 bytes | 685 (631–973) | 14 (13–21) | 1,362 (1,289–1,577) | 28 (26–42) | 690, under 1 |
| `bls12_381_G2_hashToGroup`, 65,536 bytes | 561 (539–725) | 15 (13–23) | 1,105 (1,078–1,590) | 28 (26–46) | 579, under 1 |
| `bls12_381_G1_hashToGroup`, 1 byte | 180 (171–206) | 16 (13–22) | 358 (344–448) | 31 (28–41) | 114, under 1 |
| the same, a tag of 255 bytes | 207 (171–321) | 17 (14–23) | 391 (342–639) | 32 (27–43) | 115, under 1 |
| `bls12_381_G1_hashToGroup`, 65,536 bytes | 157 (150–275) | 16 (14–19) | 325 (299–544) | 31 (29–38) | 87, under 1 |
| V2 `modInteger`, 1,537 by 2 words (unchanged code) | 394 (373–456) | 415 (405–454) | 952 (937–1,223) | 1,047 (1,018–1,111) | 149, 149 |
| V2 `remainderInteger`, 1,537 by 2 words (unchanged code) | 409 (378–479) | 421 (407–443) | 970 (944–1,133) | 1,048 (1,016–1,104) | 150, 150 |
| `sha2_256`, 32 bytes (the baseline, unchanged code) | 20 (14–28) | 18 (14–26) | 32 (29–58) | 31 (29–51) | 31, 30 |
<!-- /register -->

A budget of either hash now takes no longer than one of `sha2_256`, the baseline. A call takes about 0.24 ms for G2,
from 11, and 0.09 ms for G1, from 0.97. The table counts the JVM's heap; a call also holds its message, its tag and the
point in native memory until it returns.

Transactions in the mempool, 15 rounds after three in each JVM, and whole blocks, 15 runs of each, all counted: as
above, a block has no warm-up of its own. The first row and the block with hashing are from two JVMs of each build, the
other rows from one. The two blocks are comparable, not the same but for the builtin: each has 60 distinct list scripts,
of 24,701 to 24,760 elements with the hashing and 24,581 to 24,640 with the division; the hashing is in two of the
block's five transactions, the division in two mints of their own beside them, seven transactions in all:

<!-- register:table perf-85.t10 -->
| What is validated | Before, ms | Too slow / cut off | After, ms | Too slow / cut off |
|---|---:|---:|---:|---:|
| a transaction of 12 reference scripts and `bls12_381_G2_hashToGroup`, alone | 989 (904–1,213) | 11 / 0 of 30 | 300 (258–377) | 0 / 0 of 30 |
| the same, beside blocks | 964 (830–1,070) | 4 / 0 of 15 | 310 (268–333) | 0 / 0 of 15 |
| a transaction of `bls12_381_G2_hashToGroup`, alone | 694 (665–794) | 0 / 0 of 15 | 31 (21–37) | 0 / 0 of 15 |
| the same, beside blocks | 781 (640–926) | 0 / 0 of 15 | 26 (19–53) | 0 / 0 of 15 |
| a block of 60 list scripts and `bls12_381_G2_hashToGroup`, one after the other | 2,820 (2,553–3,134) | – | 1,380 (1,256–1,904) | – |
| the same block on the workers | 1,659 (1,453–1,975) | – | 897 (799–1,019) | – |
| a block of 60 list scripts and V2 `modInteger`, 1,537 by 2 words, one after the other | 2,149 (2,053–2,322) | – | 2,139 (2,045–2,338) | – |
| the same block on the workers | 1,262 (1,209–1,376) | – | 1,222 (1,158–1,336) | – |
<!-- /register -->

The block of reference scripts and hashing was the slowest one known. **The slowest known now is such a block with V2
division**, the last two rows, which this change does not touch. Its scripts run one after the other in 2.1 s on this
host and on the workers in 1.2 s, where the slowest block took 2.8 and 1.7 s. So the worst block is about a quarter
faster and still more than a slot when its scripts run one after the other. Its two divisions spend four fifths of the
block's steps. By subtraction, about 1.3 s of it is decoding, weighing and running the sixty scripts, and the rest the
division.

One shorter run after the change over all 776 programs (three passes after one) looked for other slow builtins. The 135
slowest blocks are all V2 divisions, the first of them, by one to four words, at 1.0 to 1.3 s on either side of
`Division`'s bounds; the next builtin is `decodeUtf8` at 0.35 s, and the six hashing programs are at about 0.03 s.
*Recommendation*, next: a faster division by divisors of a few words at the V1/V2 prices, and the weight of a constant
added up as it is decoded (above).

The results are the reference's recorded points and those of Bouncy Castle's hash (`Bls12_381Suite`,
`HashToCurveSuite`), and the costs are charged before the call, from the message's size, as they were.

**Not measured.** Mainnet's other cost model parameters; the builtins and whole transactions at protocols before 11,
where operands have no size bound (the deep type above is at protocol 10); the
builtins that mainnet's plutus release does not have; other shapes of script to decode, some of which may be slower;
whole-transaction validation by the reference; a running node with peers; other hardware.

**Every builtin.** The slowest program found for each; "V2" marks the V1/V2 cost model, the others are V3. "Heap held"
is the most heap in use after any of 60 full collections spread over about six runs, less that before, for the program
that drops each result, for one that holds them all, and for a block of the latter on four threads.

<!-- register:table perf-85.t4 -->
| Builtin and operands | Calls | CPU / memory of the budget | One transaction, ms | First timed pass, ms | Reference, ms | Allocated, MiB | Heap held, results dropped / held / block of held, MiB | A block, one after the other / four threads, ms |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| `modInteger` 4096 words by 40 words [V2] | 341 | 100% / 6% | 419 (386–444) | 398 | 32.9 (32.7–36.8) | 320 | 0.2 / 0.4 / 0.7 | 818 / 410 |
| `quotientInteger` 4096 words by 40 words [V2] | 341 | 100% / 14% | 399 (393–415) | 407 | 34.6 (31.9–38.6) | 320 | 0.2 / 10.7 / 21.3 | 787 / 403 |
| `remainderInteger` 4096 words by 40 words [V2] | 341 | 100% / 6% | 398 (392–416) | 392 | 35.3 (30.7–37.2) | 320 | 0.2 / 0.4 / 0.7 | 794 / 401 |
| `divideInteger` 4096 words by 40 words [V2] | 341 | 100% / 14% | 394 (385–419) | 387 | 34.6 (32.4–37.2) | 320 | 0.2 / 10.8 / 21.5 | 802 / 407 |
| `modInteger` 2048 words by 40 words [V2] | 854 | 100% / 15% | 384 (375–406) | 386 | 40.9 (40.2–42.9) | 395 | 0.1 / 0.6 / 1.1 | 768 / 393 |
| `remainderInteger` 2048 words by 40 words [V2] | 854 | 100% / 15% | 382 (369–406) | 377 | 41.9 (40.5–47.0) | 395 | 0.1 / 0.6 / 1.1 | 769 / 393 |
| `bls12_381_G2_hashToGroup` 1 byte | 59 | 99% / 1% | 377 (361–414) | 382 | 7.2 (6.8–7.8) | 690 | 0.0 / 0.0 / 0.1 | 781 / 383 |
| `quotientInteger` 2048 words by 8 words [V2] | 3,207 | 100% / 94% | 370 (358–402) | 362 | 59.1 (56.3–62.1) | 158 | 0.1 / 46.3 / 93.1 | 742 / 372 |
| `modInteger` 2048 words by 1 word [V2] | 5,878 | 75% / 100% | 215 (208–217) | 211 | 19.9 (18.3–20.8) | 196 | 0.1 / 1.5 / 4.4 | 562 / 216 |
| `bls12_381_G1_hashToGroup` 1 byte | 187 | 100% / 3% | 102 (95.4–118) | 115 | 8.0 (7.6–8.8) | 115 | 0.0 / 0.1 / 0.2 | 195 / 105 |
| `decodeUtf8` 16384 three-byte characters | 1,089 | 79% / 100% | 64.6 (63.9–67.6) | 68.6 | 7.9 (7.6–9.2) | 157 | 0.2 / 32.8 / 64.7 | 157 / 68.8 |
| `expModInteger` 1 word, negative, modulo 4 words | 3,936 | 100% / 19% | 39.6 (38.6–43.7) | 41.0 | 8.4 (8.2–10.3) | 21 | 0.0 / 0.7 / 1.4 | 77.4 / 40.2 |
| `remainderInteger` 64 words by 32 words | 5,064 | 100% / 34% | 33.0 (32.2–34.4) | 32.5 | 4.9 (4.5–5.5) | 11 | 0.0 / 2.1 / 4.1 | 64.8 / 32.8 |
| `quotientInteger` 80 words by 40 words | 3,596 | 100% / 24% | 30.4 (27.8–31.1) | 28.9 | 4.7 (4.4–5.4) | 56 | 0.0 / 1.7 / 3.1 | 59.1 / 30.5 |
| `divideInteger` 80 words by 40 words | 3,596 | 100% / 24% | 29.6 (27.8–31.2) | 30.5 | 4.6 (4.4–5.9) | 56 | 0.0 / 1.7 / 3.1 | 59.3 / 29.7 |
| `modInteger` 128 words by 64 words | 1,624 | 100% / 11% | 28.1 (26.7–30.8) | 28.5 | 3.9 (3.5–5.0) | 38 | 0.0 / 1.1 / 2.1 | 56.0 / 28.6 |
| `complementByteString` 65536 bytes | 1,498 | 95% / 100% | 23.4 (22.8–26.4) | 603 | 8.3 (8.1–10.2) | 98 | 0.2 / 87.2 / 169.9 | 51.4 / 25.3 |
| `multiplyInteger` 40 words by 4096 words | 83 | 100% / 4% | 22.6 (20.3–27.6) | 25.8 | 4.2 (4.1–4.4) | 108 | 0.2 / 2.8 / 5.4 | 47.6 / 25.7 |
| `equalsData` two equal, 2,000 nested lists | 45 | 99% / 1% | 22.0 (19.8–27.6) | 20.8 | 9.9 (9.2–18.2) | 123 | 0.3 / 0.2 / 0.5 | 43.4 / 26.9 |
| `integerToByteString` 1 word padded to 8,192 bytes, little-endian | 4,309 | 86% / 100% | 21.7 (20.5–25.2) | 31.1 | 7.4 (7.3–8.4) | 149 | 0.0 / 30.3 / 60.0 | 51.9 / 26.0 |
| `andByteString` 65536 bytes and as many | 792 | 100% / 53% | 21.1 (19.1–22.2) | 226 | 11.5 (10.3–12.7) | 102 | 0.4 / 49.1 / 97.8 | 42.5 / 22.1 |
| `verifyEcdsaSecp256k1Signature` valid | 228 | 100% / 4% | 20.7 (17.4–22.6) | 26.5 | 6.7 (6.1–8.6) | 27 | 0.0 / 0.1 / 0.1 | 37.9 / 20.3 |
| `orByteString` 65536 bytes and as many | 792 | 100% / 53% | 20.4 (18.8–23.4) | 208 | 8.0 (7.7–10.4) | 102 | 0.4 / 48.8 / 95.7 | 40.3 / 21.5 |
| `rotateByteString` 65536 bytes | 136 | 99% / 9% | 19.9 (18.7–20.4) | 20.1 | 6.7 (6.1–7.1) | 120 | 0.3 / 8.7 / 17.0 | 40.8 / 22.5 |
| `findFirstSetBit` 65536 zero bytes | 1,625 | 100% / 28% | 19.2 (18.3–21.5) | 18.6 | 10.6 (9.1–11.8) | 106 | 0.2 / 0.6 / 1.2 | 38.4 / 21.0 |
| `unValueData` 1 x 2000 entries, 2-byte keys | 17 | 96% / 8% | 19.2 (17.0–20.6) | 22.0 | 7.6 (6.1–8.5) | 97 | 0.5 / 1.5 / 2.9 | 39.0 / 23.3 |
| `verifySchnorrSecp256k1Signature` valid, 32 bytes | 225 | 100% / 4% | 18.6 (16.1–23.4) | 20.9 | 6.2 (6.0–8.4) | 26 | 0.0 / 0.1 / 0.1 | 36.3 / 18.5 |
| `writeBits` 4,096 bytes, 2000 indices | 258 | 100% / 5% | 18.2 (17.0–22.7) | 19.7 | 6.7 (6.5–7.6) | 83 | 0.1 / 1.2 / 2.3 | 37.1 / 22.0 |
| `shiftByteString` 1024 bytes, towards lower bits | 6,524 | 100% / 48% | 17.7 (17.2–20.0) | 19.0 | 7.7 (7.5–8.4) | 93 | 0.0 / 7.2 / 14.0 | 35.7 / 19.8 |
| `valueData` 1000 x 1 entries, 2-byte keys | 243 | 100% / 37% | 17.5 (16.3–26.9) | 22.7 | 1.1 (0.9–1.2) | 86 | 0.4 / 34.5 / 72.0 | 36.5 / 25.6 |
| `valueContains` two equal, 1000 x 1 entries, 2-byte keys | 287 | 100% / 6% | 17.3 (16.8–18.5) | 17.5 | 5.6 (5.4–5.8) | 40 | 0.4 / 0.4 / 0.9 | 34.7 / 18.9 |
| `verifyEd25519Signature` valid, 0 bytes | 184 | 100% / 3% | 15.7 (13.4–21.0) | 19.5 | 5.6 (5.5–8.1) | 2 | 0.0 / 0.1 / 0.1 | 31.3 / 17.0 |
| `addInteger` 2048 words by 2048 words | 3,396 | 69% / 100% | 15.7 (14.6–16.9) | 17.0 | 10.0 (9.6–10.3) | 62 | 0.2 / 44.7 / 133.8 | 43.1 / 17.0 |
| `bls12_381_G1_multiScalarMul` 128 points | 2 | 74% / 1% | 15.3 (14.4–20.3) | 18.3 | 4.8 (4.6–5.8) | 1 | 0.1 / 0.1 / 0.3 | 37.4 / 16.6 |
| `blake2b_256` 136 bytes | 20,072 | 100% / 96% | 15.1 (13.9–18.3) | 14.9 | 8.3 (7.7–9.4) | 49 | 0.0 / 2.9 / 5.8 | 30.3 / 16.1 |
| `ripemd_160` 65536 bytes | 49 | 100% / 1% | 15.1 (14.8–17.8) | 15.3 | 7.8 (7.4–8.3) | 3 | 0.2 / 0.2 / 0.4 | 30.5 / 15.7 |
| `blake2b_224` 136 bytes | 19,856 | 100% / 95% | 15.1 (14.0–17.0) | 14.9 | 8.6 (7.7–9.6) | 49 | 0.0 / 3.0 / 5.8 | 28.9 / 16.0 |
| `bls12_381_G2_multiScalarMul` 128 points | 1 | 97% / 1% | 14.8 (14.1–19.5) | 18.7 | 6.7 (5.9–7.2) | 1 | 0.1 / 0.1 / 0.2 | 29.3 / 15.2 |
| `subtractInteger` 2048 words by 2048 words | 3,396 | 69% / 100% | 14.7 (14.3–19.1) | 16.7 | 9.0 (8.3–11.2) | 63 | 0.1 / 46.6 / 134.2 | 41.7 / 15.9 |
| `unionValue` two equal, 1 x 1 entries, 2-byte keys | 17,104 | 100% / 90% | 13.6 (12.7–15.2) | 27.4 | 4.3 (3.7–5.0) | 62 | 0.0 / 4.4 / 8.8 | 27.4 / 16.0 |
| `xorByteString` 8 bytes and as many | 25,568 | 56% / 100% | 13.2 (11.7–14.7) | 15.4 | 5.5 (5.2–6.3) | 59 | 0.0 / 2.8 / 8.4 | 46.5 / 19.0 |
| `lookupCoin` 1000 x 1 entries, 2-byte keys | 19,784 | 100% / 95% | 12.6 (11.6–13.5) | 13.7 | 4.6 (4.1–5.3) | 51 | 0.4 / 1.6 / 3.2 | 24.5 / 14.3 |
| `bls12_381_G1_uncompress` | 186 | 100% / 3% | 11.2 (10.9–13.1) | 12.7 | 7.9 (7.3–8.2) | 2 | 0.0 / 0.1 / 0.2 | 23.4 / 12.0 |
| `replicateByte` 1 bytes | 25,536 | 76% / 100% | 11.2 (10.1–12.1) | 11.2 | 4.1 (3.7–5.7) | 49 | 0.0 / 2.8 / 6.1 | 28.6 / 14.0 |
| `consByteString` onto 65536 bytes | 1,498 | 33% / 100% | 11.2 (10.4–11.8) | 12.3 | 6.7 (6.0–9.2) | 96 | 0.2 / 88.8 / 333.3 | 50.4 / 21.4 |
| `bls12_381_G2_uncompress` | 132 | 100% / 2% | 10.7 (10.0–13.3) | 11.0 | 7.6 (6.9–8.5) | 2 | 0.0 / 0.1 / 0.2 | 21.1 / 11.5 |
| `indexArray` 4000 items | 24,384 | 86% / 100% | 10.4 (9.7–11.6) | 9.7 | 3.5 (3.1–4.4) | 42 | 0.2 / 1.3 / 2.5 | 22.8 / 12.0 |
| `insertCoin` 1 x 1 entries, 2-byte keys | 16,496 | 100% / 89% | 10.0 (8.9–11.6) | 16.2 | 4.7 (4.1–6.2) | 39 | 0.0 / 3.4 / 6.9 | 18.4 / 10.8 |
| `lessThanByteString` two equal of 65536 bytes | 5,868 | 77% / 100% | 9.8 (9.3–11.2) | 11.0 | 8.1 (7.5–8.3) | 9 | 0.2 / 1.3 / 3.5 | 24.4 / 10.4 |
| `sha2_256` 32 bytes | 19,384 | 100% / 93% | 9.8 (8.9–11.0) | 10.0 | 6.5 (5.9–6.7) | 35 | 0.0 / 2.9 / 5.8 | 19.4 / 11.0 |
| `readBit` 8 bytes | 25,568 | 54% / 100% | 9.6 (8.5–13.3) | 9.8 | 3.0 (2.8–3.3) | 42 | 0.0 / 1.6 / 4.9 | 34.0 / 13.8 |
| `listToArray` 1 items | 25,296 | 36% / 100% | 9.5 (8.3–10.0) | 9.0 | 4.5 (3.9–6.1) | 43 | 0.0 / 3.3 / 13.3 | 39.5 / 17.7 |
| `bls12_381_mulMlResult` | 3,282 | 100% / 57% | 9.3 (8.4–10.8) | 11.2 | 7.4 (6.6–9.1) | 13 | 0.0 / 4.5 / 9.0 | 18.7 / 10.4 |
| `equalsByteString` two equal of 65536 bytes | 5,868 | 78% / 100% | 9.3 (7.8–9.4) | 10.2 | 7.8 (7.5–8.1) | 9 | 0.2 / 1.3 / 3.6 | 23.8 / 9.7 |
| `lessThanEqualsByteString` two equal of 65536 bytes | 5,868 | 77% / 100% | 9.1 (8.3–10.2) | 10.2 | 7.8 (7.5–8.3) | 9 | 0.2 / 1.3 / 3.7 | 24.2 / 10.1 |
| `scaleValue` 150 x 1 entries, 32-byte keys | 170 | 100% / 7% | 8.7 (8.1–9.2) | 8.4 | 1.0 (0.9–1.1) | 31 | 0.1 / 2.2 / 4.5 | 16.6 / 9.5 |
| `countSetBits` 8 bytes | 25,568 | 58% / 100% | 8.4 (7.2–9.7) | 8.9 | 3.7 (3.1–4.0) | 36 | 0.0 / 1.6 / 4.7 | 27.9 / 11.9 |
| `lengthOfArray` 4000 items | 25,216 | 89% / 100% | 7.9 (7.1–8.9) | 7.4 | 3.7 (3.3–4.4) | 36 | 0.2 / 2.2 / 4.3 | 19.1 / 9.7 |
| `bls12_381_G2_add` | 3,691 | 100% / 64% | 7.8 (7.3–9.6) | 7.8 | 7.5 (7.1–9.1) | 11 | 0.0 / 2.1 / 3.8 | 15.2 / 8.2 |
| `bls12_381_G2_scalarMul` 255 bits | 62 | 100% / 1% | 7.6 (6.8–7.8) | 7.8 | 7.6 (6.7–9.5) | 0 | 0.0 / 0.0 / 0.1 | 15.1 / 8.2 |
| `bls12_381_G1_scalarMul` 255 bits | 127 | 99% / 2% | 7.5 (7.0–10.3) | 10.7 | 8.0 (7.5–8.7) | 0 | 0.0 / 0.1 / 0.1 | 15.0 / 8.0 |
| `mapData` 4000 entries | 24,400 | 45% / 100% | 7.4 (7.3–7.8) | 7.3 | 3.8 (3.5–4.3) | 26 | 0.6 / 2.1 / 8.1 | 33.4 / 12.1 |
| `bls12_381_G2_equal` | 5,880 | 94% / 100% | 7.3 (7.1–10.4) | 8.3 | 7.6 (6.5–8.1) | 16 | 0.0 / 1.3 / 2.6 | 15.4 / 7.4 |
| `bls12_381_millerLoop` | 38 | 98% / 1% | 7.2 (6.3–8.4) | 6.4 | 7.1 (6.0–7.2) | 0 | 0.0 / 0.1 / 0.1 | 13.2 / 7.4 |
| `bls12_381_G1_add` | 5,845 | 97% / 100% | 6.8 (6.6–7.7) | 8.7 | 7.0 (6.6–7.8) | 17 | 0.0 / 2.1 / 4.2 | 14.0 / 7.6 |
| `bls12_381_finalVerify` | 27 | 97% / 1% | 6.5 (6.3–7.5) | 8.3 | 6.5 (5.9–7.0) | 0 | 0.0 / 0.0 / 0.0 | 13.3 / 7.4 |
| `appendByteString` 1024 bytes and as many | 12,384 | 34% / 100% | 6.2 (5.6–7.2) | 6.3 | 6.0 (5.5–7.9) | 33 | 0.0 / 22.9 / 91.1 | 26.5 / 11.6 |
| `trace` 16384 three-byte characters | 24,352 | 57% / 100% | 5.9 (5.4–6.2) | 5.6 | 6.0 (5.3–7.0) | 14 | 0.6 / 1.6 / 5.1 | 19.6 / 7.0 |
| `appendString` 1 one-byte characters and as many | 25,456 | 30% / 100% | 5.6 (5.4–6.4) | 5.5 | 4.6 (4.2–5.4) | 18 | 0.0 / 3.2 / 12.2 | 23.5 / 8.6 |
| `bls12_381_G1_equal` | 5,880 | 67% / 100% | 5.3 (4.8–7.3) | 5.8 | 5.3 (4.8–5.6) | 16 | 0.0 / 1.3 / 3.9 | 15.3 / 6.0 |
| `sliceByteString` all but one of 65536 bytes | 25,424 | 37% / 100% | 4.9 (4.6–5.5) | 5.5 | 4.2 (4.0–4.8) | 14 | 0.1 / 2.4 / 8.7 | 20.9 / 7.6 |
| `lessThanInteger` two equal of 4096 words | 1,456 | 100% / 25% | 4.8 (4.5–5.2) | 4.6 | 3.2 (3.1–3.3) | 14 | 0.3 / 0.4 / 0.7 | 9.2 / 5.1 |
| `lessThanEqualsInteger` two equal of 4096 words | 1,435 | 100% / 25% | 4.8 (4.5–4.9) | 5.0 | 3.2 (3.1–3.3) | 14 | 0.3 / 0.4 / 0.8 | 9.2 / 5.1 |
| `equalsInteger` two equal of 4096 words | 1,419 | 100% / 24% | 4.7 (4.5–4.9) | 4.8 | 3.2 (3.1–3.6) | 14 | 0.3 / 0.4 / 0.7 | 9.3 / 5.0 |
| `bls12_381_G1_neg` | 5,845 | 57% / 100% | 4.1 (3.6–6.0) | 5.3 | 4.7 (4.1–5.6) | 16 | 0.0 / 2.1 / 7.7 | 13.1 / 5.5 |
| `equalsString` two equal of 1 three-byte characters | 25,568 | 30% / 100% | 4.1 (3.8–4.5) | 4.3 | 3.7 (3.1–3.9) | 11 | 0.0 / 1.5 / 5.5 | 17.5 / 6.2 |
| `bls12_381_G2_neg` | 5,808 | 57% / 100% | 4.1 (3.7–5.5) | 4.4 | 4.6 (4.4–4.8) | 16 | 0.0 / 2.8 / 9.5 | 13.2 / 5.7 |
| `indexByteString` 1024 bytes | 25,456 | 33% / 100% | 4.0 (3.9–4.6) | 4.2 | 3.1 (2.9–3.4) | 12 | 0.0 / 1.5 / 6.0 | 17.5 / 6.3 |
| `tailList` 2000 integers | 24,400 | 49% / 100% | 4.0 (3.8–4.3) | 4.2 | 3.4 (3.0–3.7) | 16 | 0.1 / 6.5 / 23.5 | 16.5 / 6.2 |
| `sha3_256` 0 bytes | 5,960 | 100% / 29% | 3.9 (3.5–6.5) | 5.8 | 6.2 (5.4–6.7) | 12 | 0.0 / 0.9 / 1.8 | 7.6 / 4.2 |
| `byteStringToInteger` 8 bytes, big-endian | 8,560 | 100% / 33% | 3.8 (3.4–4.3) | 4.9 | 1.4 (1.4–1.7) | 16 | 0.0 / 1.2 / 2.5 | 7.4 / 4.4 |
| `mkCons` onto 4000 items | 24,400 | 46% / 100% | 3.8 (3.4–5.5) | 3.8 | 3.7 (3.3–4.2) | 16 | 0.2 / 7.5 / 28.7 | 16.3 / 6.5 |
| `mkNilPairData` | 24,400 | 30% / 100% | 3.6 (3.5–5.3) | 3.5 | 2.4 (2.2–2.8) | 14 | 0.0 / 1.9 / 7.3 | 16.4 / 6.3 |
| `encodeUtf8` 1 one-byte characters | 25,456 | 30% / 100% | 3.6 (3.3–3.6) | 3.4 | 4.0 (3.6–4.1) | 12 | 0.0 / 2.7 / 10.6 | 15.2 / 5.6 |
| `dropList` 0 of 1 items | 25,456 | 60% / 100% | 3.3 (3.2–3.6) | 3.4 | 3.7 (3.2–4.0) | 9 | 0.0 / 1.2 / 3.3 | 11.2 / 4.3 |
| `lengthOfByteString` 1024 bytes | 25,216 | 35% / 100% | 3.2 (3.0–3.4) | 3.5 | 3.3 (3.1–3.9) | 10 | 0.0 / 1.5 / 6.0 | 13.8 / 5.1 |
| `mkNilData` | 24,400 | 30% / 100% | 3.1 (3.0–3.9) | 3.0 | 2.5 (2.2–2.9) | 11 | 0.0 / 1.8 / 7.5 | 13.5 / 4.9 |
| `nullList` 1 items | 24,400 | 47% / 100% | 3.0 (2.7–3.3) | 2.8 | 2.9 (2.7–3.6) | 9 | 0.0 / 1.5 / 5.8 | 11.9 / 4.0 |
| `chooseUnit` | 25,456 | 46% / 100% | 2.9 (2.8–3.2) | 2.9 | 3.0 (2.5–3.5) | 9 | 0.0 / 1.1 / 4.4 | 12.8 / 4.5 |
| `unMapData` 4000 entries | 24,400 | 35% / 100% | 2.9 (2.6–3.1) | 2.7 | 3.7 (3.4–4.7) | 11 | 0.5 / 2.2 / 8.7 | 12.9 / 5.2 |
| `constrData` 4000 fields | 24,400 | 34% / 100% | 2.7 (2.5–3.6) | 2.9 | 3.8 (3.3–4.1) | 10 | 0.2 / 2.0 / 7.6 | 12.2 / 4.8 |
| `keccak_256` 0 bytes | 4,024 | 100% / 19% | 2.6 (2.5–3.4) | 2.9 | 4.0 (3.9–5.0) | 8 | 0.0 / 0.6 / 1.2 | 5.3 / 2.8 |
| `unConstrData` | 24,400 | 35% / 100% | 2.6 (2.4–2.9) | 2.5 | 2.9 (2.6–3.2) | 10 | 0.0 / 3.4 / 13.5 | 11.0 / 4.6 |
| `unListData` 4000 items | 24,400 | 35% / 100% | 2.6 (2.3–2.9) | 2.4 | 3.4 (3.1–4.4) | 9 | 0.2 / 2.0 / 7.9 | 11.0 / 4.5 |
| `listData` 4000 items | 24,400 | 37% / 100% | 2.5 (2.4–3.1) | 2.5 | 3.5 (3.2–3.7) | 9 | 0.2 / 1.8 / 7.0 | 10.7 / 4.2 |
| `bData` | 24,400 | 31% / 100% | 2.5 (2.3–2.6) | 2.1 | 2.8 (2.4–3.1) | 8 | 0.0 / 1.7 / 6.9 | 10.8 / 3.6 |
| `chooseList` 4000 items | 24,400 | 61% / 100% | 2.5 (2.3–2.7) | 2.3 | 3.4 (3.2–4.1) | 9 | 0.2 / 1.2 / 3.6 | 7.9 / 3.1 |
| `headList` 4000 items | 24,400 | 49% / 100% | 2.4 (2.2–2.6) | 2.3 | 3.5 (3.0–4.5) | 9 | 0.2 / 1.6 / 6.2 | 10.0 / 3.8 |
| `mkPairData` | 24,400 | 31% / 100% | 2.4 (2.3–3.1) | 2.3 | 2.9 (2.6–3.3) | 10 | 0.0 / 2.8 / 10.6 | 10.3 / 4.2 |
| `ifThenElse` | 25,568 | 49% / 100% | 2.3 (2.1–2.5) | 2.2 | 3.1 (2.9–3.7) | 8 | 0.0 / 0.8 / 3.0 | 8.4 / 2.9 |
| `iData` | 24,400 | 32% / 100% | 2.3 (2.1–2.7) | 2.4 | 2.8 (2.5–3.6) | 8 | 0.0 / 1.8 / 6.8 | 9.5 / 4.0 |
| `unBData` | 24,400 | 34% / 100% | 2.2 (2.0–2.6) | 2.2 | 2.9 (2.8–3.3) | 8 | 0.0 / 1.3 / 5.6 | 9.2 / 3.7 |
| `fstPair` | 24,400 | 63% / 100% | 2.2 (2.0–2.6) | 2.2 | 3.2 (2.8–3.7) | 7 | 0.0 / 1.1 / 3.2 | 6.8 / 2.6 |
| `unIData` | 24,400 | 34% / 100% | 2.2 (2.0–2.8) | 2.2 | 3.1 (2.7–3.5) | 8 | 0.0 / 1.5 / 5.8 | 9.1 / 3.7 |
| `chooseData` | 24,400 | 52% / 100% | 2.1 (1.9–2.4) | 2.1 | 3.4 (2.9–4.0) | 7 | 0.0 / 0.7 / 2.7 | 7.9 / 2.9 |
| `bls12_381_G1_compress` | 2,853 | 100% / 49% | 2.1 (1.7–2.5) | 2.1 | 8.0 (7.6–8.7) | 7 | 0.0 / 0.7 / 1.3 | 3.4 / 2.1 |
| `sndPair` | 24,400 | 63% / 100% | 2.1 (2.0–2.4) | 2.0 | 3.3 (3.2–3.9) | 7 | 0.0 / 1.1 / 3.1 | 6.8 / 2.6 |
| `serialiseData` I 0 | 3,703 | 100% / 63% | 2.0 (2.0–2.4) | 2.5 | 3.6 (3.3–4.1) | 7 | 0.0 / 1.1 / 2.3 | 4.0 / 2.4 |
| `bls12_381_G2_compress` | 2,526 | 100% / 43% | 1.8 (1.7–2.3) | 1.8 | 8.1 (7.7–8.9) | 6 | 0.0 / 0.6 / 1.2 | 3.6 / 2.0 |
<!-- /register -->

**To repeat.** `BuiltinTimeMain budget 2 7`, `heap` and `export`, `MempoolTimeMain 3 15 none` and `blocks` (`tools`;
`--cpus 2` for table 5), with the names in tables 2 and 4, and the timer's
[README](../../scripts/oracle/plutus/timing/README.md). Raw run artifacts are not published.
