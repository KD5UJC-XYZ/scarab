<!-- SPDX-License-Identifier: Apache-2.0 -->
# Known differences of Scalus from the reference

**Status: Current fixture contract.**

`genesis-cost-models-diffs.jsonl` lists the observations of
[`genesis-cost-models`](../../../../fixtures/reference/genesis-cost-models/README.md) on which Scalus differs from the
reference, one row each: `id` is `script|model`; `stage`, `cpu` and `memory` are the reference's; `scalusStage`,
`scalusCpu` and `scalusMemory` are what Scalus gave. Scalus 1.5.0 and `1.5.0+339-86b3bfa6-SNAPSHOT` give the same rows.

## Provenance and identity

Scalus's side is the output of the consuming suite; the reference's side is copied from the corpus.
Repository-wide fixture names and SHA-256 identities are pinned by `scripts/check_test_coverage.py`; those identities
detect changes and do not independently certify the expected outcomes.

The corpus records what unchanged Plutus 1.70.0.0 gave, and the suite runs Scalus; both are Apache-2.0. The rows hold
names, stages and budgets only, no program and no source of either, and are distributed under this project's Apache-2.0
license.

## Assertions and limits

[The consuming code](../scala/xyz/kd5ujc/scarab/plutus/scalus/ScalusThreeWayEvaluationSuite.scala) requires that Scalus
differs on exactly these rows. They are recorded defects of the library under evaluation, not expected ledger verdicts.

## Changes and reproduction

When a Scalus release changes a row, the suite fails. Each run writes its rows to
`plutus-scalus/target/genesis-cost-models-diffs.jsonl`, over those of the run before.

1. Run the suite with the release and with the snapshot, and copy the written file aside after each run.
2. If the two copies agree, replace the file in this directory with one of them. If not, give each lane its own
   file here and change the suite, which reads this one file for both, to read the file of its lane.
3. Correct the counts the suite pins, for each lane if they differ.
4. Run `python3 scripts/check_test_coverage.py --refresh-fixtures` to record the SHA-256 of what changed.
5. Run the suite with both again; both must pass.
6. Say in the pull request which change of Scalus explains the difference, under the
   [project evidence process](../../../../docs/process.md).
