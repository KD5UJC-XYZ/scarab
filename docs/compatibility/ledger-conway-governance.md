<!-- SPDX-License-Identifier: Apache-2.0 -->
# Ledger: Conway governance

Part of the [compatibility matrix](../compatibility.md); the register entry is `ledger-conway-governance` in [compatibility.json](../data/compatibility.json). The three sections below are the cells of the former matrix row, unchanged.

## Status as recorded

implemented: proposals, votes, ratification, enactment, DRep pulser, guardrails, committee

## Evidence

unit/property (Ratify, ConwayGovernance suites); devnet soak/e2e compares proposals, votes, committee and committee state, constitution, DRep stake distribution and ratify state; `soak --governance-extended` (44/44 matched, epochs 0 to 18, every stage reached) drives, against the reference: SPO default votes after the bootstrap phase (pool reward accounts delegated to always-abstain, always-no-confidence and a DRep key; of two competing hard forks only the one with two voting pools is enacted, a no-confidence action is enacted on default votes alone, of three committee updates only one is), the committee term limit (an update with a term beyond `committeeMaxTermLength` that every body accepts is never enacted), a member that expires, `committeeMinSize` raised inside a ratification run and a withdrawal that stays unratified once the member has expired, a treasury withdrawal paid into a script reward account and withdrawn with the Rewarding purpose, a script DRep (Cert and Voting purposes), unelected committee voters refused at protocol 11; Preview governance fixtures and sync

Dated evidence (2026-11-14): adding a proposal whose id is already stored replaces that entry where
it stands, as `runProposalsAddAction` adds with `OMap.||>` (cardano-ledger f649f975,
`Conway/Governance/Proposals.hs:310-312`; `libs/cardano-data/src/Data/OMap/Strict.hs:192-205`), where
it was appended a second time before (#970). `RatifySuite` pins the replacement and its position. Valid
transactions cannot reach it: a proposal's id is its transaction's id and an index.

Dated evidence (2026-12-11): Conway's EPOCH enacts on Conway's typed proposals, as Dijkstra's does (#85):
`proposalsApplyEnactment`, `returnProposalDeposits`, `updateNumDormantEpochs` and the proposals' `gasDeposit` in
`totalObligation` (cardano-ledger f649f975, `Conway/Rules/Epoch.hs:269-371`,
`Conway/Governance/Proposals.hs:485-556`), the node's record read and written back at the rule's edges.
`ConwayEpochEnactSuite` checks that the state after the rule equals the one the flat rule it replaced gives, over
random forests of proposals of every purpose with votes, on the state SNAP and POOLREAP leave and across HARDFORK
to 10 and 11: the proposals and roots, the accounts after the refunds, the treasury, the deposit pot, the dormant
epochs, the committee state, the DReps and the pools.

`UpstreamGovernanceFunctionalSuite` checks the lawful Conway GOV judgments, the standalone RATIFY capture cases, and a two-boundary `ConwayEpoch.sts` run seeded from the pinned `ratify-native-positive` RATIFY capture (epochs 902–903), independently verifying enacted proposal removal, `PrevIds` roots against `expected.enact.prevIds`, governance fields (`committee`, `constitution`, `curPParams`) against `expected.enact`, the `582,000,000`-lovelace deposit pot after refund, and the return-account/treasury refund.

## Explicitly unchecked or unconfirmed

the `Proposing` script purpose (guardrails script) is not driven; an unregistered pool reward account is covered by unit tests only (all three devnet pools are registered); committee thresholds other than 1/2 and several simultaneous members expiring are not driven; the mempool refusal of unelected voters before protocol 11 is a unit test only; when a proposal replaces a stored one of the same id, the reference also resets the replaced action's children in its proposal graph (`Proposals.hs:320-333`), which Scarab, deriving children from the previous actions its proposals name, does not model (unreachable through valid transactions)
