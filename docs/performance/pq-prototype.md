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
