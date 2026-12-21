<!-- SPDX-License-Identifier: Apache-2.0 -->
# cardano-config resolution, as cardano-node 11.2.4's `config resolve` runs it

828 runs of `cardano-node config resolve --config <file>` of the unchanged official cardano-node 11.2.4 release
(`206291115de9cc2c6661827e60748468062f421b`), recorded on 2026-12-21 for
[#1002](https://github.com/KD5UJC-XYZ/scarab/issues/1002). The release links cardano-config 2.2.3.0
(`6ab54503e3ca6912cddb746185053b530b491a11`). The command reads the file as the node reads an envelope
configuration (`parseConfigurationFiles`), resolves it against its command line (`resolveConfiguration`) and prints
the result. Each document sits beside the example genesis files of cardano-config's `test/examples`, with no
credential file present: a credential flag names a path that does not exist, which resolution does not read.

`cases.jsonl` holds one case per line:
- `name`, `source` and `config`, the file name the command was given; the document itself is not repeated: an
  `examples/` or `node/` case's is the input of the case of the same group and name in
  [cardano-config-migrate](../cardano-config-migrate/README.md), a `repository/` case's is the file at its path with
  its `fileSha256`, an `override/` case's is its base example, and a `mutation/` case's is the example
  `all-sections` with the `mutation`'s `property` of its `section` set to its `value`, and an `edit/` or `peel/`
  case's is `all-sections` with each of its `edits` applied in order (the `value` at the `path`, each object on the
  way made if absent), run as `edited.json` beside the examples and the `files` the case names, with their text;
- `args`, the command line after the file;
- `exit`, `stderr`, its lines (the warnings, `Warning: ` and one per line, or the refusal), and `report`, the
  command's closing lines;
- `resolved`, the resolved configuration the command printed (YAML, read back as JSON), or `null`; a `mutation/`
  case keeps only its own section, which `kept` names.

| group | cases | what |
|---|---|---|
| `examples/` | 66 | every configuration of cardano-config's `test/examples`, as a relay and as a block producer |
| `node/` | 4 | cardano-node 11.2.4's mainnet configuration and testnet template, in both roles |
| `repository/` | 10 | the flat configurations of this repository's fixtures, in both roles |
| `override/` | 20 | `all-sections` and `grpc-tls-listener` under each command-line setting resolution reads: socket path, database path (whole, split, and the volatile half alone, which the command line refuses), non-producing, gRPC enabled, and each gRPC endpoint |
| `mutation/` | 584 | every property of the pinned schema in `all-sections` set to a string, a negative number, a fraction, an object, an array, a Boolean, `null` and 2^64 |
| `edit/section-shape/` | 40 | each section, and `HermodTracing`, given as a number, a string, an array, a Boolean and `null` |
| `edit/tracing/` | 4 | `HermodTracing` naming a missing file and a file, and inline options that trace-dispatcher refuses |
| `edit/hash/` | 4 | a genesis hash in upper case, short, of odd length and not hexadecimal |
| `edit/genesis/` | 22 | each genesis file, Dijkstra's with experimental hard forks on, given a wrong hash, missing, malformed and as `{}`; Byron's network magic required; Dijkstra's missing with the flag off |
| `peel/` | 74 | every schema property of `all-sections` set to `[1]`, then, run by run, the property each refusal names restored, so each run shows the next refusal in reading order, to the run that resolves |

`ResolveSuite` (node) reads every case. A section a case's run refused is refused by `Sections.read` in the same
words; a configuration the release resolved resolves through `Resolve.resolve` to the same sections, read back
with the sections' own codecs, with the same warnings; and one the release found inconsistent is refused with the
same violations. A refusal at a later step, of a genesis file, of the tracing options trace-dispatcher reads, or
of the command line, the suite leaves to the reading of those.

Replay or record with [run.py](../../../scripts/oracle/cardano-config-resolve/run.py) (`--replay`, `--record`), with
`--reference` naming a directory that holds clones of cardano-config and cardano-node as `git-cardano-config` and
`git-cardano-node`, and the image `cardano-reference-11.2.4:local` prepared as
[the reference image instructions](../../../docs/reference-image.md) say. Without a flag it checks the corpus against
its recorded digests offline.
