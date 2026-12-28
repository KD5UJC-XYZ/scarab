# Guard migration on quantum-dingo: Ed25519 script guard, then SLH-DSA script guard, then native ML-DSA-44

**Status: complete.** All four transactions are on quantum-dingo (2026-12-23, 22:07Z to 23:05Z), and what the 10 ada did not spend on fees is back in the wallet: the wallet ends 2.646492 ada lower, the sum of the four fees. The local run of the same four transactions is also complete.

This demo moves 10 ada through three guards on quantum-dingo (protocol 12, Plutus V3). Stages 0 and 1 need no new builtins. Stage 2 uses the network's native post-quantum key witnesses.

Context: IOG's post-quantum migration CIP draft ([cardano-foundation/CIPs#1371](https://github.com/cardano-foundation/CIPs/pull/1371)) states that SLH-DSA can be verified in Plutus within transaction limits using existing builtins. quantum-dingo ([quantum-dingo.uplc.dev](https://quantum-dingo.uplc.dev/)) is a public devnet run by Blink Labs with native post-quantum key witnesses, so the path from a script guard to a native key fits on one chain. Blocks holding these transactions were produced or validated by three node implementations: Dingo, Bean and Scarab.

1. **Stage 0, Ed25519 script guard.** A Plutus V3 script checks an Ed25519 signature with `verifyEd25519Signature`. The network accepts no Ed25519 key witnesses, so a script is the only way an Ed25519 key can guard funds here.
2. **Stage 1, SLH-DSA-SHA2-128s script guard.** IOG's vault (FIPS 205, pure mode, empty context) does the check in UPLC, using `sha2_256` and integer builtins.
3. **Stage 2, native ML-DSA-44 guard.** The output sits at a plain address whose payment credential is the hash of an ML-DSA-44 key. The ledger checks the key witness itself.

| Stage | Guard | Where the check runs | Signature | Script | Units used (mem / steps, % of 14M / 10B per tx) | Tx size | Fee |
|---|---|---|---|---|---|---|---|
| 0 | Ed25519 key, our script | Plutus V3, `verifyEd25519Signature` | 64 B | 865 B | 81,680 / 129,841,268 (0.6% / 1.3%) | 4,954 B | 0.390198 ada |
| 1 | SLH-DSA-SHA2-128s key, IOG's script | Plutus V3: SLH-DSA in UPLC (`sha2_256` + integer builtins) | 7,856 B | 2,563 B | 8,425,651 / 3,685,661,755 (60.2% / 36.9%) | 14,690 B | 1.600640 ada |
| 2 | ML-DSA-44 key | ledger (native key witness) | 2,420 B (+ 1,312 B key) | none | none | 3,872 B | 0.327749 ada |

Notes on the table:
- All figures are from the public transactions. The same four transactions were run first on a local network of three Dingo nodes and two Scarab nodes, with a tampered signature at stages 0 and 1 refused by every node.
- SLH-DSA verification cost depends on the signed message. The public stage 1 used 8.43M mem; the local runs measured 8.24M to 8.53M. IOG reports a worst case of about 66% mem and 53% steps of a 17.5M / 10B budget, which is about 83% of this network's 14M mem limit.
- Script sizes are the applied script as it sits in the witness: CBOR bytes around flat.
- In each script spend, the units were measured on the exact final transaction by two evaluators, plutigo through gouroboros and Scarab's. The two agreed exactly. The declared units are about 5% above what was used.

## Public transactions (magic 165)

| Step | Transaction | Slot | Block | Issuer (CIP-0203 tag) | Seconds to inclusion |
|---|---|---|---|---|---|
| lock (wallet -> stage 0) | `8d092be7bf64058bcb031e16c68a6a841ef87db9e9cbd36dfafe39136e86f367` | 479450 | 22623 | `614780f0…` (69) | 14 |
| stage 0 spend (Ed25519 -> SLH-DSA vault) | `d6aec58ef3c57b81bdc0668afc407a4d220befa40b7bdac0087bb568e65a25fa` | 479493 | 22625 | `614780f0…` (69) | 15 |
| stage 1 spend (SLH-DSA vault -> ML-DSA-44 address) | `220ba2f61c120f1f397ed8a4f667e11671980ced04d2f5da9b71579a5ac05272` | 482813 | 22738 | `96f50359…` (67) | 8 |
| stage 2 spend (ML-DSA-44 -> wallet) | `7dd981c491da140fda77b9d916ceefbcc9f2a0cf1c6ccd382ab1115a22261dea` | 482906 | 22745 | `96f50359…` (67) | 10 |

All four were submitted through a local Dingo node and included by the network's two producing pools, `614780f0…` and `96f50359…`. After each block, every observer extended past it with the same hash, with no rollback. The observers are three Scarab nodes and one Dingo node.

Value through the stages (lovelace): 10,000,000 locked; 9,609,802 at the SLH-DSA vault; 8,009,162 at the ML-DSA-44 address; 7,681,413 back to the wallet. Each spend's fee came out of the guarded value; the lock's came from the wallet.

## How it works

Both scripts sign the same kind of message: `sha2_256(serialiseData(SpendIntent{domain, network, vault, own_ref, inputs, outputs, fee, validity}))`.
- The domain is `"classical-vault/ed25519/v1"` for stage 0 and `"pq-vault/slh-dsa-sha2-128s/v1"` for stage 1.
- `network` is a script parameter: `"quantum-dingo/guard-demo-v1:magic=165"` here.
- The redeemer is the raw signature. The script rebuilds the intent from the script context, so the signature commits to the inputs, outputs, fee and validity range. It does not commit to the transaction id, which would be circular.

Sources:
- **Stage 1** is IOG's code, unchanged: input-output-hk/cardano-pq-explorations at `87cfed6d235e0e53cfeed754511110f58d390b9a`, `experiments/hash-sigs-plutus`, `validators/slhdsa_fips_vault.ak` with `lib/slhdsa/fips.ak` and `lib/vault_intent.ak`, Apache-2.0. Copies are in `iog-slhdsa-vault/`.
- **Stage 0** is ours, in `ed25519-guard/`. It is IOG's validator with one change: the SLH-DSA check is replaced by `verify_ed25519_signature(pk, message, redeemer)`. Its intent module is IOG's `vault_intent.ak` with only the domain constant changed.

## Reproduce

Toolchain: Aiken v1.1.21+42babe5, the release `aiken-x86_64-unknown-linux-musl.tar.gz` (sha256 `9fe0bb94efbb79f4d351664def3da0d58c7e30716fcb65590ff9b6c6b0ffb715`), with stdlib v2.2.0.

```
# stage 0 (ours)
cd ed25519-guard && aiken build            # ed25519_vault.vault.spend: 783 B, hash 4c03a4027039c310bee34f28c029ec1e009e2eb1c1d14f9fe3555f96
aiken blueprint apply -m ed25519_vault -v vault -o a1.json <network CBOR>
aiken blueprint apply -i a1.json -m ed25519_vault -v vault -o a2.json <pk CBOR>

# stage 1 (IOG, at 87cfed6d)
cd experiments/hash-sigs-plutus && python3 gen_vectors.py && aiken build
                                              # slhdsa_fips_vault.vault.spend: 2,477 B, hash 79230c5a71512633a9faca65da666f55bce18bcd7004515cdfa784fb
aiken blueprint apply -m slhdsa_fips_vault -v vault ... <network CBOR>, then <pk_seed CBOR>, then <pk_root CBOR>
```

- The parameter CBOR is in `scripts/params.txt`. The applied scripts and their hashes are in `scripts/{ed25519,slhdsa}.{cbor.hex,hash}`.
- Public hashes: stage 0 `0bcabf750f7ce22592f799df65ec45f7ef161666db8980cd391afde6`, stage 1 `3def4a49f2d2007540a47b4eabfc9689273011c588f3c7544dd107b1`.
- Each transaction's CBOR is in `transactions/`. Per-step figures are in `results.tsv`. The transaction builder is not published here; the transactions can be decoded and checked without it.
- Each script spend is built on a 12M / 6B budget, measured, rebuilt on the measured units plus 5%, and measured again on the final bytes. Scarab's evaluator must then agree exactly before the spend is sent.

## What this does not show

- **The vault's restrictions.** A spend must have exactly one script input. It must have no reference inputs, minting, certificates, withdrawals, votes, proposals, treasury fields or required signers. Our builder also writes only unbounded validity and ada-only outputs without datums. This is a single-purpose vault, not a general wallet.
- **Fee and collateral.** Every script-stage transaction also carries the wallet's ML-DSA-44 key witness, which the collateral input needs. A collateral return limits what is at risk to 150% of the fee. The fee is paid from the guarded value itself. "Classical guard" describes only what the stage-0 script checks; a post-quantum witness is present at every stage. The lock is paid from the ML-DSA-44 wallet.
- **Stage 0 is not quantum-safe.** Ed25519 is the starting point of the migration, not a destination.
- **Native verification.** Stages 0 and 1 run on today's builtins. Native SLH-DSA or ML-DSA verification inside Plutus (CIP-0206) is a proposal that needs a hard fork and a cost model. As of 2026-12-23, ML-DSA verified in plain UPLC did not fit the budget here. That no longer holds: later reports verify ML-DSA-44 in a Plutus V3 spend within 14M memory ([2026-12-24](../2026-12-24-pq-mldsa-guard/README.md), with tr from the datum) and split the verification across a registration and the spend ([2026-12-25](../2026-12-25-pq-mldsa-split/README.md)).
