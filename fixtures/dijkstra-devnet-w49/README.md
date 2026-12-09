# Conway to Dijkstra on the W49 reference build

The three-pool private Haskell cluster generated these 49 consecutive immutable blocks on
2026-12-08. It ran the final rc-2026w49 node and CLI at
`2d43d1c55d653dcdea665f638d24bc5a5349391a`. The [manifest](manifest.json) records the image
digest, versions, chain digest, genesis plan and transaction ID. This is an independent run from the
[W44 chain](../dijkstra-devnet/README.md). Both have a 200-slot epoch, 100 ms slots, security
parameter 5, active-slot coefficient 0.2 and testnet magic 1082026.

| Era | Blocks | Boundary point |
| --- | --- | --- |
| Conway | 0–35 | Last block at slot 197, `fd8936aaba42c54cae49cff2ad775dac79a5263f97dfbce3866875d5ea3879d6` |
| Dijkstra | 36–48 | First block at slot 207, `ca62ec534c4af70f3a974dd8d51a36bf63188e17965ff6b333a824c35a1a9695` |

The fork starts at slot 200. The CLI's periodic tip poll first saw Dijkstra at block 37, slot 208.
The boundary points above come from the ImmutableDB and agree with the reference ledger snapshots.
Block 40, slot 228 contains the signed payment in [transaction.json](transaction.json).

`blocks.tsv` contains the original serialized blocks from Origin. `headers.tsv` contains the
last three Conway headers and all subsequent Dijkstra headers. Under this reference release the
Conway point hashes the encoded header. The Dijkstra point hashes the original encoded header
body followed by the raw KES signature. Each successor's signed previous-hash field checks the
calculated point of its predecessor. `LeiosHeaderChainSuite` checks every recorded point and
validates the 49 headers from this chain's genesis, including the leader thresholds and epoch
nonce change at the hard fork. See [the pinned ledger](https://github.com/IntersectMBO/cardano-ledger/blob/7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f/libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs#L237-L252).

To reproduce the chain shape from a fresh checkout, use a private run name and output directory.

```sh
python3 scripts/devnet.py --name example-w49 up-dijkstra --blocks-after 8
python3 scripts/devnet.py --name example-w49 capture-dijkstra --blocks-after 8 --out /tmp/example-w49-chain
python3 scripts/devnet.py --name example-w49 down
```

The original run also retained a snapshot at each immutable block with an aggressive LedgerDB
snapshot policy. Its exact public configuration is in `genesis/config.json`. Fresh genesis keys
and leader draws change block and transaction identities on each run. The Haskell reference image
supplied the Alonzo, Conway and Dijkstra genesis templates (Apache-2.0). The local cluster generated
the keys and initial funds. Only public genesis, configuration, blocks and the signed test payment
are included.
