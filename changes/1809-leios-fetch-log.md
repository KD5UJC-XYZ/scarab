### Added (the log of the Leios fetch, #1809)

- On the Leios build the node logs what its LeiosFetch clients do, with the names, severities and fields of
  rc-2026w51: the endorser blocks and transactions that arrive (`LeiosFetch.Client.BlockArrived`, `TxsArrived`), where a
  block's transactions are taken from (`BlockTxSources`), when the store holds its body and its closure
  (`BlockAcquired`, `BlockTxsAcquired`, with their age), where the closure's bytes came from (`ClosureSummary`), and the
  requests repeated at another peer (`HedgeOpened`) or charged to a slow one (`PenaltyCharged`). Under `run` the
  configuration file's `TraceOptions` for `LeiosFetch.Client` choose among them.
