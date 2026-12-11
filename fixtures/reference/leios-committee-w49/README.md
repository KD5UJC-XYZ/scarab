<!-- SPDX-License-Identifier: Apache-2.0 -->
# W49 Leios committee selection

The 39 Haskell cases cover snapshot decoding, committee selection, rotation and KES key age. The examples use the [public verification keys and proofs](../../leios/bls/devnet-pools-w49.tsv) in the W49 encoding. The harness constructs the inputs and records the upstream results, including refusals. It does not run a whole epoch transition.

The W49 reference is cardano-node `2d43d1c5`, ledger `7e72138b`. The project generated
this corpus on December 8, 2026 using the Apache-2.0 Haskell reference. The
[provenance](provenance.json) records the immutable image and corpus digest.
The [oracle recipe](../../../scripts/oracle/leios-committee/README.md) reproduces the measurements.
