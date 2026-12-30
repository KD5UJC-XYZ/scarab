# Native post-quantum witnesses on quantum-dingo: fee per microsecond of verification

**Status: complete.** Verification was timed on 2026-12-29 and 30 (UTC) in the two implementations of quantum-dingo's native witness rule, Dingo's Go libraries and Scarab's JVM ones, on two machines. Six transactions, a funding transaction and one payment per post-quantum (PQ) scheme, were then sent on quantum-dingo (magic 165, Dijkstra era, protocol 12), after the same shapes had run on a local network through both implementations. This is an unaudited prototype, run with test funds.

A review of CIP PR #1346 asked for a price model per signature scheme: fees charge by size, while verification time differs by scheme. This report measures the two and joins them. It proposes no price model.

| Scheme | Witness (B) | Witness fee (lovelace) | Dingo: verify µs (× Ed25519) | Dingo: lovelace per µs (× Ed25519's) | Scarab: verify µs (× Ed25519) | Scarab: lovelace per µs (× Ed25519's) |
|---|---:|---:|---:|---:|---:|---:|
| Ed25519 | 101 (computed) | 4,444 | 48.5 (1.00) | 92 (1.0) | 111.0 (1.00) | 40 (1.0) |
| ML-DSA-44 | 3,747 | 164,868 | 85.7 (1.77) | 1,923 (21.0) | 73.5 (0.66) | 2,243 (56.0) |
| ML-DSA-65 | 5,276 | 232,144 | 135.8 (2.80) | 1,710 (18.7) | 115.6 (1.04) | 2,008 (50.0) |
| ML-DSA-87 | 7,234 | 318,296 | 219.1 (4.48) | 1,453 (16.0) | 186.9 (1.69) | 1,703 (42.3) |
| SLH-DSA-SHA2-128s | 7,902 | 347,688 | 241.4 (4.98) | 1,440 (15.7) | 558.3 (5.05) | 623 (15.5) |
| FN-DSA-512 | 1,578 | 69,432 | 31.0 (0.63) | 2,243 (24.8) | 35.9 (0.32) | 1,934 (48.3) |

- **Witness** is one `[key object, signature object]` item as the witness set encodes it; the PQ objects carry a 4-byte header each. Relative to an empty witness map, a transaction's first item also adds five bytes of framing (220 lovelace); the table prices the item alone. The PQ sizes are read from the public transactions (`transactions/`); Ed25519's, a 32-byte key and a 64-byte signature, is computed (quantum-dingo accepts no Ed25519 key witness). **Witness fee** is minFeeA (44 lovelace a byte) times the witness (computed).
- **Verify µs** is the median over processes of each process's median time for one verification of a valid signature over a 32-byte message, on machine A, described below (run). The ratio in parentheses is taken in each process over that process's own Ed25519 witness verifier, then the median.
- **Lovelace per µs** divides the item's contribution to the minimum fee by the elapsed library verification time; its ratio in parentheses is the scheme's fee ratio to Ed25519 over its time ratio (computed). The byte charge also pays for bandwidth, block space and storage, which this figure leaves out.
- **The denominator.** Scarab's Ed25519 verifier is slower than Dingo's (111.0 against 48.5 µs), which lowers Scarab's PQ-to-Ed25519 time ratios and raises its fee-per-µs multiples of Ed25519's.
- **For comparison (computed):** a Plutus V3 script's CPU costs 72.1 lovelace per notional µs on quantum-dingo (priceSteps 721/10^7 lovelace a step; a step is notionally one picosecond of CPU on the cost model's benchmarking machine, read). The `verifyEd25519Signature` builtin on a 32-byte message costs 53,441,443 steps, 3,853 lovelace for its CPU. The last column of `joined.tsv` gives each row as a multiple of the 72.1.

What the table supports:
- **The byte fee charges post-quantum witnesses far more per unit of verification than Ed25519 (computed from run figures).** On machine A each PQ witness pays 15.7 to 24.8 times Ed25519's fee per µs of Dingo's verification, and 15.5 to 56.0 times per µs of Scarab's. The fee is 15.6 (FN-DSA-512) to 78.2 (SLH-DSA) times Ed25519's; the verification time is 0.3 to 5.0 times, across both implementations.
- **The time ratios are not constants of the schemes (run).** They change with the Ed25519 verifier and with the machine. ML-DSA-44 takes 1.77 times Ed25519 in Dingo and 0.66 times in Scarab, whose Ed25519 verifier takes 2.3 times as long as Dingo's. SLH-DSA-SHA2-128s takes 4.98 times Ed25519 in Dingo on machine A and 10.5 times on machine B; machine B has no SHA extensions, and Go's SHA-256, which circl's SLH-DSA calls, uses them where present (read).
- **The whole witness check costs little more than the verification (run).** Checking both objects' kinds, the key hash (Blake2b-224) and the signature against verification alone: across schemes on machine A, the largest increase from verify-mode median to witness-mode median was 2.3% in Dingo and 5.2% in Scarab; on machine B the maxima were 2.6% and 6.2%.

## Machines and software

Both machines ran the same container images, each process in its own container with 2 CPUs, 2 GB and no network.
- **Machine A**, where the summary's times are from: an Intel Core Ultra 5 135H laptop (18 logical CPUs, performance and efficiency cores, SHA extensions), Linux under WSL2. It also runs quantum-dingo nodes; its load average was 0.4 to 2.0 during the run (23:32Z to 23:42Z on 2026-12-29). The containers were limited in CPU time, not pinned to cores.
- **Machine B**: an Intel Core i7-10875H laptop (16 logical CPUs, no SHA extensions), Linux, with other work running: load average 5.6 to 8.0 (23:58Z on 2026-12-29 to 00:06Z on 2026-12-30).
- **Dingo** (`bench/pricebench/`): Go 1.27.4; gouroboros 30c41160, as Dingo pq-prototype 14accd2 pins it. `pqcrypto.VerifyObject` calls Go's `crypto/mldsa` for ML-DSA, cloudflare circl v1.6.5 for SLH-DSA-SHA2-128s and pornin/go-fn-dsa v0.3.0 for FN-DSA-512; the Ed25519 witness check is gouroboros's `VerifyVKeySignature` (its strict verifier on filippo.io/edwards25519 v1.2.0). Go's `crypto/ed25519` was timed beside it: 38.6 µs on machine A, 0.79 times the node's verifier.
- **Scarab** (`bench/ScarabVerifyBench.java`): OpenJDK 25.0.4.1, Scarab's classes at e519af4bb (crypto, codec and the witness rule unchanged on this branch since). `Signatures.verifyObject` calls Bouncy Castle 1.86 for ML-DSA and SLH-DSA and Scarab's own FN-DSA-512; the Ed25519 witness check is `StrictEd25519`. The JVM ran with G1 and Scarab's JIT workaround flags.

Constant time and hardening were not goals of this measurement and were not checked. Nothing was tuned for this run.

## Verification time

Method (run): 64 keys per scheme, each signing one random 32-byte message (the size of a transaction body hash); one vectors file served both implementations (3.3 MB, not published; `pricebench gen` makes a new one). In each process: 30 seconds of warm-up, then 40 rounds. Each round takes every (scheme, mode) once, in an order rotated every round, and times one sample of k whole passes over the scheme's 64 vectors, k fixed in warm-up targeting 20 ms, with a minimum of one full pass. Every call must verify. A process's figure is the median of its 40 samples; Go and JVM processes alternated, 7 of each on machine A and 5 on machine B. **verify** is the call the witness rule makes; **witness** is the rule's whole check of one witness: both objects' kind checks, the verification and the Blake2b-224 key hash.

Machine A, µs per witness, median over 7 processes [least and greatest process]; ratio to the same process's Ed25519 (run; `timing-summary.tsv`):

| Scheme | Dingo, verify | Dingo, witness | Scarab, verify | Scarab, witness |
|---|---:|---:|---:|---:|
| Ed25519 | 48.5 [47.9–50.1]; 1.000 | 49.2 [47.6–50.0]; 1.000 | 111.0 [108.9–120.8]; 1.000 | 110.5 [109.0–122.0]; 1.000 |
| Ed25519, Go's crypto/ed25519 | 38.6 [37.4–39.7]; 0.785 | 38.5 [37.3–39.0]; 0.783 |  |  |
| ML-DSA-44 | 85.7 [84.3–89.4]; 1.771 | 87.8 [85.0–90.6]; 1.792 | 73.5 [71.9–81.7]; 0.662 | 76.6 [75.2–85.0]; 0.687 |
| ML-DSA-65 | 135.8 [133.7–139.6]; 2.795 | 137.0 [136.4–139.4]; 2.801 | 115.6 [114.5–128.0]; 1.044 | 121.6 [116.9–130.1]; 1.080 |
| ML-DSA-87 | 219.1 [213.4–222.3]; 4.481 | 222.7 [218.6–227.7]; 4.548 | 186.9 [180.6–204.3]; 1.693 | 193.0 [190.7–212.3]; 1.752 |
| SLH-DSA-SHA2-128s | 241.4 [236.7–245.3]; 4.983 | 240.3 [236.9–244.6]; 4.950 | 558.3 [548.4–631.1]; 5.046 | 554.3 [545.5–639.8]; 5.009 |
| FN-DSA-512 | 31.0 [29.9–31.4]; 0.630 | 31.6 [31.1–32.1]; 0.649 | 35.9 [34.3–39.5]; 0.324 | 37.7 [36.6–41.1]; 0.340 |

Machine B, the same, over 5 processes (run):

| Scheme | Dingo, verify | Dingo, witness | Scarab, verify | Scarab, witness |
|---|---:|---:|---:|---:|
| Ed25519 | 89.1 [88.0–89.4]; 1.000 | 89.4 [88.3–89.7]; 1.000 | 183.0 [180.2–184.4]; 1.000 | 184.3 [182.4–185.9]; 1.000 |
| Ed25519, Go's crypto/ed25519 | 69.1 [68.4–69.5]; 0.776 | 69.8 [68.5–70.0]; 0.781 |  |  |
| ML-DSA-44 | 145.8 [144.8–147.0]; 1.636 | 147.9 [146.4–148.9]; 1.664 | 119.7 [116.7–120.6]; 0.654 | 125.3 [123.3–128.3]; 0.680 |
| ML-DSA-65 | 229.2 [226.6–230.6]; 2.576 | 231.9 [230.4–232.1]; 2.597 | 190.7 [187.5–191.8]; 1.041 | 197.3 [194.7–202.0]; 1.070 |
| ML-DSA-87 | 370.2 [366.9–372.5]; 4.156 | 374.6 [369.4–375.0]; 4.192 | 308.3 [304.9–314.2]; 1.692 | 317.0 [315.1–325.0]; 1.734 |
| SLH-DSA-SHA2-128s | 929.4 [919.1–946.0]; 10.537 | 939.5 [923.4–944.0]; 10.509 | 1001.8 [982.8–1035.4]; 5.454 | 1000.4 [976.2–1035.1]; 5.427 |
| FN-DSA-512 | 48.1 [47.9–48.5]; 0.544 | 49.4 [49.3–50.0]; 0.555 | 56.7 [56.3–57.2]; 0.310 | 60.2 [60.1–60.9]; 0.329 |

On machine B, Scarab's Ed25519 takes 2.05 times as long as Dingo's, and SLH-DSA 10.5 times Ed25519 in Dingo against 5.5 times in Scarab. Bouncy Castle's SLH-DSA hashes with Bouncy Castle's own `SHA256Digest`, Java code, not the JDK's SHA-256 (read from its class references); that fits its smaller change between the machines, though it was not tested.

## Witness bytes and fees

Read from the transactions (`witness-fees.tsv`). quantum-dingo's parameters, read from a follower node at 23:51Z on 2026-12-29: minFeeA 44, minFeeB 155,381, maxTxSize 65,536, priceSteps 721/10^7, priceMem 577/10^4, max transaction units 16.5M memory and 10B steps.

| Scheme | Key object | Signature object | Witness | Witness fee | Payment on quantum-dingo: size, fee |
|---|---:|---:|---:|---:|---|
| Ed25519 | 32 | 64 | 101 | 4,444 | none (computed) |
| ML-DSA-44 | 1,316 | 2,424 | 3,747 | 164,868 | 3,911 B, 327,465 |
| ML-DSA-65 | 1,956 | 3,313 | 5,276 | 232,144 | 5,440 B, 394,741 |
| ML-DSA-87 | 2,596 | 4,631 | 7,234 | 318,296 | 7,398 B, 480,893 |
| SLH-DSA-SHA2-128s | 36 | 7,860 | 7,902 | 347,688 | 8,066 B, 510,285 |
| FN-DSA-512 | 901 | 670 | 1,578 | 69,432 | 1,742 B, 232,029 |

- Every transaction here, on the local network and on quantum-dingo, paid exactly 44 × size + 155,381, its minimum (computed by `recompute.py`). Each payment holds 164 ledger bytes outside its witness item, so the item is 90.6% (FN-DSA-512) to 98.0% (SLH-DSA) of the payment's size and 30% to 68% of its fee. Relative to an empty witness map, the first item also adds five bytes of framing (220 lovelace): the vkey-witness key, tag 258 and the array header.
- A second witness on a transaction adds its item and nothing else unless the array header grows; the five framing bytes are paid once per transaction.
- **Size** is the ledger's fee size, `sizeTxF`. Each file in `transactions/` is one byte longer: the wire encoding also holds the validity flag.

## The join and the script comparator

`joined.tsv` (computed) holds, per machine, implementation and scheme: the verify time, its ratio to Ed25519, the witness fee, lovelace per µs, that as a multiple of Ed25519's, and as a multiple of the script CPU price. On machine B, where the times are longer, the lovelace per µs is lower; its multiples of Ed25519's are 7.4 to 28.7 in Dingo (SLH-DSA lowest) and 14.3 to 56.7 in Scarab.

The script comparator rests on the step's definition (read, plutus 1.71.0.0): `plutus-core/plutus-core/src/PlutusCore/Evaluation/Machine/ExMemory.hs:112-114`, "Counts CPU units in picoseconds", and `doc/cost-model-overview/cost-model-overview.tex:79-81`, "one ExCPU unit is notionally equivalent to one picosecond of CPU time on a dedicated benchmarking machine". The builtin's cost is from quantum-dingo's PlutusV3 cost model (`verifyEd25519Signature`: intercept 53,384,111, slope 14,333 per word of the message, 4 words for 32 bytes). Our machines are not the benchmarking machine, so a multiple of the script price compares measured µs with notional ones: it shows the order of the gap, not a calibration. By that measure, on machine A the native Ed25519 witness pays 1.3 (Dingo) or 0.6 (Scarab) times the script CPU price, and each PQ witness 20.0 to 31.1 (Dingo) or 8.6 to 31.1 (Scarab) times it.

## In-script verifiers, for contrast

Three earlier reports verified PQ signatures inside Plutus V3 scripts on quantum-dingo. From their published units (`measurements/in-script.tsv`; `in-script-join.tsv`, computed), with notional µs = steps / 10^6. The table prices units used. Priced at declared units, execution was about 6%, 5% and 3% higher, respectively; the spends paid for their declared units:

| Spend (report) | Memory / steps used | Notional µs | Step fee + memory fee | Execution lovelace per notional µs | At declared units | Transaction size, fee |
|---|---:|---:|---:|---:|---:|---|
| SLH-DSA-SHA2-128s, IOG's vault script in the transaction ([2026-12-23](../2026-12-23-pq-guard-migration/README.md)) | 8,425,651 / 3,685,661,755 | 3,685.7 | 265,736 + 486,160 | 204.0 | 796,898 (+6%) | 14,690 B, 1,600,640 |
| ML-DSA-44, split vault spend after the key's registration ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)) | 5,815,286 / 3,795,852,664 | 3,795.9 | 273,681 + 335,542 | 160.5 | 640,370 (+5%) | 6,590 B, 1,202,476 |
| FN-DSA-512 vault spend, script by reference ([2026-12-28](../2026-12-28-pq-fndsa-plutus/README.md)) | 12,889,083 / 7,975,159,735 | 7,975.2 | 575,009 + 743,700 | 165.4 | 1,358,630 (+3%) | 4,750 B, 1,937,711 |

The script's execution is priced at 160 to 204 lovelace per notional µs once memory is counted, against the 72.1 for CPU alone. The native witnesses' 620 to 2,240 lovelace per measured µs on machine A (347 to 1,443 on machine B) are not on the same scale: notional µs are the cost model's, measured µs ours. In each spend the script's execution is about half the fee or more. Total fees also include the linear fee (which covers the ML-DSA-44 key witness that gives the collateral), the reference-script charge for the two vaults, and a builder margin of 2,000 or 2,001 lovelace (`in-script-join.tsv` gives each part).

## Local network

Five nodes (three Dingo, two Scarab) with quantum-dingo's protocol parameters, k = 5, 600-slot epochs (run; `measurements/lab-transactions.tsv`). Two independent sets of five fresh keys each ran the public sequence: a funding transaction, then one payment per scheme. Set A's six transactions were submitted to a Dingo pool, set B's to the Scarab pool. All twelve were accepted, paid their minimum, and after a two-minute follow were in blocks held by all five nodes. So each implementation admitted every scheme at submission. The Scarab pool forged two of the blocks (set A's FN-DSA-512 payment and set B's ML-DSA-87 one) and the Dingo pools the other ten: the Scarab nodes validated Dingo blocks holding every scheme, and the Dingo nodes the two Scarab blocks besides each other's. At the end the five tips were equal (`measurements/lab-final-tips.tsv`). The Scarab pool logged one rollback of depth 1, from a block at slot 751 to slot 734; the blocks holding the run's transactions are on all five chains. Neither implementation refused a block; the Scarab nodes' only mempool refusals were later copies of transactions they already held (`AllInputsAreSpent`). There was no disagreement to keep off the network.

Before the public run, eight builds the public path must refuse were refused (`measurements/public-path-refusals.tsv`): the public profile on the lab's magic, unpinned keys, a changed or unpinned spec, the rehearsal profile on magic 165, a second funding of keys that hold outputs, a payment without its funding transaction, and a payment from a key whose funding output was spent.

## On quantum-dingo

Between 00:07Z and 00:24Z on 2026-12-30, six valid transactions ran on quantum-dingo, each submitted once through a Dingo follower node (`transactions/`, `measurements/public-transactions.tsv`). Step 1 paid 5 ada from the test wallet, an ML-DSA-44 key, to each of five new keys, one per scheme. In each later step one of those keys paid 2 ada back to the wallet and its change to itself; its witness is the transaction's only one. The builder took only specs pinned by their SHA-256 and keys pinned by their hashes.

| Step | Transaction | Size | Fee (lovelace) | Witness | Slot | Block | Issuer (tag) |
|---|---|---:|---:|---|---:|---:|---|
| 1. the wallet pays 5 ada to each of the five keys | `ffb6640ee6fe55c4e940655a12265e531c1ff1df56f896167d59981c59c9feff` | 4,067 B | 334,329 | ML-DSA-44, 3,747 B | 1005064 | 48556 | `96f50359…` (67) |
| 2. the ML-DSA-44 key pays 2 ada to the wallet | `649dcf9fbe9ee361e8b46a1a6ed3a45ef801f1a184fffaa76cf2facf7c3e0c20` | 3,911 B | 327,465 | ML-DSA-44, 3,747 B | 1005253 | 48564 | `614780f0…` (69) |
| 3. the ML-DSA-65 key pays 2 ada to the wallet | `0bfec908526f2377bc22b4c0fad9aa0a49ebd155b17ddde2a030d0397ace5e63` | 5,440 B | 394,741 | ML-DSA-65, 5,276 B | 1005491 | 48580 | `96f50359…` (67) |
| 4. the ML-DSA-87 key pays 2 ada to the wallet | `d687fac45fbda19ddfd3f494f99d39eda6f79ba423efd646b983778c8562e1c7` | 7,398 B | 480,893 | ML-DSA-87, 7,234 B | 1005685 | 48588 | `614780f0…` (69) |
| 5. the SLH-DSA-SHA2-128s key pays 2 ada to the wallet | `a9444e34a35f206c14cc9da869a5832182a43a61b2d79665c9fdca67b4e1daad` | 8,066 B | 510,285 | SLH-DSA-SHA2-128s, 7,902 B | 1005857 | 48597 | `614780f0…` (69) |
| 6. the FN-DSA-512 key pays 2 ada to the wallet | `3248ed8b37f287393dc99f9bbacb0503adb1585a85fc21ae772a66f40fdfa34d` | 1,742 B | 232,029 | FN-DSA-512, 1,578 B | 1006074 | 48602 | `614780f0…` (69) |

- **Fees (computed).** Each transaction paid its minimum, 44 × size + 155,381. The witness sizes are those of the local network's transactions; each public transaction is 24 or 28 B larger, as it pays to the wallet's base address.
- **Before each submission (observed; `measurements/public-guards.tsv`).** The follower was at most 23 slots behind the wall clock at the end of each check, and its tip advanced during it. The network's Scarab pool and a Dingo node were at the same tip, and a Bean node at the same height. Each transaction's inputs were unspent on the follower just before it was sent. No submission was within 35 minutes before or 30 minutes after an epoch boundary, or from 6 minutes before to 1 minute after a slot the network's Scarab pool was scheduled to lead: an operator observation, as the pool's schedule is not published.
- **Follow (observed; `measurements/public-observers.tsv`, keyed by block hash).** Three nodes' logs were followed for two minutes after each inclusion: the network's Scarab pool, a Dingo node and a Bean node. For every block, the Scarab and Dingo nodes logged extending their chains with the block of that hash; the Bean node reported a tip height at or above the block's number, a height and not a hash. None of them logged a rollback or refused a block. The Scarab pool admitted each transaction to its mempool once and refused one or two later copies of each with `AllInputsAreSpent`. At 00:28:43Z the Scarab pool and the Dingo node were at the same tip, slot 1,006,294, and the Bean node at the same height (`measurements/public-final-tips.tsv`).
- **Who forged (operator observation).** None of the blocks was forged by the network's Scarab pool, which was scheduled to lead none of these slots. It validated and extended each of them.
- **Value (read from `transactions/`).** The wallet paid 25 ada and the funding fee, 0.334329 ada, and received 10 ada back; 13.054587 ada remain at the five test keys. The six fees total 2.279742 ada.

## Reproduce

```
python3 recompute.py           # recomputes the tables from measurements/ and transactions/, and compares them with the published TSVs
```

`recompute.py` (Python 3.10+, standard library only) takes each process's median from `measurements/timing-samples.tsv`, re-reads each public transaction's size, fee and witness from its CBOR, checks every fee against minFeeA × size + minFeeB, and rebuilds `timing-summary.tsv`, `witness-fees.tsv`, `joined.tsv`, `in-script-join.tsv` and the README's tables from the raw rows, rounding each figure once where it is shown; it exits non-zero on any difference (run). `--markdown` prints the README's tables. The timing programs are in `bench/`: `pricebench` builds with Go 1.27.4 from its `go.mod` and `go.sum`; `ScarabVerifyBench.java` runs as a single-file Java program on Scarab's compiled classes and their dependencies, with Scarab's JVM flags. The transaction builder, the keys, the lab's logs and the vectors are not published.

## What this does not show

- **The Haskell node's verifiers.** The times are of two implementations' libraries on two of our laptops, one under WSL2 and also running nodes, one with other work running. The Haskell node, its libraries and the cost model's benchmarking machine were not run. Another verifier can change the ratios to Ed25519 by a factor of two or more, as the two here do.
- **Constant-time or hardened verifiers.** Constant time and side-channel resistance were not goals and were not checked; a hardened verifier could be slower.
- **Cold or invalid cases.** Repeated valid vectors establish warmed steady-state timings only. Cold keys and caches, invalid signatures and tail latency were outside the measurement.
- **The whole cost of a witness.** Verification is one part of validating a transaction. Bytes also cost bandwidth, block space and storage on every node, for good; the fee per µs leaves all of that out. Decoding the transaction, the ledger rules and propagation were not timed.
- **Many transactions.** One public transaction per scheme, and on the local network one per scheme through each implementation's pool. The fees are exact; the public runs show that each shape is accepted, not its rate. No batch verification, caching or parallel verification was timed.
- **FIPS 206.** go-fn-dsa v0.3.0 is not an implementation of a published FIPS 206; Scarab's FN-DSA-512 verifies the same signatures (quantum-dingo's algorithm 0xF001). A published standard could differ in its encodings or checks, and so in size and time.
- **A price model.** This report proposes none, and the comparator is not one: the script step price and the byte fee were set for other things.
- **Not reviewed or audited.** Nothing here is audited, and everything ran with test funds.

## Files and provenance

- `measurements/timing-samples.tsv`: every timed sample: machine (A or B), implementation, process, round, scheme, mode, calls in the sample and nanoseconds.
- `timing-summary.tsv`: per machine, implementation, mode and scheme: processes, samples, the median and range of process medians, and the ratio to Ed25519 (median and range).
- `measurements/lab-transactions.tsv`: the twelve local-network transactions: key set, the node submitted to, txid, size, fee and minimum, minFeeA and minFeeB, witness scheme and bytes, key and signature object bytes, inputs, outputs, submission time, slot, block number and hash, issuer prefix and tag, the implementation that forged the block, seconds to the block, and how many of the five chains held it.
- `measurements/public-path-refusals.tsv`: the eight refused builds and the builder's message.
- `transactions/`: the six public transactions as sent, `STEP.cbor`.
- `measurements/public-transactions.tsv`: per public transaction: txid, size, fee and minimum, minFeeA and minFeeB, witness scheme and bytes, key and signature object bytes, inputs, outputs, submission time, slot, block number, hash and time, issuer prefix and tag, seconds to inclusion.
- `measurements/lab-final-tips.tsv`: the five lab nodes' tips at the end.
- `measurements/public-guards.tsv`, `public-observers.tsv` and `public-final-tips.tsv`: the readings before each submission, after each block (keyed by block hash), and at the end.
- `witness-fees.tsv`, `joined.tsv`: the fee per witness and the join (computed).
- `measurements/in-script.tsv`: used and declared units, reference-script bytes, size and fee of three in-script spends as the earlier reports published them; `in-script-join.tsv` (computed): the execution fee at used and at declared units, and the fee's parts.
- `bench/pricebench/` and `bench/ScarabVerifyBench.java`: the timing programs (ours).
- `recompute.py`: rebuilds the computed tables (ours).
