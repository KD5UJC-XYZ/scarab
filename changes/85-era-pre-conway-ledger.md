### Added (era types, #85)

- Alonzo and Babbage have their LEDGER and LEDGERS on the era types. LEDGER is Alonzo's, which Babbage's runs too: a
  transaction whose scripts pass has its withdrawals checked and its certificates judged by DELEGS on the accounts
  drained, then every transaction runs the era's UTXOW with the certificate state from before it. Alonzo's LEDGERS
  annotates its transactions through the era history extended from the block's slot, Babbage's through the era history
  as it is, as the reference's do. The LEDGER and LEDGERS failures and events have their Alonzo and Babbage cases, with
  their injections; under the 11.2 and Leios builds LEDGER injects `AccountAlreadyRegistered` too.

  On the recorded Alonzo and Babbage submissions, the refusal corpora's cases with their states, the forecast-horizon
  cases, the pre-Conway UTXO corpus's bodies and crafted cases, under each build and validation policy, and on the
  era-walking captures' blocks under the 11.1 build and both policies, both give the flat LEDGER's and LEDGERS's
  verdicts, failures in order and states. Under the 11.1
  build with every check, every refusal of the refusal corpora's Alonzo and Babbage cases is the reference's byte for
  byte. The node does not run them yet, so neither behaviour nor the persisted format changes.
