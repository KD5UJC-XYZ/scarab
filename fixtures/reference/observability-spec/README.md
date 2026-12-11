<!-- SPDX-License-Identifier: Apache-2.0 -->
# The benchmarking team's performance observability specification

Four files of IntersectMBO/cardano-node (Apache-2.0), branch `mkarg/observability-spec`, at
`f96cc4d3d46286719a07985aebdd052c56675321` (draft 0.1 of 2026-11-04), copied byte for byte from
`bench/perf-observables-spec/`: the JSON Schemas of the log events a node writes for the cluster benchmarks, and
the specification's own example of a conforming log.

| file | upstream | contents |
|---|---|---|
| `envelope.schema.json` | `schema/` | one line: `at`, `ns`, `data`, `sev`, `thread`, `host` |
| `types.schema.json` | `schema/` | the types the payloads share |
| `observables.schema.json` | `schema/` | the payload of each namespace |
| `canonical.jsonl` | `examples/` | 26 events that conform |

`scripts/devnet/observability.py` reads the schemas to judge a log of Scarab's; `scripts/tests/test_observability.py`
runs it on the example. The specification is a draft: when it is revised, copy the files again and change the pin
here and in that script's docstring.
