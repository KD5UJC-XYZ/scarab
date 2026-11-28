### Added (era types, #85)

- Alonzo has its UTXO on the era types: its predicates in the reference's order, then its UTXOS as a sub-rule, then
  its change of the UTxO state, with Alonzo's failure family and its injections, Shelley's chosen by reference build.
  As the reference's, it does not count the collateral inputs, and checks the collateral and the outputs' least
  lovelace as Alonzo does, not as Babbage does.

  On the recorded Alonzo submissions, the refusal corpora's cases with their states, the forecast-horizon cases, the
  pre-Conway UTXO corpus's bodies and crafted cases, under each build and validation policy, it gives the flat UTXO's
  verdicts, failures in order and states, and the reference's refusals byte for byte where UTXO alone refused. The
  node does not run it yet, so neither behaviour nor the persisted format changes.
