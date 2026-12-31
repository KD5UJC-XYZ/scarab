<!-- SPDX-License-Identifier: Apache-2.0 -->
# Payloads submitted to Byron's mempool

94 cases measured on 2026-12-31 against the unchanged released Byron ledger (cardano-ledger-byron 1.3.0.0 at
cardano-ledger `f649f975`), for [#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974): what `applyMempoolPayload` answers on a payment,
a delegation certificate, an update proposal or a vote that a client submits. The
[oracle](../../../scripts/oracle/byron-mempool-payload/README.md) is committed; `provenance.json` records the pins, the hash of
each reference source, of the harness and of `cases.jsonl`.

Each line of `cases.jsonl` is an object with one key:

| Key | Lines | What it holds |
|---|---|---|
| `genesis` | the first | The protocol magic, `k`, the genesis keys, their certificates, the parameters and the ledger state the reference makes of them |
| `greatest` | the second | That state with the greatest script version and an application at the greatest software version |
| `case` | 94 | One submission |
| `widened` | 134 | The payload of the case `of` with one CBOR head longer: its first `before` bytes, then `between`, then its last `after` bytes; `read` tells whether the reference reads it, and `sameAsOf` whether to the same canonical bytes. It is so for all 127 that are read |

A case has:

| Field | What it holds |
|---|---|
| `name`, `from`, `slot` | Its name, the accepted case (or `greatest`) whose state it starts from, the genesis if absent, and the slot that state is ticked to |
| `payload` | The bytes as submitted, `[kind, value]` |
| `canonical`, `id` | The bytes the reference judges, and the payload's id |
| `refused`, `error` | For the 52 refused: the constructor of the rule's error, and the error as the reference shows it |
| `after` | For the 39 accepted: the parts of the state (`utxo`, `delegation`, `update`) that are others than before |
| `malformed` | For the 3 the decoder refuses |

`ByronEngineReferenceSuite` replays every line.

Scope: the ledger's judgment alone, on states of one genesis with `k = 2`. A case whose `from` names an accepted case starts from the state that
submission left, ticked again to its slot. No node does that, as it submits to a state ticked once from its last block: these cases
compare the rules on more states, not a pool's sequence. The size check a node makes before it, the pool and
the wire are not here.
