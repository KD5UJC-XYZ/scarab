<!-- SPDX-License-Identifier: Apache-2.0 -->
# A Byron block's payment in other encodings

47 cases measured on 2026-12-31 against the unchanged released Byron ledger (cardano-ledger-byron 1.3.0.0 at
cardano-ledger `f649f975`), for [#966](https://github.com/KD5UJC-XYZ/scarab/issues/966): under which transaction id, and at
which addresses, `updateUTxO` creates the outputs of a payment whose bytes are not canonical. The
[oracle](../../../scripts/oracle/byron-block-payment/README.md) is committed; `provenance.json` records the pins, the hash of
each reference source, of the harness and of `cases.jsonl`.

The first line of `cases.jsonl` holds the outputs before the payment (`funds`) and after it (`after`). Each other line is a
case:

| Field | What it holds |
|---|---|
| `name` | `canonical`, or `head N`: the N-th CBOR head of the transaction is written one size longer |
| `tx` | `[transaction, witnesses]`, the witnesses signed over the transaction's bytes as they are here |
| `verdict` | `Accepted`, or `Unread` where the decoder refuses the bytes (2 cases: the type at the end of each address, a `Word8` that must be in its shortest form) |
| `utxo` | `canonical`: the outputs after the payment are those of `after`. It is so in all 45 accepted cases |
| `spentByReceived`, `spentByCanonical` | A second payment, of the first output, that names it by the hash of the bytes received or of the canonical ones: its bytes (`tx`) and its `verdict` |

The payment has two inputs, two outputs, one of them at an address with an attribute the ledger does not interpret, and two
transaction attributes. `ByronBlockPaymentReferenceSuite` replays every case.

Scope: one head changed at a time, and the transaction rule alone. The contents of an attribute are not changed. Longer heads of the witnesses are not here, as no hash of a
transaction covers them.
