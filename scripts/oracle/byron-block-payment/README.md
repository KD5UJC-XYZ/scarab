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

## Whether a chain has such a payment

`scan.sh` reads the Byron chunks of a public network from Mithril's per-file archives through `scan.c`, which counts the
payments whose transaction is not in the canonical encoding. Each chunk
must have the SHA-256 that Mithril's aggregator publishes for the file; a chunk that is missing, cut short or another one fails
the run. It needs a network connection, `gcc`, `curl`, `jq`, `zstd` and GNU tar.
`WORK` is an empty directory for its files, about
160 MB while it runs, which the caller removes. Run on 2026-12-31:

| Command | Main blocks | Payments | Not canonical |
|---|---|---|---|
| `scan.sh release-mainnet 0 207 WORK` | 4,490,510 | 2,400,911 | 0 |
| `scan.sh release-preprod 0 3 WORK` | 45 | 0 | 0 |

`scan -f` reads one `[transaction, witnesses]` instead. Of the fixture's 47 it finds only `canonical` canonical.
