<!-- SPDX-License-Identifier: Apache-2.0 -->
# cardano-config resolution, as cardano-node 12.0.0's `config resolve` runs it

331 runs of `cardano-node config resolve --config <file>` of the unchanged official cardano-node 12.0.0 release
(`d9ee5c7aae585c611c1f16111da100955451b998`), recorded on 2026-12-25 for
[#1979](https://github.com/KD5UJC-XYZ/scarab/issues/1979). The release links cardano-config 5.0.0.0
(`a0a47d43040c79d587846e0ff6a17d529e1245c8`).

The cases have the form, and the groups the meaning, of
[cardano-config-resolve](../cardano-config-resolve/README.md), which holds the runs of cardano-node 11.2.4; the
documents are those of [cardano-config-migrate-12.0](../cardano-config-migrate-12.0/README.md).

| group | cases |
|---|---|
| `examples/` | 64 |
| `node/` | 4 |
| `repository/` | 10 |
| `override/` | 20 |
| `mutation/` | 56: the properties whose schema differs from 2.2.3.0's, alone; the others are recorded for 11.2.4 |
| `edit/section-shape/` | 50 |
| `edit/tracing/` | 4 |
| `edit/hash/` | 4 |
| `edit/genesis/` | 21 |
| `edit/12.0/` | 21: the submission logic and its bounds, the Leios age limits and theirs, Peras, prepared forging, and a Dijkstra genesis named under `Testing` |
| `peel/` | 77 |

`Resolve12Suite` (node) reads every case as `ResolveSuite` reads those of 11.2.4, with what that leaves out.

Replay or record with [run.py](../../../scripts/oracle/cardano-config-resolve/run.py) `--release 12.0`, the image
`cardano-reference-12.0.0:local` and the clones that README names. Without another flag it checks the corpus against
its recorded digests offline.
