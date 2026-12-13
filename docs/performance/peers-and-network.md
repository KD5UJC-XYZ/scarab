<!-- SPDX-License-Identifier: Apache-2.0 -->
# Peers, connections and the network path

Part of [Performance](../performance.md). The tables and listings are copied from the register [`docs/data/performance-log.json`](../data/performance-log.json) by `scripts/render_performance.py`.

## 18. The cost of an extra hot session (G1.1)

The design asks what one more hot peer costs (D5): a hot session runs ChainSync, BlockFetch and TxSubmission2, so each one
is a header-validating client with its own pipelined reads.

**Devnet, steady state.** `devnet.py relay --seconds 300` with the Scala node following 1 and then 3 reference nodes (the
governor keeps every `--peer` hot), the container sampled every 5 s by `docker stats` (2 CPUs, 2 GB; the first minute dropped):

<!-- register:table perf-19.t1 -->
| hot peers | CPU mean (median) | resident memory mean (max) | blocks applied | relay scenario |
|---|---|---|---|---|
| 1 | 8.9% (6.6%) of the container | 275 (279) MiB | 194 | passed |
| 3 | 7.7% (6.4%) | 279 (291) MiB | 199 | passed |
<!-- /register -->

Two more hot sessions cost about 2 MiB each and no measurable CPU. The devnet makes one block about every 20 s, so this is the
price of idle sessions and keep-alives, not of fetching: the difference in CPU is below the noise of a shared host.

**Preview, one peer.** The official topology has one bootstrap peer, so one hot session is all the public network gives: a
30-minute follower from genesis (`config.json` and `topology.json` of the official Preview files, no `--peer`, `-Xmx3g`, 3 CPUs,
6 GB) applied 517,605 blocks (epoch 132, about 290 blocks/s), the container used a mean of
204% of one CPU (maximum 295%) and a mean of 1.8 GB (maximum 2.7 GB resident, heap capped at 3 GB). That number is the cost of the
sync with one hot peer; the extra cost of a second, third or twentieth session against the public network was not measured:
it needs more reachable relays than the official topology lists. The test of the full target (30 established, 20 hot) is in
`FortyBearersSuite` (in-memory bearers, no CPU figure).

**Not measured.** Fetching in parallel from several hot peers during a long catch-up (the part the fetch mode will change, issue
#144). Repeat with `devnet.py relay --peers N` and `docker stats` on the node's container, or on a Preview follower with a
topology of several local roots.

## 20. The cost of the peer metrics callbacks (G1.2)

The hot sessions report to `PeerMetrics` on the per-header and per-block path: one `Peer.Observation.HeadersArrived` per ChainSync
batch (the slots of its roll-forwards, one arrival time) and one `BlocksArrived` per BlockFetch request, each a single
`Ref.update` of an immutable value (two 180-slot sorted maps and two small registries). Mainnet applies about 25 blocks a second.

**Micro-benchmark** (`tools/runMain xyz.kd5ujc.scarab.node.PeerMetricsBench`, one JVM, three interleaved rounds, steady
state: full boards, 20 peers; median ns after warm-up; the machine was loaded by a devnet and two followers). The first round
is cold JIT, the last two are the figures:

<!-- register:table perf-21.t1 -->
| what | per header or block |
|---|---|
| a header, a batch of 128 (a pipelined round far behind), pure | 320 to 396 ns |
| a header, a batch of 16 | 330 to 416 ns |
| a header on its own (at the tip) | 478 to 556 ns |
| the same through `Ref.update` in IO, batch of 128 / of 1 | 333 to 343 ns / 508 to 542 ns |
| a block, a range of 100 / on its own | 307 to 393 ns / 781 to 866 ns |
| `hotScores` for 20 peers, once per governor pass that demotes | 21 to 26 us |
<!-- /register -->

At the tip a block and its header cost under 2 microseconds in all, against the 40 ms between mainnet blocks (0.005%); in a
catch-up at 300 blocks a second under 1 microsecond a block, against 3.3 ms (0.03%).

**Preview from genesis, base against final** (the method of section 6, D8): the build before the stage (`5f3b6174`) and this
one, started together, each `follow --genesis-dir fixtures/preview/genesis --peer preview-node.play.dev.cardano.org:3001`
in a container of 2 CPUs and 6 GB, `-Xms2g -Xmx3g`, G1 with a 20 ms pause goal, 660 s, a fresh database each, on a host
that also ran a devnet and `check`:

<!-- register:table perf-21.t2 -->
| | base | final |
|---|---|---|
| blocks applied after 120 s / 300 s / 600 s | 47,182 / 107,450 / 181,216 | 48,916 / 109,217 / 182,692 |
| blocks applied in 660 s | 188,373 | 188,979 (+0.3%) |
| reconnects, errors, stalls | 0 | 0 |
<!-- /register -->

The final build is not slower (the difference, +0.8% to +3.7%, is within the noise of two runs on a shared host); the callbacks
do not add a cost that can be measured on the apply path. One hot peer is all the public Preview topology offers, so the
update contends with no other session; the contention of 20 sessions on the one `Ref` was not measured (a compare-and-set that
retries on a 20-peer value of this size costs microseconds, once per batch).

## 22. Channel ingress and fiber boundaries (#132, #154)

The multiplexer replaces an SDU-counted blocking ingress queue with a byte-counted queue that fails an
oversized peer without blocking unrelated protocols. Each background fiber returns a closed outcome to
its owner. `tools/runMain xyz.kd5ujc.scarab.network.MuxThroughputBench` measures messages over an
in-memory bearer with a bounded credit window; `tools/runMain
xyz.kd5ujc.scarab.node.FiberBoundaryBench` measures the error scope and pool-attribution race.

Docker JDK 21.0.11, four active processors, shared loaded host, October 18 2026. The same benchmark source
ran on baseline `bea81d57` and the preserved fiber implementation `3f5a479c`; baseline source was injected
as an additional test source without changing its checkout. After the initial cold rounds, sequential
warmed runs gave these medians per message (one baseline sample, two fiber samples):

<!-- register:table perf-23.t1 -->
| payload / credit window | baseline | fiber implementation |
|---|---:|---:|
| 1,400 bytes / 64 | 6.04 us | 7.71–8.62 us |
| 400 bytes / 64 | 5.23 us | 6.92–7.03 us |
| 65,000 bytes / 8 | 211.58 us | 202.73–223.06 us |
<!-- /register -->

Small messages cost about 1–3 additional microseconds in this benchmark. Large-message differences are
within the observed run variation. This is an in-memory channel measurement, not end-to-end validation
throughput. Fiber start/join measured 496 ns without a scope and 808 ns with `Fault.fiber`; inline
`Handle.allow` was 73 ns. Queue offer/take measured 523 ns, and racing it against pool attribution measured
1,957 ns. Decoding the benchmark block took 4,936 ns. The added cost buys explicit ownership of errors
and bounded ingress without head-of-line blocking; these measurements do not claim it is free.

Original implementation `1c4d6806` versus parent `ee19ac38` also had two 330-second paired Preview
comparisons, recording a 0.4% reduction in applied blocks and no errors. These are historical stage
observations, supporting rather than replacing the channel measurements. Current regression gates use
local tests and private devnets.


## 23. Ledger peers at the Preview tip (G1.3b, #137)

Historical acceptance run on d05e38d8, 2026-10-18: official Preview configuration and topology,
no explicit peer, 1,860 seconds of observation after restoring a copied snapshot; Docker JDK21,
3 CPUs, 3GiB heap, MALLOC_ARENA_MAX=2. The original database was unchanged. This retained run
is reused during integration; no new public-network sync was started for these measurements.

The tip was reached in29 seconds. The governor held20 ordinary hot peers plus5 big-ledger hot
peers, with big-ledger known/established/active15/10/5. Container CPU after the first100 seconds
averaged7.5% of one CPU; whole-run CPU averaged14.3% and peaked229% during restore/replay/catch-up.
RSS averaged1.44GiB and peaked1.59GiB. The earlier single-peer G1.1 run averaged5.4% CPU at the tip
and1.74GiB RSS, so this run shows roughly2 percentage points more CPU for the extra sessions.
These are separate observations, not a controlled memory experiment.

One twelve-step churn round ran. Steps1–10 met their targets; steps11/12 timed out below the
known/established targets. Long-duration behavior and repeated churn remain broader G1/K4 coverage.
Source selection, traces, exact pool counts and remaining differences are in the
[peer-selection design](../design/peer-selection.md), sections7d/7e.


## 37. Coordinated BlockFetch service model (#148)

2026-10-20, JDK21 Docker, `SCARAB_BENCH=1 node/testOnly *FetchCoordinationBenchSuite`,
fixed TestControl seed 13. The production coordinator serves 24 advertised 32KiB
blocks through 20ms and 400ms RTT virtual peers, fixed 4Mbps serialization and at
most three outstanding requests per peer. Each peer has one serialized body writer;
parallel requests cannot multiply its link bandwidth. The comparison baseline is an
explicit idle-worker/serial-request model, not a run of the historical executable.

<!-- register:table perf-42.t1 -->
| Policy | All blocks available (virtual ms) | Fully drained (virtual ms) | Duplicate bytes |
|---|---:|---:|---:|
| Modeled idle/serial baseline | 1324.288 | 1324.288 | 0 |
| Bulk, target 1 | 1186.432 | 1186.432 | 0 |
| Bulk, target 2 | 1186.432 | 1186.432 | 0 |
| Deadline, target 1 | 1592.864 | 1592.864 | 0 |
| Deadline, target 2 | 1592.864 | 1710.720 | 655360 |
<!-- /register -->

Bulk's preferred-peer handover briefly has two active peers even with target 1,
as permitted upstream. The default deadline target stays on the fast peer; target 2
can duplicate traffic without improving this workload's tip time. Base payload is
786432 bytes. Per-peer peaks are three requests and 393216 estimated bytes, within
the GSV window including complete-block overshoot; all credit drains. These are
controlled service-model results, not host throughput, a mainnet forecast or an
argument to change the reference defaults. They support retaining default target 1
and exposing `MaxConcurrencyBulkSync`/`MaxConcurrencyDeadline` for measured tuning.
The former real two-peer observations above remain historical evidence for the old
range-per-idle-connection policy.

The workload was rerun unchanged on final runtime `e67e5117e` (2026-10-21 UTC),
with identical numbers above; benchmark-log SHA-256
`57050133c4f648ae8e6798cc753130fea0bf718713066797c9098e76708ae732`.
The separate private 300-second relay passed: 53/58 samples within one block,
peak lag seven, equal final tips and transaction inclusion. Twelve reconnects
were observed (eleven KeepAlive client-idle timeouts and one no intersection);
[#292](https://github.com/KD5UJC-XYZ/scarab/issues/292) tracks classification.
This finite passing gate is not a zero-reconnect or old/new throughput comparison.

The workload was rerun on 2026-10-25 UTC when the decisions moved to the reference's
decision loop (#430): each peer's fetch client now takes the requests the loop adds from
the whole candidate (24 headers at once), instead of offering 4-header publication batches.

| Policy | All blocks available (virtual ms) | Fully drained (virtual ms) | Duplicate bytes |
|---|---:|---:|---:|
| Modeled idle/serial baseline | 1324.288 | 1324.288 | 0 |
| Bulk, target 1 | 1592.864 | 1593.864 | 0 |
| Bulk, target 2 | 1186.432 | 1187.432 | 0 |
| Deadline, target 1 | 1592.864 | 1593.864 | 0 |
| Deadline, target 2 | 1592.864 | 1993.144 | 786432 |

With the whole candidate decided at once, target 1 serves it from the preferred fast
peer alone in two 393216-byte requests (the GSV window plus the crossing block), so bulk
target 1 no longer exercises the handover seen above; target 2 spreads it across both
peers. Per-peer peaks stay within the window including complete-block overshoot, and all
credit drains. The same caveats apply: a controlled service model, not a throughput claim.



## 38. Genesis integration observations (#33)

The private stage runs on Euler (2026-10-21 UTC) used frozen runtime `3819a43af`,
Docker JDK21 and cardano-node 11.1.3. These are bounded compatibility and lifecycle
observations, not a production sync-throughput benchmark or a comparison with an
older Scarab build.

<!-- register:table perf-43.t1 -->
| Scenario | Observed result |
|---|---|
| Genesis trusted-local-root relay, 300 seconds of load | All 59 tip samples within one block; equal final tips, 266 transaction inclusions and reverse duplex headers 1→148; zero errors or reconnects. Initial observation also permits the native 120-second no-intersection repromotion delay. |
| Genesis soak, 600 seconds | 318 block applications across epochs 0–12; 30/30 ledger comparisons matched, zero errors/reconnects; 231 metric series validated on both endpoints. |
| Genesis V5 restart | Both processes stopped in 0.7 and 0.6 seconds; snapshot restoration passed. |
| Genesis seven-era e2e | 1,706 block applications, 66/66 Shelley–Conway ledger comparisons matched, zero validation/fatal errors or reconnects. Byron UTxO is checked at handover because the reference CLI cannot query a Byron ledger directly. |
<!-- /register -->

Commands and association requirements are in the [Genesis design](../design/genesis.md).
The local-root relay disables peer sharing to match native `LocalRootsOnly` honest
availability; it does not change production thresholds. Earlier unrestricted-HAA
and premature-observation failures remain failed observations. The relay’s strict
final-tip, lag, transaction inclusion and continued inbound-following assertions
are unchanged. Completed run databases and owned containers were removed after
retaining compact source, input and result receipts. The subsequent negotiated-Mux correction on `43d940871` passed independent source
review, 8,379 standard tests (16 existing optional-input skips), extended fuzz and
two corrected-build 300-second relays: Genesis/no peer sharing and Praos/peer sharing.
Both had 59/59 samples within one block, equal final tips, 270 transaction inclusions,
zero errors/reconnects and continuing reverse sessions (headers 1→160 and 2→168).
These later runs use the same assertions; the earlier observations above remain
bound to `3819a43af`.


## 39. Received-forest selection and idle decisions (#309 review)

Measured on Euler on 2026-10-22 UTC, Docker JDK 21.0.11 / Scala 3.3.8 / sbt 1.10.7,
using [SelectionReviewBenchmark](../../tools/src/main/scala/xyz/kd5ujc/scarab/node/SelectionReviewBenchmark.scala)
at `b507f895b`. Reproduce with
`bash scripts/sbtw "tools/runMain xyz.kd5ujc.scarab.node.SelectionReviewBenchmark"`
in the repository's JDK container. These are synthetic header forests: a linear
path or independent one-header forks. Each condition has 20 warmup and 100 measured
calls to production `AvailableBlocks.candidates` and `CandidateSelection.project`.
Admission keeps paths containing the last hash; full rescans model startup or LoE
reconsideration. Neither condition runs ledger checks, body IO or network traffic.

<!-- register:table perf-44.t1 -->
| Forest | Originals | Mean admission elapsed / thread CPU | Mean full rescan elapsed / thread CPU |
|---|---:|---:|---:|
| Linear | 128 | 0.398 / 0.399 ms | 0.803 / 0.756 ms |
| Independent forks | 128 | 0.674 / 0.670 ms | 0.612 / 0.613 ms |
| Linear | 1,024 | 1.885 / 1.878 ms | 3.706 / 3.710 ms |
| Independent forks | 1,024 | 2.017 / 1.996 ms | 4.796 / 4.778 ms |
| Linear | 4,096 | 10.055 / 10.015 ms | 10.117 / 10.085 ms |
| Independent forks | 4,096 | 11.895 / 11.855 ms | 16.620 / 16.564 ms |
<!-- /register -->

The scan has measurable cost and grows with the retained forest. These observations
cover the stated input sizes, not a latency bound, whole-node throughput, production
memory use or a speed comparison with Haskell. JVM compilation and collection can
influence this single-process microbenchmark. Native consensus `82ecba329`
`ChainSel.hs:115–211` starts selection from the immutable-root forest, caps initial
paths at `k` with LoE enabled, and sorts eligible differences at line 1143. Receipt
caps would discard still-selectable postponed forks, so this review introduces none.
The received index and processed forest retain raw originals in memory until durable
immutable progress permits collection; this does not promise a disk-only body index's
memory footprint or bounded memory during a long LoE stall. (Later: #395 moved the received
index's bodies to its log, and #416 the processed forest's; with a received log both now keep
metadata in memory and read bodies back from the log. Since #684 the pool's cache of received
bodies holds a body only until its admission is processed, and since #683 opening the log keeps no
body.)

A separate real-storage control opens and resumes a selected suffix, acquires the
production selector, then reopens it again. The selected suffix stays unchanged and
selection performs zero additional ledger applications when it is already the native
winner. A different recovered winner still switches through its validated common
prefix. The control's 1.099-second test duration includes initial fixture/database
work and is not a restart-only latency measurement.

The native decision cadence remains 10 ms for Praos and 40 ms for Genesis (since 2026-12-11 the Praos loop
waits for a change and no longer runs at that period: section 77). A controlled
test establishes that 100 unchanged refreshes do not wake the decision watcher.
Forced-refresh measurements, after 1,000 warmup and over 10,000 measured refreshes,
were 88.92 ms elapsed / 390 ms process CPU with zero peers and 367.04 ms elapsed /
940 ms process CPU with 32 peers. Process CPU includes parallel JVM compilation and
collection; these batches do not measure whole-node steady-state idle CPU. The
coordinator serializes input observations, reservations and dynamo demotion with GSM
phase publication. A controlled test blocks demotion, requests CaughtUp, and requires
demotion completion before the phase write can proceed.

## 23. Mux receive buffer (#356)

`Mux.channel.recv` kept the bytes of a message not yet decoded as one `Bytes` and appended every SDU with
`held ++ more`, which copies the whole buffer each time: a message of n bytes arriving in 16 KiB reads costs
about n squared / 32,768 byte copies. It is now a `ReceiveBuffer`: one array that doubles when full (amortised
constant time per appended byte), shown to the decoder as a window without a copy. This is the
performance-critical imperative exception of AGENTS.md: the mutation is local to one channel, whose `recv`
holds the channel lock, behind `append`, `view`, `consume` and `clear`; bytes once shown are never written
again. The decoder also runs once per doubling of the buffer (or when the queue is empty), not after each SDU,
so a decoder that rereads a long array is also linear overall. The handshake channel still decodes after every SDU.

`tools/runMain xyz.kd5ujc.scarab.network.MuxThroughputBench` gained `one message of N MiB`: one message
sent through two node-to-client muxes over an in-memory bearer; milliseconds from send to decoded, median of five
after a warm-up. Docker JDK 21.0.11, same container image and source for both builds, shared host with a load average
of about 20 on 24 processors (October 22 2026), so the absolute figures are pessimistic and the small-message rows
are noise of the same size as their difference.

<!-- register:table perf-45.t1 -->
| message | before (`held ++ more`) | after (`ReceiveBuffer`) |
|---|---:|---:|
| 4 MiB | 52 ms | 69 ms |
| 16 MiB | 507 ms | 210 ms |
| 32 MiB | 1,877 ms | 420 ms |
| 64 MiB | 10,109 ms | 882 ms |
| 1,400 bytes / window 64 | 57.9 us | 65.7 us |
| 400 bytes / window 64 | 43.5 us | 40.8 us |
| 65,000 bytes / window 8 | 680 us | 925 us |
<!-- /register -->

Before, doubling the message size multiplied the time by 4 to 5 (quadratic); after, by 2 (about 13 ms a MiB).
The small-message rows are within the spread this loaded host gave between runs of the unchanged code (the
section 22 figures for the same rows were 5 to 8 us on an idle host).

The capacity decision of `append` was then made a pure function in `Long` arithmetic (`end + incoming` could wrap
as an `Int` near the 2 GiB array limit). On the same loaded host the two builds ran back to back (load average about
45), baseline then change: 4 MiB 85.7 / 73.5 ms, 16 MiB 351 / 258 ms, 32 MiB 587 / 660 ms, 64 MiB 1,240 / 1,484 ms,
65,000 bytes 1,349 / 1,287 us; differences are within this host's run-to-run spread. The decision allocates nothing
unless the array grows.

Batching only covers SDUs that are already queued. When the queue runs dry after every SDU the decoder runs after
each, so a decoder that rescans its prefix still does quadratic work overall; the buffer removes the copying, not
that cost. An SDU that would overflow the buffer while batching is held until the complete message already buffered
has been decoded (`Mux.Config.receiveBufferLimit` lets a test use a small limit).

## 41. Mux stream decoder partial frames

`protocol.Mux.Decoder.feed` appended each feed's share of a frame to the payload received so far with
`payload ++ more`, copying it on every feed: a frame of n bytes fed in pieces of c bytes cost about
n squared / 2c bytes. The nightly fuzz target `mux-stream` feeds its input in pieces of 1 to 23 bytes derived
from the input's first eight bytes; when all of them are 0 modulo 23 the pieces are single bytes. The decoder now
keeps the parts of the active frame, newest first, and joins them once when the frame completes, as network-mux
0.11.0.0 `Network/Mux/Bearer/Socket.hs` `recvLen'` concatenates the chunks of one SDU; a carried part is compacted
so it does not pin the caller's read buffer. Production ingress (`network.Mux`, `readPayload`) already collects
parts and does not call `feed`.

Allocation on the test thread (`ThreadMXBean.getThreadAllocatedBytes`) for the decode loop of that target, Docker
JDK 21.0.11, October 25 2026; the fuzz budget is 24 MiB plus 2,000 bytes per input byte:

<!-- register:table perf-47.t1 -->
| input | before | after |
|---|---:|---:|
| 64 frames of 4,096 bytes fed a byte at a time (262,917 bytes) | 630.5 MB (2,398 B per byte) | 107.5 MB (408 B per byte) |
| 5,797 frames of 138 bytes, pieces of 1 and 16 bytes (800,016 bytes) | 41.6 MB | unchanged |
<!-- /register -->

The nightly failure on seed 20751332 was the target's own oracle, not the decoder: it joined the re-encoded frames
with a fold over `Bytes.++`, quadratic in the frame count (1.09 GB of the 1.12 GB measured for 3,980 frames). The
oracle now compares each frame with the input slice at its offset.

## 45. The CBOR walk of the mini-protocol reader: functional against imperative (#657)

**2026-10-31.** `ProtocolWire.Reader` reads every node-to-node and node-to-client message. Its `skip` walks one CBOR
item without building it: it is how a BlockFetch `MsgBlock` and a ChainSync header are taken off the wire as
opaque items, so most of the bytes a node receives pass through it. It is imperative: a mutable position and item
count, `while` loops, a mutable stack of open containers and `boundary`/`break` for the typed failures. AGENTS.md keeps
that form only on a hot path with a measured benefit, so the same walk was written without mutation and the two timed,
in the manner of section 40.

**The functional form.** `WireSkipFunctional` (in the protocol tests): each read is a pure function of the position
that returns its value and the next position, or the failure, as an `Either`; the walk is a `@tailrec` loop whose
parameters are its whole state (the position and item count, what the innermost container still waits for, the
parents on a `List` and their count); the checks are the reader's, in the reader's order.

**Equivalence.** `WireSkipEquivalenceSuite` compares the item and where it ends, or the error, for: the 730 real
blocks of `WireCorpus` (the Haskell node's 648 Preview immutable blocks, the first 70 preprod blocks, the 12 mainnet
fixture blocks); every prefix of each up to 512 bytes and 512 evenly spaced longer ones; sixteen seeded single-bit
changes of each; each block at its own smallest accepted depth, item count, string length and message size and one
below; every short prefix under small limits, where a limit and the end of input meet; and hand-made indefinite
strings, simple values and reserved heads. All are equal. Three deliberate changes to the functional form (the depth
bound off by one, the container bound taken before the item is counted, the item counted after its head is read) are
each caught.

**Harness and environment.** `WireSkipBench`, the method of section 40: eight warm-up passes of each variant of about
50 ms, then ten rounds of about 250 ms in ABBA order; a JVM reports the median of its rounds, and the table gives
the median of four JVMs (two starting with each variant) and their range. Every input is read by both outside the
timed region and the results compared. Limits: a BlockFetch `MsgBlock` while streaming
(`Limits(2500000, 2499991, 64, 24, 8192)`), with 65,535 items for the one large message. Euler (Intel Core Ultra 9
285K, WSL2), shared with other containers (load average 2.5 to 5.3); Docker image `scarab-jdk:local`
`sha256:8f00ab6b6e1eed196c2b835bfd558507dfc29fac3153936fa38596248d7ebc76`, JVM 25.0.4.1+1-LTS,
`--cpuset-cpus=8-11 --memory=4g --network none`, `-Xms2g -Xmx2g -XX:+UseG1GC -XX:ActiveProcessorCount=4`; classes
built from `3d661a37b`.

<!-- register:table perf-51.t1 -->
| Workload | Imperative µs/op | Functional µs/op | MB/s imp. / func. | MB allocated/op imp. / func. | Time, median (per-JVM range) | Allocation, median (per-JVM range) |
|---|---:|---:|---:|---:|---:|---:|
| Preview blocks (648, 653,017 B) | 172.2 | 553.3 | 3,792 / 1,180 | 0.474 / 3.794 | 3.22× (3.11× to 3.25×) | 8.0× (8.0× to 8.0×) |
| Preprod blocks (70, 58,673 B) | 32.1 | 88.3 | 1,831 / 664 | 0.095 / 0.627 | 2.79× (2.71× to 2.96×) | 6.6× (6.6× to 7.3×) |
| Mainnet fixture blocks (12, 28,728 B) | 17.9 | 42.7 | 1,608 / 672 | 0.071 / 0.294 | 2.42× (2.36× to 2.57×) | 4.1× (4.1× to 4.5×) |
| All 730 in one message (740,420 B) | 207.1 | 614.9 | 3,576 / 1,204 | 0.448 / 4.483 | 3.00× (2.92× to 3.14×) | 10.0× (10.0× to 10.9×) |
<!-- /register -->

**Result.** The functional walk takes 2.4 to 3.2 times as long and allocates 4 to 11 times as much, on every
workload and in every JVM: a `Right`, a tuple and a position object per read, where the imperative walk allocates only
the stack and the item it returns. The reader keeps its imperative form, under a class-level `@SuppressWarnings` that
cites this section. The codecs' cursor over the reader (the typed reads a codec makes in its `readFrom`) was not
measured separately; it is built from the same reads as the walk.


## 48. The CBOR decoder: functional against imperative (#650)

**2026-10-31.** `Cbor.decode` reads every block, header, transaction and message a node receives into an index of its
items: two ints per item, where it starts and where it ends, from which the views of a decoded document are read
(`Index` and `Document` in `Cbor.scala`'s package). It is imperative: a mutable position and item count, a stack of open
containers in growable arrays, an index in growable blocks, and `boundary`/`break` for the typed failures. AGENTS.md
keeps that form only on a hot path with a measured benefit, so the same decode was written without mutation and the two
timed, in the manner of sections 40 and 45.

**The functional form.** `CborDecodeFunctional` (in the codec tests): each read is a pure function of the position that
returns its value and the next position, or the failure, as an `Either`; the open containers are immutable frames on a
`List`; the index is two persistent vectors, the start and end of each item appended as it begins, a container's end set
with `updated` when it closes; the walk is a `@tailrec` loop over its whole state. The checks are the decoder's, in the
decoder's order.

**Equivalence.** `CborDecodeEquivalenceSuite` compares the index (each item's start and end, in item order) or the error,
for: the 730 real blocks of `CborCorpus` (the corpus of section 45), also inside a larger buffer; every prefix of every
tenth block up to 256 bytes and 64 evenly spaced longer ones, decoded whole and as a prefix; sixteen seeded single-bit
changes of every fifth block; every twentieth block at its smallest accepted item, depth, string and input limits and one
below; hand-made strings, chunks, simple values, floats, tags, breaks and reserved heads under nine sets of limits; and a
nesting of 100,000 levels. All are equal. Four deliberate changes to the functional form (the depth bound off by one, the
map pair bound, the unmatched-key test of an indefinite map, the remaining bound of a chunked string) are each caught.

**Harness and environment.** `CborDecodeBench`, the harness of section 45 (`WireSkipBench`) with the decoder in place of
the walk: eight warm-up passes of each variant of about 50 ms, then ten rounds of about 250 ms in ABBA order; a JVM reports
the median of its rounds, and the table gives the median of four JVMs (two starting with each variant) and their range.
Every input is decoded by both outside the timed region and the extents of their items compared. Limits: those of a
block (`CborCorpus.Blocks`, 2,500,000 bytes and items). Euler (Intel Core Ultra 9 285K, WSL2), shared with other
containers (load average 1.7 to 2.5); Docker image `scarab-jdk:local`
`sha256:8f00ab6b6e1eed196c2b835bfd558507dfc29fac3153936fa38596248d7ebc76`, JVM 25.0.4.1+1-LTS,
`--cpuset-cpus=8-11 --memory=4g --network none`, `-Xms2g -Xmx2g -XX:+UseG1GC -XX:ActiveProcessorCount=4`.

<!-- register:table perf-54.t1 -->
| Workload | Imperative µs/op | Functional µs/op | MB/s imp. / func. | MB allocated/op imp. / func. | Time, median (per-JVM range) | Allocation, median (per-JVM range) |
|---|---:|---:|---:|---:|---:|---:|
| Preview blocks (648, 653,017 B) | 137.6 | 1,500.0 | 4,745 / 435 | 0.481 / 11.113 | 10.86× (10.83× to 10.99×) | 23.1× (23.1× to 23.1×) |
| Preprod blocks (70, 58,673 B) | 25.8 | 287.7 | 2,275 / 204 | 0.084 / 2.066 | 11.16× (11.13× to 11.21×) | 24.6× (24.6× to 24.6×) |
| Mainnet fixture blocks (12, 28,728 B) | 10.7 | 120.6 | 2,681 / 238 | 0.032 / 0.865 | 11.29× (11.08× to 11.35×) | 26.8× (26.8× to 26.8×) |
| All 730 in one message (740,420 B) | 161.3 | 2,337.5 | 4,590 / 317 | 0.231 / 16.219 | 14.41× (14.06× to 14.63×) | 70.3× (70.3× to 70.3×) |
<!-- /register -->

**Result.** The functional decode takes 10.8 to 14.6 times as long and allocates 23 to 70 times as much, on every
workload and in every JVM: a `Right`, a tuple and a position per read as in section 45, and on top of that an immutable
frame per child of a container and a persistent vector update per item. The decoder and its index keep their imperative
form, under a `@SuppressWarnings` that cites this section.

## 53. Detached RecD records: what reading them costs an ordinary decode (#687)

**2026-11-02.** #687 reads a `RecD` record written as an empty indefinite list with its fields after the break, as
the reference does: `Cbor.decode` takes the offsets of such records (`Cbor.Detached`) and says whether a decode held an
empty indefinite list; `DetachedRecords.read` decodes and reads as before, and only when that refuses or the input holds
an empty indefinite list walks the input as the reference's decoders would and reads it again. An ordinary decode pays
for two more fields of its decoder (the records, none) and a test at each indefinite list; an ordinary block read pays
that and one test of the flag.

**Harness and environment.** `CborDecodeBench` (section 48), imperative variant, and `DetachedRecordsBench` (ledger
tests, the same method: eight warm-up passes, then ten rounds of about 250 ms, the median of the rounds), each run in
two JVMs on the sources of `main` (`1b78a6d71`) and two on #687's, alternately, in one container on Euler shared with
other work (`--cpus 6`, JVM 25.0.4.1+1-LTS). `Block.decodeShelley` reads the Shelley-based blocks of `WireCorpus`; none
of them holds an empty indefinite list, so none is walked. The walk alone is timed on every block, the cost a peer
could make a block pay at most by putting an empty indefinite list in it.

<!-- register:table perf-59.t1 -->
| Workload | main µs/op (two JVMs) | #687 µs/op (two JVMs) | main B/op | #687 B/op |
|---|---:|---:|---:|---:|
| `Cbor.decode`, Preview blocks (648, 653,017 B) | 142.5 / 147.6 | 154.4 / 157.3 | 481,152 | 496,704 |
| `Cbor.decode`, preprod blocks (70, 58,673 B) | 27.2 / 27.3 | 29.4 / 28.8 | 83,936 | 85,616 |
| `Cbor.decode`, mainnet fixture blocks (12, 28,728 B) | 11.8 / 11.3 | 11.8 / 11.6 | 32,256 | 32,544 |
| `Cbor.decode`, all 730 in one message (740,420 B) | 187.2 / 172.4 | 170.0 / 172.9 | 230,576 | 230,600 |
| `Block.decodeShelley`, 674 Shelley-based blocks (691,882 B) | 2,924 / 3,001 | 3,341 / 2,978 | 7,582,797 / 7,701,419 | 7,722,155 / 7,705,982 |
| The walk alone, the same 674 blocks (after its items were skipped without a frame) |  | 472 |  | 2,352,200 |
<!-- /register -->

The two builds differ by less than one JVM differs from the next on these runs, except that a decode allocates 24
bytes more (the decoder's two fields), 3% of the smallest blocks' allocation. The walk first stepped through every item
with an immutable frame (1,036 and 933 µs, 6.7 MB, about a third of a block read); it now reads an item with no record
in it with a loop over a stack of counts, since deeply nested refused inputs took the decoder fuzz gate over its
allocation bound, and costs about a sixth of a block read (one JVM). It runs only on an input that holds the bytes
`9f ff` and that the first read refuses or whose decode holds an empty indefinite list, and the second decode and read
only on one in which it finds a detached record.

## 56. Blocking node-to-node sockets: a thread per connection at the accept limit (#854)

**2026-11-10.** #854 moves the node-to-node sockets from fs2's asynchronous channels to blocking JDK `SocketChannel`s
(`TcpSockets`), the only JDK channels that take every option the reference's `configureSocket` sets (`SO_LINGER` among
them) and that can be bound before they connect. A blocking read holds its thread, so each live connection holds one
blocking-pool thread while its multiplexer waits for bytes. This section measures that cost at the reference's hard
limit of accepted connections (512), the most a node holds inbound; outbound connections, as many as the governor's
targets, cost the same each.

**Harness and environment.** `TcpThreadCostMain` at 400fe4094 was run from the network test classpath. The unchanged
measurement code now lives at `tools/src/main/scala/xyz/kd5ujc/scarab/network/TcpThreadCostMain.scala`, compiled by
`check` and run only by hand. It listens through `BearerServer` on loopback and opens 512 plain client sockets in the
same JVM that never read (no thread of their own). With `read` each handler runs the node's multiplexer on its connection;
with `hold`, the control, each handler holds its connection and nothing reads it. A sample is taken before the clients
connect, and again once all 512 handlers hold their connections and, with readers, the JVM's thread dump shows every
reader blocked in its read: the JVM's thread count, the process's `VmRSS`, and the committed size of native memory
tracking's `Thread` category. Two runs of each, alternately, in
one container on Euler (Docker image `scarab-jdk:local`
`sha256:8f00ab6b6e1eed196c2b835bfd558507dfc29fac3153936fa38596248d7ebc76`, JVM 25.0.4.1+1-LTS, `--cpus 4 -m 4g`), with
`-XX:NativeMemoryTracking=summary -XX:+AlwaysPreTouch -Xms512m -Xmx512m` so that heap pages touched later do not count as
the connections' memory. The host carried other load during the runs; only counts and sizes are recorded, no timings.

```sh
bash scripts/sbtw \
  'set tools / Compile / run / fork := true' \
  'set tools / Compile / run / javaOptions ++= Seq("-XX:NativeMemoryTracking=summary", "-XX:+AlwaysPreTouch", "-Xms512m", "-Xmx512m")' \
  'tools/runMain xyz.kd5ujc.scarab.network.TcpThreadCostMain 512 read' # then: 512 hold
```

<!-- register:table perf-62.t1 -->
| Handlers (512 accepted connections) | Threads, run 1 / run 2 | Resident memory, MB, run 1 / run 2 | Committed thread stacks, MB, run 1 / run 2 |
|---|---:|---:|---:|
| `read`: the multiplexer reads each connection | +513 / +511 | +127.4 / +108.7 | +56.3 / +56.2 |
| `hold`: each connection held, nothing reads it (control) | +2 / +2 | +14.1 / +20.3 | +0.1 / +0.1 |
| What the readers cost (`read` less `hold`, means) | +510 | +100.9 (202 KB a connection) | +56.1 (112 KB a connection) |
<!-- /register -->

<!-- register:listing perf-62.c1 -->
```text
HOST processors=4 java=25.0.4.1+1-LTS connections=512 handlers=read
SAMPLE at=listening threads=11 rss_kb=625708 thread_stacks_committed_kb=1641
SAMPLE at=512-connections threads=524 rss_kb=756184 thread_stacks_committed_kb=59285
DELTA threads=513 rss_kb=130476 thread_stacks_committed_kb=57644 per_connection_rss_kb=254
HOST processors=4 java=25.0.4.1+1-LTS connections=512 handlers=hold
SAMPLE at=listening threads=11 rss_kb=627532 thread_stacks_committed_kb=1637
SAMPLE at=512-connections threads=13 rss_kb=642000 thread_stacks_committed_kb=1758
DELTA threads=2 rss_kb=14468 thread_stacks_committed_kb=121 per_connection_rss_kb=28
HOST processors=4 java=25.0.4.1+1-LTS connections=512 handlers=read
SAMPLE at=listening threads=12 rss_kb=630820 thread_stacks_committed_kb=1637
SAMPLE at=512-connections threads=523 rss_kb=742164 thread_stacks_committed_kb=59169
DELTA threads=511 rss_kb=111344 thread_stacks_committed_kb=57532 per_connection_rss_kb=217
HOST processors=4 java=25.0.4.1+1-LTS connections=512 handlers=hold
SAMPLE at=listening threads=11 rss_kb=625844 thread_stacks_committed_kb=1645
SAMPLE at=512-connections threads=13 rss_kb=646612 thread_stacks_committed_kb=1750
DELTA threads=2 rss_kb=20768 thread_stacks_committed_kb=105 per_connection_rss_kb=40
```
<!-- /register -->

**Result.** At the accept limit the readers hold 512 threads, and the connections with their multiplexers take about
101 MB of resident memory more than the control, 202 KB a connection (the two `read` runs differ by 19 MB). Of that,
56 MB (112 KB a connection) is committed thread stack, reserved at the JDK's default 1 MB a thread and committed only as
deep as a blocked read goes; the rest is the multiplexers' fibers, queues and read buffers, which the control does not
run. The control's own 14 to 20 MB are the accepted sockets and their handlers. Next to the heap a syncing node runs
with (gigabytes, section 8), this is small, so the blocking design stays. A non-blocking design on the cats-effect
selector would save the threads, at the cost of a readiness capability built in `Main` and a close that the JDK defers
while a channel is still registered with a selector, so that a reset could lag the close.

## 57. A near-idle node's CPU: the HTTP servers' selector and the fetch decision's sets (#1024)

**2026-11-15.** A Scarab pool in a three-pool devnet with two cardano-node 11.1.3 pools (the Antithesis trial's
`antithesis/pool` `config`: 0.1 s slots, k = 5, no transactions) used about 0.3 cores, against about 0.02 for cardano-node
in the same seat. The effect runtime's own counters (cats-effect's per-worker `WorkerThread` and `TimerHeap` JMX beans)
showed where: about 370 timers scheduled a second, and the compute workers polling about 200,000 times a second while
99% idle. The timers come from loops that run whatever the load:
- each peer session's fetch-performance refresh every 10 ms, about 100 a second per peer (since removed: the decisions read
  each connection's GSV estimate themselves, as the reference does);
- the BlockFetch decision every 10 ms, about 100 a second (not the reference's behaviour, corrected 2026-12-11:
  section 77);
- `Scheduling.monitor` every 20 ms, 50 a second;
- the slot loop, 10 a second at these slots.

The polling needed sockets registered with the runtime's integrated selector, and the only ones were the query and
metrics HTTP servers': the node-to-node sockets are blocking (section 56). With the servers on the JDK's asynchronous
channels (`fs2.io.net.Network.forAsync`), the polls fell to about one per park.

A profile with the polling removed and both timer loops slowed down showed what remained. About 37% of the samples
were in the fetch decision: each decision rebuilt a set of every fetched hash (the pool's filled bodies, its processed
blocks and the received log's holdings), then a set of fetched points for each candidate, and `FetchCandidates` built
the selected chain's point set twice more per candidate. The change answers the decision with a membership test over
that state, read once per decision, as the reference's `readFetchedBlocks :: STM m (Point block -> Bool)` is
(ouroboros-network c45735a5 `BlockFetch/ConsensusInterface.hs:100-101`), and builds the selected chain's index once
per decision. Decisions and their 10 ms cadence are unchanged. Another 21% was VRF proving, one proof a slot. Those sets
are bounded by the volatile window, about k plus forks, so at k = 5 they are small. This change's effect on them is
expected at mainnet's k = 2160 with many peers, and is not measured here.

**Harness and environment.** Cavendish, shared with other builds, so CPU varies by about ±0.03 cores between identical
runs; the runtime's counters do not. The devnet ran under `docker compose`, with s1's image built from each JAR (`main`
03461a6f8, and the same commit with this change) and JMX enabled through `JAVA_TOOL_OPTIONS`. After setup complete and
30 s more, s1's cgroup CPU (`cpu.stat` `usage_usec`) and the runtime's counters were read at the start and the end of
a 120 s window. Each slot's wake lateness is its `startLeadershipCheck` time against the slot's start from the genesis.
The variants ran alternately. Raw logs and profiles are not published.

<!-- register:table perf-63.t1 -->
| s1 (120 s after setup complete, in run order) | Compute workers' polls a second | Timers scheduled a second | s1 CPU, cores | Slot wake lateness p50 / p99, ms |
|---|---:|---:|---:|---:|
| `main` 03461a6f8, run 1 | 165,513 | 368 | 0.305 | 0.457 / 2.346 |
| this change, run 1 | 756 | 369 | 0.201 | 0.447 / 2.564 |
| `main` 03461a6f8, run 2 | 239,132 | 371 | 0.239 | 0.370 / 0.602 |
| this change, run 2 | 769 | 369 | 0.178 | 0.365 / 1.971 |
| `main` 03461a6f8, run 3 | 189,651 | 370 | 0.282 | 0.377 / 3.573 |
| this change, run 3 (a load spike on the host: h2 and h3 rose too) | 665 | 359 | 0.301 | 0.482 / 5.252 |
| median, `main` / this change | 189,651 / 756 | 370 / 369 | 0.282 / 0.201 | 0.377 / 0.447 (p50) |
<!-- /register -->

The polls fell about 250-fold in every run, and s1's CPU by about 30% at the median. The third run of the change
coincided with more load on the host, by inference from the two cardano-node pools' CPU, which rose in that run too.
The change leaves every timer as it was; whether slot wake lateness changed is not resolved by these runs: the medians
are close, and the p99 varies from run to run more than between the builds. The timers stay, at about 370 a second,
but cost little once no worker spins on the selector: slowing the two loops above removed 244 a second and saved about
0.013 cores, inside the noise.

On the nodes the project runs, the same day, from the Docker engine's cumulative container CPU at both ends of 902 s:
a Scarab mainnet relay used 0.367 cores, and a cardano-node 11.1.3 on the same host 0.016 cores; a Scarab preprod pool
(an older build) used 0.521 cores of a 2-CPU host. Measuring the relay again the same way once it runs this change shows
its effect at mainnet scale.

## 60. The mini-protocol reader resumed: a persistent stack in its CBOR walk

`ProtocolWire.Reader.skip` now resumes: a reader given the progress of a reader of a shorter prefix of the same
message goes on with the item it stopped in, so that a message the multiplexer decodes after every SDU has each head
read once. Its loop records where each step began, and keeps the counts of its open containers on an immutable stack
(`ProtocolWire.Levels`), which a step that runs out of input leaves as the progress in constant time; the mutable
array it replaces would have to be copied there, a copy as deep as the item on every SDU. A container opened now
allocates one stack cell; nothing else in the walk changed, and the chunks of an indefinite string are read one a
step as the items are.

**Harness and environment.** `tools/runMain xyz.kd5ujc.scarab.protocol.WireSkipBench imperative 6` (section 45's
harness: every block of `WireCorpus` read with `item`, the functional walk of the same checks alongside as a yardstick)
in the JDK image on cavendish, shared with other builds (load average 22 to 30), before the change (`main`
3cad1f045) and twice after it, the first time with an earlier form of the stack (a `List[Int]`, the same allocation). Both variants gave the same item and end on all 731 inputs in each run. The spread
between rounds of one run was up to twofold, so the times compare within a run, against the functional walk, more
than across runs. Raw logs are not published.

<!-- register:table perf-66.t1 -->
| Workload (`WireSkipBench`, median of 6 rounds) | Imperative ns/op, before | Imperative ns/op, after (two runs) | B/op, before | B/op, after | Functional / imperative time, before | Functional / imperative time, after |
|---|---:|---:|---:|---:|---:|---:|
| preview blocks (648) | 1,296,320 | 1,632,142 / 1,300,851 | 473,680 | 692,752 | 2.01 | 2.05 / 2.16 |
| preprod blocks (70) | 252,608 | 229,701 / 237,796 | 95,088 | 139,824 | 1.51 | 1.72 / 2.39 |
| mainnet blocks (12) | 121,090 | 125,833 / 133,842 | 71,456 | 87,320 | 1.12 | 1.36 / 2.06 |
| all blocks in one message (740,420 B) | 1,671,531 | 1,646,908 / 1,876,088 | 447,728 | 657,440 | 1.75 | 1.96 / 2.43 |
<!-- /register -->

The walk allocates 22 to 47% more, a cell per container, and its time is within the spread of the host: the
functional walk stays 1.4 to 2.4 times slower and allocates 4 to 9 times as much, so the reader keeps its imperative
form (FUN-2 (a)). Before, a message that arrived in many SDUs, with a decode attempt after each, was read from its
start on every attempt; `PacedDecodingSuite` checks, for the shapes it paces, that no head read whole is read
again, and where a part read whole was copied, that the bytes allocated grow with the message, not its square.

## 62. Chain selection from the admitted block, through the forest's successors index (#810)

Chain selection now finds a first admission's candidates from the admitted block alone. It walks back to the selected
chain and on through the processed forest's successors index, which is kept as the reference's VolatileDB keeps
`currentSuccMap` (ouroboros-consensus 82ecba32 `Storage/VolatileDB/Impl.hs:436,518-551`). The LoE reprocessing pass
walks from the successors of each selected point. Before, every selection sorted the whole forest, checked each key
and the forest's acyclicity, rebuilt the successors with `groupBy`, and walked from every selected point. The
candidates and their order are unchanged (`AvailableBlocksPropertySuite`).

**Harness and environment.**
- *Syncs*: mainnet syncs from origin on a 24-core host, 10 minutes each. Each ran in a `scarab-jdk:local` container with
  `--cpus 6 --memory 12g` and JFR at its default settings, one run at a time.
  - Genesis mode used the peer snapshot and topology of 2026-11-24; Praos mode used a copy of the mainnet
    configuration with `ConsensusMode: PraosMode` and the two backbone relays.
  - The runs at `b32068ea9` shared the host with two devnet scenarios.
  - The syncs are bound by the network and by their peers, so a block rate is one sample of a varying quantity;
    the shares of samples are steadier.
- *Microbenchmark*: `tools/runMain xyz.kd5ujc.scarab.node.SelectionReviewBenchmark` (section 39's harness, with a
  condition added to both builds: the block after the tip of a 2,160-block window, which is published afresh on each
  call as a commit publishes it). Thread CPU time of 100 calls after 20 warm-up calls.
- Raw logs and profiles are not published.

<!-- register:table perf-68.t1 -->
| Mainnet sync from origin, 10 minutes | Blocks adopted | Blocks/s while moving | `selectLocked` share of samples | `AvailableBlocks` share of samples |
|---|---:|---:|---:|---:|
| Genesis mode, before (`e201a84bc`) | 49,657 | 85.1 | 23.3% | 18.4% |
| Genesis mode, after (`5eb6c6991`) | 52,867 | 89.0 | 4.4% | 4.2% |
| Genesis mode, after (`b32068ea9`) | 71,256 | 122.9 | 4.7% | 4.4% |
| Praos mode, before (`e201a84bc`) | 49,851 | 83.9 | 12.3% | 9.4% |
| Praos mode, after (`5eb6c6991`) | 76,823 | 128.8 | 2.3% | 2.1% |
| Praos mode, after (`b32068ea9`) | 88,599 | 148.5 | 2.2% | 2.1% |
<!-- /register -->

<!-- register:table perf-68.t2 -->
| Forest (`SelectionReviewBenchmark`) | Call | Thread CPU ms per call, before (`e201a84bc`) | Thread CPU ms per call, after (`95607c735`) |
|---|---|---:|---:|
| Linear, 128 blocks, Origin selected | first admission of the last block | 0.355 | 0.267 |
| Linear, 128 blocks, Origin selected | full pass (LoE reprocessing) | 0.477 | 0.241 |
| Independent forks, 128 blocks, Origin selected | first admission of the last block | 0.137 | 0.011 |
| Independent forks, 128 blocks, Origin selected | full pass (LoE reprocessing) | 0.588 | 0.293 |
| Linear, 1,024 blocks, Origin selected | first admission of the last block | 1.492 | 0.561 |
| Linear, 1,024 blocks, Origin selected | full pass (LoE reprocessing) | 1.550 | 0.251 |
| Independent forks, 1,024 blocks, Origin selected | first admission of the last block | 0.746 | 0.003 |
| Independent forks, 1,024 blocks, Origin selected | full pass (LoE reprocessing) | 2.325 | 1.664 |
| Linear, 4,096 blocks, Origin selected | first admission of the last block | 6.727 | 1.513 |
| Linear, 4,096 blocks, Origin selected | full pass (LoE reprocessing) | 6.444 | 0.902 |
| Independent forks, 4,096 blocks, Origin selected | first admission of the last block | 3.325 | 0.002 |
| Independent forks, 4,096 blocks, Origin selected | full pass (LoE reprocessing) | 9.995 | 5.839 |
| Linear, 2,500 blocks, 2,160 selected, a fresh window each call | first admission of the block after the tip | 4.203 | 0.882 |
| Linear, 4,096 blocks, 2,160 selected, a fresh window each call | first admission of the block after the tip | 4.449 | 0.761 |
<!-- /register -->

What is left in `AvailableBlocks` in the syncs is almost all the build of the window's index by hash, on its first
lookup, once per published window. Before, the window's set of points was built at the same place. The forest's own
lookups also appear in the profiles, but they are mostly the BlockFetch decision's `Fetched` check, the same lookup
as before under another name. A first admission walks the blocks between the selected chain and the admitted block.
When the LoE holds the selection back, that path is long (the linear forests above); the candidate it returns is as
long. A full pass still walks every visible block after the selected chain.

## 65. The Genesis fetch decision's trimming to the dynamo's candidate (#810)

A mainnet Genesis sync in the Shelley era slowed from about 70 to about 38 blocks/s over its first fifteen Shelley
epochs, with about 3.5 of 8 cores busy. A 60-second JFR profile (10,760 execution samples) put 20% of the samples
in the Genesis fetch decision's trimming to the serving peer's candidate (`trimFragmentsToCandidate`,
ouroboros-network c45735a5 `BlockFetch/Decision/Genesis.hs:588-597`), almost all of it comparing hashes. Scarab
found each header's place on the candidate by a scan of the candidate. When the dynamo is behind the best candidate,
every header it lacks cost a scan of its whole candidate. The candidate's anchors and header hashes now go into
one set per decision. The decision is unchanged (`GenesisBlockFetchTrimSuite` compares it with the scanning
version).

**Harness and environment.**
- `tools/runMain xyz.kd5ujc.scarab.network.GenesisFetchBench`, which calls only `GenesisBlockFetch.decide`, so the
  same file ran against both builds. Two peers: the dynamo, first in the order, and a peer serving the best
  candidate, each with its own instances of 32-byte hashes. The sbt server ran in a `scarab-jdk:local` container
  with `--cpus 6`.
- Thread CPU milliseconds per decision, as medians. "Fresh": 20 calls, each on a new fixture whose candidates'
  hashes nothing has hashed yet (the fetched set hashes its own), after 20 warm-up calls. "Repeated": 50 calls on
  one fixture, after 20 warm-up calls on it.
- When the dynamo is at the tip, the newest block to fetch is on its candidate, so the old trimming made a single
  scan of the candidate. Building the set costs more there: about 0.2 ms fresh and 0.4 ms repeated.

<!-- register:table perf-71.t1 -->
| `GenesisFetchBench`, best candidate | Fresh, before (`d4ae5ce0b`) | Repeated, before | Fresh, after (`4f5daf07a`) | Repeated, after |
|---|---:|---:|---:|---:|
| 8,000, dynamo 2,000 behind, nothing fetched | 37.28 | 36.32 | 1.39 | 1.04 |
| 8,000, dynamo 2,000 behind, first 2,000 fetched | 44.24 | 38.87 | 2.20 | 1.05 |
| 8,000, dynamo at the tip | 1.39 | 0.73 | 1.59 | 1.13 |
| 2,000, dynamo 500 behind | 2.75 | 2.43 | 0.32 | 0.27 |
<!-- /register -->

## 77. The Praos BlockFetch loop waits for a change (#1742)

**2026-12-11.** Without Genesis, Scarab decided what to fetch every 10 ms whether or not anything had changed, because
it used a grace period of zero. The reference's node uses 10 s in either mode: it builds its configuration with
`defaultBlockFetchConfiguration` (ouroboros-consensus 82ecba32 `Node.hs` 947; ouroboros-network c45735a5
`Cardano/Network/Diffusion/Configuration.hs` 85-95). The zero that `mkGenesisConfig` gives with Genesis off
(`Node/Genesis.hs` 112-115), which Scarab had copied, does not reach the node's BlockFetch configuration. The loop now decides when the
selected chain, a peer's candidate or a peer's status changes, and otherwise after 10 s. The 10 ms are the least length
of an iteration, counted from its start with its wait included, as in the reference.

**Harness and environment.** `devnet.py pool --seconds 240 --observability 1`: Scarab and two cardano-node 11.1.3 pools
on one shared 16-thread host, 0.1 s slots, small blocks, a JVM a few minutes old. One run before the change and one after.
The first row is each node's own `DownloadedHeader` to its `SendFetchRequest`; the second is `CentiCpu` of the last
`Resources` line, after about 250 s.

<!-- register:table perf-83.t1 -->
|  | Scarab, before | Scarab, after | cardano-node 11.1.3 (same two runs) |
|---|---:|---:|---:|
| header to request, median (95th percentile), ms | 11.2 (24.1) | 5.0 (9.1) | 0.7 to 0.9 (1.1 to 2.1) |
| process CPU, s | 59.9 | 39.1 | 11.0 to 13.6 |
<!-- /register -->

What remains of the first row is not profiled. Each figure is one run on a shared host, so it shows the size of the change
and not a precise rate.
