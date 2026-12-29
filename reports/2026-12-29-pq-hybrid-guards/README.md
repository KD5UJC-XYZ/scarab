# Hybrid guards on quantum-dingo: an Ed25519 signature and a post-quantum signature on one spend

**Status: draft.** The local network runs are complete. Three of the guards, `both` with ML-DSA-44, `ed_slh` and `sunset`, were then locked and spent on quantum-dingo, on the night of 2026-12-28 to 29 (UTC); the other constructions ran on the local network only. This is an unaudited prototype, run with test funds.

A hybrid guard holds funds that move only with a classical signature and a post-quantum (PQ) signature. #1371 (lines 644-667) describes a hybrid signature that is accepted only if both its EdDSA and its PQ signature over the same message are valid. #1346 makes such a hybrid a single algorithm with its own identifier (line 131). Neither exists on quantum-dingo (magic 165, Dijkstra era, protocol 12), which accepts only native PQ witnesses (ML-DSA-44/65/87, SLH-DSA-SHA2-128s and FN-DSA-512) and refuses every Ed25519 witness. Plutus V3 still has `verifyEd25519Signature`. This report asks which hybrids can be built there today, what each signature then covers, what a break of one scheme gives an attacker, and what each costs. OR, two-of-three and time-locked forms are covered too.

| Construction | How each key is checked | Possible on quantum-dingo | Spend on the local network (selected measured shapes) | On quantum-dingo |
|---|---|---|---|---|
| (a) `both`: Ed25519 AND a native PQ signer | Ed25519 in the script; the PQ key as a required signer, witnessed natively | yes, for all five PQ algorithms | 4,740 B, 0.378974 ada (ML-DSA-44); 2,571 B, 0.283538 ada (FN-DSA-512); 58,420 / 128,744,677 | locked and spent (ML-DSA-44) |
| (b) a native script naming an Ed25519 and a PQ key hash | both natively | the script can be built, but its Ed25519 leaf is never satisfied | `any` and `atLeast 2` spend on PQ keys alone; `all` cannot be spent | local network only |
| (c) `ed_slh`: Ed25519 AND SLH-DSA, both in the script | both in the script, over one message | yes | 14,864 B, 1.610910 ada; 8.41M / 3.73B (50.96% / 37.35%) | locked and spent |
| (c) `ed_fn`: Ed25519 AND FN-DSA-512, both in the script | both in the script, over one message | yes | 18,967 B, 2.417973 ada; 12.88M / 8.01B (78.05% / 80.09%), the script in the transaction | local network only |
| (d) `either`: Ed25519 OR a native PQ signer | as (a) | yes | 4,705 B (Ed25519), 8,422 B (PQ, two witnesses) | local network only |
| (d) `two_of_three`: any two of Ed25519, ML-DSA-44, SLH-DSA | as (a) | yes | 8,570 B (Ed25519 and ML-DSA-44) to 16,435 B (both PQ keys) | local network only |
| (d) `sunset`: Ed25519 alone strictly before T, the PQ signer at any time | as (a), with the validity range | yes | 4,833 B (Ed25519, before T); 8,544 B (PQ, two witnesses) | locked, spent with Ed25519 before T and with the PQ signer after T |
| (d) `deferred`: Ed25519 always, the PQ signer as well from T | as (a), with the validity range | yes | 4,833 B (Ed25519 alone, before T); 8,611 B (both) | local network only |

- **Units** are memory / steps, with the percentage of 16.5M / 10B where it matters. They are quantum-dingo's PlutusV3 cost model and prices. A script spend's units are the same on plutigo, on gouroboros's ledger evaluation and on Scarab's evaluator (see [Offline evaluation](#offline-evaluation)).
- **Sizes** are the ledger's measure (`sizeTxF`). Each spend's only input is the guarded output, which pays the fee, and for a script spend an ML-DSA-44 or FN-DSA-512 key gives the collateral. "Two witnesses" means that a separate ML-DSA-44 key gave the collateral; in the other shapes the PQ signer, or for the in-script guards an ML-DSA-44 key, gave the collateral and the transaction's one native witness.
- **The PQ signature in (a) and (d)** is the ledger's, not the script's: the script finds the PQ key's hash among the required signers, and the ledger requires that key's witness over the whole body. The script's units therefore do not depend on the PQ algorithm.

## Can it be built, and why

The pins are those of the earlier reports:
- G = gouroboros 30c41160, as Dingo 14accd2 pins it;
- S = Scarab e519af4bb, with paths under `ledger/src/main/scala/xyz/kd5ujc/scarab/ledger/`;
- the CIP texts: #1346 at d80dde2f, #1371 at 1c927c36.

Each claim is marked **read** (from the source at the pin) or **run** (on the local network below).

- **No Ed25519 witness.** With PQ active, every vkey witness must be a PQ key object with a PQ signature over the transaction id, the Blake2b-256 of the body's bytes. Anything else is refused as "not a post-quantum object", and Byron and bootstrap witnesses are refused too (G `ledger/common/pq.go:71-103`, called at `ledger/common/verify.go:325-341`; the hash at `verify.go:76-81`. S `Verdicts.scala:82-87`, asked for each witness at `era/rules/Utxow.scala:95-103` and refused as `InvalidWitnessesUTXOW` at `era/rules/Utxow.scala:71-90`). **read**; **run**: every Ed25519 vkey witness sent was refused by all five nodes.
- **A required signer needs a witness** (G `ledger/common/rules.go:1068-1074`; S `era/rules/Utxow.scala:116-119`, `MissingVKeyWitnessesUTXOW`) and is V3's `extra_signatories` (G `ledger/common/script/context.go:657`; S `era/dijkstra/DijkstraTxInfo.scala:543-544`). **read** So a PQ key hash in the required signers forces a native PQ witness of that key over the body, and a script can see that hash. An Ed25519 key hash there forces a witness that the ledger then refuses: such a transaction cannot be valid (run: `n-kh-ed-required-nowit`, `n-kh-ed-required-edwit`).
- **(b) Native scripts.** A native script can name both kinds of key hash: `sig` holds when its key hash is among the transaction's vkey witnesses' key hashes (G `ledger/common/script.go:1828-1841`; S `era/dijkstra/DijkstraNativeScript.scala:170`). **read** No Ed25519 witness can be present on quantum-dingo, so the hashes can be mixed in the script, but both kinds of key cannot satisfy their leaves. A native hybrid would need a network that takes both kinds of witness, which neither mainnet nor quantum-dingo is. #1346 states the cost: a key hash written into a native script keeps depending on the Ed25519 key until its owner moves (line 395). **read** Run, with the scripts of `scripts/lab-native-scripts.tsv`:
  - `all [Ed25519, ML-DSA-44]`: refused with the ML-DSA-44 witness alone (native script failed) and with an Ed25519 witness added (not a PQ object). Funds locked there are unspendable.
  - `any [Ed25519, ML-DSA-44]`: spent with the ML-DSA-44 witness alone. It is a PQ-only lock.
  - `atLeast 2 [Ed25519, ML-DSA-44, FN-DSA-512]`: spent with the two PQ witnesses; refused with ML-DSA-44 alone and with ML-DSA-44 plus an Ed25519 witness.
- **(c) In-script PQ verification** needs no native witness of the guard's PQ key, only a collateral key's witness. **run**
  - The SLH-DSA verifier is IOG's (`lib/slhdsa/fips.ak`, cardano-pq-explorations 87cfed6d, Apache-2.0, unchanged): SLH-DSA-SHA2-128s in its pure mode, called with an empty context (`hybrid-guards/validators/in_script.ak:44, 69`; the prefix at `lib/slhdsa/fips.ak:55-68`). **read**
  - The FN-DSA-512 verifier is the 2026-12-28 report's, hash `4939f551…`, unchanged, with that report's limits: it refuses a signature that needs more than 15 HashToPoint blocks, where go-fn-dsa reads on, which affects liveness only; and its checks are go-fn-dsa v0.3.0's, not those of a published FIPS 206, which that report did not find.
- **(d) Time.** The script sees the validity range in POSIX time. In Plutus V3, invalid-hereafter slot s becomes an exclusive upper bound at the POSIX time of s (G `ledger/common/script/context.go:586, 906-937`; S `era/conway/ConwayTxInfo.scala:435-453`, through `era/dijkstra/DijkstraTxInfo.scala:509-512`). **read** The guards' classical-only path needs a finite upper bound u with u ≤ T if exclusive, u < T if inclusive (`hybrid-guards/validators/native_signer.ak:28-42`). With invalid-hereafter T, a transaction can be included through slot T − 1, strictly before T; a transaction with no upper bound, or one past T, cannot use that path even if it is sent before T. A transaction with invalid-hereafter T is accepted on that path and one with T + 1 is not (**run**, both slots, both implementations).

**What the CIPs propose instead.** #1346's hybrid is one witness of one algorithm, in a PQ witness entry of its own (lines 131, 283), and a script credential does not show which algorithms it checks (line 222). #1371's Table 7 (lines 1219-1235) is a credential that commits to both keys and requires only the EdDSA signature until a governance-set activation epoch; `deferred` mirrors that with a slot T fixed in the script. None of it exists on quantum-dingo; every guard here is a script, so its address is a script address and its rules are only what the script checks.

## What each signature covers

| Guard | Ed25519 signs | The PQ key signs | Not signed by the Ed25519 key |
|---|---|---|---|
| `both`, `either`, `two_of_three`, `sunset`, `deferred` | sha2_256 of `serialiseData` of: the domain `"hybrid-guard/ed25519/v1"`, the network string, and V3 TxInfo's inputs, reference inputs, outputs, fee, mint, certificates, withdrawals, validity range, required signers, votes, proposals, current treasury amount and treasury donation (`hybrid-guards/lib/hybrid_intent.ak:20-40`) | the transaction id (native witness): every body field, among them the script data hash, which commits to the redeemers, so to the Ed25519 signature | which input is being spent, redeemers, the datum map, the transaction id, collateral inputs, collateral return, total collateral, the auxiliary data hash, the body's network id |
| `ed_slh` | sha2_256 of `serialiseData` of IOG's `SpendIntent` with the domain `"hybrid-vault/ed25519+slh-dsa-sha2-128s/v1"`: network string, the vault's script hash, the spent output's reference, all input references, outputs, fee, validity range (`hybrid-guards/lib/hybrid_vault_intent.ak`) | the same 32 bytes, in the script | the fields of the row above but the spent output, and the fields the script requires to be empty (below) |
| `ed_fn` | blake2b_256 of `serialiseData([ownRef, outputs])`, improve.blue's example wrapper message (`uplc/hybrid_wrappers.py:46-71`) | the same 32 bytes, in the script | everything but the spent output's reference and the outputs: other inputs, fee, validity range, and any network |

- **The network string** is a parameter of the Aiken guards: `quantum-dingo/hybrid-guards-v1:magic=42` on the local network, `…:magic=165` for the public guards. A signature for one network is over a different message on the other. `ed_fn` has none: its message binds the output it spends, not a network.
- **`ed_slh` limits the transaction:** exactly one script input, which is the one being spent; no reference inputs, mint, certificates, withdrawals, votes, proposals, treasury fields or required signers (IOG's `supported`, unchanged, `hybrid-guards/lib/hybrid_vault_intent.ak:46-58`). The collateral key's witness signs the body.
- **`ed_fn`'s keys** are in the spent output's datum, not in the script, and the script hash is the same for every pair. The wrapper requires a spending datum to be present, reads its first two fields as the Ed25519 key and the FN-DSA key, and checks neither the constructor's tag nor the number of fields (`uplc/hybrid_wrappers.py:15-18, 51-71`). In the lab the datum was inline, `Constr 0 [B ed25519_key, B fndsa_key]`; the ledger also supplies a datum given by hash with the datum in the witness set (S `era/EraUTxO.scala:743-747`, read).

**Separation and replay (run, all five nodes refused each).** These refusals establish the cases named, no more.
- Another transaction's Ed25519 signature (`n-a-replay-ed`), and both signatures of another `ed_slh` or `ed_fn` spend (`n-ed-slh-replay`, `n-ed-fn-replay`), were refused: each message includes the spent input, which differs.
- The two halves of an in-script redeemer swapped (`n-ed-slh-swap`, `n-ed-fn-swap`): refused, the Ed25519 builtin failing on the PQ signature's length.
- One half missing, one bit flipped in either half, or either half by another key: refused (six cases per in-script guard; for `both`'s Ed25519 half, three).
- In `both`, the PQ key hash absent from the required signers, another ML-DSA-44 key or an ML-DSA-65 key in its place, or its witness left out: refused (the last in phase 1, as a missing witness). A PQ key object with its algorithm byte changed was refused at decode.

**Two guarded inputs in one transaction.** The native-signer guards do not look at which output they are spending (`_own`, `hybrid-guards/validators/native_signer.ak:49, 65, 87, 112, 134`), and their projection includes the whole input list. One Ed25519 signature therefore authorizes every input of the transaction held by a native-signer guard with the same Ed25519 key and network string, and each input stays under its own guard's PQ predicate. A signature made before an input was added does not fit, as the projection changes. **run**, off the network on plutigo, gouroboros's ledger path and Scarab's evaluator, with identical verdicts and units (`measurements/two-input-evaluations.tsv`). The context was constructed from two lab contexts, a `both-44` input and a `both-65` input under the same Ed25519 key:
- signed over the two-input projection, with both PQ keys among the required signers: both inputs' scripts pass (61,718 / 147,927,346 and 58,588 / 147,024,293);
- with the one-input transaction's signature, made before the second input was added: both fail;
- signed over the two-input projection, with only the ML-DSA-44 key among the required signers: the `both-44` input passes and the `both-65` input fails.

`ed_slh` requires exactly one script input (`hybrid-guards/lib/hybrid_vault_intent.ak:46-58`), and `ed_fn`'s message includes the spent output's reference, so two `ed_fn` inputs have two messages (read, not run).

**The guarantee, per guard.** Assumptions: Ed25519 and each PQ scheme are unforgeable unless broken; SHA-256, Blake2b-256 and the Blake2b-224 key hashes are collision resistant, so a required signer or a native `sig` leaf binds the key it names; distinct messages have distinct `serialiseData` encodings; and the nodes verify native witnesses and evaluate scripts as the cited code does. "Breaks" means can forge signatures for a key whose secret it does not hold. Approval means a guard key signed the value its branch checks: the body for a native signer, or the projection, intent or message for an in-script signer. The table states whether such an attacker can authorize a spend that an intact key the branch needs never approved. The attacker starts with no signature an intact key made for that spend; re-using the signatures of a pending spend is below the table.

| Guard | An attacker who breaks only Ed25519 | An attacker who breaks only the PQ scheme |
|---|---|---|
| `both` | cannot: every spend needs the PQ key's witness over its body | cannot: every spend needs an Ed25519 signature over its projection, and the attacker cannot make one for a new projection |
| `either` | can authorize any spend | can authorize any spend |
| `two_of_three` (Ed25519, ML-DSA-44, SLH-DSA) | cannot: it needs a witness of one of the two PQ keys as well | cannot: a break of ML-DSA-44 or of SLH-DSA gives one of the three keys, and the attacker cannot make a second's signature for a new spend. Two breaks can: Ed25519 and one PQ scheme, or both PQ schemes |
| `sunset` | can authorize any spend whose validity ends at or before T, so strictly before T; from T on, cannot | can authorize any spend, at any time |
| `deferred` | strictly before T, can authorize any spend whose validity ends at or before T; from T on, cannot, as it needs the PQ key's witness too | cannot: every spend needs an Ed25519 signature over its projection |
| `ed_slh` | cannot: it needs an SLH-DSA signature over the intent | cannot: it needs an Ed25519 signature over the intent |
| `ed_fn` | cannot: it needs an FN-DSA signature over the message | cannot: it needs an Ed25519 signature over the message |
| native `any [Ed25519, PQ]` on quantum-dingo | cannot: the Ed25519 leaf is never satisfied | can authorize any spend |

- **A pending spend's signatures.** Whoever sees a pending spend can put its signatures in another transaction, but only one with the same projection, intent or message, so with the outputs an intact key signed; and only one of the two transactions can spend the guarded input. What else it can change:
  - native-signer guards: only fields outside the projection, such as collateral, collateral return or auxiliary data. Where the guard's path needs a PQ signer (`both`; `two_of_three` with a PQ key; `deferred` from T), a changed body needs a fresh witness from every required native signer, so only an attacker who can sign for each of them can make one. On the two-PQ branch of `two_of_three`, that is both PQ keys. On the Ed25519-only paths (`either`, `sunset` before T, `deferred` before T), no break is needed if the new body's other witnesses can be given, as below;
  - `ed_slh`: only fields outside the intent, such as collateral or auxiliary data;
  - `ed_fn`: other inputs, fee and validity too. Anyone can submit a pending `ed_fn` spend's two signatures with fee inputs and collateral of their own, breaking nothing.
- **Collateral and other key witnesses.** Every collateral input and every key input needs its owner's witness over the body, and every Plutus spend has collateral. In these runs each spend's only input was the guarded output, which paid the fee, and one key gave the collateral and its witness. Collateral is outside every guard's Ed25519 message, so a transaction re-using a pending spend's signatures can carry collateral of its own. These witnesses bind a body, not the guard: the guarantees in the table hold whichever key gives them.
- **The table is derived** from the scripts and the cited rules. The lab exercised each refusal it relies on, with keys of our own; it did not exercise a broken scheme.

## Cost

Measured on the local network, with quantum-dingo's protocol parameters (`measurements/lab-transactions.tsv`). Witness bytes count each witness's key object and signature object without CBOR framing: ML-DSA-44 3,740, ML-DSA-65 5,269, ML-DSA-87 7,227, SLH-DSA 7,896, FN-DSA-512 1,571.

| Spend | Native witnesses | Script | Redeemer | Memory / steps | Size | Fee (lovelace) |
|---|---|---:|---:|---|---:|---:|
| `both`, the ML-DSA-44 signer gives the collateral | ML-DSA-44 | 650 B | 66 B | 58,420 / 128,744,677 | 4,740 B | 378,974 |
| `both`, the FN-DSA-512 signer gives the collateral | FN-DSA-512 | 650 B | 66 B | 58,420 / 128,744,677 | 2,571 B | 283,538 |
| `both`, ML-DSA-44 collateral + ML-DSA-44 signer | 2 × ML-DSA-44 | 650 B | 66 B | 58,420 / 128,744,677 | 8,487 B | 543,842 |
| `both`, ML-DSA-44 collateral + ML-DSA-65 / ML-DSA-87 / SLH-DSA / FN-DSA-512 signer | 2 | 650 B | 66 B | 58,420 / 128,744,677 | 10,016 / 11,974 / 12,642 / 6,318 B | 611,118 / 697,270 / 726,662 / 448,406 |
| `either`, Ed25519 | ML-DSA-44 (collateral) | 650 B | 66 B | 56,838 / 126,499,433 | 4,705 B | 377,174 |
| `either`, PQ signer | 2 × ML-DSA-44 | 650 B | 1 B | 19,398 / 5,616,595 | 8,422 B | 529,520 |
| `two_of_three`, Ed25519 + ML-DSA-44 | 2 × ML-DSA-44 | 731 B | 66 B | 71,101 / 132,413,980 | 8,570 B | 548,521 |
| `two_of_three`, Ed25519 + SLH-DSA | ML-DSA-44, SLH-DSA | 731 B | 66 B | 71,101 / 132,413,980 | 12,725 B | 731,341 |
| `two_of_three`, ML-DSA-44 + SLH-DSA | 2 × ML-DSA-44, SLH-DSA | 731 B | 1 B | 32,243 / 9,358,196 | 16,435 B | 883,133 |
| `sunset`, Ed25519 before T | ML-DSA-44 (collateral) | 772 B | 66 B | 71,642 / 132,846,695 | 4,833 B | 384,157 |
| `sunset`, PQ signer | 2 × ML-DSA-44 | 772 B | 1 B | 20,330 / 5,781,339 | 8,544 B | 534,956 |
| `deferred`, Ed25519 before T | ML-DSA-44 (collateral) | 772 B | 66 B | 66,826 / 131,080,734 | 4,833 B | 383,740 |
| `deferred`, Ed25519 + PQ signer | 2 × ML-DSA-44 | 772 B | 66 B | 67,663 / 131,914,829 | 8,611 B | 550,084 |
| `ed_slh` | ML-DSA-44 (collateral) | 2,699 B | 8,174 B | 8,407,774 / 3,734,758,443 (50.96% / 37.35%) | 14,864 B | 1,610,910 |
| `ed_fn`, script in the transaction | ML-DSA-44 (collateral) | 14,212 B | 760 B | 12,878,982 / 8,009,258,406 (78.05% / 80.09%) | 18,967 B | 2,417,973 |
| native `any`, ML-DSA-44 | ML-DSA-44 | 67 B | | | 3,959 B | 329,577 |
| native `atLeast 2`, ML-DSA-44 + FN-DSA-512 | ML-DSA-44, FN-DSA-512 | 100 B | | | 5,570 B | 400,461 |

- **Units vary per spend for in-script PQ.** The verifiers' work depends on the message and the signature, so the same guard costs different units per spend. Across the four main lab `ed_slh` spends: 8,371,745 to 8,621,536 memory and 3,704,398,053 to 3,834,024,034 steps; the public one used 8,292,195 / 3,669,792,998 ([On quantum-dingo](#on-quantum-dingo)). Across the three `ed_fn` spends: 12,878,748 to 13,541,578 and 8,009,258,406 to 8,364,991,718 (82.07% / 83.65% at the top). The builder declared a margin above the measured units (both are in the TSV); the exact-unit probes declared the measured units.
- **The Ed25519 path** (building the message, hashing it and the builtin) costs 37,440 to 51,312 more memory and 120.9M to 127.1M more steps than the same guard's PQ path (`either`, `two_of_three`, `sunset` above).
- **Fees.** The ledger's minimum is 44 × size + 155,381 + ⌈0.0577 × memory + 0.0000721 × steps⌉ at the declared units, rounded up once (S `era/EraTx.scala:139-143`; cardano-ledger 6176e413 `libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:198-203`; read). The `ed_slh` spend's is 654,016 + 155,381 + ⌈513,368.32 + 286,143.29⌉ = 1,608,909 lovelace, and it paid 1,610,910, 2,001 more. The builder rounds the two unit charges up apart, so its minimum is one lovelace higher on 14 rows; the TSV gives both.

**Against single-scheme guards.** The single-scheme rows are public spends on quantum-dingo from the earlier reports; the hybrid rows are local-network spends from the table above. The public hybrid spends are in [On quantum-dingo](#on-quantum-dingo).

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

- `both` costs about what the Ed25519 guard alone costs. Its PQ half is a native witness, which is the transaction's only one when the PQ signer also gives the collateral.
- `ed_slh` costs about what IOG's SLH-DSA guard alone costs. Its spread across its six spends (four in the main lab series, one in the local rehearsal, one on quantum-dingo), 329,341 memory and 164.2M steps, is larger than the Ed25519 path's cost, so these spends do not separate the two.
- `ed_fn` carried its 14,212-byte script in each spend. The FN-DSA vault read its script from a reference input (4,750 B). With a reference script, the `ed_fn` spend was not run.

**Against mainnet's 16,384 bytes (estimated, not run).** Mainnet takes no PQ witness at all, so (a), (b) and (d) cannot be built there in this form. For (c), the lab collateral key's ML-DSA-44 witness takes 3,747 bytes as encoded (a 1,319-byte key field and a 2,427-byte signature field, as in the 2026-12-28 report), and an Ed25519 witness 101. With every other field unchanged, the `ed_slh` spend would be 14,864 − 3,646 = 11,218 B and the `ed_fn` spend, its script still in the transaction, 18,967 − 3,646 = 15,321 B, both under 16,384. Their units are within 16.5M / 10B, the same per-transaction limits as mainnet's, but mainnet's PlutusV3 cost model was not run. Size alone establishes no mainnet result. #1346 notes the same limit for native witnesses: two SLH-DSA signatures leave about 672 bytes under 16,384 (line 160).

## Local network

Five nodes on magic 42: three Dingo 14accd2 (a relay and two forging pools) and two Scarab e519af4bb (a forging pool and a follower). The genesis had quantum-dingo's per-transaction limits of 16.5M / 10B, prices 0.0577 / 0.0000721 and 350 PlutusV3 cost parameters (equal to those used offline), with k = 5, an active-slot coefficient of 0.1, 600-slot epochs and 1-second slots (read from the genesis files). The relay reported minFeeA 44, minFeeB 155,381, coinsPerUTxOByte 4,310, maxTxSize 65,536 and protocol 12 (read through its local socket). The local network's transactions, logs and keys are not published; the rows below are its records. The TSVs keep apart what a node replied to a submission and which chains later held the transaction.

- **Valid transactions.** 63, each on all five nodes' chains (`measurements/lab-transactions.tsv`, read from each node): 2 payments, 21 locks and 40 spends.
  - Submission: 61 were sent to one node, 31 to a Dingo pool and 30 to the Scarab pool. The node accepted each, except that for `c-ed-slh-scarab` the reply was not recorded: the run was interrupted after the submission, and its block, slot 3026, is on all five chains. Both `c-ed-slh-scarab` and `c-ed-slh-dingo` paid 0.89 ada more than their minimum, by an earlier rule of the builder; `c-ed-slh-dingo-2` is the same spend at its minimum plus the margin.
  - The two horizon cases below, sent as negatives, were sent to all five: the three Dingo nodes accepted them, and both Scarab nodes refused them as `AllInputsAreSpent`, the transaction having reached their mempools from the network first. All five chains then held both.
- **Every construction through both implementations.** Each of `both`, `either`, `two_of_three`, `sunset`, `deferred`, `ed_slh` and `ed_fn` had at least one spend sent to a Dingo node and one sent to the Scarab pool, each accepted at submission.
- **Blocks.** The 63 transactions are in 63 blocks: Dingo forged 37 and Scarab 26 (CIP-0203 tags 69 and 73, in the TSV). Each Plutus guard was spent in blocks of both implementations; the three native-script spends are all in Scarab's blocks. Of the 490 blocks up to slot 5064 on the relay's chain, Scarab forged 148; of the 779 up to slot 7939, after the rehearsal below, 248 (read from the relay; the block list is not published).
- **Final tips.** All five were at the same tip after the lab cases, slot 5064, `754cf3d3…`, and again after the rehearsal, slot 7947, `3bd66786…` (`measurements/lab-final-tips.tsv`).
- **Exact units.** For seven guards (`both` ML-DSA-44, `either`, `two_of_three`, `sunset`, `deferred`, `ed_slh`, `ed_fn`), the same spend was built three times and sent in this order: one memory unit short of its measured units, one step short, then exactly at them. Each short one was sent to all five nodes, and all five refused it (Dingo: "out of budget"; Scarab: `OutOfBudget`). Each exact one was sent to one node, which accepted it, and all five chains then held it.

**Negative cases.** 65 cases were sent to all five nodes, and all five refused each one at submission (`measurements/lab-negatives.tsv`, with each node's reason). On every case, the two implementations refused for the same kind of reason:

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
- **Also in the TSV, not counted above.** Nine more transactions no node accepted: seven first attempts at the T boundary whose invalid-hereafter slot was past the forecast horizon when sent (refused for that by every node they were sent to; three were sent to one node only), and two native-script negatives whose input an earlier step had spent (all five: inputs already spent), sent again on a new output.

**The forecast horizon.** A script's context gives the validity range in POSIX time, which needs the slot-to-time conversion to reach the range's end. Both implementations refuse a transaction with redeemers whose invalid-hereafter slot lies past the end of the epoch that holds tip + 3k/f: 150 slots on the local network, 25,920 on quantum-dingo (k = 432, f = 0.05). Dingo refuses it as `OutsideForecast` (G `ledger/common/rules.go:89-103`), and Scarab when it translates the context (S `era/AlonzoTxInfo.scala:125-135`, `Horizon.scala:5-13`). **read** **Run:** 50 slots past the epoch end, refused by all five at submission; 400 slots ahead, within it, accepted by the three Dingo nodes (the Scarab nodes held it already, above) and held by all five chains. So a "before T" spend can name T only within that horizon of the tip.

**Time-lock boundaries** (T = slot 2024; **run**; refusals by all five at submission, accepted spends held by all five chains):
- before T: `sunset` and `deferred` accepted the Ed25519 path with invalid-hereafter T, sent once to a Dingo pool and once to the Scarab pool, and refused it with T + 1 and with no upper bound; `sunset` accepted the PQ signer alone; `deferred` accepted Ed25519 with the PQ signer, and refused the PQ signer alone;
- after T: `sunset` accepted the PQ signer alone and refused the Ed25519 path; `deferred` accepted Ed25519 with the PQ signer, and refused Ed25519 alone and the PQ signer alone. Invalid-hereafter T was refused as expired.

## Offline evaluation

Every script context the lab builder recorded, 112 in all (the case with a changed algorithm byte, which no node decoded, has none), was evaluated off the network on three paths: plutigo's CEK machine (v0.13.5, as Dingo 14accd2 pins it), gouroboros's ledger evaluation of the same script and context, and Scarab's evaluator (e519af4bb). All three gave the same verdict and the same units on every context, and for each failing context the same units at the point of failure (`measurements/offline-evaluations.tsv`). The units the builder had measured for each lab spend, through Dingo's evaluation path, equal them. The first two paths run plutigo, so the comparison is between two evaluator implementations. The cost model is quantum-dingo's 350 PlutusV3 parameters (the 2026-12-28 report's `plutusv3-costs.json`).
- 72 contexts succeed and 40 fail. The 72 are the 30 script spends the network accepted outside the exact-unit probes; the 32 contexts of the 8 probe sets (each set's build and its three declarations: offline evaluation does not cap the units, so the one-short declarations succeed too; one set is a first attempt refused for the horizon); and 10 contexts of transactions refused in phase 1: an omitted PQ witness or an added Ed25519 one, the two `keyhash_slh` cases, two expired spends, and four past the forecast horizon. Every failing context is one of a transaction no node accepted.
- **`keyhash_slh`.** It pairs an Ed25519 required signer with an in-script SLH-DSA check: the shape that would need no in-script Ed25519 check on a network that takes Ed25519 witnesses. On quantum-dingo it cannot be spent. Its script accepted both contexts offline (8,504,629 / 3,723,719,153 and 8,567,837 / 3,754,709,264), and the nodes refused both transactions in phase 1.
- **Two guarded inputs.** The six contexts of [Two guarded inputs in one transaction](#what-each-signature-covers) were constructed, not built from a submitted transaction, and ran on the same three paths.

## On quantum-dingo

Between 23:58Z on 2026-12-28 and 02:13Z on 2026-12-29, seven valid transactions locked and spent three guards on quantum-dingo: `both` with ML-DSA-44, `ed_slh` and `sunset` (`transactions/`, `measurements/public-transactions.tsv`). The guards are those of `scripts/public-guards.tsv`: new keys, the network string `quantum-dingo/hybrid-guards-v1:magic=165`, and for `sunset` T = 2026-12-29T02:10:00Z (slot 926,008), applied to the script and pinned at 23:57Z. One ML-DSA-44 key, paid by the test wallet, is the PQ signer of `both` and `sunset`, gives each spend's collateral and its one native witness, and ultimately receives the remaining value: step 6 pays back to `sunset`. Each spend pays its fee from the guarded output, and no collateral was taken. Each transaction was submitted once, through a Dingo follower's node-to-client socket, and was accepted.

| Step | Transaction | Size | Fee (lovelace) | Declared memory / steps | Used memory / steps | Slot | Block | Issuer (tag) |
|---|---|---:|---:|---|---|---:|---:|---|
| 1. the wallet pays 20 ada to the ML-DSA-44 key | `4d7c746d1a63b86eb697f533eb7c2faee9393f6251fdc7d4094c92ffa8b37b5d` | 3,915 B | 327,641 | | | 918153 | 44217 | `614780f0…` (69) |
| 2. the wallet locks 10 ada at `both` and 10 ada at `ed_slh` | `956a5e80e26d2b5c98e45c615387d6645280b9af86631ab2ee0632f17b44e1dd` | 3,960 B | 329,621 | | | 918365 | 44228 | `614780f0…` (69) |
| 3. spend `both`: Ed25519 in the redeemer, the ML-DSA-44 key a required signer | `b2fe3e5f6aad342f4ec05c78563aba000b92b22feb1afbd3ceab11819e04fe96` | 4,741 B | 379,018 | 60,173 / 132,607,018 | 58,420 / 128,744,677 | 918574 | 44242 | `96f50359…` (67) |
| 4. spend `ed_slh`: Ed25519 and SLH-DSA in the redeemer | `2936c5683cbd99f04803c1d6960c4d45d4a2d1bdc9c9b0aa42a8c7b4973fbcb9` | 14,865 B | 1,597,444 | 8,762,839 / 3,888,849,777 | 8,292,195 / 3,669,792,998 (50.26% / 36.70%) | 918792 | 44252 | `96f50359…` (67) |
| 5. the wallet locks 10 ada at `sunset` | `4b35a25369a889cfe1155e0de18328e71d7599c56a9ad8d194db5dea7b5420a4` | 3,921 B | 327,905 | | | 918987 | 44260 | `96f50359…` (67) |
| 6. before T: spend `sunset` with Ed25519 alone, invalid-hereafter slot 920,898, back to `sunset` | `735fcd732f50f961a1152efd9ee7b13f160ac884f07268c9cef1c2970bd789c6` | 4,836 B | 384,289 | 73,792 / 136,832,096 | 71,642 / 132,846,695 | 919171 | 44268 | `614780f0…` (69) |
| 7. after T: spend `sunset` with the ML-DSA-44 key alone, no Ed25519 signature, to that key | `cc410c86310dd9fd6ec28bb1df17e3bf048a42f0d61f948c029adac721d1cdc6` | 4,798 B | 370,132 | 20,940 / 5,954,780 | 20,330 / 5,781,339 | 926204 | 44651 | `96f50359…` (67) |

Full block hashes, submission and block times, and the seconds from submission to the follower's observation of the block (7 to 36) are in the TSV. Block time is systemStart (2026-12-18T08:56:32Z) plus the slot in seconds.

- **Units (run, four paths; `measurements/public-evaluations.tsv`).** After inclusion, each spend's script context was rebuilt from the follower's ledger state and the earlier public transactions, and evaluated on Dingo's path (gouroboros `EvaluatePlutusScripts` over plutigo v0.13.5), on plutigo's CEK machine, on gouroboros's ledger evaluation and on Scarab's evaluator (e519af4bb). All four gave the builder's units on every spend. The node's 350 PlutusV3 parameters equal those used offline (read). The `both` spend and both `sunset` spends used exactly the units of the same lab spends. The `ed_slh` spend used fewer than any of the four main lab spends or the rehearsal's.
- **Fees.** The payment and the locks paid their minimum. The ledger's minimum, from size and declared units as in [Cost](#cost), is 377,018 for the `both` spend, 1,595,443 for `ed_slh` (the builder's 1,595,444), 382,289 for the Ed25519 `sunset` spend and 368,131 for the PQ one (the builder's 368,132). Each spend paid 2,000 above the builder's minimum.
- **The sunset boundary.** The Ed25519 spend was submitted at 00:15:37Z, slot 919,138 at the follower's tip, with invalid-hereafter slot 920,898, 5,110 slots before T, and was included at slot 919,171. The PQ spend was submitted at 02:12:49Z, 169 seconds after T, with no validity bound, and was included at slot 926,204. The PQ path needs no bound at any time, so this spend shows that the PQ key still moves the funds once the Ed25519 path has closed. No Ed25519 spend was sent after T on quantum-dingo: that refusal is the local network's.
- **Before each submission (observed; `measurements/public-guards.tsv`).** The follower was at most 39 slots behind the wall clock at the end of each check, and its tip advanced during it. The network's Scarab pool and a Dingo node were at the same tip, and a Bean node at the same height. No submission was within 35 minutes before or 30 minutes after an epoch boundary, or from 6 minutes before to 1 minute after a slot the network's Scarab pool was scheduled to lead: an operator observation, as the pool's schedule is not published.
- **Follow (observed; `measurements/public-observers.tsv`, keyed by block hash).** Three nodes' logs were followed for two minutes after each inclusion: the network's Scarab pool, a Dingo node and a Bean node. For every block, the Scarab and Dingo nodes logged extending their chains with the block of that hash. The Bean node reported a tip height at or above the block's number: a height, not a read of the block's hash. None of them logged a rollback or refused a block. The Scarab pool admitted each transaction to its mempool once and refused 1 to 11 later copies of each with `AllInputsAreSpent`, as copies of a transaction it already held. At 02:15Z, after the last follow, the Scarab pool and the Dingo node were at the same tip, slot 926,338 (`19a462f6…`), and the Bean node at height 44,657, the Scarab pool's height there (`measurements/public-final-tips.tsv`).
- **Who forged (operator observation).** None of the blocks was forged by the network's Scarab pool, which was scheduled to lead none of these slots. It validated and extended each of them.
- **Value (read from `transactions/`).** The wallet paid 50 ada and the three fees of steps 1, 2 and 5, 0.985167 ada; steps 1, 2 and 5 returned change to it. Of the 50 ada, 47.269117 ada ended at the ML-DSA-44 key: its 20 ada and the three spent outputs less their fees. The seven fees total 3.716050 ada.
- **Only pinned bytes could be built.** The builder for this sequence refuses any spec whose bytes' SHA-256 is not pinned, any guard whose script hash, kind and network string are not pinned, any magic but 165, and every negative option. Before the run, five builds it must refuse were refused (`measurements/public-path-refusals.tsv`): one in its public profile (magic 42), and four in its rehearsal profile (the lab's own guards, unpinned; a lab negative spec; the public `sunset` spec's bytes; the public keys and guards). That check also found that the two lock specs lacked the expected-verdict field the builder requires; they were fixed and pinned again.
- **Rehearsal (run).** The same seven steps ran first on the local network through the same builder in its rehearsal profile, each from its pinned spec (`measurements/rehearsal.tsv`), with fresh keys, the lab network string, invalid-hereafter 100 slots ahead for the Ed25519 `sunset` spend (the lab's horizon), and T 40 minutes ahead. All seven were accepted. For six, all five nodes held the block after the 2-minute follow. The seventh, the `sunset` lock, was first seen in a Dingo block that lost a slot battle to another Dingo block at the same slot, which also held the transaction. The follow checks the block, so it stopped as designed; the transaction was found in the winning block on all five chains, recorded by hand, and the sequence resumed. The rehearsal's `ed_slh` spend paid 10,853 above its minimum: the builder never lowers a fee after its second round, and that spend's declared units were lowered after its fee was set (read from the builder).

## Reproduce

```
# aiken v1.1.21+42babe5, Go 1.27.4 and python3. OUT must be new or empty; stops at the first difference.
./reproduce.sh OUT
```

`reproduce.sh` checks the rebuilt unapplied validators against their published sizes and script hashes, and compares the rebuilt applied and native scripts and the FN-DSA hybrid against their published bytes (run, offline, with stdlib v2.2.0 already fetched):
- the seven validators of `hybrid-guards/` (`aiken build`), against `scripts/unapplied.tsv`;
- each Aiken guard, the validator applied to its parameters: the lab guards from `scripts/lab-guards.tsv`, against `scripts/NAME.cbor.hex`, the table's hash and `NAME.hash`; the public guards from `scripts/public-guards.tsv`, against its script and hash;
- the three native scripts, encoded from their form and leaf key hashes in `scripts/lab-native-scripts.tsv`, against its script and hash;
- the FN-DSA hybrid: `uplc/hybrid_wrappers.py` writes the wrapper, and the 2026-12-28 report's harness encodes it and applies it to that report's verifier (`fndsa512/scripts/verifier.flat.hex`); the flat programs are compared with `uplc/fn_hybrid/`, and the CBOR made from the rebuilt program with `uplc/fn_hybrid/program.cbor.hex`, `scripts/ed-fn.cbor.hex` and both hash files.

It does not reproduce the measurements: the transaction builder, the evaluation harness for the contexts, the contexts themselves, the lab's logs and the keys are not published. A script's units can be checked by evaluating it on a context of one's own: the units depend on the context's bytes, and for `ed_slh` and `ed_fn` on the message. The public transactions are in `transactions/`, so their sizes, fees, declarations and witnesses can be read from them.

## What this does not show

- **The CIPs' hybrid.** quantum-dingo has no hybrid algorithm, no PQ witness entry of its own and no Ed25519 witness, so neither #1346's hybrid algorithm nor #1371's hybrid credential was built. The guards here are scripts: (a) and (d) check an Ed25519 signature in Plutus beside a native PQ witness, (c) checks both signatures in Plutus, (b) is a native script, and `keyhash_slh` checks an Ed25519 required signer's hash. A wallet sees a script address, not a hybrid key.
- **A broken scheme.** The attacker table is derived from the scripts and the cited rules. No scheme was broken, and the replays used our own signatures.
- **Two guarded inputs on a network.** The two-input result ran off the network, on constructed contexts of `both`; `ed_slh`'s and `ed_fn`'s two-input behaviour is read, not run.
- **Mainnet.** None of these ran on mainnet. (a), (b) and (d) need native PQ witnesses, which mainnet does not take. The mainnet sizes for (c) are estimates; mainnet's cost model was not run.
- **Most constructions in public.** Only `both` with ML-DSA-44, `ed_slh` and `sunset` ran on quantum-dingo, and only valid transactions were sent there. `both` with the other PQ algorithms, the native scripts, `ed_fn`, `either`, `two_of_three`, `deferred`, `keyhash_slh`, every negative case and every exact-unit probe ran on the local network only.
- **The ML-DSA-44 in-script hybrid.** `uplc/hybrid_wrappers.py` also writes an Ed25519 + ML-DSA-44 wrapper around the 2026-12-25 split vault's spend core. It was built (7,692 B as CBOR), not evaluated, and is not in `uplc/`.
- **`ed_fn` from a reference script.** Each `ed_fn` spend carried the script. A spend reading it from a reference input was not run.
- **Units across signatures.** `ed_slh` ran six spends in all (four in the main lab series, one in the local rehearsal and one on quantum-dingo) and `ed_fn` three, each with its own message. They do not bound the units of every message. The FN-DSA verifier's 15-block cap and its go-fn-dsa v0.3.0 basis carry over from the 2026-12-28 report, which records cases over the budget.
- **The Ed25519 message.** The native-signer guards sign a projection of the V3 TxInfo, the same fields as the classical script of the [2026-12-28 account report](../2026-12-28-pq-account-migration/README.md) signs. It leaves out the fields listed above; the PQ witness covers them. The in-script guards' messages are narrower, and `ed_fn`'s is improve.blue's example message.
- **The reference node.** The Haskell node and ledger were not run. The implementations compared are Dingo and Scarab; plutigo underlies Dingo's evaluation and two of the three offline paths.
- **Block application of refused shapes.** Every negative was refused at submission. No producer forged a block holding one, so block validation of such a transaction was not exercised.
- **Not reviewed or audited.** Nothing here is audited, and everything ran with test funds.

## Files and provenance

- `hybrid-guards/`: the Aiken project (ours): `validators/native_signer.ak` (`both`, `either`, `two_of_three`, `sunset`, `deferred`), `validators/in_script.ak` (`ed_slh`, `keyhash_slh`), `lib/hybrid_intent.ak`, and `lib/hybrid_vault_intent.ak`, which is IOG's `lib/vault_intent.ak` with its domain changed. `lib/slhdsa/fips.ak` is IOG's, unchanged; both IOG files are from cardano-pq-explorations 87cfed6d, Apache-2.0 (`LICENSE-iog-hash-sigs-plutus`).
- `uplc/hybrid_wrappers.py` (ours) and `uplc/fn_hybrid/`: the wrapper as text and flat, and the program applied to the FN-DSA-512 verifier, as flat, CBOR and hash.
- `scripts/`: the applied lab guards (`NAME.cbor.hex`, `NAME.hash`), `lab-guards.tsv` (validator, size, hash, network string, T and the parameters as CBOR, keys' public parts only), `unapplied.tsv`, `lab-native-scripts.tsv` (the three native scripts and their leaves), and `public-guards.tsv` (the three public guards: validator, size, hash, network string, parameters, script, T).
- `measurements/lab-transactions.tsv`: every valid lab transaction: guard, txid, size, fee, the builder's and the ledger's minimum fee, witness bytes by algorithm, script and redeemer bytes, used and declared units, each node's reply to the submission, how many chains held it, and its block (slot, number, hash, issuer prefix, implementation and tag).
- `measurements/lab-negatives.tsv`: every transaction no node accepted, with each node's verdict and reason, and a note where it is not what its name says.
- `measurements/offline-evaluations.tsv`: the 112 contexts on the three paths, with the lab builder's units.
- `measurements/two-input-evaluations.tsv`: the six constructed two-input contexts on the three paths.
- `measurements/lab-final-tips.tsv`: the five nodes' tips after the lab cases and after the rehearsal.
- `measurements/rehearsal.tsv`: the rehearsal of the public sequence on the local network: each step's pinned spec hash, txid, size, fee, units, block and follow.
- `measurements/public-path-refusals.tsv`: the five builds the builder refused before the rehearsal, with the profile each used.
- `transactions/`: the seven public transactions as sent, `STEP.cbor`.
- `measurements/public-transactions.tsv`: per public transaction: what it does, txid, size, fee, the builder's and the ledger's minimum, witness, script and redeemer bytes, declared and used units, validity interval, submission time and the follower's tip then, slot, block time, block number and hash, issuer prefix and tag, and seconds to inclusion.
- `measurements/public-evaluations.tsv`: each public spend's units on the four paths.
- `measurements/public-guards.tsv`, `public-observers.tsv` and `public-final-tips.tsv`: the readings before each submission, after each block (keyed by block hash), and at the end.
- `reproduce.sh`: the script rebuild above.
