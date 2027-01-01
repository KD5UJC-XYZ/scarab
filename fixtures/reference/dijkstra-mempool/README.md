<!-- SPDX-License-Identifier: Apache-2.0 -->
# Dijkstra transactions, submitted and in a block

238 cases measured on 2027-01-01 against the unchanged ledgers of the Leios testnet's build and of 12.0, for
[#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974): what each answers on a transaction a client submits (MEMPOOL) and on
the same one in a block (LEDGER). The [oracle](../../../scripts/oracle/dijkstra-mempool/README.md) is committed; `provenance.json`
records the pins and the hashes.

`leios.jsonl.gz` and `release-12.0.jsonl.gz` have the same lines in the same order. A line with a `state` begins a group: every case
up to the next one starts from it.

| Field of a group | What it holds |
|---|---|
| `slot` | The slot of the cases, to which the state is ticked |
| `history` | Consensus's interpreter of the era history, whose clock the ledger was given (`Serialise`, hex) |
| `state` | The `NewEpochState` (hex) |

| Field of a case | What it holds |
|---|---|
| `name` | The case |
| `submission`, `block` | The transaction's bytes in each form (hex) |
| `submitted`, `inBlock` | The answer to each |

An answer is one of:

- `accepted`: the state after, as `[a, middle, b]`, which is the first `a` bytes of the group's state, `middle`, and its last `b` bytes; `"same"`
  in a block is the submission's;
- `refused`: the failures as the ledger encodes them, a submission's as one `ApplyTxError`, a block's each on its own, in order;
- `malformed`: the decoder's error as Haskell shows it. Only that there is one is the reference's answer.

The genesis files are those of `fixtures/reference/dijkstra-epoch-w49/image-genesis`. The second group has four cases at the limit of a
transaction's reference scripts and a state that holds those scripts.

**Where the builds differ:** a zero withdrawal from a funded account in a transaction that runs a script of Plutus V1 to V3 (refused by
Leios, accepted by 12.0); the tag of `GuardScriptHashesNotSupported`; the bytes of a stored output that holds assets; and the text of a
bound past the horizon, which names the package with the hash cabal gave it.

**What the comparison leaves out:** `DijkstraEngineReferenceSuite` compares the encoded failures whole, but for that hash and for the text of a failed
PlutusV4 script, of which it compares the cause (`error`, the builtin that failed, or the budget) ([#796](https://github.com/KD5UJC-XYZ/scarab/issues/796)).

**Not covered:** an endorser block's transactions, Leios votes, and the limits of a block, which LEDGERS checks and not LEDGER.
