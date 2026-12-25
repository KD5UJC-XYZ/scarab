<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: verdicts outside the node (`ledger-engine`)

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-engine` in [compatibility.json](../data/compatibility.json). The [design](../design/ledger-engine.md) says what a session is and what the caller must hold.

## Status as recorded

implemented: `submit` runs the rule the reference's mempool runs (MEMPOOL in Conway, LEDGER before it) and `inBlock` runs LEDGER, on the transaction's own bytes, with the rules, the reader and the Plutus release the node uses for the same reference build

## Evidence

- **Against the reference:** `LedgerEngineDugiteSuite` puts the Dugite Conway LEDGER vectors to `inBlock` from their original bytes: 932 cases, 930 decoded, 839 accepted with the recorded state after, 91 refused.
- **Against the callers of the same rules, so a regression check and no evidence about the reference:** `LedgerEngineCorpusSuite` compares both entry points with the ledger-rules report's judgment and the node's mempool run on Amaru's 368 ledger-rules cases, and `LedgerEngineReaderSuite` compares the reader with the node's.
- `SessionSuite` (the states, slots and histories that are refused), `LedgerEngineSuite` (both entry points, among them the Plutus release of the build and Alonzo's extension of the history), `OutcomeMappingSuite` (what is a refusal and what is no verdict) and `EngineAccessSuite` (what a Scala caller cannot build).

## Explicitly unchecked or unconfirmed

- Byron and Dijkstra are not covered: a session is of an era from Shelley to Conway.
- Every Dugite environment has index 0, and its refusals record no failure names. No reference corpus covers the eras before Conway through this module.
- The Amaru cases are not in the repository, so CI reports that test as skipped ([#294](https://github.com/KD5UJC-XYZ/scarab/issues/294)).
- A session cannot tell that an account, pool or representative was left out of the state, that a release-layout state was not ticked to the slot, or that the history is shorter than the reference's forecast.
- What the node checks around the ledger's judgment is not in the module: the measurement of a transaction and the correction of a peer's validity flag.
