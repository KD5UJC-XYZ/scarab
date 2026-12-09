<!-- SPDX-License-Identifier: Apache-2.0 -->
# Genesis fields

**Status: Current** — optional offline reference oracle for [#497](https://github.com/KD5UJC-XYZ/scarab/issues/497).

Build the [existing context-reference image](../plutus/context/README.md) first, then:

```sh
docker build -f scripts/oracle/genesis-fields/Dockerfile -t scarab-genesis-fields497-oracle:local .
python3 scripts/oracle/genesis-fields/run.py            # offline: the generated cases and the base files match the fixture
python3 scripts/oracle/genesis-fields/run.py --replay   # run the image (no network, read-only) and compare every verdict
python3 scripts/oracle/genesis-fields/run.py --record   # rewrite the fixture and its provenance
```

Before recording or replaying, the runner resolves the local tag to an immutable Docker image ID.
It checks the image's `Main.hs` against the checkout, then compiles and links it in an empty
temporary directory. It checks the fresh GHC interface's source fingerprint and matches its package
IDs to the versions and archive hashes in Cabal's plan. The verdict run mounts that directory
read-only and runs the freshly linked executable in the same image. A rebuilt image can have a different ID.
Pass `--image TAG` to select a local build. Each invocation reads the selected base files once
and uses that inventory and those bytes for case generation, execution and provenance. The
offline check verifies the recorded package pins, program and base hashes, case count and case
definitions. Replay also compares the image's program digest directly to the recorded one.

`Main.hs` applies the released `FromJSON` instances for Shelley, Alonzo and Conway to the 87
whole genesis files selected by `SETS` and the refusal corpus in `run.py`. Another 240 cases
change one field in a preview, devnet or Leios file. A refusal keeps aeson's error. A Shelley
acceptance keeps the decoded protocol parameters and update quorum. The
[provenance](../../../fixtures/reference/genesis-fields/provenance.json) identifies the individual
package versions and revisions. The [fixture](../../../fixtures/reference/genesis-fields/README.md)
describes the cases.
