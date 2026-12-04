### Added (era types, #85)

- Shelley's LEDGER (`ledgerTransition`) and LEDGERS (`ledgersTransition`) for Shelley, Allegra and Mary on the era
  types, as the reference writes them: for each transaction the withdrawals' test, then DELEGS on the certificate
  state with the withdrawn accounts drained, then the era's UTXOW with the certificate state before the transaction,
  and the transactions of a block in order, each at its index. Shelley's LEDGER failure and event, and LEDGERS's,
  serve the three eras, with each era's injections; the later builds' injections into LEDGER (Shelley's
  `AccountAlreadyRegistered` and, for Allegra and Mary, Allegra's UTXO failure) follow the build. They give the flat
  rules' judgments on every recorded Shelley, Allegra and Mary refusal, whose bytes are the reference's, and the flat
  rules' and the node's states on every captured block of these eras, transaction by transaction. Nothing in the
  node runs them yet; the flat rules still apply these eras' blocks.
