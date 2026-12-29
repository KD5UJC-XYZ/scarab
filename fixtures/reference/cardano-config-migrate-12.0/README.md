<!-- SPDX-License-Identifier: Apache-2.0 -->
# cardano-config `migrate`, as cardano-node 12.0.0 runs it

116 configuration documents, each run through `cardano-node config migrate -` of the unchanged official cardano-node
12.0.0 release (`d9ee5c7aae585c611c1f16111da100955451b998`), recorded on 2026-12-25 for
[#1979](https://github.com/KD5UJC-XYZ/scarab/issues/1979). The release links cardano-config 5.0.0.0
(`a0a47d43040c79d587846e0ff6a17d529e1245c8`), whose documents are of format version 5. `provenance.json` records the
image, the release's version line and the digest of the pin's schema.

The cases have the form, and the groups the meaning, of
[cardano-config-migrate](../cardano-config-migrate/README.md), which holds the verdicts of cardano-node 11.2.4 on
format 2; the examples, the test documents and cardano-node's configurations are those of the 5.0.0.0 and 12.0.0 pins.

| group | cases |
|---|---|
| `examples/` | 32 |
| `main-hs/` | 15 |
| `own/` | 36 |
| `own-12.0/` | 26: what format 5 changes. The transaction submission logic under its old and new names with its flat settings, the Dijkstra genesis moved from `Testing` to `Protocol`, the Leios age limits and Peras, a flat key its section states too, the order of the warnings, and a version past 5 |
| `node/` | 2 |
| `repository/` | 5 |

`Migrate12Suite` (node) reads every case as `MigrateSuite` reads those of 11.2.4. The documents of cardano-config and
cardano-node are under the Apache License 2.0 ([licences](../../licenses/README.md)).

Replay or record with [run.py](../../../scripts/oracle/cardano-config-migrate/run.py) `--release 12.0`, the image
`cardano-reference-12.0.0:local` and the clones that README names. Without another flag it checks the corpus against
its recorded digests offline.
