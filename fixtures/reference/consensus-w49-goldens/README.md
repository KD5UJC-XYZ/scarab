# W49 consensus wire examples

The corpus retains 355 original Haskell golden files. Each TSV row gives the path under
`ouroboros-consensus-cardano/golden` and the hex of that entire file. To verify a row,
read that path at the pinned revision and compare its binary contents to the decoded hex.
The larger TSVs use gzip compression. [Upstream source and license](https://github.com/IntersectMBO/ouroboros-consensus/tree/d6856cd1ef9bf303cd73798f5aff6032f555c5d6/ouroboros-consensus-cardano/golden).

| File | Rows | Comparison |
| --- | ---: | --- |
| `queries.tsv` | 253 | Block and top-level request constructors, era indices and arguments |
| `blocks-headers-tips.tsv.gz` | 63 + 8 | Original block and header encodings and encoded ledger-tip answers |
| `ledger-config.cbor` | 1 | Dijkstra genesis subitem of the published V23 ledger configuration |
| `disk-states.tsv.gz` | 30 | Disk ledger states, chain-dependent states and extended states for Cardano and the two standalone eras |

The 30 disk examples include 16 Shelley-based ledger or extended states with populated inline
UTxO maps. The W49 snapshot importer reads those entries from a separate tables file. The
tests assert its specific inline-map refusal for these examples. The 14 other disk examples
exercise the two standalone protocols and the Cardano hard-fork codecs. Byron ledger payloads
are retained as opaque CBOR items.

The W49 configuration selects Cardano node-to-node version 2 and Cardano node-to-client
version 19 (wire version 23). The latter selects QueryVersion3, Byron version 1 and
Shelley version 15. Standalone examples enter the Cardano decoder in their corresponding
era envelope. Query request evidence covers decoding a supplied request. Local clients
can have additional version gates when they construct a request. W49 publishes `GetFuturePParams`
examples for the five eras before Conway and the standalone Shelley binding. Its decoder requires
the Conway governance dictionary and refuses all six.

The raw ledger configuration example is the Haskell
`cardano/QueryVersion3/CardanoNodeToClientVersion19/LedgerConfig` file. The comparison supplies
the same Dijkstra example that the Haskell test uses and checks its complete 24-field genesis.
The separate no-genesis case uses the built-in W49 configuration.

Copyright 2019–2023 Input Output Global Inc (IOG), INTERSECT 2023–2024.
[Upstream license](../../licenses/block-fetch-consensus-LICENSE) and
[notice](../../licenses/block-fetch-consensus-NOTICE) are retained with the fixtures.
