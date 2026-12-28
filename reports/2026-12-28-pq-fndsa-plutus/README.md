# FN-DSA-512 verification in one Plutus V3 transaction, in quantum-dingo's variant

**Status: complete.** All six transactions are on quantum-dingo (magic 165, protocol 12) on 2026-12-28, 19:52Z to 20:10Z: the vault published as a reference script, two vaults of 10 ada locked and spent, and the value returned with two native FN-DSA-512 spends. A longer sequence ran first on a local network of five nodes (three Dingo 14accd2, two Scarab e519af4bb), which also refused a tampered signature, declarations one unit short and a declaration over the limit. This is an unaudited prototype, run with test funds.

FN-DSA-512 verification fits in one Plutus V3 transaction with the builtins that exist today. On the 158 main cases, each through its interface, and on the key, message and signature of each of the 700 offline vault contexts, the verifier gave the verdict of go-fn-dsa v0.3.0's `Verify`, as quantum-dingo's nodes call it for native witnesses. go-fn-dsa was not run on the probe cases, whose hash output is chosen. That is agreement on the tested inputs, not a proof of equivalence. One difference is by design: the script reads at most 15 HashToPoint blocks and refuses a signature that needs more, where go-fn-dsa reads on. That cap, and the execution budget (every tested 14- and 15-block case exceeded both limits), can refuse a valid signature; neither can make the script accept a signature that go-fn-dsa refuses. They limit liveness, not soundness. The verifier is not checked against FIPS 206: we found no published FIPS 206, draft or final, to check it against (see "The variant verified").

| | Units used (mem / steps; % of 16.5M / 10B) | Size | Fee (lovelace) |
|---|---|---|---|
| vault spend 1, signature needing 8 HashToPoint blocks (public) | 12,889,083 / 7,975,159,735 (78.12% / 79.75%) | 4,750 B | 1,937,711 |
| vault spend 2, signature needing 9 blocks (public) | 13,538,216 / 8,311,862,896 (82.05% / 83.12%) | 4,750 B | 2,006,941 |
| vault spends, 200 offline: separate maxima, from two different spends (both 9 blocks) | memory 13,538,611 (82.05%); steps 8,325,152,451 (83.25%) | | |
| vault spend, 13 blocks (derived: probe-build verifier cost plus the wrapper allowance; one output): maxima of the 8 tested cases | 16,181,814 / 9,852,931,649 (98.07% / 98.53%) | | |
| vault spend, 14 blocks (derived, as above) | all 8 tested cases over both limits | | |
| publish the vault as a reference script (public) | | 18,112 B | 952,309; the output locks 62,020,900, the minimum ada for it |
| native FN-DSA-512 spend, for comparison (public) | | 1,703 B | 232,313 |

- **Vault.** improve.blue's plutus-falcon-512 example wrapper, unchanged, applied to this verifier: 14,177 B flat, 14,180 B as CBOR, Plutus V3 hash `c36916303b9b79d150dd971abcdb984ee8959f04c5c0909c692a06df`. Its datum is `B pk` (897 bytes), its redeemer `B sig` (666 bytes), and its message blake2b_256(serialiseData([ownRef, outputs])), 32 bytes.
- **Verifier.** The bare verifier is 14,050 B flat, hash `4939f5510f61b9f7f9ee402173338611f9b13f69dd073e85e18c0d21`: `\pk msg sig -> True` over Data bytestrings, any failed check an evaluation error.
- **Units.** Every figure is quantum-dingo's PlutusV3 cost model (`fndsa512/plutusv3-costs.json`) and protocol 12. The 158 cases and the 700 vault contexts ran on plutigo v0.13.5 (the evaluator Dingo 14accd2 pins) and on Scarab's evaluator (e519af4bb), with identical units on every run. The stage costs, the probe builds and the plutus-falcon-512 record ran on plutigo only.
- **Sizes.** Sizes are the ledger's measure (`sizeTxF`); each CBOR file in `transactions/` is one byte longer. The payer and collateral key is a test ML-DSA-44 key. Its native witness (a 1,312-byte key and a 2,420-byte signature, 3,747 bytes as encoded) is most of a spend's 4,750 bytes (see "Sizes and limits"). `script_flat_B` in `results.tsv` is the flat program; reference-script fees count the CBOR form, `script_cbor_B`.

## Public transactions (magic 165)

| Step | Transaction | Size | Fee (lovelace) | Declared mem / steps | Used mem / steps | HashToPoint blocks | Slot | Block | Block time (UTC) | Issuer (CIP-0203 tag) |
|---|---|---|---|---|---|---|---|---|---|---|
| 1. publish the vault as a reference script | `ff84c4c08cd8f5ebc7a79d2574745bdd1a6d87c26d262fb88bcb5734b3e18544` | 18,112 B | 952,309 | | | | 903367 | 43482 | 19:52:39 | `96f50359…` (67) |
| 2. lock two vaults of 10 ada | `ae61ca5ccb381171cb5ba79d114a2bac5b87e5df51a52812df574033608d7f16` | 5,832 B | 411,989 | | | | 903573 | 43493 | 19:56:05 | `614780f0…` (69) |
| 3. vault spend 1 | `b2f05b3f516577a198ed163af640a9e7bee97d767aede7b08772947a1b51d7e3` | 4,750 B | 1,937,711 | 13,300,000 / 8,200,000,000 | 12,889,083 / 7,975,159,735 | 8 | 903834 | 43508 | 20:00:26 | `96f50359…` (67) |
| 4. vault spend 2 | `9836fbd20f4cc00a79c2dc24b3c786931c4eea7a779c7921963e1e55bf183eed` | 4,750 B | 2,006,941 | 14,000,000 / 8,600,000,000 | 13,538,216 / 8,311,862,896 | 9 | 904070 | 43516 | 20:04:22 | `96f50359…` (67) |
| 5. native FN-DSA-512 spend to the wallet | `031494cd1ee3087f140a7b4465541049df52575acfc0859833eaedbf5d541afe` | 1,703 B | 232,313 | | | | 904265 | 43527 | 20:07:37 | `614780f0…` (69) |
| 6. native FN-DSA-512 spend to the wallet | `f5e8d975fad86688979f65a14dc3232272d40db6cc9156752d4a27f704bb17f5` | 1,703 B | 232,313 | | | | 904444 | 43534 | 20:10:36 | `614780f0…` (69) |

Full block hashes, block times and seconds to inclusion (4 to 29) are in `results.tsv`. Block time is systemStart (2026-12-18T08:56:32Z) plus the slot in seconds. Seconds to inclusion run from the submission to the moment the Dingo follower received the block holding the transaction, on the submitting machine's clock, rounded to the nearest second; the block's slot time is earlier, by up to about two seconds. Spend 2, for example, was submitted at 20:03:54.8, its block's slot time is 20:04:22, and the follower received it 29 seconds after the submission.

- **Signatures.** The vault key signs with deterministic randomness derived from the key and the message. Each spend was signed again with other derived randomness until its signature needed the chosen number of HashToPoint blocks: 8 for spend 1 (the third signature), 9 for spend 2 (the first; `signing_attempt` in `measurements/evaluations.tsv`). So both cost levels are on chain. `fndsa512/gen/spends.py` derives each spend's key (the lock transaction's inline datum), message (from the spent output's reference and the outputs) and signature (the redeemer) from `transactions/`. The Python model verifies each signature and gives 8 and 9 blocks (`cases/public-spends.tsv`, run).
- **Declared units.** Each spend was first built declaring the limits and measured, on Dingo's path and on the CEK machine, which agreed. It was then rebuilt declaring the measured units plus 3%, rounded up (memory to 100,000, steps to 100,000,000). The final transaction was evaluated again on four paths before it was sent, and all four gave the same units (`measurements/evaluations.tsv`):
  - Dingo's path (gouroboros `EvaluatePlutusScripts` over plutigo v0.13.5, as Dingo 14accd2 pins them, from the ledger's inputs);
  - plutigo's CEK machine on that context;
  - gouroboros's ledger evaluation of it;
  - Scarab's evaluator (e519af4bb).

  The first three run plutigo, so the four paths compare two evaluator implementations. The node's PlutusV3 cost model equalled the one used offline (read). The at-limits build's units differ a little from the final's, because the declaration changes the fee, the outputs, the message and so the signature.
- **Fee of spend 2,** 2,006,941 lovelace:
  - size, 44 × 4,750 + 155,381 = 364,381;
  - memory, 14,000,000 × 0.0577 = 807,800;
  - steps, 8,600,000,000 × 0.0000721 = 620,060;
  - the reference script, 14,180 × 15 = 212,700;
  - a margin of 2,000.
- **Guards before each submission (observed; `measurements/public-guards.tsv`).** The node submitted through reported 16.5M / 10B, at the check and again just before the send. The follower's tip advanced during each check and was at most 19 slots behind the wall clock. The network's Scarab pool and a Dingo node were at the same tip, and a Bean node at the same height. Each transaction was submitted once, through a Dingo follower's node-to-client socket, between 19:52Z and 20:10Z: none within 35 minutes before or 30 minutes after an epoch boundary, which the guard took to fall at 08:56:32Z each day (the follower reported all six blocks in epoch 10). No submission was from 6 minutes before to 1 minute after a slot the network's Scarab pool was scheduled to lead: an operator observation, as the pool's schedule is not published.
- **Follow (observed; `measurements/public-observers.tsv`).** Three nodes' logs were followed for two minutes after each inclusion: the network's Scarab pool, a Dingo node and a Bean node. For all six blocks, the Scarab and Dingo nodes logged extending their chains with the block of that hash. The Bean node reported a tip height at or above the block's number: a height, not a read of the block's hash. None of them logged a rollback or refused a block. The Scarab pool admitted each transaction to its mempool once, logged no mempool timeout, and refused 1 to 6 later copies of each with `AllInputsAreSpent`, as copies of a transaction it already held. At 20:14Z, after the last follow, the Scarab pool and the Dingo node were at the same tip, block 43,541 (`771c8faf…`), and the Bean node at height 43,541 (`measurements/public-final-tips.tsv`). A later read of the follower's chain held all six blocks with these transactions (operator observation; the read is not published).
- **Who forged (operator observation).** None of the six blocks was forged by the network's Scarab pool: it was scheduled to lead none of these slots. It validated and extended each of them.
- **Value.** Each vault held 10 ada. Each spend paid its fee from the vault and sent the rest to a test FN-DSA-512 key, which sent it back to the wallet (steps 5 and 6). The wallet's balance, read from a node before and after (not published), fell from 36,837.772493 to 36,769.978017 ada. The difference, 67.794476 ada, is exactly the six fees (5.773576 ada) plus the 62.020900 ada locked with the reference script (the fees are in `results.tsv`; the locked value is in `transactions/publish.cbor`). No collateral was taken.
- **What is left on chain.** Output `ff84c4c0…#0` holds the vault as a reference script with 62,020,900 lovelace, the minimum for that output: (160 + 14,230) × 4,310, where 14,230 bytes is the output's size and 4,310 the lovelace per byte. It is at the enterprise address `addr_test1vzl5a9r7wahlaz6ju6uwxrgw8jz9pj66drrf48r5m4qqdcskdhwlq` of a test ML-DSA-44 key. It was unspent at the end of the run: any transaction can use it as a reference input. Both vault outputs are spent.

## The variant verified

quantum-dingo's FN-DSA-512 is go-fn-dsa v0.3.0. The checks here are that library's. We found no published FIPS 206 text to compare: NIST's post-quantum project page, as updated 2026-12-14 and read 2026-12-28, lists FIPS 203, 204 and 205 as released and says of Falcon that it "was selected for ongoing standardization; that process is underway"; it lists no FIPS 206, draft or final. go-fn-dsa's README says that no FN-DSA draft had been published when it was written, and that on 2026-07-22 it was adjusted to a "best guess" at the draft, without backward compatibility (read).

The native path (read, at the pins of Dingo 14accd2: gouroboros `30c41160dd48`, go-fn-dsa v0.3.0, `go.mod` lines 24 and 43):
- gouroboros `ledger/common/pq.go:103`: a witness is checked with `pqcrypto.VerifyObject(vw.Vkey, txHash[:], vw.Signature)`.
- `pqcrypto/object.go:52-54` and `128-130`: FN-DSA-512 is identifier 0xF001, with a key body of exactly 897 bytes and a signature body of exactly 666.
- `pqcrypto/sign.go:220-222` and `kes/leaf.go:148-155`: `fndsa.Verify(vk, fndsa.DOMAIN_NONE, 0, msg, sig)` inside a `recover`: pure FN-DSA, empty context.

go-fn-dsa v0.3.0's checks, each present in the script (read: `fndsa/vrfy.go:47-121`, `util.go`, `codec.go`, `mq.go`):

| go-fn-dsa | The script |
|---|---|
| key header `0x0X`, signature header `0x3X`, the same logn, logn in [9, 10], lengths `VerifyingKeySize(logn)` and `SignatureSize(logn)` (`vrfy.go:34`, `52-69`) | key header `0x09`, signature header `0x39`, 897 and 666 bytes. go-fn-dsa's `Verify` would also take FN-DSA-1024 (logn 10); the native path's object sizes refuse it, and so does the script. |
| mu = SHAKE256(SHAKE256(pk, 64) ‖ 0x00 ‖ 0x00 ‖ msg, 64) for `DOMAIN_NONE` and id 0 (`util.go:65-118` `ComputeMu`) | the same, over the 32-byte wrapper message |
| key: 512 values of 14 bits, little-endian groups, each below q = 12289, h held in NTT form (`codec.go:105-130` `modq_decode`; `kgen.go:116-123` writes NTT(g)/NTT(f)) | the same decoding and range check, then the inverse NTT on chain |
| s2: sign, 7 low bits, unary high part; magnitude at most 840; no minus zero; every trailing bit and byte zero (`codec.go:204-263` `comp_decode`, `b_inf` = 840 at line 9) | the same, every check |
| c: SHAKE256(nonce ‖ mu) as 16-bit little-endian words, kept when below 61445, reduced mod q, reading as many words as it takes (`util.go:183-201` `hash_to_point`) | the same, for up to 15 blocks of 136 bytes; a signature that needs more is refused. A difference by design, in liveness only. |
| s1 = c − s2·h mod (x^512 + 1, q), each value centred in [−840, 840], else the norm is 0xFFFFFFFF (`mq.go:241-255` `mqpoly_sqnorm_binf`) | the same bound on every value of s1 |
| accept iff `norm1 < -norm2` (uint32) and norm1 + norm2 ≤ 34034726 (`vrfy.go:120`, `mq.go:271-289`) | s2 ≠ 0, and the sum of the squared norms at most 34034726. In uint32, −0 = 0, so go-fn-dsa refuses s2 = 0 through `norm1 < -norm2`; the script checks it directly. |

The published case `s2-zero` (`cases/main.tsv`, an edge case through the mu interface) has s2 = 0, so s1 = c, and only 59 of its 512 values are within ±840: it would also fail the bound on s1, so the row does not isolate the s2 ≠ 0 check. The probe pair does (see "Correctness"): on the probe case `s2zero`, whose chosen hash output passes every other check, the probe build fails and the probe build without the s2 ≠ 0 check succeeds.

## Why the plutus-falcon-512 record is not reused

improve.blue's plutus-falcon-512 challenge (commit `4b34c450`) verifies round-3 Falcon, and its README says it is not FN-DSA (read). Its record, ramosn-falcon-stride (promoted 2026-12-26), used 5,803,270 to 5,848,676 memory and 2,863,891,676 to 2,869,394,423 steps on the challenge's two valid official vectors (run: the program its submission publishes, on plutigo, with quantum-dingo's costs; `measurements/prior-art.tsv`). It cannot give go-fn-dsa's verdicts with a wrapper around it:
- **The key.** The challenge's key holds h as coefficients, big-endian; go-fn-dsa's holds h in NTT form, so the verifier needs an inverse NTT.
- **The hash.** The challenge hashes nonce ‖ msg; go-fn-dsa hashes nonce ‖ mu, and mu hashes the key.
- **The bounds.** The challenge's decoder takes magnitudes up to 2,047, go-fn-dsa's up to 840, and go-fn-dsa also bounds every value of s1 by 840, inside the computation.

The verifier here is new code (see `fndsa512/NOTICE` for what it borrows). The two extra stages of the variant cost about 3.1B steps here: the key's inverse NTT, 1.39B (measured: the two key stages below, which also hold the decoding and range check any key needs), and the hash of the 897-byte key into mu, 7 of mu's 8 Keccak permutations, about 1.73B (estimated as 7/8 of mu's measured cost).

## Design

The verifier is a straight-line UPLC program generated by `fndsa512/gen/` (Python, standard library). Values are packed into bytestrings of fixed-width cells, so that one integer operation or bitwise builtin works on all 512 values at once.

- **Keccak.** SHAKE256 runs on maxalexweber1-try14-20261214's sequential Keccak-f[1600] (97 UPLC definitions, unchanged).
- **Key.** It decodes the 896-byte payload to 16-bit cells and checks every value below q. It then computes the inverse NTT as a group convolution over the odd residues mod 1024: fixed permutations (Beneš networks of delta swaps, masks expanded from control bits in the script), eight levels of one multiplication and two reductions modulo B^n ± 1, then reduction mod q. Model: `gen/intt_model.py`.
- **s2.** The decoder spreads the 5,000 bits into 16-bit cells, builds a per-position table of value and length, and walks it from the end. Every canonical-encoding check of `comp_decode` is a check of the walk.
- **HashToPoint.** It squeezes 8 blocks of 68 words (7 give only 476), then one more while fewer than 512 are kept, up to 15 blocks, and fails if 15 are not enough (every tested 14-block case already exceeded the budget: see "Cost"). Each time, it recounts the rejected words of the whole buffer. The kept words are moved to the front by a compaction in log steps: one round per power of two up to the number of rejected words, so the rounds grow with it.
- **Lattice.** s2·h is one product of packed integers (base 2^40) modulo 2^(40·512) + 1. The digits of c + KZ − s2·h, reduced mod q, give s1 + 6144. The bound |s1_i| ≤ 840 is two bit tests per cell. Each squared norm is the coefficient of B^511 in V·reverse(V).
- **Test builds.** `verify.program_core` also builds, for the tests only: `full`, `pfx` and `mu`, which return unit and take the pure interface, a ComputeMu prefix, or mu itself; `probe`, which XORs each squeezed block with the next 136 bytes of a fourth argument, so that the hash output is any chosen stream; and `probe-nozero`, the probe without the s2 ≠ 0 check. With their hooks unused, the generator writes the published scripts byte for byte (run: `build.sh`).

Stage costs of the bare verifier (measured on plutigo: each stage is the difference between the program cut after it and the program cut before it; `measurements/stages.tsv`):

| Stage | Steps (9 blocks) | Memory (9 blocks) |
|---|---:|---:|
| setup: definitions, arguments, lengths, headers | 44,766,474 | 135,002 |
| key: the masks, the 14-bit values as cells | 308,842,332 | 206,812 |
| key: range check, inverse NTT | 1,080,257,828 | 523,665 |
| s2 decoding | 954,737,750 | 1,589,583 |
| mu (8 permutations) | 1,975,345,338 | 5,048,316 |
| HashToPoint, sampling, reduction (9 blocks; 8 blocks: 2,519,225,181 / 5,229,078) | 2,871,983,720 | 5,891,868 |
| lattice, range of s1, s2 ≠ 0, the two norms | 1,050,223,658 | 126,087 |
| the norm bound and the result | 305,045 | 1,003 |
| total, case v2 (9 blocks; case v0, 8 blocks: 7,933,665,125 / 12,859,546) | 8,286,462,145 | 13,522,336 |

## Correctness

On all 158 cases of `cases/main.tsv` (run), three implementations gave the same verdict: the Python model `fndsa512/ref/fndsa_ref.py`, go-fn-dsa v0.3.0 (`harness/`), and the verifier, on two evaluators (plutigo and Scarab's evaluator), with identical units on both. Scarab's JVM verifier (`crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/pq/jvm/FnDsa512.scala` at e519af4bb) ran the 135 of them it has an interface for (the pure and context interfaces, not the pre-hash or mu cases), with the same verdicts. Counts per set: `measurements/offline-summary.tsv`; every case: `measurements/offline-cases.tsv`. Together with the reading of the source above, this supports agreement on the tested inputs; it does not establish that the packed arithmetic is equivalent on every input.

| Set | Cases | Expected | What it is |
|---|---:|---|---|
| valid | 60 | true | 40 signatures under 12 keys, each over its own 32-byte message; messages of 0, 1, 64, 69, 70, 135, 200 and 1,000 bytes; 4 with a context and 4 pre-hashed (SHA3-256); 4 through the mu interface |
| kat | 11 | true | go-fn-dsa v0.3.0's FN-DSA-512 known-answer vectors: ten regenerated from their seeds as `fndsa_test.go` does and checked against its SHA3-256 digests (`kat_512`), and the `TestVerify512` vector of `vrfy_test.go` (`harness/kat.go`; the harness's `fndsa kat`) |
| tampered | 48 | false | for 12 keys, one bit of the nonce, of s2, of the message and of the key |
| header | 10 | false | wrong headers on the signature or the key, logn 8 and 10 among them |
| length | 6 | false | signatures of 665, 667 and 0 bytes; keys of 896, 898 and 1,793 bytes |
| noncanonical | 6 | false | nonzero padding bits and bytes, minus zero, an encoding that runs past the end, a missing unary terminator |
| outofrange | 7 | false | magnitudes 841 and −841, unary parts of 7 and 8 zeros, key values ≥ q |
| edge | 10 | 6 true, 4 false | constructed keys with chosen s1 and s2: the norm at, one above and one below the bound; s1 values of ±840 and ±841; s2 = 0, a single 1, and the largest magnitude |

- **Interfaces.** 125 of the 158 cases use the pure, empty-context interface, the only one the vault uses. 19 (the context and pre-hash cases of the valid and kat sets) go through the `pfx` test build, which takes the bytes `ComputeMu` puts between the hashed key and the message. 14 (the edge set and four valid cases) go through the `mu` test build, which takes mu itself.
- **Vault contexts (run).** 700 Plutus V3 spending contexts, 100 test keys × 7 variants: a good spend with one output and with two; and five that must fail: a flipped signature bit, changed outputs, a replay with another output reference, a flipped key bit in the datum, another key's signature. All 700 gave the expected outcome on three paths over two evaluator implementations: plutigo's CEK machine and gouroboros's ledger evaluation of the same context (both run plutigo), and Scarab's evaluator. Units were identical on all three. The Python model and go-fn-dsa also checked each context's datum key, the wrapper's message (derived from the context) and the redeemer's signature, with the same verdicts (`measurements/vault-offline.tsv`).
- **Probe cases (run).** `cases/probe.tsv`, from `fndsa512/gen/probe_cases.py`: 64 cases whose hash output needs 8 to 15 blocks, with constructed keys (see "Cost"), and two more with the public key of case `v0`. `s2zero` has s2 = 0 and every other check passing: its chosen hash output makes c small, so s1 = c is in range and its norm under the bound, as the Python model reports. The probe build refuses it, and the probe build without the s2 ≠ 0 check accepts it, so that check is what refuses it. go-fn-dsa cannot be given a chosen hash output; by reading, its `norm1 < -norm2` refuses an all-zero s2 (`vrfy.go:120`). `cap` needs more than 15 blocks, and the probe build refuses it. All 66 gave the expected outcome on both probe builds, on plutigo (`measurements/blocks-probe.tsv`).
- **Earlier component tests (run, not published).** The inverse NTT, the decoder, HashToPoint and SHAKE256 were each checked against the Python model on their own before the whole was assembled.

## Cost

**Measured, 200 accepted vault spends** (100 keys, the two good variants: 100 spends with one output and 100 with two; `measurements/vault-offline.tsv`, which gives each spend's block count):

| HashToPoint blocks | Spends | Steps min / median / max | Memory min / median / max |
|---|---:|---|---|
| 8 | 73 | 7,951,386,963 / 7,962,808,867 / 7,993,652,613 | 12,875,321 / 12,875,458 / 12,889,423 |
| 9 | 127 | 8,302,532,131 / 8,315,400,330 / 8,325,152,451 | 13,538,089 / 13,538,249 / 13,538,611 |
| all | 200 | 7,951,386,963 / 8,309,458,644 / 8,325,152,451 | 12,875,321 / 13,538,181.5 / 13,538,611 |

- **What drives the maximum.** The number of SHAKE256 blocks HashToPoint needs. From 8 to 9 blocks, the HashToPoint stage costs 352,758,539 steps and 662,790 memory more (measured: `stages.tsv`, cases v0 and v2; the whole verifier, 352,797,020 steps more). Within a block count, the number of rejected words (which sets the compaction's rounds), the key, the message, s2 and the outputs move a spend by up to 42.3M steps and 14,102 memory (8 blocks) and 22.6M steps and 522 memory (9 blocks) (measured). The maxima of steps and of memory come from two different spends.
- **The wrapper.** The vault costs 23,243,109 to 23,251,465 steps and 15,833 memory more than the bare verifier on the same key, message and signature on the 100 one-output spends, and 35,042,117 / 15,943 more on each of the 100 two-output spends (measured; on the two public spends, which have one output, 23,243,109 / 15,833: `measurements/wrapper-overhead.tsv`).
- **Refused contexts** cost 375,859,537 to 7,895,482,070 steps in the offline evaluations (measured). Collateral is forfeited only when a block includes a transaction whose `isValid` flag is false, the mark of a script failure. None of these evaluations was in a block: the offline ones were never submitted, and the local network's failing transactions were refused at submission, so none of them cost collateral.
- **Longer messages (bare verifier only).** mu absorbs the message, so every 136 bytes add a Keccak permutation: 200 bytes cost 8,173,950,359 / 13,485,684, and 1,000 bytes 9,991,201,951 / 17,905,825, over 16.5M memory (measured). The vault's message is always 32 bytes.

**Signatures needing 10 to 15 blocks (probe build: probe costs measured; verifier costs are probe cost less the probe's overhead, which is extrapolated beyond 9 blocks; vault costs derived).** Signing until one turns up is impractical: a 10-block signature takes about 2^60 signing attempts (estimated, from the probability below). So the HashToPoint stage was driven with chosen hash outputs instead, on the probe build. `gen/probe_cases.py` builds, for each block count from 8 to 15, four cases with the fewest rejected words that count allows and four with the most. Each of these 64 cases has a key built so that it verifies with a real signature's s1 and s2 (h = (c − s1)/s2 for the chosen c).

- **The probe's own cost.** Measured with a zero mask on the 40 valid pure-interface cases with 32-byte messages (40 signatures under 12 keys), it is 3,226,586 steps and 12,070 memory at 8 blocks (18 cases) and 3,618,154 / 13,501 at 9 (22 cases), the same on every case of a count (`measurements/probe-overhead.tsv`). Each further block adds the same work: `lengthOfByteString` of the buffer, `sliceByteString` of the fixed 2,040-byte mask and `xorByteString` of two 136-byte strings, whose costs do not depend on the buffer's growing length (read: the hook in `gen/verify.py` and these builtins' cost-model forms). So the overhead is taken as 94,042 + 391,568 × blocks steps and 622 + 1,431 × blocks memory, the line through the two measured counts: derived, not measured, beyond 9 blocks. It is subtracted from each probe case's measured cost, giving the verifier's cost had SHAKE256 produced that output.
- **The vault figures** are derived: that verifier cost plus the wrapper's overhead on the public spends, 23,243,109 / 15,833 (one output; on the 100 offline one-output spends it is at most 8,356 steps more). No vault program ran on a probe case.
- **What the cases cover.** The two ends bound the number of rejected words for each block count. They do not bound the cost over all keys, signatures and arrangements of the words: the figures are for the cases tested.
- **A check.** The probe cases with 32 rejected words (8 blocks) and 33 (9 blocks), counts real signatures reach, fall inside the bare verifier's range on the real signatures of `cases/main.tsv` with the same block count (18 and 22 pure-interface cases with 32-byte messages: 7,927,811,045 to 7,957,984,606 and 8,279,523,652 to 8,289,893,110 steps). The cases with 0 and 100 rejected words are the extremes the counts allow; the real signatures above have 18 to 32 and 36 to 49, and the probe's costs at 0 and 100 fall outside their ranges (`measurements/blocks-probe.tsv`).

| Blocks needed | Probability of needing that many (per signature, estimated) | Rejected words (probed) | Verifier steps, min to max (probe cost, measured, less overhead) | Verifier memory, min to max (probe cost, measured, less overhead) | Vault spend, maxima (derived; one output), steps / memory | Within 16.5M / 10B (tested cases) |
|---:|---|---|---|---|---|---|
| 8 | 0.4075 | 0 to 32 | 7,763,756,440 to 7,956,212,914 | 12,790,395 to 12,873,255 | 7,979,456,023 / 12,889,088 | all 8 |
| 9 | 0.5925 | 33 to 100 | 8,284,742,224 to 8,319,291,230 | 13,522,295 to 13,536,400 | 8,342,534,339 / 13,552,233 | all 8 |
| 10 | 7.8 × 10^-19 | 101 to 168 | 8,658,873,346 to 8,692,577,414 | 14,185,920 to 14,200,132 | 8,715,820,523 / 14,215,965 | all 8 |
| 11 | 2.2 × 10^-54 | 169 to 236 | 9,046,701,892 to 9,049,988,740 | 14,850,146 to 14,850,352 | 9,073,231,849 / 14,866,185 | all 8 |
| 12 | 4.1 × 10^-99 | 237 to 304 | 9,412,094,309 to 9,449,431,161 | 15,500,442 to 15,514,986 | 9,472,674,270 / 15,530,819 | all 8 |
| 13 | 1.0 × 10^-149 | 305 to 372 | 9,827,336,669 to 9,829,688,540 | 16,165,697 to 16,165,981 | 9,852,931,649 / 16,181,814 | all 8 |
| 14 | 1.8 × 10^-204 | 373 to 440 | 10,217,323,418 to 10,219,302,149 | 16,816,695 to 16,816,942 | over both | none of 8 |
| 15 | 2.3 × 10^-262 | 441 to 508 | 10,618,458,683 to 10,620,806,387 | 17,467,921 to 17,468,259 | over both | none of 8 |

The probabilities are estimates: they assume SHAKE256's output is uniform. A signature needs k blocks when its first 68·(k−1) words keep fewer than 512 and its first 68·k keep at least 512, with the rejection probability 4091/65536 per word.

- **Cost of one more block, at one more rejected word.** Compare the four most-rejected cases of k − 1 blocks with the four least-rejected of k (32 and 33 rejected words, then 100 and 101, up to 440 and 441), where the compaction runs the same number of rounds. Over the 16 pairs of cases at each transition, the differences are 328.5M to 332.6M steps from 8 to 9 blocks, and they rise at each transition, to 399.2M to 400.5M from 14 to 15: the recount of rejected words over a growing buffer. Memory rises by 649,040 to 651,407 over these seven pairs of counts.
- **At the same end.** From 9 blocks on, between cases at the same end of consecutive counts, the rejected words grow by 68, and the compaction adds a round where they pass a power of two. Those differences are uneven: 356.2M to 416.3M steps and 650,053 to 665,280 memory.
- **The linear projection this replaces.** It added the 8-to-9 difference once per block to the 9-block maximum, and put a 13-block vault spend at 9,736,340,531 steps and 16,189,771 memory: 116.6M steps under the derived maximum above, 9,852,931,649, and 7,957 memory over it, 16,181,814.
- **13 blocks.** All 8 tested 13-block cases fit, with at least 147M steps and 318,000 memory to spare (derived; one output; with two outputs, 135M and 318,000). That margin is larger than the spread measured across keys and signatures at a fixed block count, but it does not show that every 13-block signature fits.
- **14 and 15 blocks.** Every tested 14- and 15-block case exceeded both limits; the bare verifier alone was over by at least 217M steps and 316,000 memory. **The liveness limit.** A signature whose spend exceeds the budget verifies natively but cannot spend the vault, and its signer signs again with a fresh nonce. Needing 14 blocks or more has a probability of about 1.8 × 10^-204 per signature (estimated). The hard cutoff that the code establishes is the refusal of a signature needing more than 15 blocks (probability about 1.0 × 10^-322, estimated). Both limit liveness, not soundness: no case showed the script accepting what go-fn-dsa refuses.

**Key-only precomputation (estimated, not built).** SHAKE256(pk, 64) depends only on the key. With it in the datum next to pk (both chosen by the funder), a spend would save about 1.73B steps and 4.4M memory, 7 of mu's 8 permutations. It was not built, because the single transaction fits.

## Sizes and limits

- **Spend.** 4,750 B on quantum-dingo, against its 65,536 and against the 16,384 of mainnet, preprod and preview (`maxTxSize`, read on 2026-12-28 from each network's current protocol parameters through Koios's `cli_protocol_params`; mainnet was in epoch 676). The vault script is read from a reference input. The test ML-DSA-44 key that pays the collateral adds its native witness. A native FN-DSA-512 spend is 1,703 B and a native ML-DSA-44 spend 3,872 B (2026-12-25 report), both on quantum-dingo.
- **Publication.** 18,112 B, over the 16,384 of mainnet because of the ML-DSA-44 payer witness. The script alone is 14,180 B.
- **With an Ed25519 payer (estimated, not run).** The ML-DSA-44 payer's witness takes 3,747 bytes in each of the publication, the lock and the two vault spends: a two-element array of a 1,319-byte key field and a 2,427-byte signature field (read from `transactions/`). The two native returns carry an FN-DSA-512 witness instead, and are 1,703 B in all. An Ed25519 witness takes 101 (a 32-byte key and a 64-byte signature). With every other field unchanged, the publication would be 18,112 − 3,646 = 14,466 B and a spend 4,750 − 3,646 = 1,104 B, both under 16,384. At quantum-dingo's prices and spend 2's declaration, that spend's minimum fee is 44 × 1,104 + 155,381 + 807,800 + 620,060 + 212,700 = 1,844,517 lovelace, and 1,846,517 with the same 2,000 margin: about 1.85 ada. Mainnet's per-transaction limits are also 16.5M / 10B (read the same day), but its PlutusV3 cost model was not run. Size alone establishes no mainnet execution result.
- **Builtins of the FN-DSA core** (counted in the bare verifier, run): integer arithmetic (`addInteger`, `subtractInteger`, `multiplyInteger`, `divideInteger`, `modInteger`, `equalsInteger`, `lessThanInteger`, `lessThanEqualsInteger`); `integerToByteString` and `byteStringToInteger`; `andByteString`, `orByteString`, `xorByteString`, `complementByteString`, `shiftByteString`, `rotateByteString`, `countSetBits`, `writeBits` and `replicateByte`; bytestring access (`appendByteString`, `consByteString`, `sliceByteString`, `indexByteString`, `lengthOfByteString`, `equalsByteString`); `unBData`. The core uses no hash builtin: SHAKE256 is computed in the script.
- **Builtins the wrapper adds** (`wrapper/wrapper.uplc`, read): `blake2b_256`, `serialiseData`, `bData`, `listData`, `unConstrData`, `mkCons`, `headList`, `tailList`, `fstPair`, `sndPair` and `ifThenElse`, with `equalsInteger`. A node that runs the vault needs both sets.

## Against other post-quantum guards

All are public vault spends on quantum-dingo, from the earlier reports and this one.

| Guard | Signature | Script | Memory / steps (% of 16.5M / 10B) | Tx size | Fee (lovelace) |
|---|---:|---:|---|---:|---:|
| SLH-DSA-SHA2-128s, IOG's script ([2026-12-23](../2026-12-23-pq-guard-migration/README.md)) | 7,856 B | 2,563 B | 8,425,651 / 3,685,661,755 (51.06% / 36.86%) | 14,690 B | 1,600,640 |
| ML-DSA-44, unmodified record vault ([2026-12-24](../2026-12-24-pq-mldsa-guard/README.md)) | 2,420 B | 11,145 B | 14,233,457 / 8,288,025,609 (86.26% / 82.88%) | 6,558 B | 2,081,358 |
| ML-DSA-44, A1, tr in the datum (2026-12-24) | 2,420 B | 11,128 B | 12,220,497 / 7,327,420,826 (74.06% / 73.27%) | 6,558 B | 1,887,833 |
| ML-DSA-44, split spend ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)), after a registration per key | 2,420 B | 7,651 B | 5,815,286 / 3,795,852,664 (35.24% / 37.96%) | 6,590 B | 1,202,476 |
| ML-DSA-65, split spend (2026-12-25), after a registration per key | 3,309 B | 6,255 B | 9,852,188 / 6,701,926,019 (59.71% / 67.02%) | 7,593 B | 1,671,328 |
| FN-DSA-512, this vault, spend 1 (8 blocks) | 666 B | 14,180 B | 12,889,083 / 7,975,159,735 (78.12% / 79.75%) | 4,750 B | 1,937,711 |
| FN-DSA-512, this vault, spend 2 (9 blocks) | 666 B | 14,180 B | 13,538,216 / 8,311,862,896 (82.05% / 83.12%) | 4,750 B | 2,006,941 |

FN-DSA-512 has the smallest signature and spend transaction here, and the largest script. Its units are close to the unmodified ML-DSA-44 vault's.

## Local network

Five nodes on magic 42: three Dingo 14accd2 (a relay and two forging pools) and two Scarab e519af4bb (a forging producer and a follower). The local network's transactions, logs and keys are not published; the rows below are its records. Each node reported quantum-dingo's parameters before the run: 16,500,000 / 10,000,000,000 per transaction, maxTxSize 65,536, minFeeA 44, minFeeB 155,381, coinsPerUTxOByte 4,310, prices 577/10000 and 721/10000000, 15 lovelace per reference-script byte, protocol 12, 350 PlutusV3 parameters (operator observation; the readings are not published). Rows: `measurements/lab-transactions.tsv`, `lab-evaluations.tsv` and `lab-refusals.tsv`.

- **Valid transactions.** All 25 were held by all five nodes:
  - a funding transaction and the publication;
  - 10 locks of 10 ada (the first with two vault outputs);
  - 11 vault spends, 5 needing 8 blocks and 6 needing 9 (`lab-evaluations.tsv`);
  - 2 native FN-DSA-512 spends that returned the value.
- **Who forged.** Scarab's producer forged the block with spend11 and those with five of the locks; Dingo's pools forged the rest.
- **Final tips.** All five ended at the same tip, slot 746, `b3fb4826…` (`measurements/lab-final-tips.tsv`).
- **Units.** For every spend, Dingo's path (gouroboros `EvaluatePlutusScripts` over plutigo v0.13.5, from the ledger's inputs), plutigo's CEK machine on the built context, gouroboros's ledger evaluation of it and Scarab's evaluator gave identical units (`lab-evaluations.tsv`).
- **Exact declaration.** spend1 declared exactly its measured units, 12,875,380 / 7,956,004,883. The same transaction declaring one unit less memory, and then one step less, was refused by all five (Dingo: out of budget; Scarab: `OutOfBudget`). The exact declaration was accepted.
- **Tampered signature.** Bit 0 of the signature's byte 300 was flipped, at the limits. Plutigo's CEK machine, gouroboros's ledger evaluation and Scarab's evaluator failed it at 13,490,217 / 7,891,289,120, and Dingo's path reported the script failed. All five nodes refused it (Dingo: the script failed; Scarab: `CekError ErrorTerm`).
- **Over the limit.** A declaration of 16,500,001 memory was refused by all five (Scarab: `ExUnitsTooBigUTxO`; Dingo's logs have no line with this transaction's id).
- **Other node events (operator observation; the logs are not published).** Slot battles caused short rollbacks: Scarab's producer logged rollbacks of 1 to 2 blocks around slots 78 and 299 to 303, and Dingo's nodes rollbacks to slot 297. All five nodes held every transaction at the end, and none logged a refused block.

## Reproduce

```
# Go 1.27.4; modules as pinned in harness/go.mod and go.sum. Each step runs only if the one before succeeded.
(cd harness && go build -o fndsaplutus .) &&
  (cd fndsa512 && FNDSAPLUTUS=../harness/fndsaplutus ./build.sh out) &&
  (cd fndsa512 && FNDSAPLUTUS=../harness/fndsaplutus ./replay.sh replay)
```

`build.sh` writes the verifier as textual UPLC (`gen/emit.py`), encodes it to flat and applies the wrapper (the harness's `encode` and `apply`), writes the CBOR forms and the script hashes (`gen/cborhash.py`), and compares all six files with `scripts/`. It reproduces them byte for byte (run). `*.cbor.hex` is the flat program as a CBOR byte string, the form a witness or reference script holds; `*.hash` is blake2b-224 of 0x03 followed by it.

`replay.sh` replays every offline measurement whose inputs are published, on plutigo with `plutusv3-costs.json`. It reproduces these exactly (run):
- the 158 cases: it builds the `full`, `pfx` and `mu` test builds, the programs these cases ran on (`gen/jobs.py` turns `cases/main.tsv` into the harness's batch jobs). It runs the cases on them, on go-fn-dsa (the harness's `fndsa verify`, which reads the columns of `cases/main.tsv` by name) and on the Python model. It compares every verdict and unit with `offline-cases.tsv`;
- the public spends' key, message and signature (`gen/spends.py`, against `cases/public-spends.tsv`);
- the probe cases on both probe builds, the probe's overhead with a zero mask, and the bare verifier on the two public spends. It compares `blocks-probe.tsv`, `probe-overhead.tsv` and `wrapper-overhead.tsv` byte for byte (`gen/replay_check.py`).

`gen/replay_check.py` exits non-zero on any difference. Each run must hold exactly the jobs it was given, once each, and each of the three main runs exactly the cases of its interface. Each job must carry the expected outcome given to it and reach that outcome: `unit` or `error`, exactly, for the 158 cases and the probe cases, and `unit` for every zero-mask and public-spend job. The one exception is the probe build without the s2 ≠ 0 check: it must reach `unit` on `s2zero`, whose expected outcome is `error`, and the expected outcome on the other 65 probe cases. go-fn-dsa's expected verdict and its verdict must match the case's, and every verdict and unit must equal the published one.

**Checking the transactions.** Each file in `transactions/` is a whole public transaction. Its id is blake2b-256 of the body's CBOR bytes. Its outputs, reference script, inline datum, redeemer and declared units can be decoded and compared with `results.tsv` and `fndsa512/scripts/`. `gen/spends.py` derives the spends' messages from them, and the Python model verifies the signatures.

**Not reproducible from the published files:**
- the 700 vault contexts of `vault-offline.tsv` (5 MB, not published);
- the Scarab evaluator and JVM verifier columns (their runner is not published);
- the stage costs of `stages.tsv` (the cut programs are not published);
- the local network's runs;
- `prior-art.tsv` (the program and vectors are improve.blue's, at the commit named above, and are not copied here);
- the public run's guard, observer and tip readings, which are node logs and queries.

Also not published: the transaction builder, the case generator of `cases/main.tsv` and the test keys.

## What this does not show

- **No public block from the Scarab pool.** None of the six public blocks was forged by the network's Scarab pool. On the local network, a Scarab producer forged the block with one vault spend.
- **No refusal on a public network.** The negative cases ran on the local network only.
- **Not the Haskell node, ledger or evaluator.** The units come from plutigo, gouroboros's ledger path and Scarab's evaluator.
- **Only quantum-dingo's cost model.** Mainnet's PlutusV3 cost model was not run, so units there may differ.
- **No real signature beyond 9 blocks.** Signatures needing 10 to 15 blocks were measured on the probe build, not on the vault: the probe replaces the hash output and its own overhead is subtracted (measured at 8 and 9 blocks, derived beyond). The vault figures are derived, adding the wrapper's measured overhead. Eight cases were tested per block count, at the two ends of its range of rejected words; they do not bound the cost of every signature needing that many blocks. The per-signature probabilities are estimates.
- **The 15-block cap.** The script refuses a signature that needs more than 15 HashToPoint blocks; go-fn-dsa reads on. Like the budget, which every tested 14- and 15-block case exceeded, it affects liveness only.
- **Not FIPS 206.** We found no published FIPS 206, draft or final, on 2026-12-28. The checks are go-fn-dsa v0.3.0's. A later go-fn-dsa release, or a published FIPS 206, would need its compatibility checked again; only a change in behaviour that the script must follow would need a new script, with a new hash.
- **FN-DSA-512 only.** The script refuses FN-DSA-1024 keys and signatures, as the native path's object sizes do.
- **The vault's message only.** Messages other than the 32-byte wrapper message ran only in the bare verifier, offline. Vault spends were tested with one vault input and one or two outputs only.
- **Correctness rests on tests.** On the 158 cases, the Python model, go-fn-dsa and the verifier (on plutigo and on Scarab's evaluator) agree, and Scarab's JVM verifier ran 135 of them. 125 of the 158 use the pure interface the vault uses; 19 use a context or pre-hash prefix and 14 take mu, through test builds. The 700 contexts ran on three paths over two evaluator implementations (two of the paths run plutigo), and the Python model and go-fn-dsa checked each context's key, message and signature. Agreement on these inputs is not equivalence on every input; nothing is proven.
- **Not reviewed or audited.** Neither the verifier nor the vault is audited. The challenge describes its example wrapper as not an audited contract or a recommended design, and it commits only to the spent output's reference and the outputs. Everything ran with test funds.

## Files and provenance

- `fndsa512/`: the generator (`gen/`), the Python model (`ref/`), the Keccak definitions (`keccak/`), the example wrapper (`wrapper/`), `build.sh`, the programs (`scripts/`), `NOTICE` and `LICENSE`. It is derived in part from improve.blue (commit `4b34c450659331003222f9aceda164a4cef1c519`, Apache-2.0); `NOTICE` lists what is borrowed, what is taken as an approach and what is new. For the tests: `replay.sh`, `gen/probe_cases.py`, `gen/jobs.py`, `gen/spends.py`, `gen/replay_check.py`, and `plutusv3-costs.json`, quantum-dingo's 350 PlutusV3 cost parameters as its nodes reported them on 2026-12-28.
- `harness/`: this project's Go harness, over plutigo v0.13.5, the gouroboros commit Dingo 14accd2 pins and go-fn-dsa v0.3.0. It is a copy of the split ML-DSA report's harness; its ML-DSA commands (`gen`, `ctx`, `vectors`) are not used here. `harness/kat.go` copies go-fn-dsa's known-answer data (public domain, the Unlicense): the ten SHA3-256 digests of `fndsa_test.go` and the `TestVerify512` key and signature of `vrfy_test.go`.
- `cases/`:
  - `main.tsv`: the 158 offline cases (key, prefix, message, signature, expected verdict), with test keys' public parts only;
  - `probe.tsv`: the 66 probe cases (key, message, signature, mask). The 64 cases of 8 to 15 blocks have constructed keys, which have no secret part; `s2zero` and `cap` use the public key of case `v0`;
  - `public-spends.tsv`: the two public spends' key, message and signature.
- `measurements/`:
  - `offline-summary.tsv`: counts and agreement per set;
  - `offline-cases.tsv`: every offline case, with each implementation's verdict and the units;
  - `vault-offline.tsv`: the 700 vault contexts on three paths, with the Python model's and go-fn-dsa's verdicts and, for the 200 accepted, the block count and the bare verifier's units;
  - `stages.tsv`: the stage costs;
  - `blocks-probe.tsv`, `probe-overhead.tsv` and `wrapper-overhead.tsv`: the probe cases, the probe's overhead, the wrapper's overhead;
  - `prior-art.tsv`: the plutus-falcon-512 record's program on the challenge's vectors;
  - `evaluations.tsv`: the two public spends' units on each path, at the limits and as sent;
  - `public-guards.tsv`, `public-observers.tsv` and `public-final-tips.tsv`: the readings before each submission, after each block (keyed by block hash), and at the end;
  - `lab-transactions.tsv`, `lab-evaluations.tsv`, `lab-refusals.tsv` and `lab-final-tips.tsv`: the local network.
- `results.tsv` and `transactions/`: the six public transactions, with full block hashes and seconds to inclusion, and their CBOR.
