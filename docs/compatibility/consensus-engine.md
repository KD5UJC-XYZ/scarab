<!-- SPDX-License-Identifier: Apache-2.0 -->
# Consensus: headers and forks outside the node (`consensus-engine`)

Part of the [compatibility matrix](../compatibility.md); the register entry is `consensus-engine` in [compatibility.json](../data/compatibility.json). The [design](../design/consensus-engine.md) says what a selection and a candidate are and what the caller must hold.

## Status as recorded

implemented: `Candidate.extend` runs the header rules the node runs, on the header's own bytes, from the ledger the caller gives, and `Selection.compare` is the reference's comparison of two chains by their headers, with no Peras weights. Shelley to Conway, in the builds 11.1 and 11.2

## Evidence

- **Against the reference:** `RecordedStatesSuite` starts from the first chain-dependent state cardano-node 11.1.3 answered on the era-walking chain of `fixtures/chain-dep` and extends it by the 739 headers after it. All are valid, and the state is the reference's, byte for byte, at the other 42 recorded points. It also starts from each recorded state and reaches the next.
- **Against chains others made:** `RecordedHeadersSuite` finds valid the first 20 blocks of Preview, from Origin, the Shelley-based blocks of `fixtures/eras` after the first, which the reference forged, and the 23 of preprod after its first Shelley block. It compares the states with the node's own block rules, which is a regression check and no evidence about the reference.
- **Against the reference's source, with no recorded verdict:** `RefusedHeadersSuite` signs headers again after a change, in each of the six eras, with one of 13 or 14 parts wrong and with every pair of those, and expects the failure the reference meets first. `ForecastSuite` has the range of a forecast and the era and limits it gives; `SelectionSuite` the forks, rollbacks and preferences.
- `NoVerdictSuite` and `OutcomesSuite` (what is a refusal and what is no verdict), `ContextSuite` (the configurations and checkpoints that are refused) and `ConsensusEngineAccessSuite` (what a Scala caller cannot build). A property of `SelectionSuite` compares the preference with `ChainSelection.decide`, the node's own: a regression check.

## Explicitly unchecked or unconfirmed

- Byron, the handover to Shelley and Dijkstra are not covered yet: a header of either era gets no verdict, and a selection does not start in them ([#2024](https://github.com/KD5UJC-XYZ/scarab/issues/2024)). The first Shelley block after a Byron span is therefore not judged.
- No reference verdict is recorded for an altered header. One would need a program linked against ouroboros-consensus.
- No recorded chain has a fork, so the preference between two chains rests on the reference's source.
- A header whose slot is before the ledger's block is refused by the envelope alone, in its order: the number, then the slot. There is no verdict where the check reached needs the successor of the parent's number or slot and that is the last of 64 bits. The reference has no forecast there, and its client asks for none.
- Under a ledger whose forecast is in an era before the parent's, a header the envelope refuses, for its era too, stays refused, as the reference checks that first. Any other header gets no verdict, whatever its own faults.
- A ledger that throws while the check is prepared gives no verdict, also for a header the envelope would refuse.
- The engine cannot tell that a ledger is the one its chain produces, that its pools' shares and keys and its genesis delegations could come from a chain, that its count of blocks after the voting deadline is right, or that a checkpoint is a real one.
- It judges headers only: a body's hash and size, and the clock, are the caller's.
