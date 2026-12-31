<!-- SPDX-License-Identifier: Apache-2.0 -->
# Payloads submitted to Byron's mempool

**Status: Current** — optional offline reference oracle for
[#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974).

Build the [existing context-reference image](../plutus/context/README.md) first, then:

```sh
docker build -f scripts/oracle/byron-mempool-payload/Dockerfile -t scarab-byron-mempool-payload:local .
docker run --rm --network none --read-only scarab-byron-mempool-payload:local > /tmp/byron-mempool-payload.jsonl
cmp /tmp/byron-mempool-payload.jsonl fixtures/reference/byron-mempool-payload/cases.jsonl
```

`Main.hs` makes a small network (three genesis keys, `k = 2`) and every payload from fixed seeds. It reads each payload, encodes the
value again as `decodeByronGenTx` does (ouroboros-consensus 82ecba32; those few lines are repeated in `canonicalise`), ticks the
state to the payload's slot and runs the released `applyMempoolPayload`. It then writes some of the payloads with one CBOR head at a
time longer than it needs to be, and records what they are read as. The
[fixture](../../../fixtures/reference/byron-mempool-payload/README.md) lists the fields and the scope. No network, node or key is needed.
