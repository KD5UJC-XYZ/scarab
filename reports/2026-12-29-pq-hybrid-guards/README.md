# Hybrid guards on quantum-dingo: an Ed25519 signature and a post-quantum signature on one spend

**Status: draft.** The local network runs are complete. A public sequence for three of the guards is prepared and was rehearsed on the local network; it has not run on quantum-dingo. This is an unaudited prototype, run with test funds.

A hybrid guard holds funds that move only with a classical signature and a post-quantum (PQ) signature. #1371 (lines 644-667) describes a hybrid signature that is accepted only if both its EdDSA and its PQ signature over the same message are valid. #1346 makes such a hybrid a single algorithm with its own identifier (line 131). Neither exists on quantum-dingo (magic 165, Dijkstra era, protocol 12), which accepts only native PQ witnesses (ML-DSA-44/65/87, SLH-DSA-SHA2-128s and FN-DSA-512) and refuses every Ed25519 witness. Plutus V3 still has `verifyEd25519Signature`. This report asks which hybrids can be built there today, what each signature then covers, what a break of one scheme gives an attacker, and what each costs. OR, two-of-three and time-locked forms are covered too.

| Construction | How each key is checked | Possible on quantum-dingo | Spend, measured on the local network (smallest shape) |
|---|---|---|---|
| (a) `both`: Ed25519 AND a native PQ signer | Ed25519 in the script; the PQ key as a required signer, witnessed natively | yes, for all five PQ algorithms | 4,740 B, 0.378974 ada (ML-DSA-44); 2,571 B, 0.283538 ada (FN-DSA-512); 58,420 / 128,744,677 |
| (b) a native script mixing an Ed25519 and a PQ key hash | both natively | no: the Ed25519 leaf can be named but never satisfied | `any` and `atLeast 2` spend on PQ keys alone; `all` cannot be spent |
| (c) `ed_slh`: Ed25519 AND SLH-DSA, both in the script | both in the script, over one message | yes | 14,864 B, 1.610910 ada; 8.41M / 3.73B (50.96% / 37.35%) |
| (c) `ed_fn`: Ed25519 AND FN-DSA-512, both in the script | both in the script, over one message | yes | 18,967 B, 2.417973 ada; 12.88M / 8.01B (78.05% / 80.09%), the script in the transaction |
| (d) `either`: Ed25519 OR a native PQ signer | as (a) | yes | 4,705 B (Ed25519), 8,422 B (PQ, two witnesses) |
| (d) `two_of_three`: any two of Ed25519, ML-DSA-44, SLH-DSA | as (a) | yes | 8,570 B (Ed25519 and ML-DSA-44) to 16,435 B (both PQ keys) |
| (d) `sunset`: Ed25519 alone until T, the PQ signer at any time | as (a), with the validity range | yes | 4,833 B (Ed25519, before T); 8,544 B (PQ, two witnesses) |
| (d) `deferred`: Ed25519 always, the PQ signer as well from T | as (a), with the validity range | yes | 4,833 B (Ed25519 alone, before T); 8,611 B (both) |

- **Units** are memory / steps, with the percentage of 16.5M / 10B where it matters. They are quantum-dingo's PlutusV3 cost model and prices. A script spend's units are the same on plutigo, on gouroboros's ledger evaluation and on Scarab's evaluator (see [Offline evaluation](#offline-evaluation)).
- **Sizes** are the ledger's measure (`sizeTxF`). "Two witnesses" means that a separate ML-DSA-44 key paid the fee and the collateral. In the smallest shape, the PQ signer is also the payer, so the transaction carries one native witness.
- **The PQ signature in (a) and (d)** is the ledger's, not the script's: the script finds the PQ key's hash among the required signers, and the ledger requires that key's witness over the whole body. The script's units therefore do not depend on the PQ algorithm.

## Can it be built, and why

The pins are those of the earlier reports:
- G = gouroboros 30c41160, as Dingo 14accd2 pins it;
- S = Scarab e519af4bb, with paths under `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/`;
- the CIP texts: #1346 at d80dde2f, #1371 at 1c927c36.

Each claim is marked **read** (from the source at the pin) or **run** (on the local network below).

- **No Ed25519 witness.** With PQ active, every vkey witness must be a PQ key object with a PQ signature over the transaction id, the Blake2b-256 of the body's bytes. Anything else is refused as "not a post-quantum object", and Byron and bootstrap witnesses are refused too (G `ledger/common/pq.go:71-103`, called at `ledger/common/verify.go:325-341`; the hash at `verify.go:76-81`. S `Verdicts.scala:77-87`, refused as `InvalidWitnessesUTXOW` at `era/rules/Utxow.scala:71-90`). **read**; **run**: every Ed25519 vkey witness sent was refused by all five nodes.
- **A required signer needs a witness** (G `ledger/common/rules.go:1068-1074`; S `era/rules/Utxow.scala:116-119`, `MissingVKeyWitnessesUTXOW`) and is V3's `extra_signatories` (G `ledger/common/script/context.go:657`; S `era/dijkstra/DijkstraTxInfo.scala:543-544`). **read** So a PQ key hash in the required signers forces a native PQ witness of that key over the body, and a script can see that hash. An Ed25519 key hash there forces a witness that the ledger then refuses: such a transaction cannot be valid (run: `n-kh-ed-required-nowit`, `n-kh-ed-required-edwit`).
- **(b) Native scripts.** `sig` holds when its key hash is among the witnesses' key hashes (G `ledger/common/script.go:1828-1841`; S `era/dijkstra/DijkstraNativeScript.scala:170`). **read** No Ed25519 witness can be present, so a `sig` leaf naming an Ed25519 key hash is never satisfied on quantum-dingo. A native hybrid would need a network that takes both kinds of witness, which neither mainnet nor quantum-dingo is. #1346 states the cost: a key hash written into a native script keeps depending on the Ed25519 key until its owner moves (line 395). **read** Run, with the scripts of `scripts/lab-native-scripts.tsv`:
  - `all [Ed25519, ML-DSA-44]`: refused with the ML-DSA-44 witness alone (native script failed) and with an Ed25519 witness added (not a PQ object). Funds locked there are unspendable.
  - `any [Ed25519, ML-DSA-44]`: spent with the ML-DSA-44 witness alone. It is a PQ-only lock.
  - `atLeast 2 [Ed25519, ML-DSA-44, FN-DSA-512]`: spent with the two PQ witnesses; refused with ML-DSA-44 alone and with ML-DSA-44 plus an Ed25519 witness.
- **(c) In-script PQ verification** needs no native PQ witness, only a fee payer. The SLH-DSA verifier is IOG's (`lib/slhdsa/fips.ak`, cardano-pq-explorations 87cfed6d, Apache-2.0, unchanged); the FN-DSA-512 verifier is the 2026-12-28 report's, hash `4939f551…`, unchanged. **run**
- **(d) Time.** The script sees the validity range in POSIX time. In Plutus V3, invalid-hereafter slot s becomes an exclusive upper bound at the POSIX time of s (G `ledger/common/script/context.go:586, 906-937`; S `era/conway/ConwayTxInfo.scala:435-453`, through `era/dijkstra/DijkstraTxInfo.scala:509-512`). **read** The guards take "before T" to mean a finite upper bound u with u ≤ T if exclusive, u < T if inclusive (`hybrid-guards/validators/native_signer.ak:28-42`). A transaction with invalid-hereafter T is then accepted as "before T" and one with T + 1 is not (**run**, both slots, both implementations).

**What the CIPs propose instead.** #1346's hybrid is one witness of one algorithm, in a PQ witness entry of its own (lines 131, 283), and a script credential does not show which algorithms it checks (line 222). #1371's Table 7 (lines 1219-1235) is a credential that commits to both keys and requires only the EdDSA signature until a governance-set activation epoch; `deferred` mirrors that with a slot T fixed in the script. None of it exists on quantum-dingo; every guard here is a script, so its address is a script address and its rules are only what the script checks.

## What each signature covers

| Guard | Ed25519 signs | The PQ key signs | Not signed by the Ed25519 key |
|---|---|---|---|
| `both`, `either`, `two_of_three`, `sunset`, `deferred` | sha2_256 of `serialiseData` of: the domain `"hybrid-guard/ed25519/v1"`, the network string, and V3 TxInfo's inputs, reference inputs, outputs, fee, mint, certificates, withdrawals, validity range, required signers, votes, proposals, current treasury amount and treasury donation (`hybrid-guards/lib/hybrid_intent.ak`) | the transaction id (native witness): every body field, among them the script data hash, which commits to the redeemers, so to the Ed25519 signature | redeemers, the datum map, the transaction id, collateral inputs, collateral return, total collateral, the auxiliary data hash, the body's network id |
| `ed_slh` | sha2_256 of `serialiseData` of IOG's `SpendIntent` with the domain `"hybrid-vault/ed25519+slh-dsa-sha2-128s/v1"`: network string, the vault's script hash, the spent output's reference, all input references, outputs, fee, validity range (`hybrid-guards/lib/hybrid_vault_intent.ak`) | the same 32 bytes, in the script | the fields of the row above, and the fields the script requires to be empty (below) |
| `ed_fn` | blake2b_256 of `serialiseData([ownRef, outputs])`, improve.blue's example wrapper message (`uplc/hybrid_wrappers.py`) | the same 32 bytes, in the script | everything but the spent output's reference and the outputs: other inputs, fee, validity range |

- **The network string** is a script parameter: `quantum-dingo/hybrid-guards-v1:magic=42` on the local network, `…:magic=165` for the public guards. A signature for one network is over a different message on the other.
- **`ed_slh` limits the transaction:** exactly one script input, which is the one being spent; no reference inputs, mint, certificates, withdrawals, votes, proposals, treasury fields or required signers (IOG's `supported`, unchanged). The payer's inputs are key inputs, and the payer's own witness signs the body.
- **`ed_fn`'s keys** are in the locked output's inline datum (`Constr 0 [B ed25519_key, B fndsa_key]`), not in the script. Whoever locks chooses them, and the script hash is the same for every pair.

**Separation and replay (run, all five nodes refused each).**
- Another transaction's Ed25519 signature (`n-a-replay-ed`), and both signatures of another `ed_slh` or `ed_fn` spend (`n-ed-slh-replay`, `n-ed-fn-replay`), were refused: each message includes the spent input, which differs.
- The two halves of an in-script redeemer swapped (`n-ed-slh-swap`, `n-ed-fn-swap`): refused, the Ed25519 builtin failing on the PQ signature's length.
- One half missing, one bit flipped in either half, or either half by another key: refused (six cases per in-script guard; for `both`'s Ed25519 half, three).
- In `both`, the PQ key hash absent from the required signers, another ML-DSA-44 key or an ML-DSA-65 key in its place, or its witness left out: refused (the last in phase 1, as a missing witness). A PQ key object with its algorithm byte changed was refused at decode.

**The guarantee, per guard.** Each holds under these assumptions: Ed25519 and the PQ scheme are unforgeable unless broken; SHA-256 and Blake2b-256 are collision resistant; distinct messages have distinct `serialiseData` encodings; and the nodes verify native witnesses and evaluate scripts as the cited code does. "Breaks" means can forge signatures for a key whose secret it does not hold.

| Guard | An attacker who breaks only Ed25519 | An attacker who breaks only the PQ scheme |
|---|---|---|
| `both` | cannot spend: it also needs the PQ key's witness over this body | cannot spend: it needs an Ed25519 signature over the projection. A pending spend's Ed25519 signature fits only that projection (the same inputs, outputs, fee, validity and signers); with the broken PQ key it can re-sign a body that differs outside it, such as in collateral or auxiliary data |
| `either` | can spend | can spend |
| `two_of_three` (Ed25519, ML-DSA-44, SLH-DSA) | cannot spend: it needs one of the PQ keys too | cannot spend with one scheme broken: it holds one of three. A break of Ed25519 and one PQ scheme together can spend |
| `sunset` | can spend until T, in a transaction that must be included before T; cannot after T | can spend at any time |
| `deferred` | can spend until T; cannot after T | cannot spend: Ed25519 is always required |
| `ed_slh` | cannot spend | cannot spend. A pending spend's two signatures fit only the same intent (the same inputs, outputs, fee and validity), and the body still needs the payer's witness |
| `ed_fn` | cannot spend to outputs of its choice | cannot spend to outputs of its choice. A pending spend's two signatures fit any transaction with the same spent output and the same outputs (below) |
| native `any [Ed25519, PQ]` on quantum-dingo | cannot spend: the Ed25519 leaf is never satisfied | can spend |

- **`ed_fn`'s message** is the spent output's reference and the outputs only. Anyone who sees a pending `ed_fn` spend, breaking nothing, can submit its two signatures in another transaction with other payer inputs, fee or validity; the value still goes to the signed outputs, and only one of the two transactions can be included.
- **The table is derived** from the scripts and the cited rules. The lab exercised each refusal it relies on, with keys of our own; it did not exercise a broken scheme.

## Cost

Measured on the local network, with quantum-dingo's protocol parameters (`measurements/lab-transactions.tsv`). Witness bytes count each witness's key object and signature object without CBOR framing: ML-DSA-44 3,740, ML-DSA-65 5,269, ML-DSA-87 7,227, SLH-DSA 7,896, FN-DSA-512 1,571.

| Spend | Native witnesses | Script | Redeemer | Memory / steps | Size | Fee (lovelace) |
|---|---|---:|---:|---|---:|---:|
| `both`, ML-DSA-44 signer pays | ML-DSA-44 | 650 B | 66 B | 58,420 / 128,744,677 | 4,740 B | 378,974 |
| `both`, FN-DSA-512 signer pays | FN-DSA-512 | 650 B | 66 B | 58,420 / 128,744,677 | 2,571 B | 283,538 |
| `both`, ML-DSA-44 payer + ML-DSA-44 signer | 2 × ML-DSA-44 | 650 B | 66 B | 58,420 / 128,744,677 | 8,487 B | 543,842 |
| `both`, ML-DSA-44 payer + ML-DSA-65 / ML-DSA-87 / SLH-DSA / FN-DSA-512 signer | 2 | 650 B | 66 B | 58,420 / 128,744,677 | 10,016 / 11,974 / 12,642 / 6,318 B | 611,118 / 697,270 / 726,662 / 448,406 |
| `either`, Ed25519 | ML-DSA-44 (payer) | 650 B | 66 B | 56,838 / 126,499,433 | 4,705 B | 377,174 |
| `either`, PQ signer | 2 × ML-DSA-44 | 650 B | 1 B | 19,398 / 5,616,595 | 8,422 B | 529,520 |
| `two_of_three`, Ed25519 + ML-DSA-44 | 2 × ML-DSA-44 | 731 B | 66 B | 71,101 / 132,413,980 | 8,570 B | 548,521 |
| `two_of_three`, Ed25519 + SLH-DSA | ML-DSA-44, SLH-DSA | 731 B | 66 B | 71,101 / 132,413,980 | 12,725 B | 731,341 |
| `two_of_three`, ML-DSA-44 + SLH-DSA | 2 × ML-DSA-44, SLH-DSA | 731 B | 1 B | 32,243 / 9,358,196 | 16,435 B | 883,133 |
| `sunset`, Ed25519 before T | ML-DSA-44 (payer) | 772 B | 66 B | 71,642 / 132,846,695 | 4,833 B | 384,157 |
| `sunset`, PQ signer | 2 × ML-DSA-44 | 772 B | 1 B | 20,330 / 5,781,339 | 8,544 B | 534,956 |
| `deferred`, Ed25519 before T | ML-DSA-44 (payer) | 772 B | 66 B | 66,826 / 131,080,734 | 4,833 B | 383,740 |
| `deferred`, Ed25519 + PQ signer | 2 × ML-DSA-44 | 772 B | 66 B | 67,663 / 131,914,829 | 8,611 B | 550,084 |
| `ed_slh` | ML-DSA-44 (payer) | 2,699 B | 8,174 B | 8,407,774 / 3,734,758,443 (50.96% / 37.35%) | 14,864 B | 1,610,910 |
| `ed_fn`, script in the transaction | ML-DSA-44 (payer) | 14,212 B | 760 B | 12,878,982 / 8,009,258,406 (78.05% / 80.09%) | 18,967 B | 2,417,973 |
| native `any`, ML-DSA-44 | ML-DSA-44 | 67 B | | | 3,959 B | 329,577 |
| native `atLeast 2`, ML-DSA-44 + FN-DSA-512 | ML-DSA-44, FN-DSA-512 | 100 B | | | 5,570 B | 400,461 |

- **Units vary per spend for in-script PQ.** The verifiers' work depends on the message and the signature, so the same guard costs different units per spend. Across the four `ed_slh` spends: 8,371,745 to 8,621,536 memory and 3,704,398,053 to 3,834,024,034 steps. Across the three `ed_fn` spends: 12,878,748 to 13,541,578 and 8,009,258,406 to 8,364,991,718 (82.07% / 83.65% at the top). The builder declared a margin above the measured units (both are in the TSV); the exact-unit probes declared the measured units.
- **The Ed25519 path** (building the message, hashing it and the builtin) costs 37,440 to 51,312 more memory and 120.9M to 127.1M more steps than the same guard's PQ path (`either`, `two_of_three`, `sunset` above).
- **Fee of the `ed_slh` spend,** 1,610,910 lovelace: size 44 × 14,864 + 155,381 = 809,397; memory 8,897,198 × 0.0577 and steps 3,968,700,301 × 0.0000721 at its declared units; and a 2,000 margin.

**Against single-scheme guards.** The single-scheme rows are public spends on quantum-dingo from the earlier reports; the hybrid rows are local-network spends from the table above.

| Guard | Signatures | Script | Memory / steps | Size | Fee (lovelace) |
|---|---|---:|---|---:|---:|
| Ed25519 alone, our script ([2026-12-23](../2026-12-23-pq-guard-migration/README.md), stage 0) | Ed25519 in the script | 865 B | 81,680 / 129,841,268 | 4,954 B | 390,198 |
| native ML-DSA-44 spend ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)) | ML-DSA-44 native | | | 3,872 B | 327,749 |
| native FN-DSA-512 spend ([2026-12-28](../2026-12-28-pq-fndsa-plutus/README.md)) | FN-DSA-512 native | | | 1,703 B | 232,313 |
| SLH-DSA, IOG's script (2026-12-23) | SLH-DSA in the script | 2,563 B | 8,425,651 / 3,685,661,755 | 14,690 B | 1,600,640 |
| ML-DSA-44, split spend (2026-12-25), after a registration per key | ML-DSA-44 in the script | 7,651 B | 5,815,286 / 3,795,852,664 | 6,590 B | 1,202,476 |
| FN-DSA-512 vault, spend 1 (2026-12-28), reference script | FN-DSA-512 in the script | 14,180 B | 12,889,083 / 7,975,159,735 | 4,750 B | 1,937,711 |
| **`both`, ML-DSA-44** (lab) | Ed25519 in the script, ML-DSA-44 native | 650 B | 58,420 / 128,744,677 | 4,740 B | 378,974 |
| **`both`, FN-DSA-512** (lab) | Ed25519 in the script, FN-DSA-512 native | 650 B | 58,420 / 128,744,677 | 2,571 B | 283,538 |
| **`ed_slh`** (lab) | both in the script | 2,699 B | 8,407,774 / 3,734,758,443 | 14,864 B | 1,610,910 |
| **`ed_fn`** (lab), script in the transaction | both in the script | 14,212 B | 12,878,982 / 8,009,258,406 | 18,967 B | 2,417,973 |

- `both` costs about what the Ed25519 guard alone costs. Its PQ half is the native witness, which the payer's witness already is when the PQ signer pays.
- `ed_slh` costs about what IOG's SLH-DSA guard alone costs. Its spread across four spends, 249,791 memory and 129.6M steps, is as large as the Ed25519 path's cost, so these spends do not separate the two.
- `ed_fn` carried its 14,212-byte script in each spend. The FN-DSA vault read its script from a reference input (4,750 B). With a reference script, the `ed_fn` spend was not run.

**Against mainnet's 16,384 bytes (estimated, not run).** Mainnet takes no PQ witness at all, so (a), (b) and (d) cannot be built there in this form. For (c), the lab payer's ML-DSA-44 witness takes 3,747 bytes as encoded (a 1,319-byte key field and a 2,427-byte signature field, as in the 2026-12-28 report), and an Ed25519 witness 101. With every other field unchanged, the `ed_slh` spend would be 14,864 − 3,646 = 11,218 B and the `ed_fn` spend, its script still in the transaction, 18,967 − 3,646 = 15,321 B, both under 16,384. Their units are within 16.5M / 10B, the same per-transaction limits as mainnet's, but mainnet's PlutusV3 cost model was not run. Size alone establishes no mainnet result. #1346 notes the same limit for native witnesses: two SLH-DSA signatures leave about 672 bytes under 16,384 (line 160).

## Local network

Five nodes on magic 42: three Dingo 14accd2 (a relay and two forging pools) and two Scarab e519af4bb (a forging pool and a follower). The genesis had quantum-dingo's per-transaction limits of 16.5M / 10B, prices 0.0577 / 0.0000721 and 350 PlutusV3 cost parameters (equal to those used offline), with k = 5, an active-slot coefficient of 0.1, 600-slot epochs and 1-second slots (read from the genesis files). The relay reported minFeeA 44, minFeeB 155,381, coinsPerUTxOByte 4,310, maxTxSize 65,536 and protocol 12 (read through its local socket). The local network's transactions, logs and keys are not published; the rows below are its records.

- **Valid transactions.** All 63 were held by all five nodes (`measurements/lab-transactions.tsv`): 2 payments, 21 locks and 40 spends. 33 were sent through a Dingo pool or the Dingo relay and 30 through the Scarab pool. For one, `c-ed-slh-scarab`, the run's record was lost when its run was interrupted after submission; its block, slot 3026, is on all five nodes' chains (read), and its fee was 0.89 ada above its minimum, as was `c-ed-slh-dingo`'s (an earlier rule of the builder; `c-ed-slh-dingo-2` is the same spend at its minimum plus the margin).
- **Every construction through both implementations.** Each of `both`, `either`, `two_of_three`, `sunset`, `deferred`, `ed_slh` and `ed_fn` was spent at least once through Dingo and once through Scarab.
- **Blocks.** The 63 transactions are in 63 blocks: Dingo forged 37 and Scarab 26 (CIP-0203 tags 69 and 73, in the TSV). Each Plutus guard was spent in blocks of both implementations; the three native-script spends are all in Scarab's blocks. Of the 490 blocks up to slot 5064 on the relay's chain, Scarab forged 148; of the 779 up to slot 7939, after the rehearsal below, 248 (read from the relay; the block list is not published).
- **Final tips.** All five were at the same tip after the lab cases, slot 5064, `754cf3d3…`, and again after the rehearsal, slot 7947, `3bd66786…` (`measurements/lab-final-tips.tsv`).
- **Exact units.** For seven guards (`both` ML-DSA-44, `either`, `two_of_three`, `sunset`, `deferred`, `ed_slh`, `ed_fn`), the same spend was sent declaring exactly its measured units, then one memory unit short, then one step short. All five nodes accepted the exact declaration and refused both short ones (Dingo: "out of budget"; Scarab: `OutOfBudget`).

**Negative cases.** 65 cases were sent to all five nodes, and all five refused each one (`measurements/lab-negatives.tsv`, with each node's reason). On every case, the two implementations refused for the same kind of reason:

| Cases | Count | Dingo | Scarab |
|---|---:|---|---|
| a signature missing, tampered, by another key, swapped, or over another transaction; the PQ key hash missing from the required signers, or another key's; `either` with neither; `two_of_three` with one; `deferred` without Ed25519 (before or after T) | 31 | script failed: "error explicitly called", or `verifyEd25519Signature: invalid signature length` | `CekError ErrorTerm`, or `CekError Builtin VerifyEd25519Signature` |
| time locks, `sunset` and `deferred` each: the Ed25519 path with invalid-hereafter T + 1, or with none; after T, the Ed25519 path alone, invalid-hereafter 100 slots ahead | 6 | script failed | `CekError ErrorTerm` |
| after T, with invalid-hereafter T (expired) | 2 | rule 23: outside the validity interval | `OutsideValidityIntervalUTxO` |
| one memory unit or one step short (7 guards) | 14 | out of budget | `OutOfBudget` |
| an Ed25519 vkey witness: added beside the PQ ones; as `both`'s Ed25519 half, the key a required signer, in place of the redeemer's signature; for `keyhash_slh`'s Ed25519 required signer; for a native script's Ed25519 leaf (two cases) | 5 | rule 18: not a post-quantum object | `InvalidWitnessesUTXOW` |
| a required witness left out: the PQ signer's, or an Ed25519 required signer's | 2 | rule 14: missing vkey witness | `MissingVKeyWitnessesUTXOW` |
| a native script not satisfied (`all` with the PQ key alone; `atLeast 2` with one PQ key) | 2 | rule 53: native script failed | `ScriptWitnessNotValidatingUTXOW` |
| a PQ key object with its algorithm byte changed | 1 | decode error: neither a 32-byte key nor a post-quantum key object | local submission closed at decode: `ByteLength(vkey,32,1316)` |
| invalid-hereafter past the forecast horizon (below) | 2 | rule 24: `OutsideForecast` | `CollectErrors`, `TimeTranslationPastHorizon` |

- **Reasons.** Dingo's are its "failed to add transaction" log lines. Scarab's are its `mempoolRejected` log events: at this pin, Scarab closes a local submission refused under Dijkstra's rules without a reply, because those refusals have no wire encoding there (S `node/src/main/scala/xyz/kd5ujc/scarab/node/mempool/LocalSubmission.scala:40-54, 165, 262-264`; `network/src/main/scala/xyz/kd5ujc/scarab/network/LocalTxSubmissionServer.scala:26-31`; read). The decode refusals carry no transaction id and were matched by time.
- **Also in the TSV, not counted above.** Nine more transactions no node accepted: seven first attempts at the T boundary whose invalid-hereafter slot was past the forecast horizon when sent (refused for that by every node they were sent to), and two native-script negatives whose input an earlier step had spent (all five: inputs already spent), sent again on a new output. Two transactions sent as negatives, `n-horizon-sunset` and `n-horizon-deferred`, were valid (invalid-hereafter 400 slots ahead, inside the horizon) and are among the 63.

**The forecast horizon.** A script's context gives the validity range in POSIX time, which needs the slot-to-time conversion to reach the range's end. Both implementations refuse a transaction with redeemers whose invalid-hereafter slot lies past the end of the epoch that holds tip + 3k/f: 150 slots on the local network, 25,920 on quantum-dingo (k = 432, f = 0.05). Dingo refuses it as `OutsideForecast` (G `ledger/common/rules.go:89-103`), and Scarab when it translates the context (S `era/AlonzoTxInfo.scala:125-135`, `Horizon.scala:5-13`). **read**; **run**: refused by all five 50 slots past the epoch end, accepted by all five 400 slots ahead within it. So a "before T" spend can name T only within that horizon of the tip. The public sequence's Ed25519 spend names a slot 1,800 ahead.

**Time-lock boundaries** (T = slot 2024; **run**, all five nodes):
- before T: `sunset` and `deferred` accepted the Ed25519 path with invalid-hereafter T, through Dingo and through Scarab, and refused it with T + 1 and with no upper bound; `sunset` accepted the PQ signer alone; `deferred` accepted Ed25519 with the PQ signer, and refused the PQ signer alone;
- after T: `sunset` accepted the PQ signer alone and refused the Ed25519 path; `deferred` accepted Ed25519 with the PQ signer, and refused Ed25519 alone and the PQ signer alone. Invalid-hereafter T was refused as expired.

## Offline evaluation

Every script context the lab builder recorded, 112 in all (the case with a changed algorithm byte, which no node decoded, has none), was evaluated off the network on three paths: plutigo's CEK machine (v0.13.5, as Dingo 14accd2 pins it), gouroboros's ledger evaluation of the same script and context, and Scarab's evaluator (e519af4bb). All three gave the same verdict and the same units on every context, and for each failing context the same units at the point of failure (`measurements/offline-evaluations.tsv`). The units the builder had measured for each lab spend, through Dingo's evaluation path, equal them. The first two paths run plutigo, so the comparison is between two evaluator implementations. The cost model is quantum-dingo's 350 PlutusV3 parameters (the 2026-12-28 report's `plutusv3-costs.json`).
- 72 contexts succeed and 40 fail. The 72 are the 30 script spends the network accepted outside the exact-unit probes; the 32 contexts of the 8 probe sets (each set's build and its three declarations: offline evaluation does not cap the units, so the one-short declarations succeed too; one set is a first attempt refused for the horizon); and 10 contexts of transactions refused in phase 1: an omitted PQ witness or an added Ed25519 one, the two `keyhash_slh` cases, two expired spends, and four past the forecast horizon. Every failing context is one of a transaction no node accepted.
- **`keyhash_slh`.** It pairs an Ed25519 required signer with an in-script SLH-DSA check: the shape that would need no in-script Ed25519 check on a network that takes Ed25519 witnesses. On quantum-dingo it cannot be spent. Its script accepted both contexts offline (8,504,629 / 3,723,719,153 and 8,567,837 / 3,754,709,264), and the nodes refused both transactions in phase 1.

## The public sequence (prepared, not run)

Three guards are prepared for quantum-dingo: `both` (ML-DSA-44), `ed_slh` and `sunset`. The keys are new, and the scripts are applied to `quantum-dingo/hybrid-guards-v1:magic=165`. One ML-DSA-44 key pays, provides the collateral, is the PQ signer and receives the value. The test wallet funds it.

| Step | What | Size in the rehearsal | Fee in the rehearsal (lovelace) |
|---|---|---:|---:|
| pub-fund | the wallet pays 20 ada to the ML-DSA-44 key | 3,887 B | 326,409 |
| pub-lock | the wallet locks 10 ada at `both` and 10 ada at `ed_slh` | 3,930 B | 328,301 |
| pub-both-44 | spend the `both` output: Ed25519 in the redeemer, the ML-DSA-44 key as required signer | 4,740 B | 378,974 |
| pub-ed-slh | spend the `ed_slh` output: Ed25519 and SLH-DSA in the redeemer | 14,864 B | 1,592,175 |
| pub-sunset-lock | after T is fixed and the `sunset` guard applied: the wallet locks 10 ada there | 3,891 B | 326,585 |
| pub-sunset-ed | before T: Ed25519 alone, back to the `sunset` guard; invalid-hereafter 1,800 slots after the tip (100 in the rehearsal) | 4,833 B | 384,157 |
| pub-sunset-pq | after T: the ML-DSA-44 key alone, no Ed25519 signature | 4,797 B | 370,088 |

- **On quantum-dingo (estimated).** The sizes and fees are the rehearsal's, measured on the local network with the lab network string. On quantum-dingo the public scripts are one byte longer (651 and 2,700 B) for the network string, the slot numbers are larger, and the in-script SLH-DSA units depend on the message, so each transaction would differ by a few bytes and the `ed_slh` spend by its units. The rehearsal's fees total 3.706689 ada. On those figures, the wallet pays 50 ada and three fees, about 50.98 ada; about 47.27 ada ends at the ML-DSA-44 key, and no step returns it. The sequence takes at least two hours, as T is fixed at least two hours ahead.
- **Before each submission** the flow requires: no submission from 35 minutes before to 30 minutes after an epoch boundary (08:56:32Z); none from 6 minutes before to 1 minute after a slot our producer leads (its schedule supplied when the flow runs); the follower at most 240 slots behind the wall clock, and its tip advancing; the observers agreeing on the tip. After each inclusion it follows the observers for 2 minutes. A wallet output that must never be spent is excluded from every build, and the flow stops if a build names it.
- **Only pinned bytes can be built.** The builder for this sequence refuses any spec whose bytes' SHA-256 is not pinned, any guard whose script hash, kind and network string are not pinned, any magic but 165, and every negative option. T for `sunset` is fixed when the flow runs, at least two hours ahead, and that guard's hash is then pinned.
- **Rehearsal (run).** The same seven steps ran on the local network through the same builder in its lab profile, each built from its pinned spec (`measurements/rehearsal.tsv`). They used fresh keys, the lab network string, invalid-hereafter 100 slots ahead for the Ed25519 `sunset` spend (the lab's horizon), and T 40 minutes ahead, in place of two hours. All seven were accepted. For six, all five nodes held the block after the 2-minute follow. The seventh, the `sunset` lock, was first seen in a Dingo block that lost a slot battle to another Dingo block at the same slot, which also holds the transaction. The follow checks the block, so it stopped as designed; the transaction was found in the winning block on all five chains, recorded by hand, and the sequence resumed. Before the rehearsal, five builds the builder must refuse were refused: a wrong magic for the profile, unpinned guards twice, a lab negative spec, and the public spec bytes under the lab profile (`measurements/public-path-refusals.tsv`). That check found that the two lock specs lacked the expected-verdict field the builder requires; they were fixed and pinned again before the rehearsal.

## Reproduce

```
# aiken v1.1.21+42babe5, Go 1.27.4 and python3. Writes into OUT; stops at the first difference.
./reproduce.sh OUT
```

`reproduce.sh` rebuilds every script in `scripts/` and `uplc/` and compares it byte for byte (run, offline, with stdlib v2.2.0 already fetched):
- the seven validators of `hybrid-guards/` (`aiken build`), against `scripts/unapplied.tsv`;
- each Aiken lab guard, the validator applied to its parameters from `scripts/lab-guards.tsv`, against `scripts/NAME.cbor.hex` and `NAME.hash`;
- the FN-DSA hybrid: `uplc/hybrid_wrappers.py` writes the wrapper, and the 2026-12-28 report's harness encodes it and applies it to that report's verifier (`fndsa512/scripts/verifier.flat.hex`), against `uplc/fn_hybrid/`.

It does not reproduce the measurements: the transaction builder, the evaluation harness for the contexts, the contexts themselves, the lab's logs and the keys are not published. A script's units can be checked by evaluating it on a context of one's own: the units depend on the context's bytes, and for `ed_slh` and `ed_fn` on the message.

## What this does not show

- **The CIPs' hybrid.** quantum-dingo has no hybrid algorithm, no PQ witness entry of its own and no Ed25519 witness, so neither #1346's hybrid algorithm nor #1371's hybrid credential was built. Every guard here is a Plutus script that checks Ed25519 itself. A wallet sees a script address, not a hybrid key.
- **A broken scheme.** The attacker table is derived from the scripts and the cited rules. No scheme was broken, and the replays used our own signatures.
- **Mainnet.** None of these ran on mainnet. (a), (b) and (d) need native PQ witnesses, which mainnet does not take. The mainnet sizes for (c) are estimates; mainnet's cost model was not run.
- **The ML-DSA-44 in-script hybrid.** `uplc/hybrid_wrappers.py` also writes an Ed25519 + ML-DSA-44 wrapper around the 2026-12-25 split vault's spend core. It was built (7,692 B as CBOR), not evaluated, and is not in `uplc/`.
- **`ed_fn` from a reference script.** Each `ed_fn` spend carried the script. A spend reading it from a reference input was not run.
- **Units across signatures.** `ed_slh` ran four spends and `ed_fn` three, each with its own message. They do not bound the units of every message.
- **The Ed25519 message.** The native-signer guards sign a projection of the V3 TxInfo, the same fields as the classical script of the [2026-12-28 account report](../2026-12-28-pq-account-migration/README.md) signs. It leaves out the fields listed above; the PQ witness covers them. The in-script guards' messages are narrower, and `ed_fn`'s is improve.blue's example message.
- **The reference node.** The Haskell node and ledger were not run. The implementations compared are Dingo and Scarab; plutigo underlies Dingo's evaluation and two of the three offline paths.
- **Block application of refused shapes.** Every negative was refused at submission. No producer forged a block holding one, so block validation of such a transaction was not exercised.
- **The public network.** The public sequence is prepared and rehearsed, not run.
- **Not reviewed or audited.** Nothing here is reviewed or audited, and everything ran with test funds.

## Files and provenance

- `hybrid-guards/`: the Aiken project (ours): `validators/native_signer.ak` (`both`, `either`, `two_of_three`, `sunset`, `deferred`), `validators/in_script.ak` (`ed_slh`, `keyhash_slh`), `lib/hybrid_intent.ak`, and `lib/hybrid_vault_intent.ak`, which is IOG's `lib/vault_intent.ak` with its domain changed. `lib/slhdsa/fips.ak` is IOG's, unchanged; both IOG files are from cardano-pq-explorations 87cfed6d, Apache-2.0 (`LICENSE-iog-hash-sigs-plutus`).
- `uplc/hybrid_wrappers.py` (ours) and `uplc/fn_hybrid/`: the wrapper as text and flat, and the program applied to the FN-DSA-512 verifier, as flat, CBOR and hash.
- `scripts/`: the applied lab guards (`NAME.cbor.hex`, `NAME.hash`), `lab-guards.tsv` (validator, size, hash, network string, T and the parameters as CBOR, keys' public parts only), `unapplied.tsv`, and `lab-native-scripts.tsv` (the three native scripts and their leaves).
- `measurements/lab-transactions.tsv`: every valid lab transaction: guard, txid, size, fee and minimum fee, witness bytes by algorithm, script and redeemer bytes, used and declared units, the node it was sent to, how many nodes held it, and its block (slot, number, hash, issuer prefix, implementation and tag).
- `measurements/lab-negatives.tsv`: every transaction no node accepted, with each node's verdict and reason, and a note where it is not what its name says.
- `measurements/offline-evaluations.tsv`: the 112 contexts on the three paths, with the lab builder's units.
- `measurements/lab-final-tips.tsv`: the five nodes' tips after the lab cases and after the rehearsal.
- `scripts/public-guards.tsv`: the two public guards prepared in advance (validator, size, hash, network string, parameters, script); the `sunset` guard is applied when the flow runs.
- `measurements/rehearsal.tsv`: the rehearsal of the public sequence on the local network: each step's pinned spec hash, txid, size, fee, units, block and follow.
- `measurements/public-path-refusals.tsv`: the five builds the public builder refused.
- `reproduce.sh`: the script rebuild above.
