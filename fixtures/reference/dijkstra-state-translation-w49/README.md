<!-- SPDX-License-Identifier: Apache-2.0 -->
# Conway to Dijkstra on W49

The input is block 35 at slot 197, the last Conway block on the [reference devnet](../../dijkstra-devnet-w49/README.md). The Haskell oracle extracted bytes 117 through 12,253 (inclusive) from the [ledger snapshot](../../leios/state-w49/README.md). Conway decoded and re-encoded those bytes identically. The ledger translated the state using that devnet’s Dijkstra genesis. The resulting 16,646 bytes also round-tripped. The row includes each of the seven UTxO table outputs before and after translation. This measures the ledger translation before Dijkstra ticks or applies its first block.

The W49 reference is cardano-node `2d43d1c5`, ledger `7e72138b`. The project generated
this corpus on December 8, 2026 using the Apache-2.0 Haskell reference. The
[provenance](provenance.json) records the immutable image and corpus digest.
The [oracle recipe](../../../scripts/oracle/dijkstra-state-translation/README.md) reproduces the measurements.
