# FN-DSA-512 verification in one Plutus V3 transaction, in quantum-dingo's variant

**Status: complete.** All six transactions are on quantum-dingo (magic 165, protocol 12) on 2026-12-28, 19:52Z to 20:10Z: the vault published as a reference script, two vaults of 10 ada locked and spent, and the value returned with two native FN-DSA-512 spends. A longer sequence ran first on a local network of five nodes (three Dingo 14accd2, two Scarab e519af4bb), which also refused a tampered signature, declarations one unit short and a declaration over the limit. This is an unaudited prototype, run with test funds.

FN-DSA-512 verification fits in one Plutus V3 transaction with the builtins that exist today. The verifier matches go-fn-dsa v0.3.0's `Verify` as quantum-dingo's nodes call it for native witnesses. It is not checked against a published FIPS 206: none was compared (see "The variant verified").

| | Units used (mem / steps; % of 16.5M / 10B) | Size | Fee (lovelace) |
|---|---|---|---|
| vault spend 1, signature needing 8 HashToPoint blocks (public) | 12,889,083 / 7,975,159,735 (78.12% / 79.75%) | 4,750 B | 1,937,711 |
| vault spend 2, signature needing 9 blocks (public) | 13,538,216 / 8,311,862,896 (82.05% / 83.12%) | 4,750 B | 2,006,941 |
| vault spend, worst of 200 offline (9 blocks) | 13,538,611 / 8,325,152,451 (82.05% / 83.25%) | | |
| vault spend, 13 blocks (estimated) | 16,189,771 / 9,736,340,531 (98.12% / 97.36%) | | |
| publish the vault as a reference script (public) | | 18,112 B | 952,309, deposit 62,020,900 |
| native FN-DSA-512 spend, for comparison (public) | | 1,703 B | 232,313 |

- **Vault.** improve.blue's plutus-falcon-512 example wrapper, unchanged, applied to this verifier: 14,177 B flat, 14,180 B as CBOR, Plutus V3 hash `c36916303b9b79d150dd971abcdb984ee8959f04c5c0909c692a06df`. Its datum is `B pk` (897 bytes), its redeemer `B sig` (666 bytes), and its message blake2b_256(serialiseData([ownRef, outputs])), 32 bytes.
- **Verifier.** The bare verifier is 14,050 B flat, hash `4939f5510f61b9f7f9ee402173338611f9b13f69dd073e85e18c0d21`: `\pk msg sig -> True` over Data bytestrings, any failed check an evaluation error.
- **Units.** Every figure is quantum-dingo's PlutusV3 cost model and protocol 12. Offline runs were on plutigo v0.13.5 (the evaluator Dingo 14accd2 pins) and Scarab's evaluator (e519af4bb); both gave identical units on every run.
- **Sizes.** Sizes are the ledger's measure (`sizeTxF`); each CBOR file in `transactions/` is one byte longer. The payer and collateral key is a test ML-DSA-44 key; its native witness (a 1,312-byte key and a 2,420-byte signature) is most of a spend's 4,750 bytes (see "Sizes and limits").

## Public transactions (magic 165)

| Step | Transaction | Size | Fee (lovelace) | Declared mem / steps | Used mem / steps | HashToPoint blocks | Slot | Block | Block time (UTC) | Issuer (CIP-0203 tag) |
|---|---|---|---|---|---|---|---|---|---|---|
| 1. publish the vault as a reference script | `ff84c4c08cd8f5ebc7a79d2574745bdd1a6d87c26d262fb88bcb5734b3e18544` | 18,112 B | 952,309 | | | | 903367 | 43482 | 19:52:39 | `96f50359…` (67) |
| 2. lock two vaults of 10 ada | `ae61ca5ccb381171cb5ba79d114a2bac5b87e5df51a52812df574033608d7f16` | 5,832 B | 411,989 | | | | 903573 | 43493 | 19:56:05 | `614780f0…` (69) |
| 3. vault spend 1 | `b2f05b3f516577a198ed163af640a9e7bee97d767aede7b08772947a1b51d7e3` | 4,750 B | 1,937,711 | 13,300,000 / 8,200,000,000 | 12,889,083 / 7,975,159,735 | 8 | 903834 | 43508 | 20:00:26 | `96f50359…` (67) |
| 4. vault spend 2 | `9836fbd20f4cc00a79c2dc24b3c786931c4eea7a779c7921963e1e55bf183eed` | 4,750 B | 2,006,941 | 14,000,000 / 8,600,000,000 | 13,538,216 / 8,311,862,896 | 9 | 904070 | 43516 | 20:04:22 | `96f50359…` (67) |
| 5. native FN-DSA-512 spend to the wallet | `031494cd1ee3087f140a7b4465541049df52575acfc0859833eaedbf5d541afe` | 1,703 B | 232,313 | | | | 904265 | 43527 | 20:07:37 | `614780f0…` (69) |
| 6. native FN-DSA-512 spend to the wallet | `f5e8d975fad86688979f65a14dc3232272d40db6cc9156752d4a27f704bb17f5` | 1,703 B | 232,313 | | | | 904444 | 43534 | 20:10:36 | `614780f0…` (69) |

Full block hashes, block times and seconds to inclusion (4 to 29) are in `results.tsv`. Block time is systemStart (2026-12-18T08:56:32Z) plus the slot in seconds.

- **Signatures.** The vault key signs with deterministic randomness derived from the key and the message. Each spend was signed again with other derived randomness until its signature needed the chosen number of HashToPoint blocks: 8 for spend 1 (third signature), 9 for spend 2 (first). So both cost levels are on chain. The Python model read each final transaction's signature from its bytes, verified it over the message the builder computed, and gave its block count.
- **Declared units.** Each spend was first built declaring the limits and measured. It was then rebuilt declaring the measured units plus 3%, rounded up (memory to 100,000, steps to 100,000,000). The final transaction was evaluated again on four paths before it was sent, and all four gave the same units (`measurements/evaluations.tsv`):
  - Dingo's path (gouroboros `EvaluatePlutusScripts` over plutigo v0.13.5, as Dingo 14accd2 pins them, from the ledger's inputs);
  - plutigo's CEK machine on that context;
  - gouroboros's ledger evaluation of it;
  - Scarab's evaluator (e519af4bb).

  The first three run plutigo, so the four paths compare two evaluator implementations. The node's PlutusV3 cost model equalled the one used offline. The at-limits build's units differ a little from the final's, because the declaration changes the fee, the outputs, the message and so the signature.
- **Fee of spend 2,** 2,006,941 lovelace:
  - size, 44 × 4,750 + 155,381 = 364,381;
  - memory, 14,000,000 × 0.0577 = 807,800;
  - steps, 8,600,000,000 × 0.0000721 = 620,060;
  - the reference script, 14,180 × 15 = 212,700;
  - a margin of 2,000.
- **Guards before each submission (observed).** The node submitted through reported 16.5M / 10B. The follower was within 240 slots of the wall clock and advancing. The network's Scarab pool, a Dingo node and a Bean node agreed on the tip. No submission was within 35 minutes before or 30 minutes after an epoch boundary, or from 6 minutes before to 1 minute after a slot the network's Scarab pool was scheduled to lead. Each transaction was submitted once, through a Dingo follower's node-to-client socket.
- **Follow (observed; `measurements/public-observers.tsv`).** Three nodes' logs were followed for two minutes after each inclusion: the network's Scarab pool, a Dingo node and a Bean node. For all six blocks, the Scarab and Dingo nodes logged extending their chains with the block of that hash. The Bean node reported a tip height at or above the block's number: a height, not a read of the block's hash. None of them logged a rollback or refused a block. The Scarab pool admitted each transaction to its mempool once, logged no mempool timeout, and refused 1 to 6 later copies of each with `AllInputsAreSpent`, as copies of a transaction it already held. At 20:14Z the Scarab pool and the Dingo node were at the same tip, block 43,541 (`771c8faf…`), and the Bean node at height 43,541. The follower's chain then held all six blocks with these transactions.
- **Who forged (observed).** None of the six blocks was forged by the network's Scarab pool: it was scheduled to lead none of these slots. It validated and extended each of them.
- **Value (read from a node before and after).** Each vault held 10 ada. Each spend paid its fee from the vault and sent the rest to a test FN-DSA-512 key, which sent it back to the wallet (steps 5 and 6). The wallet's balance fell from 36,837.772493 to 36,769.978017 ada. The difference, 67.794476 ada, is exactly the six fees (5.773576 ada) plus the reference script's deposit (62.020900 ada). No collateral was taken.
- **What is left on chain.** Output `ff84c4c0…#0` holds the vault as a reference script with 62,020,900 lovelace, the minimum for its 14,180-byte script, at the enterprise address `addr_test1vzl5a9r7wahlaz6ju6uwxrgw8jz9pj66drrf48r5m4qqdcskdhwlq` of a test ML-DSA-44 key. It was unspent at the end of the run: any transaction can use it as a reference input. Both vault outputs are spent.

## The variant verified

quantum-dingo's FN-DSA-512 is go-fn-dsa v0.3.0. The checks here are that library's, and no FIPS 206 text was compared. go-fn-dsa's README says that no FN-DSA draft had been published when it was written, and that on 2026-07-22 it was adjusted to a "best guess" at the draft, without backward compatibility (read).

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
| c: SHAKE256(nonce ‖ mu) as 16-bit little-endian words, kept when below 61445, reduced mod q (`util.go:183-201` `hash_to_point`) | the same |
| s1 = c − s2·h mod (x^512 + 1, q), each value centred in [−840, 840], else the norm is 0xFFFFFFFF (`mq.go:241-255` `mqpoly_sqnorm_binf`) | the same bound on every value of s1 |
| accept iff `norm1 < -norm2` (uint32) and norm1 + norm2 ≤ 34034726 (`vrfy.go:120`, `mq.go:271-289`) | s2 ≠ 0, and the sum of the squared norms at most 34034726. In uint32, −0 = 0, so go-fn-dsa refuses s2 = 0 through `norm1 < -norm2`; the script checks it directly. |

## Why the plutus-falcon-512 record is not reused

improve.blue's plutus-falcon-512 challenge (commit `4b34c450`) verifies round-3 Falcon, and its README says it is not FN-DSA (read). Its record, ramosn-falcon-stride (promoted 2026-12-26), used 5,803,270 to 5,848,676 memory and 2,863,891,676 to 2,869,394,423 steps on the challenge's two valid official vectors (run: the program its submission publishes, on plutigo, with quantum-dingo's costs). It cannot give go-fn-dsa's verdicts with a wrapper around it:
- **The key.** The challenge's key holds h as coefficients, big-endian; go-fn-dsa's holds h in NTT form, so the verifier needs an inverse NTT.
- **The hash.** The challenge hashes nonce ‖ msg; go-fn-dsa hashes nonce ‖ mu, and mu hashes the key.
- **The bounds.** The challenge's decoder takes magnitudes up to 2,047, go-fn-dsa's up to 840, and go-fn-dsa also bounds every value of s1 by 840, inside the computation.

The verifier here is new code (see `fndsa512/NOTICE` for what it borrows). The two extra stages of the variant cost about 3.1B steps here: the key's inverse NTT, 1.39B (measured: the two key stages below, which also hold the decoding and range check any key needs), and the hash of the 897-byte key into mu, 7 of mu's 8 Keccak permutations, about 1.73B (estimated as 7/8 of mu's measured cost).

## Design

The verifier is a straight-line UPLC program generated by `fndsa512/gen/` (Python, standard library). Values are packed into bytestrings of fixed-width cells, so that one integer operation or bitwise builtin works on all 512 values at once.

- **Keccak.** SHAKE256 runs on maxalexweber1-try14-20261214's sequential Keccak-f[1600] (97 UPLC definitions, unchanged).
- **Key.** It decodes the 896-byte payload to 16-bit cells and checks every value below q. It then computes the inverse NTT as a group convolution over the odd residues mod 1024: fixed permutations (Beneš networks of delta swaps, masks expanded from control bits in the script), eight levels of one multiplication and two reductions modulo B^n ± 1, then reduction mod q. Model: `gen/intt_model.py`.
- **s2.** The decoder spreads the 5,000 bits into 16-bit cells, builds a per-position table of value and length, and walks it from the end. Every canonical-encoding check of `comp_decode` is a check of the walk.
- **HashToPoint.** It squeezes 8 blocks of 68 words (7 give only 476), then one more while fewer than 512 are kept, up to 15 blocks, and fails if 15 are not enough (beyond the budget anyway). The kept words are moved to the front by a compaction in log steps.
- **Lattice.** s2·h is one product of packed integers (base 2^40) modulo 2^(40·512) + 1. The digits of c + KZ − s2·h, reduced mod q, give s1 + 6144. The bound |s1_i| ≤ 840 is two bit tests per cell. Each squared norm is the coefficient of B^511 in V·reverse(V).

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

Four implementations gave the same verdict on all 158 cases of `cases/main.tsv` (run): the Python model `fndsa512/ref/fndsa_ref.py`, go-fn-dsa v0.3.0 (`harness/`), the verifier on plutigo, and the verifier on Scarab's evaluator. Scarab's JVM verifier (`crypto/src/main/scala/xyz/kd5ujc/scarab/crypto/pq/jvm/FnDsa512.scala` at e519af4bb) also ran the 135 cases it has an interface for, with the same verdicts. Units were identical on plutigo and Scarab's evaluator for all 158. Counts per set: `measurements/offline-summary.tsv`; every case: `measurements/offline-cases.tsv`.

| Set | Cases | Expected | What it is |
|---|---:|---|---|
| valid | 60 | true | 40 keys with 32-byte messages; messages of 0, 1, 64, 69, 70, 135, 200 and 1,000 bytes; 4 with a context and 4 pre-hashed (SHA3-256); 4 through the mu interface |
| kat | 11 | true | go-fn-dsa v0.3.0's FN-DSA-512 known-answer vectors (`fndsa_test.go`, copied in `harness/kat.go`) |
| tampered | 48 | false | for 12 keys, one bit of the nonce, of s2, of the message and of the key |
| header | 10 | false | wrong headers on the signature or the key, logn 8 and 10 among them |
| length | 6 | false | signatures of 665, 667 and 0 bytes; keys of 896, 898 and 1,793 bytes |
| noncanonical | 6 | false | nonzero padding bits and bytes, minus zero, an encoding that runs past the end, a missing unary terminator |
| outofrange | 7 | false | magnitudes 841 and −841, unary parts of 7 and 8 zeros, key values ≥ q |
| edge | 10 | 6 true, 4 false | constructed keys with chosen s1 and s2: the norm at, one above and one below the bound; s1 values of ±840 and ±841; s2 = 0, a single 1, and the largest magnitude |

- **Interfaces.** The valid and kat sets use pure FN-DSA (empty context, as the vault), a context, or a pre-hash identifier, through test builds that take the bytes `ComputeMu` puts between the hashed key and the message. The edge set and four valid cases use a build that takes mu itself. The vault uses only the pure, empty-context interface.
- **Vault contexts (run).** 700 Plutus V3 spending contexts, 100 test keys × 7 variants: a good spend with one output and with two; and five that must fail: a flipped signature bit, changed outputs, a replay with another output reference, a flipped key bit in the datum, another key's signature. All 700 gave the expected outcome on three paths: plutigo's CEK machine, gouroboros's ledger evaluation of the same context, and Scarab's evaluator. Units were identical on all three (`measurements/vault-offline.tsv`).
- **Earlier component tests (run).** The inverse NTT, the decoder, HashToPoint and SHAKE256 were each checked against the Python model on their own before the whole was assembled; those tests are not published.

## Cost

**Measured, 200 accepted vault spends** (100 keys, the two good variants; `measurements/vault-offline.tsv`):

| HashToPoint blocks | Spends | Steps min / median / max | Memory min / median / max |
|---|---:|---|---|
| 8 | 73 | 7,951,386,963 / 7,962,808,867 / 7,993,652,613 | 12,875,321 / 12,875,458 / 12,889,423 |
| 9 | 127 | 8,302,532,131 / 8,315,400,330 / 8,325,152,451 | 13,538,089 / 13,538,249 / 13,538,611 |
| all | 200 | 7,951,386,963 / 8,309,458,644 / 8,325,152,451 | 12,875,321 / 13,538,181 / 13,538,611 |

- **What drives the maximum.** The number of SHAKE256 blocks HashToPoint needs: each block is about 352.8M steps and 662,790 memory (measured: the difference between cases v2 and v0). The key, the message and s2 move the rest by less than 45M steps.
- **Refused contexts** cost 375,859,537 to 7,895,482,070 steps (measured); a failing script costs its submitter collateral.
- **Longer messages (bare verifier only).** mu absorbs the message, so every 136 bytes add a Keccak permutation: 200 bytes cost 8,173,950,359 / 13,485,684, and 1,000 bytes 9,991,201,951 / 17,905,825, over 16.5M memory (measured). The vault's message is always 32 bytes.

**The worst valid signature (estimated).** The probabilities below are estimates: they assume SHAKE256's output is uniform. A signature needs k blocks when its first 68·(k−1) words keep fewer than 512 and its first 68·k keep at least 512. With the rejection probability 4091/65536 per word:

| Blocks needed | Probability per signature (estimated) | Vault spend, steps / memory (estimated beyond 9) | Fits 16.5M / 10B |
|---:|---|---|---|
| 8 | 0.4075 | measured above | yes |
| 9 | 0.5925 | measured above | yes |
| 10 | 7.8 × 10^-19 | 8,677,949,471 / 14,201,401 | yes |
| 11 | 2.2 × 10^-54 | 9,030,746,491 / 14,864,191 | yes |
| 12 | 4.1 × 10^-99 | 9,383,543,511 / 15,526,981 | yes |
| 13 | 1.0 × 10^-149 | 9,736,340,531 / 16,189,771 | yes |
| 14 or more | 1.8 × 10^-204 | 10,089,137,551 / 16,852,561 at 14 | no: both limits |

The estimates add one measured block per extra block to the measured 9-block maximum. Only the key's holder can make valid signatures (FN-DSA's unforgeability is assumed), and a 10-block one would take about 2^60 signing attempts. **The liveness limit.** A signature that needs 14 blocks or more (probability about 1.8 × 10^-204 per signature, estimated) verifies natively but cannot spend the vault: its spend would exceed both limits. Its signer signs again with a fresh nonce. That is a difference in liveness, not soundness: no case showed the script accepting what go-fn-dsa refuses.

**Key-only precomputation (estimated, not built).** SHAKE256(pk, 64) depends only on the key. With it in the datum next to pk (both chosen by the funder), a spend would save about 1.73B steps and 4.4M memory, 7 of mu's 8 permutations. It was not built, because the single transaction fits.

## Sizes and limits

- **Spend.** 4,750 B on quantum-dingo, against its 65,536 and against mainnet's, preprod's and preview's 16,384. The vault script is read from a reference input. The test ML-DSA-44 key that pays the collateral adds its native witness. A native FN-DSA-512 spend is 1,703 B and a native ML-DSA-44 spend 3,872 B (2026-12-25 report), both on quantum-dingo.
- **Publication.** 18,112 B, over mainnet's 16,384 because of the ML-DSA-44 payer witness. The script alone is 14,180 B.
- **Mainnet sizes (estimated, not run).** With an Ed25519 payer, as on mainnet, the publication would be about 14.5 KB, under 16,384, and the spend about 1,090 B, at a fee of about 1.84 ada at quantum-dingo's prices with spend 2's declaration. Mainnet's parameters were not queried.
- **Builtins used** (counted in the program, run): integer arithmetic (`addInteger`, `subtractInteger`, `multiplyInteger`, `divideInteger`, `modInteger`, comparisons); `integerToByteString` and `byteStringToInteger`; `andByteString`, `orByteString`, `xorByteString`, `complementByteString`, `shiftByteString`, `rotateByteString`, `countSetBits`, `writeBits` and `replicateByte`; bytestring access (`appendByteString`, `consByteString`, `sliceByteString`, `indexByteString`, `lengthOfByteString`, `equalsByteString`); `unBData`. No hash builtin: SHAKE256 is computed in the script.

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

Five nodes on magic 42: three Dingo 14accd2 (a relay and two forging pools) and two Scarab e519af4bb (a forging producer and a follower). This section reports observations: the local network's transactions, logs and keys are not published. Each node reported quantum-dingo's parameters before the run (read from each node): 16,500,000 / 10,000,000,000 per transaction, maxTxSize 65,536, minFeeA 44, minFeeB 155,381, coinsPerUTxOByte 4,310, prices 577/10000 and 721/10000000, 15 lovelace per reference-script byte, protocol 12, 350 PlutusV3 parameters. Rows: `measurements/lab-transactions.tsv` and `measurements/lab-refusals.tsv`.

- **Valid transactions.** All 25 were held by all five nodes:
  - a funding transaction and the publication;
  - 10 locks of 10 ada (the first with two vault outputs);
  - 11 vault spends, 5 needing 8 blocks and 6 needing 9;
  - 2 native FN-DSA-512 spends that returned the value.
- **Who forged.** Scarab's producer forged the block with spend11 and those with five of the locks; Dingo's pools forged the rest.
- **Final tips.** All five ended at the same tip, slot 746, `b3fb4826…` (`measurements/lab-final-tips.tsv`).
- **Units.** For every spend, Dingo's path (gouroboros `EvaluatePlutusScripts` over plutigo v0.13.5, from the ledger's inputs), plutigo's CEK machine on the built context, gouroboros's ledger evaluation of it and Scarab's evaluator gave identical units.
- **Exact declaration.** spend1 declared exactly its measured units, 12,875,380 / 7,956,004,883. The same transaction declaring one unit less memory, and then one step less, was refused by all five (Dingo: out of budget; Scarab: `OutOfBudget`). The exact declaration was accepted.
- **Tampered signature.** Bit 0 of the signature's byte 300 was flipped, at the limits. All three evaluators failed it at 13,490,217 / 7,891,289,120, and all five nodes refused it (Dingo: the script failed; Scarab: `CekError ErrorTerm`).
- **Over the limit.** A declaration of 16,500,001 memory was refused by all five (Scarab: `ExUnitsTooBigUTxO`; Dingo's logs have no line with this transaction's id).
- **Other node events.** Slot battles caused short rollbacks: Scarab's producer logged rollbacks of 1 to 2 blocks around slots 78 and 299 to 303, and Dingo's nodes rollbacks to slot 297. All five nodes held every transaction at the end, and none logged a refused block.

## Reproduce

```
cd harness && go build -o fndsaplutus . && cd ..     # Go 1.27.4; modules as pinned in go.mod and go.sum
(cd fndsa512 && FNDSAPLUTUS=../harness/fndsaplutus ./build.sh out)
```

`build.sh` writes the verifier as textual UPLC (`gen/emit.py`), encodes it to flat and applies the wrapper (the harness's `encode` and `apply`), writes the CBOR forms and the script hashes (`gen/cborhash.py`), and compares all six files with `scripts/`. It reproduces them byte for byte (run). `*.cbor.hex` is the flat program as a CBOR byte string, the form a witness or reference script holds; `*.hash` is blake2b-224 of 0x03 followed by it. The harness's `fndsa` command runs go-fn-dsa on a cases file (`harness/fndsa.go`), and its `batch` command runs a program on plutigo.

**Checking the transactions.** Each file in `transactions/` is a whole public transaction. Its id is blake2b-256 of the body's CBOR bytes. Its outputs, reference script, inline datum, redeemer and declared units can be decoded and compared with `results.tsv` and `fndsa512/scripts/`. Given the wrapper's message, blake2b_256 of the serialised Data list of the spent output's reference and the outputs, `fndsa512/ref/fndsa_ref.py` verifies the redeemer's signature under the datum's key and gives its HashToPoint block count. Here it ran on the two spends with the message the transaction builder computed; the message was not derived again from the CBOR.

Not published: the transaction builder, the case generator, the test keys, the run logs, and the runner for Scarab's evaluator.

## What this does not show

- **No public block from the Scarab pool.** None of the six public blocks was forged by the network's Scarab pool. On the local network, a Scarab producer forged the block with one vault spend.
- **No refusal on a public network.** The negative cases ran on the local network only.
- **Not the Haskell node, ledger or evaluator.** The units come from plutigo, gouroboros's ledger path and Scarab's evaluator.
- **Only quantum-dingo's cost model.** Mainnet's PlutusV3 cost model and parameters were not run, so units there may differ.
- **Worst cases beyond 9 blocks are estimated.** No signature needing 10 or more HashToPoint blocks was made or run.
- **Not FIPS 206.** The checks are go-fn-dsa v0.3.0's. A different FIPS 206, or a later go-fn-dsa, would need a new script, with a new hash.
- **FN-DSA-512 only.** The script refuses FN-DSA-1024 keys and signatures, as the native path's object sizes do.
- **The vault's message only.** Messages other than the 32-byte wrapper message ran only in the bare verifier, offline. Vault spends were tested with one vault input and one or two outputs only.
- **Correctness rests on tests.** Four implementations agree on 158 cases and 700 contexts; nothing is proven.
- **Not reviewed or audited.** Neither the verifier nor the vault is audited. The challenge describes its example wrapper as not an audited contract or a recommended design, and it commits only to the spent output's reference and the outputs. Everything ran with test funds.

## Files and provenance

- `fndsa512/`: the generator (`gen/`), the Python model (`ref/`), the Keccak definitions (`keccak/`), the example wrapper (`wrapper/`), `build.sh`, the programs (`scripts/`), `NOTICE` and `LICENSE`. It is derived in part from improve.blue (commit `4b34c450659331003222f9aceda164a4cef1c519`, Apache-2.0); `NOTICE` lists what is borrowed, what is taken as an approach and what is new.
- `harness/`: this project's Go harness, over plutigo v0.13.5, the gouroboros commit Dingo 14accd2 pins and go-fn-dsa v0.3.0. It is a copy of the split ML-DSA report's harness; its ML-DSA commands (`gen`, `ctx`, `vectors`) are not used here. `harness/kat.go` copies go-fn-dsa's known-answer vectors (public domain, the Unlicense).
- `cases/main.tsv`: the 158 offline cases (key, prefix, message, signature, expected verdict), with test keys' public parts only.
- `measurements/`:
  - `offline-summary.tsv`: counts and agreement per set;
  - `offline-cases.tsv`: every offline case, with each implementation's verdict and the units;
  - `vault-offline.tsv`: the 700 vault contexts on three paths;
  - `stages.tsv`: the stage costs;
  - `evaluations.tsv`: the two public spends' units on each path, at the limits and as sent;
  - `public-observers.tsv`: the three observers' readings after each public block, by block hash;
  - `lab-transactions.tsv`, `lab-refusals.tsv` and `lab-final-tips.tsv`: the local network.
- `results.tsv` and `transactions/`: the six public transactions, with full block hashes and seconds to inclusion, and their CBOR.
