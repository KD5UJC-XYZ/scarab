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

## Assertions and limits

[The consuming code](../scala/xyz/kd5ujc/scarab/plutus/scalus/ScalusThreeWayEvaluationSuite.scala) requires that Scalus
differs on exactly these rows. They are recorded defects of the library under evaluation, not expected ledger verdicts.

## Changes and reproduction

When a Scalus release changes a row, replace the file with the rows the suite reports and say in the pull request which
change of Scalus explains them, under the [project evidence process](../../../../docs/process.md).
