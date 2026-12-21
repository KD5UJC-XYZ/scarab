<!-- SPDX-License-Identifier: Apache-2.0 -->
# The post-quantum prototype's JVM verifier

Part of [Performance](../performance.md).

## 78. LaV-128-FS verification on the JVM: boxing and the products modulo 61

The prototype branch verifies the LaV-128-FS VRF of Dingo's post-quantum devnet on the JVM as well as through the Go
library (`Lav` of the `crypto.pq.jvm` package, a port of gouroboros 21e6ecb575 `internal/lav/internal/core`). The
first port was about 8 times slower than the library. Times are from
`PqTiming --only=LaV128Fs --warmup=6 --rounds=200` in a fresh JVM (JDK 25, a container with 4 CPUs, an i7-10875H
shared with other work), one certificate of the library's making under the public network's setup, batches of about
50 ms alternating the two implementations. The library's time includes the foreign call. Profiles are JFR
(`settings=profile`) execution samples of the same runs.

<!-- register:table perf-84.t1 -->
| Build | JVM median (10th-90th percentile), ms | Library median, ms | JVM / library |
|---|---:|---:|---:|
| before: `IArray.tabulate` and folds over ranges | 35.08 (34.31-35.99) | 4.17 | 8.4 |
| ring arithmetic without boxing, constants read once | 7.34 (7.17-7.48) | 4.18 | 1.76 |
| transcript bytes written without boxing, the gadgets once | 5.65 (5.55-5.82) | 4.17 | 1.35 |
| the dot products' parts indexed as arrays | 5.16 (5.06-5.27) | 4.18 | 1.24 |
<!-- /register -->

Before, 55% of the samples were in one lambda: the negacyclic product's fold over a `Range`, which boxes its `Long`
accumulator, called 1,920 times per certificate for the residues modulo 61 of the 48 x 40 outer matrix products.
`IArray.tabulate` boxed every coefficient it wrote, and the Plantard constants were parsed from their decimal strings
on every product. The changes, each keeping every value the same:

- `LavRing.longs` fills a fresh `Array[Long]` with `java.util.Arrays.setAll` and freezes it at once; `sumOver` and
  `foldOver` are inlined tail-recursive loops. The arithmetic is unchanged. This is the kept site of FUN-2 (a)
  for this path: the array is local to the call and never seen before it is frozen.
- The residues modulo 61 of a dot product are summed over all its terms and reduced once. Every term and every
  partial sum the reference forms is a canonical residue, so the value is the same. The P parts of `crtDotNTT` are
  Plantard products the reference does not reduce, and they are still summed step by step, as `crtAdd` sums them.
- The transcript's bytes are written by index (`LavRing.bytes`), and the constant gadget block of the outer prefix
  is built once.

<!-- register:table perf-84.t2 -->
| Where the time went | before | after |
|---|---:|---:|
| `reconstruct` (the 48 x 40 outer products), inclusive | 64.7% | 30.5% |
| of which `crtDotNtt` | 62.5% | 25.7% |
| `plusVerify` (transcript, outer challenge, LANES), inclusive | 22.5% | 39.1% |
| SHAKE256 (Bouncy Castle Keccak), self | 1.8% | 17.6% |
| the proof decoder (`LavProof.decode`), inclusive | 3.4% | 13.0% |
<!-- /register -->

What is left is the products modulo 61 themselves (about 2 million multiply-adds per certificate, as in the
reference), SHAKE256 over the outer prefix (about 220 KB per certificate, 180 KB of it the setup's LANES matrices),
and the proof decoder, which still builds its coefficients one `Option` at a time. The LaV suite's differential
properties against the library gave the same answers after each change, and the replay of the 4,174 epoch-0
certificates of the public devnet, with their 12,522 one-byte changes, after the last.

## 79. FN-DSA-512 verification on the JVM: boxing, the NTT's remainders and the decoder

Every KES signature of a post-quantum header ends in an FN-DSA-512 verification (the leaf of Sum6KES), and the JVM's
(`FnDsa512` of the `crypto.pq.jvm` package, after go-fn-dsa v0.3.0) took more than twice the library's time. Times are
from `PqTiming --only=<scheme> --warmup=6 --rounds=200`, as in measurement 78: a fresh JVM (JDK 25, a container with 4
CPUs, an i7-10875H shared with other work), signatures of the library's making, batches alternating the two
implementations; the library's time includes the foreign call. Sum6KES is the whole KES verification over an
FN-DSA-512 leaf, the path a header takes.

<!-- register:table perf-85.t1 -->
| Build | Scheme | JVM median (10th-90th percentile), us | Library median, us | JVM / library |
|---|---|---:|---:|---:|
| before: `IArray.tabulate`, `Math.floorMod` in 64 bits, a `Vector` decoder | FN-DSA-512 | 263.3 (243.3-431.0) | 113.4 | 2.3 |
| before | Sum6KES over FN-DSA-512 | 241.2 (229.2-259.6) | 104.9 | 2.3 |
| after: arrays filled without boxing, remainders in 32 bits, loops over bytes | FN-DSA-512 | 55.2 (51.8-104.2) | 55.6 | 0.99 |
| after | Sum6KES over FN-DSA-512 | 64.3 (61.3-76.7) | 57.9 | 1.11 |
<!-- /register -->

The library's time halves between the two builds although the library is the same: beside the old JVM code it took
103 to 122 us a verification, beside the new 55 to 63 us, in five of six pairs of runs of the three FN-DSA schemes
(in the sixth, under heavier load, both implementations took more than 115 us). The garbage collector's pauses do not
account for it (169 collections pausing 0.21 s in the 27 s of the old run, 82 and 0.12 s in the new); the cause was
not found. Against the library's 55.6 us, the old JVM code took 4.7 times as long.

<!-- register:table perf-85.t2 -->
| Where the time went, inclusive, of the samples in `FnDsa512.verify` | before | after |
|---|---:|---:|
| the norm check (`short`: s2 h through the NTT, s1, the norms) | 56.0% | 63.1% |
| of which the forward NTT | 21.7% | 5.2% |
| of which the inverse NTT | 21.7% | 26.4% |
| the signature's decoder (`compressed`) | 21.5% | 6.3% |
| `hashToPoint` | 13.4% | 11.8% |
| the message representative (`mu`) | 4.6% | 14.6% |
| SHAKE256 (Bouncy Castle Keccak), self and below | 7.0% | 23.1% |
| `Integer.valueOf` (boxing) | 8.4% | 0.1% |
<!-- /register -->

The changes, each keeping every value and every refusal, in the same order:

- The polynomials are filled by `java.util.Arrays.setAll` into a fresh `Array[Int]` frozen at once, as `LavRing.longs`
  does (the kept site of FUN-2 (a) for this path), and the norms and searches are tail-recursive loops.
- The NTT's operands are below q = 12289, so a product is below 2^31: the remainders are taken in 32 bits, a sum or
  difference is corrected by one subtraction or addition of q, and a layer's block and place are a shift and a mask.
- The signature's decoder reads its bytes as `Int`s and writes each coefficient into the array, where it appended to a
  `Vector` through a chain of `Either`s; the key's coefficients are read from the three bytes that hold each, where
  each read seven bytes into a `Long`; `hashToPoint` keeps its values in a loop over the stream, not an iterator.

SHAKE256 is now the largest single part: `mu` and `hashToPoint` absorb the key's digest and squeeze 1,536 bytes per
verification, through Bouncy Castle's Keccak as before. The FN-DSA, KES and differential suites against the library
gave the same answers, and so did the replay of the recorded chains (the public devnet's 6,085 KES signatures and
their 12,170 one-byte changes among them) and of the crafted and mutated vectors.

## 80. A header's VRF proof verified once, however many peers send it

A follower of the public devnet with two relays and `--pq-crypto jvm` counted 22,778 `vrf_verify` calls for 9,913
blocks, 2.3 a block, and a LaV verification is the largest cost of its sync. The count is reproduced here by a
replay: two Scarab nodes serve the recorded public chain (6,884 blocks to slot 146,869, epochs 0 and 1), and a third
syncs it from origin from one or both on a Docker network of their own, each with 4 CPUs of an i7-10875H shared with
other work. The counts are `scarab_pq_jvm_calls_total` (`scarab_pq_shim_calls_total` with `shim`) at the tip.

<!-- register:table perf-86.t1 -->
| Build | Backend | Peers | `vrf_verify` | a block | `kes_verify` | headers validated |
|---|---|---:|---:|---:|---:|---:|
| before (5936b39c3) | jvm | 1 | 6,884 | 1.00 | 6,884 | 6,884 |
| before (5936b39c3) | jvm | 2 | 13,646 | 1.98 | 10,328 | 13,768 |
| before (5936b39c3), the host more loaded | jvm | 2 | 12,729 | 1.85 | 7,823 | 13,768 |
| feat/pq-prototype (9ed156457) | shim | 2 | 13,504 | 1.96 | 9,454 | 13,768 |
| after (17f7421cd) | jvm | 1 | 6,884 | 1.00 | 6,884 | 6,884 |
| after (17f7421cd) | jvm | 2 | 6,884 | 1.00 | 13,425 | 13,768 |
| after, with measurement 79 (edb15e3aa), the host more loaded | jvm | 2 | 6,884 | 1.00 | 9,210 | 13,768 |
| after, with measurement 79 (edb15e3aa), the host more loaded | shim | 2 | 6,886 | 1.00 | 9,096 | 13,768 |
<!-- /register -->

Each peer's header-first validation checks the header, and the block's validation asks for the same verdicts
through the verification cache. Three things made a proof verified again. The second peer's validation often asked
while the first peer's verification of the same proof was still running (about 5 ms on the JVM): a diagnostic build
(not kept) counted 5,839 such asks in 6,500 blocks. The block's validation took the answer out of the cache (a
verdict was taken once), so a peer that reached the header after the block computed it again. And on the public
follower, of the 22,778 verifications, 9,913 are one a block and at most 4,172 are second validations (14,085
header validations less 9,913); the other 8,693 or more are the block side's (its validation or its warming) for
headers already verified, which the post-quantum bound accounts for (inferred, not counted): at 1,024 VRF answers
the whole map was cleared while ChainSync ran up to about 3k headers (1,296 at k = 432) ahead of the blocks. The shim backend shows the same pattern, so it is the cache's, not
the JVM's.

Now an answer is a lazy value put once per key: an ask that finds it being computed waits for it, the block's ask
leaves it for a later one, and a full map drops its older half, not all of it; a warming never waits, and an
answer that is a provider's defect is not handed to another ask. The post-quantum bound is 4,096 answers. The
verdicts, and the order in which the rules come to them, are the same. Five mutants of the change (no waiting, the
block taking the answer, clearing the whole map, handing a defect over, a warming that waits) each fail at least one
of the seven tests of `VerificationCacheVrfSuite`. The two calls above 6,884 with `shim` are the library's own check
at load, which verifies one proof twice.

The KES signatures are verified 1.1 to 1.95 times a block with two peers. Their cache is unchanged; that the count
rose with the change is presumably because a peer that waits for the other's VRF answer reaches the KES check at
the same moment as the other (not measured). At the 55 to 64 us of measurement 79, the 6,541 repeated
verifications of the worst run are about 0.4 s of the sync.

## 81. A post-quantum pool's leader schedule with the JVM's VRF key and the library's

A forger decides each slot of an epoch from its VRF output. The library has no output without its proof, so a pool
whose key it evaluates proves every slot; the JVM's key (`JvmVrfKey`) computes the output alone and proves only a
slot it leads. `PqScheduleTiming` decides one whole epoch of the public devnet (86,400 slots, epoch 1 and its
nonce, f = 1/20) with one VRF key file read both ways, at a stake of 1 in 1,000 so that nearly every slot is not
led: in a fresh JVM (JDK 25, a container with 4 CPUs, an i7-10875H shared with other work, load average 6 to 19),
4 threads, the two keys one after the other over the same slots. A projection to 17 threads assumes a thread's rate
holds, as far as the processors that run them allow.

<!-- register:table perf-87.t1 -->
| Key | Seconds | Slots a second | A thread's slots a second | Slots led | VRF calls | 17 threads, projected, s |
|---|---:|---:|---:|---:|---|---:|
| the JVM's (`--pq-crypto jvm`) | 21.5 | 4,017.5 | 1,004.4 | 2 | 86,400 outputs, 2 proofs | 5 |
| the library's (`--pq-crypto shim`) | 4,731.9 | 18.3 | 4.6 | 2 | 86,400 proofs | 1,113 |
<!-- /register -->

The two schedules are the same slots (113,762 and 117,478). A thread decides about 220 times as many slots with the
JVM's key as with the library's. The library's projection agrees with a run of `PqLeaderSlots` on another machine
with 17 threads, which decided an epoch with the library in 1,084 s. A sample of the first 8,640 slots under the
same conditions gave 2,445 and 21.2 slots a second.

## 82. A header's operational certificate verified once, and the header checks counted by the work they did

The replay of measurement 80, after the operational certificate verdicts are kept as the VRF answers are and after
feat/pq-prototype's header-work label of `scarab_header_verify_seconds` is merged: two Scarab nodes serve the
recorded public chain (6,884 blocks), and a third syncs it from origin from one or both, each with 4 CPUs of an
i7-10875H shared with other work. The counts are at the tip; a dash is a build without the label.

<!-- register:table perf-88.t1 -->
| Build | Backend | Peers | `kes_verify` | a block | `vrf_verify` | header checks | `Verified` | `Reused` |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| before: measurement 80 (17f7421cd) | jvm | 2 | 13,425 | 1.95 | 6,884 | 13,768 | – | – |
| before: measurement 80 (edb15e3aa), the host more loaded | jvm | 2 | 9,210 | 1.34 | 6,884 | 13,768 | – | – |
| certificate verdicts kept (fc0b71abf) | jvm | 2 | 6,884 | 1.00 | 6,884 | 13,768 | 13,385 | 383 |
| and a check claimed as it begins (3ed046d6b) | jvm | 1 | 6,884 | 1.00 | 6,884 | 6,884 | 6,884 | 0 |
| and a check claimed as it begins (3ed046d6b) | jvm | 2 | 6,884 | 1.00 | 6,884 | 13,768 | 6,883 | 6,885 |
| and a check claimed as it begins (3ed046d6b) | shim | 2 | 6,886 | 1.00 | 6,886 | 13,768 | 6,884 | 6,884 |
<!-- /register -->

The KES signatures were verified 1.3 to 1.95 times a block with two peers: a second peer's header-first check that
asked while the first's verification ran computed its own, and the block's validation took the verdict out of the
cache, so a peer that reached the header later verified it again. The verdicts are now kept in the same kind of map
as the VRF answers: one answer a key, waited for by an ask that finds it being computed, left by the block's ask,
the older half dropped past the count (8,192 on a post-quantum network); a warming never waits, and a provider's
defect is never handed to another ask. An answer lets go of its computation once it has a value, so a kept verdict
does not hold its header. What is checked, and in what order, is unchanged. Seven mutants of the change each fail
at least one test of `VerificationCacheOpCertSuite`, `VerificationCacheVrfSuite` or `ProviderDefectBoundarySuite`.

With the verdicts shared, the merged label first said 13,385 checks verified for 6,884 verifications. The two peers
check each header in step: both read the verdict as not there before either asks for it, and the one that then
waits for the other's verification was counted `Verified`. A measured check now holds a claim on its header while
it runs, so of two that begin at once one is `Verified` and the other `Reused`, and the counts match the
verifications (the shim's two more are the library's own check at load). The two mutants that ignore the claim or
keep it after the check each fail a test. With `jvm` and two peers the `Reused` checks took 55.3 s in all and the
`Verified` ones 57.4 s: a reused check here mostly waits for the verification of the other peer's.
