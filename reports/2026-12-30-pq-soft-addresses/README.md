# Watch-only script addresses with one post-quantum account key

**Status: draft.** Run on 2026-12-31 (UTC) on a local network that follows quantum-dingo's rules (Dijkstra era, native ML-DSA-44, FN-DSA-512 and SLH-DSA-SHA2-128s witnesses), with two implementations: Dingo b628f6a7 (a relay and two pools) and Scarab e519af4bb (a pool and a follower). The measurements below are from that local network; the salted spends were then repeated on the public quantum-dingo test network ([Public network](#public-network)). Nothing was run against the Haskell node. Unaudited prototype, test funds.

- **What it is.** Child address i is the hash of a native script that names the hash of one account verification key K and a per-child salt. The wallet derives child addresses. The ledger checks its existing native script and PQ witness. No signature is verified in a script.
- **What it is for.** A watch-only party holding the key hash and a chain code computes the child addresses; a spend needs one witness by K, whatever the number of child inputs.
- **Prior art.** On 28 March 2026, conduition proposed reusing a SPHINCS key across non-hardened children and varying its fallback leaf with a nonce derived from off-chain public keys and chain-code material ([bitcoin-dev](https://groups.google.com/g/bitcoindev/c/5tLKm8RsrZ0)). Here the salted Cardano native script is the sole spending path. Matt Corallo had proposed reusing one emergency PQ key across outputs in February 2025 without specifying a nonce ([bitcoin-dev](https://groups.google.com/g/bitcoindev/c/oQKezDOc4us)). [CIP-1854](https://cips.cardano.org/cip/CIP-1854) already derives script addresses from templates by inserting derived cosigner key hashes at a common index. This construction keeps one key hash and varies a salt. What this report adds is the native-script encoding and its measurement.
- **What it costs.** Against one key address, the salted spend added 76 bytes and 3,344 lovelace for one input, or 147 bytes and 6,468 lovelace for two, in all three schemes. All children use the same signing secret. Payment spends and witnessed stake operations can publish the account verification key.

- The published TSV lists 113 transactions found on all five nodes; 73 in blocks forged by Dingo, 40 by Scarab (`measurements/lab-transactions.tsv`).
- Both implementations refused 12 test cases, each offered to both with identical bytes (`measurements/lab-refusals.tsv`).
- All five nodes reported the same final tip hash and block count in each run (136 and 85) (`measurements/lab-final-tips.tsv`).

The scripts reproduce the vectors from the supplied key objects and check the published measurement tables. The lab TSV omits funding transactions and four accepted spends using an earlier salt formula.

## The construction

K is the serialized public verification-key object carried in the witness; kh = Blake2b-224(K), 28 bytes.

```
salt_i     = Blake2b-224( "pq-soft/v1/salt" (15 B) || chain code (32 B) || kh (28 B) || role (1 B) || i (8 B, big endian) )
script_i   = all [ sig kh, atLeast 0 of [ sig salt_i ] ]          CBOR [1, [[0, kh], [3, 0, [[0, salt_i]]]]], 71 bytes
enterprise = 0x70 || Blake2b-224( 0x00 || script_i )                              test network, no stake part
base       = 0x30 || paymentScriptHash || stakeScriptHash                         test network, script stake credential
```

For the ML-DSA-44 vector, child 0 (`vectors/mldsa44.json`):

```
8201 82 8200581c d402df967e2b742b86da8968c580f957ce34b39714da5c9cc4721eed          all [ sig kh,
        830300 81 8200581c 43603367376c575f1ac1ca1a1e53064ce0253f6b9d5367b7505fefcb       atLeast 0 of [ sig salt_0 ] ]
script hash d40c6b11b0de47c944a0e679d6692a9ff69234d2b6c278efcdb182d8
address     addr_test1wr2qc6c3kr0y0j2y5rn8n4nf920ldy3562mvy780ekcc9kqr7ux2f
```

- **The 0-of-1 term** is true in the evaluator (`isValidMOf n _ = n <= 0`, cardano-ledger 9df9f98c, `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:594-615`, read), which still evaluates the outer `all`, including `sig kh`. The wrong-key and substituted-script cases were refused (below).
- **Role** is 0 in a payment script's salt and 2 in a stake script's salt. Both scripts name the same kh. The numbers are those of [CIP-1852](https://cips.cardano.org/cip/CIP-1852) (0 external, 1 change, 2 staking), which specifies Icarus/BIP32-Ed25519 derivation; this prototype borrows its path numbers and uses its own seed derivation.
- **An index variant** was also run: `all [ sig kh, after i ]`, `[1, [[0, kh], [4, i]]]`, 38 bytes for i < 24. It needs no chain code. A spend must carry a validity start of at least i (run: index 100,000 at slot 953 was refused by both).
- No replay, malleability or attack-resistance claim is made from these tests. Network magic is not in the salt.

### From a seed

The purpose, coin type and account steps are hardened, after SLIP-0010's hardened step, then two labelled HKDF outputs:

```
I = HMAC-SHA512( key "pq-soft/v1/seed", seed );  (k, c) = (I[0:32], I[32:64])
for n in 1852, 1815, account:  I = HMAC-SHA512( key c, 0x00 || k || be32(n + 2^31) );  (k, c) = halves of I
key seed   = HKDF-SHA256( ikm k, no salt, info "pq-soft/v1/key/" || scheme name, the scheme's seed length )
chain code = HKDF-SHA256( ikm k, no salt, info "pq-soft/v1/chain", 32 bytes )
```

The key pair is the scheme's key generation on the key seed. Scheme names are `ML-DSA-44`, `FN-DSA-512` and `SLH-DSA-SHA2-128s`; seed lengths 32, 32 and 48 bytes. The chain-code label does not include the scheme.

### What the watch-only party holds

kh and the chain code, 60 bytes, together with the address profile (network, enterprise or base, which stake script). From them it computes the salt, script and address of any index with a hash function alone (`derive.py`). A spend needs a witness by K.

The payment script discloses its own salt. Computing the specified salt for another index requires the chain code. Given `kh` and the chain code, the verifier reproduces the scripts revealed by the published public spends (children 0–7 of each scheme).

## Size and fee

One or two child outputs spent into one output. Bytes are serialized transaction lengths. Fees are the amounts in the transaction bodies. The ledger charges for one byte fewer than shown and adds an execution fee for Plutus. "One key address" spends outputs that all sit at K's own key address. "Per-child keys" gives each child its own key, the watcher holding a list of key hashes.

| Scheme | Funds at | 1 input: bytes | fee | over one key address | 2 inputs: bytes | fee | over one key address | Baseline submissions to Scarab + Dingo (unannotated rows) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| ML-DSA-44 | one key address | 3,849 | 324,693 |  | 3,885 | 326,277 |  | 3 + 3 |
| ML-DSA-44 | index script | 3,894 | 326,673 | +45 B, +1,980 | 3,968 | 329,929 | +83 B, +3,652 | 4 + 4 |
| ML-DSA-44 | salted script | 3,925 | 328,037 | +76 B, +3,344 | 4,032 | 332,745 | +147 B, +6,468 | 2 + 2 |
| ML-DSA-44 | indexed Plutus V3 script | 4,101 | 336,561 | +252 B, +11,868 | 4,271 | 344,821 | +386 B, +18,544 | 4 + 4 |
| ML-DSA-44 | per-child keys | 3,849 | 324,693 | +0 B, +0 | 7,632 | 491,145 | +3,747 B, +164,868 | 6 + 6 |
| FN-DSA-512 | one key address | 1,680 | 229,257 |  | 1,716 | 230,841 |  | 2 + 2 |
| FN-DSA-512 | index script | 1,725 | 231,237 | +45 B, +1,980 | 1,799 | 234,493 | +83 B, +3,652 | 2 + 2 |
| FN-DSA-512 | salted script | 1,756 | 232,601 | +76 B, +3,344 | 1,863 | 237,309 | +147 B, +6,468 | 2 + 2 |
| FN-DSA-512 | indexed Plutus V3 script | 1,932 | 241,125 | +252 B, +11,868 | 2,102 | 249,385 | +386 B, +18,544 | 2 + 2 |
| FN-DSA-512 | per-child keys | 1,680 | 229,257 | +0 B, +0 | 3,294 | 300,273 | +1,578 B, +69,432 | 4 + 4 |
| SLH-DSA-SHA2-128s | one key address | 8,004 | 507,513 |  | 8,040 | 509,097 |  | 2 + 2 |
| SLH-DSA-SHA2-128s | index script | 8,049 | 509,493 | +45 B, +1,980 | 8,123 | 512,749 | +83 B, +3,652 | 2 + 2 |
| SLH-DSA-SHA2-128s | salted script | 8,080 | 510,857 | +76 B, +3,344 | 8,187 | 515,565 | +147 B, +6,468 | 2 + 2 |
| SLH-DSA-SHA2-128s | indexed Plutus V3 script | 8,256 | 519,381 | +252 B, +11,868 | 8,426 | 527,641 | +386 B, +18,544 | 2 + 2 |
| SLH-DSA-SHA2-128s | per-child keys | 8,004 | 507,513 | +0 B, +0 | 15,942 | 856,785 | +7,902 B, +347,688 | 4 + 4 |

- 97 of the 115 listed fees equal the minimum; the 18 Plutus fees are 1 lovelace per input above it (execution fee 779 for one input).
- The measured byte deltas were equal across the three schemes.
- The indexed Plutus V3 comparator used 116 script bytes and declared 9,778 memory units and 2,976,187 steps per input. The two ML-DSA-44 one-unit-underbudget tests were refused. Its script and transactions are not published here.

More inputs, the salted script against per-child keys:

| Scheme | Inputs | Salted script: bytes | fee | Per-child keys: bytes | fee | Per-child ÷ salted, bytes |
|---|---:|---:|---:|---:|---:|---:|
| ML-DSA-44 | 1 | 3,925 | 328,037 | 3,849 | 324,693 | 0.98 |
| ML-DSA-44 | 2 | 4,032 | 332,745 | 7,632 | 491,145 | 1.89 |
| ML-DSA-44 | 5 | 4,353 | 346,869 | 18,981 | 990,501 | 4.36 |
| ML-DSA-44 | 20 | 5,965 | 417,797 | 75,733 (not submitted: over maxTxSize) | 3,487,589 | 12.70 |
| FN-DSA-512 | 1 | 1,756 | 232,601 | 1,680 | 229,257 | 0.96 |
| FN-DSA-512 | 2 | 1,863 | 237,309 | 3,294 | 300,273 | 1.77 |
| FN-DSA-512 | 5 | 2,184 | 251,433 | 8,136 | 513,321 | 3.73 |
| FN-DSA-512 | 20 | 3,796 | 322,361 | 32,353 | 1,578,869 | 8.52 |
| SLH-DSA-SHA2-128s | 1 | 8,080 | 510,857 | 8,004 | 507,513 | 0.99 |
| SLH-DSA-SHA2-128s | 2 | 8,187 | 515,565 | 15,942 | 856,785 | 1.95 |
| SLH-DSA-SHA2-128s | 5 | 8,508 | 529,689 | 39,756 | 1,904,601 | 4.67 |
| SLH-DSA-SHA2-128s | 20 | 10,120 | 600,617 | 158,833 (not submitted: over maxTxSize) | 7,143,989 | 15.69 |

- Across the measured 1-, 2-, 5- and 20-input transactions, growth averaged 107–108 bytes per additional distinct salted child.
- The 26 listed salted spends comprise 24 with one witness and 2 with two.
- With per-child keys, 20 inputs exceed maxTxSize (65,536) for ML-DSA-44 and SLH-DSA-SHA2-128s; those two were built and measured, not submitted.

## Linkability

This table describes direct matches from payment credentials and revealed scripts for fresh enterprise addresses. Common funding, change, address reuse, collateral and stake credentials can supply additional links.

| Variant | Before a payment spend | After one or more spends | With watch-only material |
|---|---|---|---|
| Index native script | Fresh enterprise addresses expose script hashes. | Once `kh` is known from any source, a watcher can compute addresses at chosen indices. The vector reproduces indices 0–2. | `kh` suffices for any specified index. |
| Salted native script | Fresh enterprise addresses expose script hashes. | A revealed payment script shows `kh` and that child's salt. Revealed siblings match on `kh` and `K`. Other outputs at that same address remain identifiable. | `kh` and the chain code reproduce any specified child. |
| Per-child keys | Distinct child payment credentials have no common account identifier in the address. | A spend reveals that child's key. Distinct keys do not themselves identify siblings. Co-spending and other graph evidence remain visible. | A list identifies the listed credentials. |
| BIP-32 non-hardened keys | For a specified address type, distinct child credentials have no common account identifier in the address. | The revealed child key does not itself identify its siblings. The same graph qualification applies. | An xpub derives descendants reached entirely through non-hardened steps within its subtree. |
| Plain shared key / indexed V3 comparator | The plain address repeats from funding. The indexed V3 address commits to its program and parameters. | The plain address already matches. For the V3 template, `kh` and a candidate index determine the child script. | Address reuse suffices for plain. The V3 comparator additionally requires the script template. |

The bytes behind the first two rows, from the transactions of the ML-DSA-44 vector (`transactions/`):

- **One spend** (`vec-A2-1in.cbor`, `vec-A-1in.cbor`): the revealed script carries kh (1 occurrence each), the witness carries K (1,316 B, Blake2b-224(K) = kh).
- **Index script:** kh taken from `vec-A-1in.cbor` gives the scripts of indexes 0 to 4, equal to the vector's.
- **Salted script:** the revealed script contains one salt. With the chain code, the verifier reproduces the scripts revealed by the published public spends (below).
- **Two inputs** (`vec-A2-2in.cbor`, `vec-A-2in.cbor`): one witness; kh occurs 2 times, once per revealed script.

The per-child-key and BIP-32 linkability observations were not tested. [BIP-32](https://bips.dev/32/) defines public child derivation for non-hardened children only.

## Stake

A base address also carries a stake credential. Three options were run for the salted script (ML-DSA-44), each with spends through both implementations:

| Stake part of a child address | Registration and delegation | Deposit |
|---|---|---:|
| none (enterprise address) | none | 0 |
| one salted script for the account | one transaction: 4,072 B, fee 334,505 | 2,000,000 |
| one salted script per child | three credentials in one transaction: 4,420 B, fee 349,817 | 2,000,000 each |

- Three credentials cost 348 bytes and 15,312 lovelace more than one.
- In this run the per-child spends (slots 486 and 496) preceded registration (slot 531).
- Enterprise addresses contain no stake credential.
- A shared stake hash (role 2, index 0) matches across these base addresses from funding. With separate stake hashes (role 2, index i), the three registration-and-delegation scripts disclose the common `kh`.
- A per-child stake credential therefore matches its siblings when the script is revealed. [CIP-11](https://cips.cardano.org/cip/CIP-0011) recommends stake index 0 and permits several stake keys.
- Both registration transactions were included on all five nodes (TSV rows `stakereg-shared`, `stakereg-perchild`). Rewards and withdrawals were not run.

## Collateral

Collateral must sit at a key address: `validateScriptsNotPaidUTxO` fails on any collateral output that is not `vKeyLocked` (cardano-ledger 9df9f98c, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxo.hs:275-276, 340-345`, called from `eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:244`; read). Run: a Plutus spend with a salted child as collateral was refused by both implementations, with and without the child's script in the witness set; with collateral at K's own key address it was included through both.

A wallet holding only salted outputs must first obtain a key-locked output to provide its own collateral. Reusing a collateral payment credential supplies a visible link among transactions that use it. In a separate native-spend test, an additional ML-DSA-44 witness increased the size from 3,925 to 7,672 bytes. A Plutus spend with collateral at a separate key was not measured.

## What both implementations refused

`measurements/lab-refusals.tsv`, 12 rows, all on the local network:
A salted child spent with the right script and a witness by another key, with the script of another index, or with a script that names another key and the same salt, signed by that key. An index child spent before its slot, without a validity start, or with one below the index. The two collateral cases above, and two Plutus spends declaring one unit less than used. A Plutus spend whose validity end lay past the time horizon; a rerun with a nearer validity end was included (`B-44-D-8+9b`).

## Public network

On 2026-12-31 (UTC) the salted spends were repeated on the public quantum-dingo test network (network magic 165) with the vector accounts of this report. The tag is the software id in the block header (69 Dingo, 67 Bean). The public spend comparisons use cases also measured in the lab.

| Scheme | Funds at | Inputs | Bytes | Fee | Slot | Block | Tag | Transaction |
|---|---|---:|---:|---:|---:|---:|---:|---|
| ML-DSA-44 | salted script | 1 | 3,927 | 328,125 | 1105250 | 53567 | 69 | `0ca16aedc11dbfc1…` |
| ML-DSA-44 | salted script | 2 | 4,034 | 332,833 | 1105449 | 53573 | 67 | `bc955d3c400d65d2…` |
| ML-DSA-44 | salted script | 5 | 4,355 | 346,957 | 1105625 | 53585 | 69 | `908877589da992c3…` |
| FN-DSA-512 | salted script | 1 | 1,758 | 232,689 | 1106026 | 53603 | 67 | `3398d5f064cbf257…` |
| FN-DSA-512 | salted script | 2 | 1,865 | 237,397 | 1106220 | 53614 | 69 | `7f94ce56f9f45b46…` |
| FN-DSA-512 | salted script | 5 | 2,186 | 251,521 | 1106440 | 53625 | 67 | `ebc9b4c1603e3cbc…` |
| SLH-DSA-SHA2-128s | salted script | 1 | 8,082 | 510,945 | 1106866 | 53640 | 67 | `8bba24c0eba73c37…` |
| SLH-DSA-SHA2-128s | salted script | 2 | 8,189 | 515,653 | 1107053 | 53647 | 69 | `f28422fbc33f28c3…` |
| SLH-DSA-SHA2-128s | salted script | 5 | 8,510 | 529,777 | 1107266 | 53660 | 67 | `3aff10913401f58d…` |
| ML-DSA-44 | per-child keys | 1 | 3,851 | 324,781 | 1109532 | 53784 | 69 | `7becb4a91e480b74…` |
| ML-DSA-44 | per-child keys | 2 | 7,634 | 491,233 | 1109688 | 53796 | 69 | `05d551ab31ac35fd…` |
| ML-DSA-44 | per-child keys | 5 | 18,983 | 990,589 | 1109934 | 53808 | 69 | `a1a4bc5af972d42f…` |
| ML-DSA-44 | salted script | 20 | 5,960 | 417,577 | 1110367 | 53829 | 67 | `db84741f50cd39ec…` |
| ML-DSA-44 | salted script, base address | 2 | 4,034 | 332,833 | 1110903 | 53856 | 67 | `22747ef3c611bb1d…` |

- The TSV records 22 transactions in 22 distinct blocks. Fifteen blocks carry tag 69 and seven carry tag 67 (`measurements/public-transactions.tsv`).
- Each of the 12 enterprise-address spends of 1, 2 or 5 inputs is 2 bytes and 88 lovelace above the lab transaction of the same scheme, variant and input count: the validity end is a larger slot number and takes 5 bytes, not 3. The 20-input public spend was 5 bytes smaller and cost 220 lovelace less.
- `transactions/public-*.cbor` are 9 of the spends as submitted. For each scheme, the three published spends reference outputs 0-7 of its `fund-A2` transaction. Their revealed scripts match children 0-7.
- Stake: two per-child salted stake credentials were registered and delegated in one transaction (4,248 B, fee 342,249, deposits 4,000,000, slot 1110752); the base-address spend of the two children followed it (slot 1110903).
- To check the addresses paid, a reader needs the funding transactions from the chain: `python3 derive.py KH CC 8` prints a vector account's first child addresses, and outputs 0 to 7 of that scheme's `fund-A2-<scheme>` transaction in the TSV are to pay children 0 to 7 (`fund-A2-v44-20`: outputs 0 to 19, children 8 to 27). The per-child-key rows use keys that are not in the vectors.

## Limits

- All children use the same signing secret. Payment spends and witnessed stake operations can publish the account verification key. Revealed siblings match on kh and K.
- The largest case had 20 inputs. Testing covered a local network, three signature schemes, registration and delegation, and a repeat of the salted spends on one public test network. Wallet recovery and signing-key lifetime were outside the experiment.

## Reproduce

- `python3 derive.py` checks `vectors/*.json` from the key object, the chain code and the hash functions; `python3 derive.py KH CC 20` prints the first 20 child scripts and addresses; `python3 recompute.py` checks the vectors, the transactions, the TSVs and this file's tables.
- `vectors/*.json` are **public test vectors** of a throwaway test account, one file per scheme. They hold public values only: chain code, key object, kh, and for children 0 to 4 the salt, script, script hash, address, base address and the index variant's script and address. The chain code is that account's watch-only material. No seed and no signing key is published. Never use them for funds.
- `transactions/` holds four lab spends of the ML-DSA-44 vector's children (`vec-*`) and the public salted spends (`public-*`), as submitted. The lab's size and fee tables come from other keys, which are not published; their transactions are listed by id in the TSV.
- The derivation in "From a seed" is specified above and is not checkable from these files: they carry no seed, and `derive.py` does not implement the schemes' key generation. The vectors were written by a Go implementation of that derivation (over gouroboros 30d54e0c's `pqcrypto`).
- `measurements/lab-parameters.tsv` is an extract of the local network's genesis files (magic 42, 1-second slots, 600-slot epochs, k = 5, the fee and execution prices). The genesis files, the script that generated the network and the raw run artifacts are not published.
