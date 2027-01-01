<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: verdicts outside the node (`ledger-engine`)

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-engine` in [compatibility.json](../data/compatibility.json). The [design](../design/ledger-engine.md) says what a session is and what the caller must hold.

## Status as recorded

implemented: `submit` runs the rule the reference's mempool runs (MEMPOOL in Conway, LEDGER before it) and `inBlock` runs LEDGER, on the transaction's own bytes, with the rules, the reader and the Plutus release the node uses for the same reference build. In Byron `submit` runs the rule of the payload's kind (a payment, a delegation certificate, an update proposal or a vote) on its canonical encoding, and `inBlock` runs a block's payment on its own bytes. In Dijkstra `submit` runs MEMPOOL and `inBlock` LEDGER, under the Leios build and 12.0, the two whose node enters the era; 11.1 and 11.2 have no session there

## Evidence

- **Against the reference:** `LedgerEngineDugiteSuite` puts the Dugite Conway LEDGER vectors to `inBlock` from their original bytes: 932 cases, 930 decoded, 839 accepted with the recorded state after, 91 refused.
- **Against the reference, Byron:** `ByronEngineReferenceSuite` replays 94 payloads of the four kinds, of which the released decoder refuses 3 and the released `applyMempoolPayload` judges 91: the canonical bytes, the id, the verdict, the error's constructor and the outputs, delegation and update state after. `ByronEngineRecordedSuite` puts recorded payments of mainnet and preprod's proposals and votes to the engine; `ByronEngineOutcomeSuite` has what is no verdict.
- **Against the reference, Dijkstra:** `DijkstraEngineReferenceSuite` replays 238 cases measured on the ledgers of the Leios build (cardano-ledger 8261c3ff) and of 12.0, each through both entries: the verdict, the encoded failures in order and the whole state after. `DijkstraEngineNodeSuite` has the one payment of a reference devnet's Dijkstra chain.
- **Against the callers of the same rules, so a regression check and no evidence about the reference:** `LedgerEngineCorpusSuite` compares both entry points with the ledger-rules report's judgment and the node's mempool run on Amaru's 368 ledger-rules cases, and `LedgerEngineReaderSuite` compares the reader with the node's. `DijkstraEngineNodeSuite` compares `submit` with the node's pool on every case of the Dijkstra fixture.
- `SessionSuite` (the states, slots and histories that are refused), `LedgerEngineSuite` (both entry points, among them the Plutus release of the build and Alonzo's extension of the history), `OutcomeMappingSuite` and `DijkstraEngineOutcomeSuite` (what is a refusal and what is no verdict) and `EngineAccessSuite` (what a Scala caller cannot build).

## Explicitly unchecked or unconfirmed

- Dijkstra: the text in the failure of a PlutusV4 script differs from the reference's, as in the node ([item of #796](https://github.com/KD5UJC-XYZ/scarab/issues/796#issuecomment-8289561715)), and the comparison leaves it out but for the cause; so it does the hash cabal gives a package in the text of a slot past the horizon. An endorser block's transactions, Leios votes and a block's own limits are not in the module.
- Byron: no capture of a submission to a Byron node exists, so `submit` rests on the oracle; the fields inside an error are not compared; `2k`, `4k` and the start of Shelley wrapping at 64 bits are read from the source.
- Every Dugite environment has index 0, and its refusals record no failure names. No reference corpus covers Shelley to Babbage through this module.
- The Amaru cases are not in the repository, so CI reports that test as skipped ([#294](https://github.com/KD5UJC-XYZ/scarab/issues/294)).
- A session cannot tell that an account, pool or representative was left out of the state, that a release-layout state was not ticked to the slot, or that the history is shorter than the reference's forecast.
- What the node checks around the ledger's judgment is not in the module: the measurement of a transaction and the correction of a peer's validity flag.
