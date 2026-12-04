# Conway to Dijkstra devnet chain of rc-2026w49 (reference only)

Status: Current — the devnet chain of the Leios build re-pinned to the re-cut rc-2026w49 (#1573), for the suites
whose expectations follow that build: its Dijkstra headers are hashed as rc-2026w49 hashes them, its Dijkstra genesis
holds the 369-parameter PlutusV4 cost model and the multi-asset fee under `refInputsCostPerMultiAssetByte`.

A capture of the `devnet.py up-dijkstra` reference cluster, as [`../dijkstra-devnet`](../dijkstra-devnet/README.md)
is of rc-2026w44: a 3-pool network of the build the public Leios testnet runs, which starts in Conway and forks into
Dijkstra at epoch 1, with one Dijkstra transaction. Scarab took no part in the run. `../dijkstra-devnet` stays as it
is, the input of the suites that read it as they should (its README lists why it is kept). Read with
[docs/leios.md](../../docs/leios.md) and [the Leios fixtures](../leios/README.md).

Recorded on 2026-12-04 (the manifest's `capturedAt`), a re-recording the owner approved for the fixtures the w49
re-pin's known faults touch (asked 2026-12-04T05:45:13Z, answered 2026-12-04T05:46:14Z, #1573), with

```sh
python3 scripts/devnet.py --name fxw491 up-dijkstra       # returns once the transaction's block is immutable
python3 scripts/devnet.py --name fxw491 capture-dijkstra  # writes this directory from node 1's ImmutableDB
python3 scripts/devnet.py --name fxw491 down
```

## Reference

The image `ghcr.io/input-output-hk/ouroboros-leios/cardano-node-testnet:rc-2026w49`, run by digest
`sha256:eb2296ddbfad5a59ab7dff9c288bfc88ef2c6021b93e119dba181ee0eb32ff3f` (`scripts/devnet/dijkstra.py` pins it):
`cardano-node` 11.3.0.164 and `cardano-cli` 11.7.0.0 of cardano-node `78843ec2cf0b43fd323387224c60df66acc636c5`
(the exact `--version` lines are in `manifest.json`), which pins cardano-ledger `fa5547e6` and ouroboros-consensus
`34a515b8`; `docs/data/reference-pins.json` registers the node and the ledger.

## Cluster parameters

As `../dijkstra-devnet`: network magic 1082026, k = 5, f = 0.2, epochs of 200 slots of 0.1 s, every Shelley-based era
up to Conway from epoch 0, Dijkstra at epoch 1 (`TestDijkstraHardForkAtEpoch`), `ExperimentalHardForksEnabled`, the
Shelley genesis and the ledger at protocol 12.0 in both epochs, no governance action. The network comes from
`cardano-cli dijkstra genesis create-testnet-data` with the Alonzo, Conway and Dijkstra genesis files of the image as
specifications (the respun testnet's, which the image carries) and its Shelley genesis without funds, delegates and
stake; the node configuration is the image's with this network's genesis hashes, no `MinNodeVersion` and tracing to
stdout.

| Era | Blocks | First block | Notes |
|---|---|---|---|
| Conway | 0-31 | block 0, slot 0 | tag 7, 5-element blocks, empty |
| Dijkstra | 32-41 | block 32, slot 211 | tag 8, `[header, [txs, leios_cert, peras_cert]]`; block 38 (slot 243) holds the transaction |

The manifest's `eras` are tips `up-dijkstra` saw while polling, so its first Dijkstra entry is a later block than the
first Dijkstra block above; `firstDijkstraBlock` is taken from the capture. Its Conway entry, a block 0 at slot 37, is
a tip of node 1 that the chain then rolled back: the immutable chain's block 0 is at slot 0 (`blocks.tsv`).

## Files

As in `../dijkstra-devnet`, with the header hash of rc-2026w49:

| File | Contents |
|---|---|
| `blocks.tsv` | 42 blocks, contiguous from Origin to the third block after the transaction's, read from node 1's ImmutableDB chunk files. Columns: block tag, block number, slot, header hash, the `[tag, block]` in hex. A Conway header's hash is the Blake2b-256 of its original bytes; a Dijkstra header's the Blake2b-256 of its body's original bytes followed by its raw 448-byte KES signature (cardano-ledger fa5547e6 `libs/cardano-protocol/src/Cardano/Protocol/Leios/BlockHeader.hs:237-252`). |
| `headers.tsv` | The original header bytes of the last three Conway blocks and every Dijkstra block, as above with the header in the last column. Each header is also in its block. |
| `transaction.json` | The transaction as `cardano-cli dijkstra transaction sign` wrote it: a text envelope of type `Tx DijkstraEra` whose CBOR is the 3-element mempool form; in block 38 it is the 4-element block form, `is_valid` last. Its id is in `manifest.json`. |
| `manifest.json` | Image, binary versions, blocks per era, the first Dijkstra block, the transaction's id, block and slot, the plan, the protocol major per epoch, the cluster parameters and the SHA-256 of `blocks.tsv`. |
| `genesis/*.json` | The exact genesis files and node configuration the nodes read. `shelley-genesis.json` must stay byte-identical: the initial Praos nonce is its Blake2b-256 hash. |

`scripts/tests/test_devnet_dijkstra.py` checks that the files are what the capture code writes from the blocks, that
the chain is contiguous, that every header names the recorded hash of the block before it, and the transaction's
place and forms.

## Cross-check with the pinned ledger

Every block was decoded by the Leios testnet block oracle (`scripts/oracle/leios-testnet`) built with the cabal
project of cardano-node 78843ec2 (cardano-ledger fa5547e6, cardano-base 3446787a, CHaP of 2026-12-01T19:19:30Z) in
place of the committed one, each as a case of kind `block`: all 42 accepted, each with the same header hash as
`blocks.tsv`, and in block 38 the one transaction with the id in the manifest, valid. That build of the oracle and its
output are not kept here: the committed oracle still pins cardano-ledger 9df9f98c (#1573).

## Provenance and licence

Generated by this project from a throwaway local cluster of the published Leios testnet image
(input-output-hk/ouroboros-leios, Apache-2.0, not redistributed). The Alonzo, Conway and Dijkstra genesis files are
the image's as `create-testnet-data` writes them again; the chain, keys and other genesis content exist only for that
run. No signing key was copied. Raw run data and node logs are not published.
