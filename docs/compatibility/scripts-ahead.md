<!-- SPDX-License-Identifier: Apache-2.0 -->
# Plutus scripts collected and evaluated ahead of the selection worker (#1499)

Part of the [compatibility matrix](../compatibility.md); the register entry is `scripts-ahead` in [compatibility.json](../data/compatibility.json).

## Status as recorded

Implemented as an Optimisation (REF-6), approved on 2026-11-27 for [#1499](https://github.com/KD5UJC-XYZ/scarab/issues/1499) item 4. The speculator collects and evaluates the Plutus scripts of the blocks waiting in the add-block queue, on threads of its own. The rules of the eras from Alonzo to Conway take a kept collection only where it is their own collection: equal inputs and the same answers of the clock. The evaluator takes a kept result only for an equal request. Verdicts, budgets, traces, refusals, events and observations do not change; only when a script is collected and evaluated does. Design: [parallel Plutus](../design/parallel-plutus.md#scripts-collected-and-evaluated-ahead-of-the-worker).

## Evidence

- **Equivalence, flat rules.** `ScriptsAheadSuite` applies recorded preprod script transactions (`PreparedBlockFixture`) through the flat rules with what was kept and without it, serially and through four workers, and compares state, refusals and every phase-2 observation. Schedules:
  - all found;
  - an input made by an earlier queued block;
  - an input changed, as after a rollback;
  - parameters changed at an epoch boundary;
  - another era history;
  - failing scripts with either validity flag;
  - collections taken without results.
- **Flat rules.** `ScriptsAheadKeySuite` changes any set of the parts of the flat rules' inputs (`Phase2.Inputs`) and their clock, in a property: the rules get the collection of their own inputs, and take the kept one only where nothing changed (`Phase2.collected`). Since #1586 the node applies Alonzo and Babbage blocks with their era rules, so no block it applies with the flat rules holds a Plutus script; the flat rules' hook stays with them while they remain (#85).
- **Alonzo and Babbage.** `AlonzoBbodySuite` and `BabbageBbodySuite` collect the blocks of the V1-context submissions the reference accepted with the speculator's own collector (`ScriptsAheadEras.eraCollection`), through the clock the era's LEDGERS annotates through, and apply them through the era's run with those contexts kept: the same result serially and through the prepared plan, and no script evaluated anew.
- **Conway.** `ScriptsAheadKeySuite` collects a scripted Conway block with the speculator's own collector and applies it through Conway's era run. The key's every part (the outputs, the transaction, the protocol version, the cost models, the clock's answers and the scripts used as resolved) is changed alone. `ContextInputsSuite` covers the scripts used, compared strictly. `ScriptsAheadSameSuite` holds the comparison of requests to `==`.
- **Mutation checks.** Each part of the key was dropped from the comparison in turn, and each change fails a test.
- **Scenarios.** The relay, restart and e2e devnet scenarios pass. With the node at four processors, the e2e scenario's rules took the speculator's collections.

## Explicitly unchecked or unconfirmed

Not measured on mainnet by this change's author:
- the hit rate;
- the cost of a hit on mainnet contexts (the full key was measured on recorded Preview and preprod transactions; mainnet transactions were compared alone);
- why results were abandoned on the probe (`scarab_plutus_ahead_reached_total` says where each block's speculation was).

Not tested: a recorded scripted window speculated and applied through `MirrorRules` (#1499 item). Not speculated: Dijkstra blocks of the Leios build. The thread count is unchanged: a quarter of the processors, at most two, and none below four, so the devnet's two-processor node does not speculate.
