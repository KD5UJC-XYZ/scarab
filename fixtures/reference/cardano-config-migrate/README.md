<!-- SPDX-License-Identifier: Apache-2.0 -->
# cardano-config `migrate`, as cardano-node 11.2.4 runs it

91 configuration documents, each run through `cardano-node config migrate -` of the unchanged official cardano-node
11.2.4 release (`206291115de9cc2c6661827e60748468062f421b`), recorded on 2026-12-21 for
[#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002). The release links cardano-config 2.2.3 (`^>= 2.2.3`); the
schema its `config schema` prints is byte for byte the one of cardano-config at
`6ab54503e3ca6912cddb746185053b530b491a11`, the pinned 2.2.3.0. `provenance.json` records the image, the release's
version line and that schema's digest. The command is the one the node's configuration reader runs on every
document before reading it (`parseConfigurationFiles`), with two checks of its own: it refuses a declared version
past the current one in its own words, and it ends with a line saying what it wrote.

`cases.jsonl` holds one case per line:
- `name` and `source`: where the document comes from;
- `input`, the document, or `file`, a configuration of this repository by path with its `fileSha256`;
- `exit`, `output` (the migrated document, `null` when refused) and `stderr`, its lines: one `Warning: ` line per
  warning `migrate` returned, in order, then the closing line; or the refusal;
- `again`, for a document that migrated: the command run on its own output (`sameOutput` when it left it unchanged,
  as it did for every case recorded);
- `resolve`: the standard error of `cardano-node config resolve --config` on the same document, beside the example
  genesis files of cardano-config's `test/examples` (a repository configuration in its own directory). The reader
  runs first there, so its refusal, or the warnings it returns, open that output.

| group | cases | from |
|---|---|---|
| `examples/` | 33 | every configuration document of cardano-config's `test/examples` at the pin; its genesis files and its tracing sub-file are not configurations |
| `main-hs/` | 15 | the documents cardano-config's `test/Main.hs` builds for its `migrate` cases, and `version1-renames.json` with the numeric override its `withNumericOverride` sets |
| `own/` | 36 | this exporter's: the order of the reshape's merges, scoped renames, `Protocol` as a string and as a section, tracing keys beside `HermodTracing`, the version and `MinNodeVersion` annotations, sections that name files (one in non-ASCII text), every property of the schema flat at the top level, and documents that are not objects |
| `node/` | 2 | cardano-node 11.2.4's `configuration/cardano/mainnet-config.json` (an envelope) and `testnet-template-config.json` |
| `repository/` | 5 | the flat configurations of `fixtures/mainnet`, `preprod`, `preview`, `dijkstra-devnet` and `leios/testnet` |

`MigrateSuite` (node) reads every case. A document the command migrated gives the same document and the same
warnings through `Migrate.migrate`, and its output migrates as the command's did; a refusal has the command's
words. Through `ConfigFile.read` each document is refused as `config resolve` refuses it, or read with the warnings
it printed. YAML documents are not in the corpus: the reference reads YAML, Scarab's node does not yet (#1002).

Replay or record with [run.py](../../../scripts/oracle/cardano-config-migrate/run.py) (`--replay`, `--record`), with
`--reference` naming a directory that holds clones of cardano-config and cardano-node as `git-cardano-config` and
`git-cardano-node`, and the image `cardano-reference-11.2.4:local` prepared as
[the reference image instructions](../../../docs/reference-image.md) say. Without a flag it checks the corpus against
its recorded digests offline.
