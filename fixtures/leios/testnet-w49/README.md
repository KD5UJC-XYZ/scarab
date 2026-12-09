<!-- SPDX-License-Identifier: Apache-2.0 -->
# Musashi W49 public chain samples

These public blocks and headers came from a Haskell relay running node `2d43d1c5`,
ledger `7e72138b` and consensus `d6856cd1`. They were read from closed ImmutableDB chunks
on December 8, 2026. The first 50 headers start in Conway. The eight Dijkstra successors
of the [slot 505,431 snapshot](../state-w49/README.md) start at block 24,190.

`headers-from-origin.tsv` and `headers-after-505431.tsv` contain the HFC era index,
block number, slot, point hash and ChainSync header envelope. The envelope wraps the
original ImmutableDB header as `[era, tag24(bytes)]`. `blocks.tsv` holds blocks 0, 1,
24,190, 24,192, 24,193 and 24,194 in their original disk encoding. Extract the first two chunks
and chunks 467 and 468 of the W49 reference ImmutableDB, select those block numbers and
use the hash rule documented for the [same reference release](../../dijkstra-devnet-w49/README.md).
Every adjacent pair was checked against the successor's signed previous-hash field.

The six files under `config/` come from the [published Musashi environment](https://book.play.dev.cardano.org/environments-pre/leios/).
All five genesis file SHA-256 digests matched the relay's files. The corresponding release
image also bundles development genesis files with different initial conditions.
The samples contain public testnet data. The node and network configuration are Apache-2.0.
