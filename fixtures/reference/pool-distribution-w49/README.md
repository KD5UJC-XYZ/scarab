<!-- SPDX-License-Identifier: Apache-2.0 -->
# Stable and W49 pool distributions

The Haskell harness recorded ten cases from stable 11.1 (ledger `f649f975`) and fourteen from the W49 ledger. It measures snapshot pool distributions and the encoding and decoding of individual pool stakes. All ten stable rows are byte-identical to the [previous recording](../pool-distribution/README.md), including refusal inputs and results.

The W49 reference is cardano-node `2d43d1c5`, ledger `7e72138b`. The project generated
this corpus on December 8, 2026 using the Apache-2.0 Haskell reference. The
[provenance](provenance.json) records the immutable image and corpus digest.
The [oracle recipe](../../../scripts/oracle/pool-distribution/README.md) reproduces the measurements.
