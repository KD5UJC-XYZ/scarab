# Guard migration on quantum-dingo: Ed25519 script guard, then ML-DSA-44 verified in a Plutus V3 script, then native ML-DSA-44

**Status: complete.** All five transactions are on quantum-dingo (2026-12-24, 15:40Z to 15:53Z). What the 10 ada did not spend on fees is back in the wallet. The same five transactions were run first on a local network, with a tampered ML-DSA-44 signature refused there by every node. On 2026-12-28, after quantum-dingo's memory limit per transaction was raised from 14M to 16.5M, the record verifier was also run there without the change ([last section](#2026-12-28-the-unmodified-record-verifier-under-the-165m-limit)).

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
- All figures are from the public transactions. In each script spend, the units were measured on the exact final transaction on three paths: Dingo's ledger path (gouroboros over plutigo), plutigo on the script context alone, and Scarab's evaluator. All three agreed exactly. `measurements/evaluations.tsv` has each path's units, and gouroboros's evaluation of the built context, which agreed too.
- Each spend declares the measured units plus 3%, rounded up (memory to 100,000, steps to 100,000,000): stage 1 declared 12,600,000 / 7,600,000,000, which is 90.0% / 76.0% of the limits at the time.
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

Sizes are the ledger's measure of a transaction (`sizeTxF`); each CBOR file is one byte longer. Each transaction was sent through a Dingo node, and three nodes' logs were followed for two minutes after its inclusion: a Scarab node (the network's Scarab pool), that Dingo node and a Bean node.
- The Scarab and Dingo nodes logged extending their chains with each of these blocks, by hash, and both ended at the same tip.
- The Bean node reported a tip height at or above each block's number: a height, not a read of the block's hash.
- No node logged a rollback. The Scarab and Dingo logs had no line naming a refused or invalid block, and Bean's phase-2 block-refusal counters stayed at 0.
- These are observations from the nodes' logs and Bean's metrics, counted per block and keyed by block hash in `measurements/public-observers.tsv`.

- **The reference script.** Output `ada84e5f…#0` held the stage-1 vault, script hash `b4cd5e738914ceb70d9c524777df9fb9fdc85c933c36356321ab77c1`, with 48,866,780 lovelace (the minimum for its 11,128-byte script). It was at the enterprise address of a test ML-DSA-44 key, `addr_test1vpdwcer8cmurx9hcu64gjvtcpl68j85kc2e43493scepemqfwa9le`, and was unspent at the end of the run, available to any transaction as a reference input. It was spent on 2026-12-25 by `fb8b8422caa61e864c2e5a2e640ffa343269555884f989ef27263dfea49a6ef2` (slot 588636, block 28005), which returned the deposit less its fee to the wallet.
- **Script hashes.** Stage 0: `0bcabf750f7ce22592f799df65ec45f7ef161666db8980cd391afde6`. Stage 1: `b4cd5e738914ceb70d9c524777df9fb9fdc85c933c36356321ab77c1`.
- **Value through the stages (lovelace).** 10,000,000 locked; 9,541,357 at the ML-DSA-44 vault; 7,653,524 at the ML-DSA-44 address; 7,325,775 back to the wallet. Each spend's fee came out of the guarded value; the lock's and the publication's came from the wallet. The five fees total 3,820,151 lovelace.
- **Stage 1's fee.** Size 44 × 6,558 + 155,381 = 443,933; memory 12,600,000 × 0.0577 = 727,020; steps 7,600,000,000 × 0.0000721 = 547,960; the reference script 11,128 × 15 = 166,920; and a margin of 2,000. Mainnet's execution-unit prices and reference-script fee are the same as quantum-dingo's, as pinned by the challenge's judge (mainnet parameters of 2026-12-04).

## The ML-DSA-44 guard

The verifier is improve.blue's record for the plutus-ml-dsa-44 challenge, `colll78-v8-20261218` (by colll78, building on `maxalexweber1-try15-20261215`; Apache-2.0), at improve.blue commit `04340edc0ddbc052a72b2e71e4f81b03e0a544b9`. On the 1,000 vault spends measured below, the record uses 14.12M to 14.28M memory, above this network's limit at the time, 14M (16.5M from 2026-12-28). One change brings it under:

- **The change.** FIPS 204 verification starts by hashing the public key: tr = SHAKE256(pk, 64). In this guard, tr is read from the vault output's datum instead of computed. The datum is `Constr 0 [B pk, B tr]` (1,426 bytes as CBOR). Everything else is the record's: the length checks, hint parsing and its count checks, the z norm check, ExpandA, SampleInBall, the arithmetic, UseHint and the final hash. `mldsa44-guard/v8-to-a1.diff` shows the whole change, in the record's own terms (try15's decoder); `mldsa44-guard/src/cut_tr.py` makes it from the record's program.
- **The saving.** The record absorbs the public key's first six 136-byte blocks in its parallel Keccak and the last four in a scalar sponge. The change removes that scalar tail (three absorptions and one permutation). It saves exactly 1,949,196 memory and 928,764,876 steps on every case measured, as expected for removing work that does not depend on the input.
- **The vault.** The challenge's example wrapper, unchanged, applied to the changed verifier. It reads the datum and verifies the redeemer, the raw 2,420-byte signature, over blake2b_256(serialiseData([ownRef, outputs])).

### Cost on 1,000 keys

1,000 fresh keys, each spending the vault with the 32-byte message it signs, in a synthetic script context of one vault input and one output. Quantum-dingo's PlutusV3 cost model (protocol 12), which equals the mainnet model pinned by the challenge's judge (all 350 parameters). Per-case units, and the record's on the same cases, are in `measurements/vault-1000-keys.tsv`.

| | min | median | p99 | max |
|---|---:|---:|---:|---:|
| memory | 12,170,828 | 12,235,608 | 12,303,621 | 12,326,206 |
| % of 14,000,000 (quantum-dingo until 2026-12-28) | 86.93% | 87.40% | 87.88% | 88.04% |
| % of 16,500,000 (mainnet; quantum-dingo from 2026-12-28) | 73.76% | 74.16% | 74.57% | 74.70% |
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

## 2026-12-28: the unmodified record verifier under the 16.5M limit

At the epoch boundary of 2026-12-28 08:56:32Z, the parameter change `aa93cd86d367b679231eba5498db6006e5c238ae06da34f4ceac310903e5c67d#0` raised quantum-dingo's maxTxExUnits from 14,000,000 / 10,000,000,000 to 16,500,000 / 10,000,000,000, mainnet's values. The enactment is an observation of the network's state that the files here do not show: in epoch 10, a node's governance state named that action as the last enacted parameter change. The limits read before each public submission below are in `measurements/public-observers.tsv`. The record verifier then fits one transaction without A1's change. It was run unmodified, inside the challenge's example wrapper, offline, on two local networks and on quantum-dingo (six transactions, 17:18Z to 17:35Z). All figures in this section are measured unless marked estimated.

**The bytes.**
- The verifier and the wrapper are `mldsa44-guard/record/colll78-v8-20261218.verifier.flat.hex` and `mldsa44-guard/record/wrapper.flat.hex`, both unchanged. At improve.blue commit `93d0c0b35efb89a8c2358ed68e49acbb19e765ce` (2026-12-28), the challenge's baseline, the record's patch and the wrapper are the same git blobs as at `04340edc`, and the record is still the challenge's last promoted entry.
- The vault, `mldsa44-guard/record-vault.cbor.hex`, is the wrapper applied to the verifier: 11,142 B flat, 11,145 B as CBOR, script hash `1698071566e89edd091cb85eeea59c65433ba26f92921ee98f325da7` (`mldsa44-guard/record-vault.hash`). The commands below rebuild it byte for byte, and the hash recomputes from the reference script in the publishing transaction.
- The datum is the wrapper's own, inline `B pk` (1,356 B as CBOR). The redeemer is the raw 2,420-byte signature over blake2b_256(serialiseData([ownRef, outputs])). tr = SHAKE256(pk, 64) is computed on chain, as in FIPS 204, so the datum holds no tr for a reader to check.

```
cd mldsa44-guard && mkdir -p out
python3 -B src/vault.py record/wrapper.flat.hex record/colll78-v8-20261218.verifier.flat.hex out/record-vault.flat.hex
cmp out/record-vault.cbor.hex record-vault.cbor.hex
```

**Offline.** The vault ran on the 1,000 keys of `measurements/vault-1000-keys.tsv` and on 200 fresh keys, with the same cost model and context shape as above.
- Memory: 14,120,024 to 14,275,402, which is 85.58% to 86.52% of 16.5M, and over 14M on all 1,200 keys.
- Steps: 8,223,556,749 to 8,313,924,674, which is 82.24% to 83.14% of 10B.
- The units were identical on plutigo v0.13.5, gouroboros's ledger path and Scarab's evaluator (e519af4bb). On the 1,000 keys they equal the `v8_*` columns measured on 2026-12-24.
- 50 tampered spends (10 each of a signature bit, another key's signature, changed outputs, a datum pk bit and a replay on another output) failed on all three.
- Under the declaration rule used in public (below), the largest case would declare 14,800,000 / 8,600,000,000 (estimated), inside the limit.
- `measurements/record-vault-2026-12-28.tsv` has all 1,250 runs, on the three paths: the 1,000 keys, the 200 fresh keys and the 50 tampered spends.

**Local networks.** Each had five nodes on magic 42 with quantum-dingo's protocol parameters: three Dingo 14accd2 nodes (a relay and two forging pools) and two Scarab e519af4bb nodes (a forging producer and a follower). One network had maxTxExUnits memory at 16,500,000 and the other at 14,000,000, read live from every node before its run. `results-2026-12-28.tsv` has every transaction sent to either network.
- **At 16.5M, accepted.** All five nodes held every valid transaction (each node read back the block holding it), and the five tips ended equal.
  - Vault spend 1 declared exactly its units, 14,196,275 / 8,257,244,685. It was sent to a Scarab node and forged in a Dingo block.
  - Vault spend 2 declared 14,700,000 / 8,600,000,000 and used 14,200,409 / 8,270,312,616. It was sent to a Dingo node and forged in a Scarab block.
- **At 16.5M, refused by all five nodes.**
  - Spend 1 declaring one unit less of memory, then one less of steps: out of budget. The exact declaration was accepted next.
  - A tampered signature (byte 1000, bit 0): the script fails at 14,232,303 / 8,279,210,116.
  - A spend declaring 16,500,001 memory: over the limit, a phase-1 refusal.
- **At 14M, refused by all five nodes.**
  - The spend declaring the limit, 14,000,000 / 10,000,000,000, needed 14,233,332 / 8,285,925,137 and ran out of budget.
  - Rebuilt declaring the public rule's 14,700,000 / 8,600,000,000 (it then needed 14,205,640 / 8,267,897,800), it was over the limit, a phase-1 refusal.
  - So the same validator and spend pattern is accepted at 16.5M and refused at 14M. The transactions differ: lines 5, 22 and 23 of `results-2026-12-28.tsv` are the accepted spend `ab494881…`, the spend at the 14M limit `31a9ac5c…` and its rebuild `1d79519e…`. The two networks also locked differently, two vault outputs at 16.5M and one at 14M.
- **Units.** For both accepted spends, four paths gave identical units: Dingo's path (gouroboros over plutigo v0.13.5, as Dingo 14accd2 pins them), plutigo on the script context, gouroboros's ledger path and Scarab's evaluator. For the tampered signature and the two 14M cases, the last three gave identical units, at failure or without a budget limit. The first three run plutigo, so the paths compare two evaluator implementations. `measurements/evaluations.tsv` has each path's units for these spends and for the public ones.

**Public transactions (magic 165).**

| Step | Transaction | Size | Fee (lovelace) | Declared mem / steps | Used mem / steps | Slot | Block | Block time (UTC) | Issuer (CIP-0203 tag) | Seconds to inclusion |
|---|---|---|---|---|---|---|---|---|---|---|
| 1. publish the vault as a reference script | `2214ccf2fac3fa0441e355aadc391e72b16cc8b3179a89a1497409f3b45710d7` | 15,077 B | 818,769 | | | 894100 | 42998 | 17:18:12 | `96f50359…` (67) | 4 |
| 2. lock two vaults of 10 ada | `c1d1aa220426e2ddf9b2f44b376181bc370a6c109f5a4e137ef82130262429ff` | 6,688 B | 449,653 | | | 894286 | 43009 | 17:21:18 | `614780f0…` (69) | 8 |
| 3. vault spend 1 | `094c8d100152fb82fb0406ae365abdb68ce8620f4492d89d8a8203749222ba5c` | 6,558 B | 2,081,358 | 14,700,000 / 8,600,000,000 | 14,233,457 / 8,288,025,609 | 894479 | 43025 | 17:24:31 | `96f50359…` (67) | 13 |
| 4. vault spend 2 | `27ca94e753cb8cc606eadd32ba22792671769ff39c891e890e5ead3b9f3b35b4` | 6,558 B | 2,081,358 | 14,700,000 / 8,600,000,000 | 14,216,822 / 8,271,292,889 | 894666 | 43036 | 17:27:38 | `96f50359…` (67) | 5 |
| 5. native ML-DSA-44 spend to the wallet | `797deb538711b42756814bfab1011283a7f8ef7df3f15a51214ee7beb70e7e6e` | 3,872 B | 327,749 | | | 894911 | 43046 | 17:31:43 | `96f50359…` (67) | 56 |
| 6. native ML-DSA-44 spend to the wallet | `d2c3b18469bc9e2ddf9c039905cf9a674fd8800a1672fd8f1abb8483bbf54335` | 3,872 B | 327,749 | | | 895089 | 43054 | 17:34:41 | `614780f0…` (69) | 5 |

- **Units.** Each spend was built declaring the limits and measured, then rebuilt declaring the measured units plus 3%, rounded up as above. The final transaction was evaluated again on the four paths, which agreed. Spend 1 used 86.26% of the memory limit (101.67% of the old 14M) and 82.88% of the steps. The declaration is 89.09% / 86.00% of the limits.
- **A spend's fee.** Size 44 × 6,558 + 155,381 = 443,933; memory 14,700,000 × 0.0577 = 848,190; steps 8,600,000,000 × 0.0000721 = 620,060; the reference script 11,145 × 15 = 167,175; and a margin of 2,000.
- **Sizes and times.** Sizes are `sizeTxF`; each CBOR file in `transactions/2026-12-28/` is one byte longer. Block time is systemStart (2026-12-18T08:56:32Z) plus the slot in seconds. Every transaction is under mainnet's 16,384-byte limit, the largest being the publication (15,077 B). Each id recomputes as blake2b-256 of its file's body bytes.
- **Observers.** These are observations, like those of 2026-12-24, keyed by block hash in `measurements/public-observers.tsv`.
  - Before each submission, the node it went through reported the 16.5M / 10B limits.
  - Each transaction was sent through a Dingo node and followed as on 2026-12-24. The Scarab and Dingo nodes logged extending their chains with each of these blocks, by hash, and ended at the same tip.
  - The Bean node reported a tip height at or above each block's number (a height, not a hash).
  - No node logged a rollback. The Scarab and Dingo logs had no line naming a refused or invalid block, and Bean's phase-2 block-refusal counters stayed at 0.
  - None of the six blocks was forged by the network's Scarab pool.
- **Value (lovelace).** Each vault held 10,000,000. Each spend paid its fee from the vault and sent 7,918,642 to a test ML-DSA-44 key, which sent 7,590,893 back to the wallet. The wallet's balance, read from a node before and after, fell by 55,026,686: the six fees (6,086,636) plus the reference script's deposit (48,940,050). No collateral was taken.
- **What is left on chain.** Output `2214ccf2…#0` holds the vault as a reference script with 48,940,050 lovelace, the minimum for its 11,145-byte script. It sits at the enterprise address `addr_test1vrgs82rve655az6c9qzvd9r6sma7k7hmtsx7696z5654qnqlmgv28` of a test ML-DSA-44 key, and was unspent at the end of the run: any transaction can use it as a reference input. Both vault outputs are spent.

**Per vault spend: unmodified, A1 and split.** All three are public spends on quantum-dingo: A1's from this report, the split's from the [2026-12-25 split report](../2026-12-25-pq-mldsa-split/README.md).

| | Unmodified record, spend 1 | A1, tr from the datum (`1b4911f8…`) | Split, vault spend 1 (`6037f77c…`) |
|---|---:|---:|---:|
| memory (% of 16.5M) | 14,233,457 (86.26%) | 12,220,497 (74.06%) | 5,815,286 (35.24%) |
| steps (% of 10B) | 8,288,025,609 (82.88%) | 7,327,420,826 (73.27%) | 3,795,852,664 (37.96%) |
| declared | 14.7M / 8.6B | 12.6M / 7.6B | 6.1M / 4.0B |
| size | 6,558 B | 6,558 B | 6,590 B |
| fee (lovelace) | 2,081,358 | 1,887,833 | 1,202,476 |
| vault datum | `B pk` | `Constr 0 [B pk, B tr]` | `B n`, a certificate name |
| once for all keys (lovelace) | the vault as a reference script: fee 818,769, deposit 48,940,050 | the same: fee 818,021, deposit 48,866,780 | P and the vault as reference scripts: fees 1,410,014, deposits 75,593,090 |
| once per key (lovelace) | nothing | nothing | the registration: fee 2,212,149, certificate deposit 71,033,110 |

- **Against A1.** The unmodified spend uses 2,012,960 more memory (+16.47%) and 960,604,783 more steps (+13.11%), is the same size and pays 193,525 lovelace more (+10.25%). The two public spends sign different messages; on the same 1,000 cases the difference is exactly A1's saving above, 1,949,196 / 928,764,876. What the extra buys is the challenge's vault as published, with nothing in the datum to check.
- **Against the split.** The unmodified spend uses 2.45× the memory and 2.18× the steps, is 32 B smaller and pays 878,882 lovelace more (+73.09%). It needs no registration, no certificate and no second reference input. Counted in fees, the split's registration is paid back by its cheaper spends from the 3rd spend under one key. Counting the split's two publications as well (3,622,163 of setup fees against 818,769), it is paid back from the 4th. Deposits left on chain for one key: 146,626,200 for the split, 48,940,050 here.

**What was not tested (2026-12-28).**
- The Haskell node, ledger and evaluator. The units come from Dingo's path, plutigo, gouroboros's ledger path and Scarab's evaluator.
- A vault spend in a public block forged by the network's Scarab pool. On the local network, a Scarab node forged the block holding spend 2.
- Messages other than the wrapper's 32-byte hash, more than one vault input or output, and keys beyond the 1,200 measured.
- A refused transaction on quantum-dingo. The negative cases ran on the local networks only.
- Reclaiming the reference script's deposit.
- Review. The vault has not been reviewed or audited, and the caveats on the example wrapper above apply unchanged. Everything ran with test funds.
