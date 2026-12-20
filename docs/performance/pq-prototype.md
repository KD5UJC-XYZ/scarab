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
