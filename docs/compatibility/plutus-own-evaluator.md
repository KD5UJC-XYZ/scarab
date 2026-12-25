<!-- SPDX-License-Identifier: Apache-2.0 -->
# Plutus: Scarab's own evaluator

Part of the [compatibility matrix](../compatibility.md); the register entry is `plutus-own-evaluator` in [compatibility.json](../data/compatibility.json).

## Status as recorded

partial (I2, [#43](https://github.com/KD5UJC-XYZ/scarab/issues/43), [ADR 0027](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md)):
the `uplc` module is the node's default and forging Plutus evaluator
([ADR 0027, amendment of 2026-11-13](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-11-13-the-own-evaluator-forges)
and [amendment of 2026-12-14](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-12-14-re-adopting-scalus-as-an-opt-in-compatible-second-vm)).
It evaluates phase 2 and admits scripts in the block rules, the mempool and the forger, and evaluates
protocol 12 and later as plutus 1.71.0.0 does ([Plutus at protocol 12](plutus-v4-dijkstra.md), #1099).
Unmodified upstream Scalus `1.5.0` (`plutus-scalus`) is available as an opt-in, evaluation-only second VM
behind `--plutus-vm scalus` (`--plutus-vm scarab` is the default; [flags](../running/flags.md)). `--forge`
with `--plutus-vm scalus` is refused, as block production with Scalus waits for a full Scalus mode
([ADR 0027, amendment of 2026-12-25](../adr/0027-own-uplc-evaluator-as-a-correctness-backend.md#amendment-2026-12-25-block-production-with-scalus-waits-for-the-full-scalus-mode)), and reference builds
whose Plutus release Scalus `1.5.0` does not support (such as Leios / plutus `1.73.0.0`) are refused at start.
What each suite shows is in [the conformance profile](../plutus-conformance.md#scarabs-own-evaluator) and the
three-way Scalus evaluation in [Scalus evaluation](../design/scalus-evaluation.md).

## Evidence

Recorded while the Scalus backend was the node's default and the own evaluator ran under `--plutus-vm scarab`;
the commands below are those of that time.

- **Upstream conformance:** the 1,009 cases of the pinned evaluation corpus, without exclusions, and the
  906 of them in Flat form through the own Flat decoder, with exact results and budgets.
- **Costing oracle:** 55,740 observations of 1,858 scripts under 30 parameter lists and 111,552 budget
  boundaries, plus 5,661 genesis cost-model observations, all against the unchanged Haskell costing of
  plutus 1.70.0.0.
- **Boundary corpora:** the 477 and 54 Haskell verdicts of `plutus-boundaries` and
  `plutus-upstream-boundaries`, through the ledger's evaluation.
- **Generated scripts:** the 3,000 of `fixtures/reference/uplc-generated`, judged by the pinned Haskell
  evaluator, agree in stage, error, budget and logs; two larger corpora of 15,000 each, not retained,
  also agreed ([corpus](../../fixtures/reference/uplc-generated/README.md)).
- **Differential:** both backends on 752 recorded script requests, with no difference in verdict or
  failure class; the successes also agree in execution units and logs.
- **Recorded script requests**, 2026-11-16: the 253 script requests the ledger collects for the recorded
  Preview and preprod transactions, judged by the pinned Haskell evaluator of plutus 1.70.0.0, agree with
  the node's evaluator in stage, error, budget (on success and on failure) and logs
  (`RecordedRequestOracleSuite`, [fixture](../../fixtures/reference/plutus-recorded-requests/README.md)).
- **Devnet `e2e`**, at `b736b7fa7` and again at `766324062` after a rebase, with `--plutus-vm scarab`:
  Byron to Conway, with every projected and whole-state comparison matched and the Plutus cases accepted
  or refused as the reference does.
- **Preview from genesis**, at `b736b7fa7` on 2026-11-13, with `--plutus-vm scarab`: all 4,760,847 blocks
  of a Haskell node's Preview ChainDB, to block 4,760,846 at slot 125,430,904, replayed through the full
  block rules (`import-haskell-db`, then `follow --plutus-vm scarab --dump-state --dump-state-at
  epoch-boundaries` with its peer unreachable). The ledger state at every epoch boundary was compared with the
  `db-analyser` projection of cardano-node 11.1.3 for the same block
  (`oracle_compare.py diff --require-complete --expected-epochs 1451`): 1,451 of 1,451 compared and
  matched, 0 mismatched, none excluded. The node logged the own evaluator as its backend, and thread
  samples in the first epochs showed the own machine evaluating and no Scalus frame. Raw run data is
  not published.
- **Preprod from genesis**, at `2cf627c2` on 2026-11-14, with `--plutus-vm scarab`, beside the same build with
  `--plutus-vm scalus` as the control: all 5,406,450 blocks of a verified Mithril preprod snapshot, to block
  5,406,449 at slot 138,866,397, replayed through the full block rules each way (`import-haskell-db`, then
  `follow --dump-state --dump-state-at epoch-boundaries` with its peer unreachable). The ledger state at every
  epoch boundary from 5 to 325 was compared with the `db-analyser` projection of cardano-node 11.1.3 for the
  same block (`oracle_compare.py reference --byron-epochs 4 --byron-epoch-slots 21600 --epoch-slots 432000`,
  then `diff --require-complete --expected-epochs 321`): 321 of 321 matched with each evaluator, 0
  mismatched. Epoch 4, the first Shelley epoch, has no digest because the replay starts in Byron
  ([the oracle](../running/oracle.md)). Each run logged the evaluator it was given. Raw run data is not
  published.

## Explicitly unchecked or unconfirmed

- **Forging on a public network:** no pool has forged on preprod or mainnet with the own evaluator. The devnet
  `pool` run's scripts are trivial (one that always succeeds and one that fails with `error`, in V1 and V2, at
  protocol 10): it shows the path of a validity flag from admission to a forged block that the Haskell pools
  adopt, not the evaluator's agreement on real scripts. Plutus V3 is not in its load.
- **Protocol 12 and later** (Leios, PlutusV4) are evaluated as plutus 1.71.0.0 does, against its conformance
  corpus and generated scripts judged by its Haskell evaluator ([PlutusV4 and Dijkstra](plutus-v4-dijkstra.md),
  #1099), and on a sample of 273 scripts recorded on the public Leios testnet's chain, PlutusV1 to PlutusV4,
  whose verdicts, budgets and logs equal plutus 1.71.0.0's
  ([leios-testnet-chain-scripts](../../fixtures/reference/leios-testnet-chain-scripts/README.md)); but the node
  stops at `MaxMajorProtVer` 11 and never reaches them, the chain's scripts in the sample all succeed (the
  chain has no transaction with a false validity flag), and their arguments are the reference's, the node
  building only the PlutusV4 ones ([PlutusV4 and Dijkstra](plutus-v4-dijkstra.md)).
- **Mainnet:** no replay with the own evaluator is recorded.
- **Projection scope:** the Preview comparison covers the fields of the oracle's projection
  ([the oracle](../running/oracle.md)), not every byte of the state, and only the state at epoch
  boundaries. It compares no single script's verdict or budget; a different verdict that left the projected
  state unchanged would not show.
- **Recorded script requests:** of the 253 Preview and preprod requests the reference judged, 251 succeed and the
  2 that fail run out of a budget of 10 steps and 10 units of memory, so failures of real chain scripts are barely
  sampled. The requests are the ledger's own collection; that cardano-ledger builds the same ones is shown by
  `RecordedScriptContextsSuite` ([recorded contexts](../../fixtures/reference/recorded-contexts/README.md)): for
  all 253, the pinned Haskell collection gives the same requests in the same order, with the same script,
  arguments (datum, redeemer and context, byte for byte; by SHA-256 for the 158 of preprod `tx-c70243bb`),
  budget, cost model and protocol version.
- **ExUnits conversion:** the conversion of a redeemer's `ExUnits` to a budget is not compared with cardano-ledger's own.
- **Finite samples:** no corpus shows equality for every program, size or cost-model list.
