### Changed (the LocalTxMonitor answer of rc-2026w51, #1873)

- Under the Leios build (`leios-rc-2026w51`, ouroboros-consensus `ee9649b0`, ouroboros-consensus#2578), LocalTxMonitor's
  `NextTx` lists a Dijkstra transaction in its block form, `[body, wits, aux / null, is_valid]`, with the phase-2
  validity flag the mempool admitted it with, wrapped as before (`[7, #6.24(tx)]`), where it listed the submission
  form `[body, wits, aux / null]`. A client can tell a phase-2 invalid transaction the mempool admitted from a valid
  one.
- Transactions of Shelley to Conway keep the bytes of their `GenTx`, under every build; releases `11.1` and `11.2`
  never hold a Dijkstra transaction and are unaffected. LocalTxSubmission and transaction relay are unchanged.
