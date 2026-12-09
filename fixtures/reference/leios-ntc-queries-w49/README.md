# W49 pool state and committee query answers

The Haskell ledger at `7e72138b` produced the 24 era-level query results in
[cases.jsonl](cases.jsonl). The source and executable identities, snapshot and genesis hashes,
extracted byte ranges, and checkouts used by the measured image are in [provenance.json](provenance.json).
The Haskell driver calls the functions used by the final W49 node (`2d43d1c5`) and consensus
(`d6856cd1`), then encodes each result at the era's lowest protocol version.

| Source | Epoch | Slot | Registered pools | With a voting key | Current / future seats |
| --- | ---: | ---: | ---: | ---: | ---: |
| Private devnet, last Conway block | 0 | 197 | 3 | 0 | 0 / 0 |
| Private devnet, first Dijkstra block | 1 | 207 | 3 | 0 | 0 / 3 |
| Public Musashi Dojo | 23 | 505431 | 140 | 140 | 140 / 140 |

Each snapshot supplies eight cases. Five query all pools, a restricted set, or the empty set,
varying the delegator flag. One requests the current and future committees. The remaining two
use a copy of the ledger state in memory in which the smallest pool retires in the next epoch
and has future parameters, once with delegators and once without. The oracle decodes the original
new-epoch state and verifies a byte-for-byte encode round trip before making these queries.

The cases capture result CBOR. The Scala suite compares all cases under node-to-client version
23, including their `GetCBOR` wrappers. A separate live smoke run exercised both commands with
the released W49a CLI. [Oracle commands](../../../scripts/oracle/leios-ntc-queries/README.md#final-w49-release)
and [live protocol evidence](../../../docs/compatibility/node-to-client.md#w49a-client-against-w49-servers).

The source packages are Apache-2.0. The private inputs came from disposable Haskell-only
devnet state, and the Musashi input is public testnet state. [Private chain](../../dijkstra-devnet-w49/README.md).
