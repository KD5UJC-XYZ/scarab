# Guard migration on quantum-dingo: Ed25519 script guard, then ML-DSA-44 verified in a Plutus V3 script, then native ML-DSA-44

**Status: complete.** All five transactions are on quantum-dingo (2026-12-24, 15:40Z to 15:53Z). What the 10 ada did not spend on fees is back in the wallet. The same five transactions were run first on a local network, with a tampered ML-DSA-44 signature refused there by every node.

This demo moves 10 ada through three guards on quantum-dingo (protocol 12, Plutus V3). It is the [2026-12-23 demo](../2026-12-23-pq-guard-migration/README.md) with its middle stage replaced: an ML-DSA-44 signature checked inside a Plutus V3 script with the builtins Plutus has today, in place of SLH-DSA.

1. **Stage 0, Ed25519 script guard.** A Plutus V3 script checks an Ed25519 signature with `verifyEd25519Signature`. It is the 2026-12-23 demo's applied script, byte for byte the same.
2. **Stage 1, ML-DSA-44 script guard.** The script checks a FIPS 204 ML-DSA-44 signature (pure mode, empty context) in UPLC. It is improve.blue's record verifier for the plutus-ml-dsa-44 challenge with one change, described below, inside the challenge's example wrapper. The script is not in the spending transaction: it sits in an earlier output as a reference script, so the spend is 6,558 bytes.
3. **Stage 2, native ML-DSA-44 guard.** The output sits at a plain address whose payment credential is the hash of an ML-DSA-44 key. The ledger checks the key witness itself.

| Stage | Guard | Where the check runs | Signature | Script | Units used (mem / steps; % of 14M / 10B per tx; % of mainnet's 16.5M mem) | Tx size | Fee |
|---|---|---|---|---|---|---|---|
| 0 | Ed25519 key, our script | Plutus V3, `verifyEd25519Signature` | 64 B | 865 B, in the witness set | 82,048 / 173,133,928 (0.59% / 1.73%; 0.50%) | 6,388 B | 0.458643 ada |
| 1 | ML-DSA-44 key, the record verifier with tr from the datum | Plutus V3: ML-DSA-44 in UPLC (existing builtins) | 2,420 B | 11,128 B, a reference script | 12,220,497 / 7,327,420,826 (87.29% / 73.27%; 74.06%) | 6,558 B | 1.887833 ada |
| 2 | ML-DSA-44 key | ledger (native key witness) | 2,420 B (+ 1,312 B key) | none | none | 3,872 B | 0.327749 ada |

Notes on the table:
- All figures are from the public transactions. In each script spend, the units were measured on the exact final transaction on three paths: Dingo's ledger path (gouroboros over plutigo), plutigo on the script context alone, and Scarab's evaluator. All three agreed exactly.
- Each spend declares the measured units plus 3%, rounded up (memory to 100,000, steps to 100,000,000): stage 1 declared 12,600,000 / 7,600,000,000, which is 90.0% / 76.0% of the limits.
- ML-DSA-44 verification cost depends on the signature. Stage 1's public spend used 12.22M memory; the same spend on the local network, with another signature, used 12.23M. Both lie inside the distribution measured on 1,000 keys (below).
- Every transaction is under mainnet's 16,384-byte limit. The largest is the one that publishes the reference script (15,060 B). The same stage-1 spend with the script in its witness set was 17,625 B when measured on a local network.

## Public transactions (magic 165)

| Step | Transaction | Slot | Block | Block time (UTC) | Issuer (CIP-0203 tag) | Seconds to inclusion | Size | Fee (lovelace) |
|---|---|---|---|---|---|---|---|---|
| 1. publish the ML-DSA-44 vault as a reference script | `ada84e5f5ceb7d63d973a5a969285fb7a2c79bfdc851f6b6e30a96b83f7fb09e` | 542677 | 25654 | 15:41:09 | `96f50359…` (67) | 20 | 15,060 B | 818,021 |
| 2. lock (wallet -> stage 0) | `143185bc9d7b4ff712b23b744eace0c424ff2ef958e4ad70a1e941b66ad00430` | 542846 | 25665 | 15:43:58 | `96f50359…` (67) | 24 | 3,921 B | 327,905 |
| 3. stage 0 spend (Ed25519 -> ML-DSA-44 vault) | `ed2226cfd0b02f9ea38911aefd968426553c70abaa9d1850bd25d40dda62331b` | 543043 | 25673 | 15:47:15 | `96f50359…` (67) | 26 | 6,388 B | 458,643 |
| 4. stage 1 spend (ML-DSA-44 vault -> ML-DSA-44 address) | `1b4911f858963aff40e36e718cd8bd8708e08002bf58b8c540bce11d0f73e3ea` | 543219 | 25681 | 15:50:11 | `96f50359…` (67) | 3 | 6,558 B | 1,887,833 |
| 5. stage 2 spend (ML-DSA-44 -> wallet) | `c16de2be264b4c7e3a4135b588646c3115c590f9ea9d0bacb0aa32a13828d817` | 543399 | 25691 | 15:53:11 | `614780f0…` (69) | 18 | 3,872 B | 327,749 |

Sizes are the ledger's measure of a transaction (`sizeTxF`); each CBOR file is one byte longer. Each transaction was sent through a Dingo node, and the observers were followed for two minutes after its inclusion: a Scarab node (the network's Scarab pool), that Dingo node and a Bean node. The Scarab and Dingo nodes extended past every one of these blocks with the same hash, and the Bean node's tip passed each block's number, with no rollback and no block refused by any of them.

- **The reference script.** Output `ada84e5f…#0` holds the stage-1 vault, script hash `b4cd5e738914ceb70d9c524777df9fb9fdc85c933c36356321ab77c1`, with 48,866,780 lovelace (the minimum for its 11,128-byte script). It is at the enterprise address of a test ML-DSA-44 key, `addr_test1vpdwcer8cmurx9hcu64gjvtcpl68j85kc2e43493scepemqfwa9le`, and is still unspent: any transaction can use it as a reference input.
- **Script hashes.** Stage 0: `0bcabf750f7ce22592f799df65ec45f7ef161666db8980cd391afde6`. Stage 1: `b4cd5e738914ceb70d9c524777df9fb9fdc85c933c36356321ab77c1`.
- **Value through the stages (lovelace).** 10,000,000 locked; 9,541,357 at the ML-DSA-44 vault; 7,653,524 at the ML-DSA-44 address; 7,325,775 back to the wallet. Each spend's fee came out of the guarded value; the lock's and the publication's came from the wallet. The five fees total 3,820,151 lovelace.
- **Stage 1's fee.** Size 44 × 6,558 + 155,381 = 443,933; memory 12,600,000 × 0.0577 = 727,020; steps 7,600,000,000 × 0.0000721 = 547,960; the reference script 11,128 × 15 = 166,920; and a margin of 2,000. Mainnet's execution-unit prices and reference-script fee are the same as quantum-dingo's, as pinned by the challenge's judge (mainnet parameters of 2026-12-04).

## The ML-DSA-44 guard

The verifier is improve.blue's record for the plutus-ml-dsa-44 challenge, `colll78-v8-20261218` (by colll78, building on `maxalexweber1-try15-20261215`; Apache-2.0), at improve.blue commit `04340edc0ddbc052a72b2e71e4f81b03e0a544b9`. On the 1,000 vault spends measured below, the record uses 14.12M to 14.28M memory, above this network's 14M limit. One change brings it under:

- **The change.** FIPS 204 verification starts by hashing the public key: tr = SHAKE256(pk, 64). In this guard, tr is read from the vault output's datum instead of computed. The datum is `Constr 0 [B pk, B tr]` (1,426 bytes as CBOR). Everything else is the record's: the length checks, hint parsing and its count checks, the z norm check, ExpandA, SampleInBall, the arithmetic, UseHint and the final hash. `mldsa44-guard/v8-to-a1.diff` shows the whole change, in the record's own terms (try15's decoder); `mldsa44-guard/src/cut_tr.py` makes it from the record's program.
- **The saving.** The record absorbs the public key's first six 136-byte blocks in its parallel Keccak and the last four in a scalar sponge. The change removes that scalar tail (three absorptions and one permutation). It saves exactly 1,949,196 memory and 928,764,876 steps on every case measured, as expected for removing work that does not depend on the input.
- **The vault.** The challenge's example wrapper, unchanged, applied to the changed verifier. It reads the datum and verifies the redeemer, the raw 2,420-byte signature, over blake2b_256(serialiseData([ownRef, outputs])).

### Cost on 1,000 keys

1,000 fresh keys, each spending the vault with the 32-byte message it signs, in a synthetic script context of one vault input and one output. Quantum-dingo's PlutusV3 cost model (protocol 12), which equals the mainnet model pinned by the challenge's judge (all 350 parameters). Per-case units, and the record's on the same cases, are in `measurements/vault-1000-keys.tsv`.

| | min | median | p99 | max |
|---|---:|---:|---:|---:|
| memory | 12,170,828 | 12,235,608 | 12,303,621 | 12,326,206 |
| % of 14,000,000 (quantum-dingo) | 86.93% | 87.40% | 87.88% | 88.04% |
| % of 16,500,000 (mainnet) | 73.76% | 74.16% | 74.57% | 74.70% |
| steps | 7,294,791,873 | 7,331,299,826 | 7,365,592,766 | 7,385,159,798 |
| % of 10,000,000,000 | 72.95% | 73.31% | 73.66% | 73.85% |
| the record, memory | 14,120,024 | 14,184,804 | 14,252,817 | 14,275,402 |

- The units were equal on every case on plutigo v0.13.5, on gouroboros's ledger path (the path Dingo runs for a V3 spend) and on Scarab's evaluator.
- Verdicts were as expected on 4,463 runs on each evaluator. Besides the 1,000 vault spends, the runs were:
  - tampered vault spends: a signature bit, another key's signature, changed outputs, a datum pk bit with its own tr, a replay on another output;
  - vault spends whose datum carries a wrong tr, either with one bit flipped or another key's;
  - the bare verifier on 1,000 keys with 32-byte messages, and on 1,000 keys with messages of 0 to 1,024 bytes;
  - every single-bit change of c̃ and of the message for one key;
  - NIST ACVP sigVer ML-DSA-44 cases. The expected verdict is Go's `crypto/mldsa` Verify (pure, empty context).

### Why taking tr from the datum is sound (an argument, not a proof)

- **The datum is fixed with the output.** It is set when the output is created, an output can only be consumed, and every spend runs the guard against that datum. No one can change an existing output's datum, not even its owner.
- **With the true tr.** The guard computes FIPS 204 ML-DSA.Verify(pk, M, σ) with an empty context. tr is a public function of pk, so putting it in the datum reveals nothing.
- **With a wrong tr′ ≠ SHAKE256(pk, 64).** The guard then accepts exactly the signatures valid for μ′ = H(tr′ ‖ 00 00 ‖ M) under the datum's (ρ, t1), with all of FIPS 204's other checks.
  - **The owner's ordinary signatures do not spend it.** A standard signer derives tr from pk, and acceptance would need H(μ′ ‖ w1) = H(μ ‖ w1) on 32 bytes, a SHAKE256 collision.
  - **Nobody else gains.** Forging for prefix tr′ needs a valid signature on a fresh μ′ under the owner's (ρ, t1): the same problem as forging a signature on a fresh message. This treats SHAKE256 as a random oracle.
  - **Who loses.** Whoever creates an output with a wrong tr makes it unspendable, which they could do anyway by paying to a burn address. ρ and t1 still come from the datum's pk and A is still derived on-chain from ρ, so an output naming the owner's pk can only be spent with the owner's secret key, whatever tr says.
- **A malformed datum fails.** A datum of another shape fails evaluation. A tr of another length is a wrong tr. The guard does not check tr's length.
- **What a reader of the chain must check.** Software that treats outputs at this vault naming pk X as X's funds should check that tr = SHAKE256(pk, 64), which anyone can do. `mldsa44-guard/src/datum.py` computes the datum for a key.

## How it works

- **Stage 0's message.** Stage 0 signs `sha2_256(serialiseData(SpendIntent{domain, network, vault, own_ref, inputs, outputs, fee, validity}))`, as in the 2026-12-23 demo. Its outputs include the stage-1 output's inline datum, so the Ed25519 signature also commits to the ML-DSA-44 key the funds move to.
- **Stage 1's message.** Stage 1 signs blake2b_256(serialiseData([ownRef, outputs])), a 32-byte message. The redeemer is the raw signature.
- **Stage 1's reference input.** The stage-1 spend names the reference-script output as a reference input; its witness set holds no script. The fee includes minFeeRefScriptCostPerByte (15) times the script's 11,128 bytes.
- **Declared units.** The declared units change the fee, the fee changes the output, and the output changes the signed message and so the signature. So each script spend was built at the limits and measured, then built again declaring the measured units plus 3%. The exact final transaction was then evaluated again on all three paths before it was sent.

## Reproduce

```
cd mldsa44-guard && mkdir -p out
python3 -B src/cut_tr.py record/colll78-v8-20261218.verifier.flat.hex out/verifier.flat.hex -datum
                                           # 10,998 B flat
python3 -B src/vault.py record/wrapper.flat.hex out/verifier.flat.hex out/vault.flat.hex
                                           # 11,125 B flat, 11,128 B as CBOR, hash b4cd5e738914ceb70d9c524777df9fb9fdc85c933c36356321ab77c1
cmp out/verifier.flat.hex verifier.flat.hex && cmp out/vault.cbor.hex vault.cbor.hex
python3 -I src/datum.py PK_HEX             # the vault datum Constr 0 [B pk, B tr] for a 1,312-byte public key
```

- The scripts need only Python 3 and its standard library. `cut_tr.py` and `vault.py` use try15's decoder and encoder (`tools/try15`, unchanged).
- The stage-0 script is the 2026-12-23 demo's; its source and build are in [`../2026-12-23-pq-guard-migration/ed25519-guard/`](../2026-12-23-pq-guard-migration/ed25519-guard/). Its applied script and parameters are in `scripts/`.
- The datum used on quantum-dingo is `scripts/vault-datum.cbor.hex`, with its hash and tr in `scripts/vault-datum.txt`.
- Each transaction's CBOR is in `transactions/`, and per-step figures are in `results.tsv`. The transaction builder is not published here; the transactions can be decoded and checked without it.

## What this does not show

- **Messages are 32 bytes.** The guard verifies messages of any length, but its cost grows with the length: on messages of 0 to 1,024 bytes, 532 of 1,000 exceeded 14M memory (the largest used 16,175,383). The vault always signs a 32-byte hash.
- **Not reviewed.** The change and the argument above have not been reviewed by anyone else. The challenge says its records are not audited: its judge checks a program's answers on its cases, not its design.
- **The example wrapper.** The challenge describes its wrapper as "one example validator, written by hand for this measurement, not an audited contract or a recommended design. Do not deploy it." It was used here only on a test network, with test funds. Its signature commits to the spent output's reference and to the outputs, nothing else.
- **The Haskell evaluator was not run.** The units come from plutigo, gouroboros's ledger path and Scarab's evaluator.
- **The judge's own verify suite was not run** on the changed verifier. The code it exercises beyond the cases above (edges of z and the hint, malformed hint encodings, keys with ρ changed) is the record's, unchanged.
- **One transaction shape.** One vault input and one output. More outputs add a little to the wrapper's serialiseData and blake2b cost.
- **Fee and collateral.** As in the 2026-12-23 demo, each script spend also carries the wallet's ML-DSA-44 key witness, which its collateral input needs, so a post-quantum witness is present at every stage. Stage 0 is not quantum-safe: Ed25519 is the starting point of the migration, not a destination.
