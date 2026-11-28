### Added (era types, #85)

- Alonzo has its UTXO on the era types: its predicates in the reference's order, then its UTXOS as a sub-rule, then
  its change of the UTxO state, with Alonzo's failure family and its injections, Shelley's chosen by reference build.
  As the reference's, it does not count the collateral inputs, and checks the collateral and the outputs' least
  lovelace as Alonzo does, not as Babbage does.

  On the recorded Alonzo submissions, the refusal corpora's cases with their states, the forecast-horizon cases, the
  pre-Conway UTXO corpus's bodies and the crafted cases compared with the flat UTXO, under each build and validation
  policy, it gives the flat UTXO's verdicts, failures in order and states, but for one crafted case: where a spent
  input is missing, the flat UTXOS also records the scripts' context failing to translate, which Alonzo's UTXOS does
  not, as the reference's does not. The flat UTXO has no forecast check, so a transaction past the forecast is refused
  by this rule alone, as the reference refuses it. It gives the reference's recorded verdicts where they were
  recorded, with every check and, for the refusal corpora, under 11.1, where the refusals UTXO alone gave are the
  reference's byte for byte. The node does not run it yet, so neither behaviour nor the persisted format changes.
