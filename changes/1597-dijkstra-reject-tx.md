### Fixed (local transaction submission, #1597)

- Under the Leios build (`--reference-build leios`), a Dijkstra transaction the mempool refuses is answered with
  `MsgRejectTx` and its reason, Dijkstra's `ApplyTxError` as the reference writes it, where the node had closed the
  local client's connection and the client saw `BearerClosed`. Every MEMPOOL, LEDGER, UTXOW, UTXO, ENTITIES, CERTS,
  GOV and sub-transaction failure is written. A refusal that names a missing redeemer's purpose, or a script
  context that cannot be built (`CollectErrors`), still ends the connection without a reply.
