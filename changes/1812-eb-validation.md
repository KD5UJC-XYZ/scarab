### Changed (the endorser-block validation of rc-2026w51, #1812)

- Before it votes, a node of the Leios build checks an endorser block as rc-2026w51's re-builder does (cardano-ledger
  `8261c3ff`). The sizes its references declare are no longer added up and refused before the first transaction: the
  limit is only on the transactions' own bytes, as they are applied. A block refused there keeps the transactions
  before it recorded as validated.
- The vote round is asked whether to go on after each transaction that validated, the last one included, and no longer
  before each. If the tip moved during the last transaction, the block is not reported valid.
- The debug line `leiosEbTxApplying` is replaced by `leiosEbTxValidated`, written after a transaction validated, with
  its hash as `applied` or `reapplied`.
- `leiosEbValidated`'s `duration` includes taking the announcing block's state and no longer the record in the cache.
- A check that begins just after the chain was extended still validates one transaction for the cache.
- The Leios build counts the transactions each applied block brings to the ledger, its own and those of the endorser
  block it certifies: the counters `cardano_node_metrics_cumulativeTxs_counter`, `cumulativeTxBytes`,
  `cumulativeTxExUnitsMem` and `cumulativeTxExUnitsSteps`, and the log line `appliedBlockTotals`, silent by default
  as in the reference. Blocks replayed at the start are not counted.
