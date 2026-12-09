### Fixed (Leios voting, #1573)

- Under the Leios build, the transaction cache keys a validated transaction on the full major protocol version, as
  rc-2026w49 does, rather than on its parity; and the voter applies a closure's transactions by Dijkstra's LEDGER as
  rc-2026w49's re-builder does, skipping the static checks only for a transaction the cache holds validated, and traces
  a refused transaction as the block's refusal, `ebInvalid`, with LEDGER's failures and its position.
