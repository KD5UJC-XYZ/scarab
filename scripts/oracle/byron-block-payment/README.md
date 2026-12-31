<!-- SPDX-License-Identifier: Apache-2.0 -->
# A Byron block's payment in other encodings

**Status: Current** — optional offline reference oracle for
[#966](https://github.com/KD5UJC-XYZ/scarab/issues/966).

Build the [existing context-reference image](../plutus/context/README.md) first, then:

```sh
docker build -f scripts/oracle/byron-block-payment/Dockerfile -t scarab-byron-block-payment:local .
docker run --rm --network none --read-only scarab-byron-block-payment:local > /tmp/byron-block-payment.jsonl
cmp /tmp/byron-block-payment.jsonl fixtures/reference/byron-block-payment/cases.jsonl
```

`Main.hs` makes a payment and its keys from fixed seeds, writes it once for each of its CBOR heads with that head one size
longer, signs those bytes, reads the result as a block body's transaction is read (`ATxAux`), and runs the released `updateUTxO`
on it. The [fixture](../../../fixtures/reference/byron-block-payment/README.md) lists the fields and the scope. No network, node
or key is needed.
