<!-- SPDX-License-Identifier: Apache-2.0 -->
# W49 reference ledger snapshots

The Haskell node at `2d43d1c55d653dcdea665f638d24bc5a5349391a` wrote these states with
ledger `7e72138b` and consensus `d6856cd1`. The deployed image digest was
`sha256:40f490ff4620b437f104ec26690720bcb636883ffcbcb1a305e6e3ceb90f1be4`.
All four are original version-2 Haskell extended ledger states. The older version-1
[captures](../state/README.md) document the previous release.

| Network and era | Block | Slot | SHA-256 of the state |
| --- | ---: | ---: | --- |
| Private devnet, last Conway | 35 | 197 | `54af67ca5c29e5e514efebb65b0ee398ae71d5dd247e04d1ea237c7fa23f4622` |
| Private devnet, first Dijkstra | 36 | 207 | `a47f0a104377c42a1e2946307ecf95cbfaca2a7b9df8cee38d9f6d3c29b6827a` |
| Private devnet, second Dijkstra | 37 | 208 | `1bc58cc8b4a6e72c7c38209679fec4c932abf7e4426a2305618c00756b55146d` |
| Musashi, Dijkstra epoch 23 | 24,189 | 505,431 | `a6166dea389030739a03bf8d7621ca5d60ae24d19af335e32a38182b1818db35` |

The [private chain](../../dijkstra-devnet-w49/README.md) supplies the corresponding blocks,
genesis and exact node configuration. The three-pool reference cluster ran on December 8, 2026
with a snapshot at each immutable block. Its `LedgerDB.Snapshots` configuration used
`SnapshotInterval=1`, `NumOfDiskSnapshots=400` and zero for `SlotOffset`, `RateLimit`,
`MinDelay` and `MaxDelay`. Copy the `state`, `tables` and `meta` files from the three adjacent
ledger directories that straddle slot 200. Each state's ledger and header tip identify the
corresponding ImmutableDB block. Check the two component CRC-32s in the order state, tables
against their combined checksum in `meta`. Fresh runs generate different pool keys and tips.

The public state was read from a following Haskell node on December 8, 2026 at 23:26 UTC.
Its point hash is `f84c073be19118a95d48bd7a9997e1f1b65fc68b144c7bf29eca510388cc5176`.
The [public chain samples and network configuration](../testnet-w49/README.md) identify the
respinned network. This state contains 140 registered pools with voting keys, 132 issuer
counters and an announced endorser block. The public fixture contains only the state file.

`LeiosLayoutSuite` and `DijkstraEpochStateSuite` check the decoded values and re-encoded
bytes. Run the independent file comparison in the project build environment with
`tools/runMain xyz.kd5ujc.scarab.node.tools.LeiosStateRoundTripMain` followed by the
state paths. The private fixtures were generated for the project and the public
fixture contains public testnet ledger data. The reference implementation is Apache-2.0.
