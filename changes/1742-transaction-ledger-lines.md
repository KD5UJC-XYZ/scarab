### Added (logging, #1742)

- What becomes of transactions and of the ledger is logged as the reference traces it: `txSubmissionCollected` and
  `txSubmissionProcessed` around each reply of a peer's transactions, `addedTx`, `rejectedTx` and `removeTxs` from the
  mempool, `tookSnapshot` around a ledger snapshot, and `ledgerMetrics`, the ledger's figures once a slot. None is
  written, and the ledger's figures are not taken, unless a sink admits them: under `follow` a `--log-severity`;
  under `run` the configuration file's `TraceOptions`, whose cardano-node defaults admit the mempool's three lines
  and `tookSnapshot`.
