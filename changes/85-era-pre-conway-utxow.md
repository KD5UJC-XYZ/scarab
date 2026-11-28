### Added (era types, #85)

- Alonzo and Babbage have their UTXOW on the era types. Babbage's checks the quorum of genesis signatures a move of
  rewards needs first, then the predicates it shares with Conway, then runs Babbage's UTXO. Alonzo's runs every native
  script it is given, on the signal alone, reports missing scripts before extraneous ones and checks the quorum after
  the key witnesses, as the reference's does, then runs Alonzo's UTXO. Conway's UTXOW, which the node runs, now takes
  its UTXO as a rule and asks for Babbage's classes, as the reference's does; it judges as before.

  On the recorded Alonzo and Babbage submissions, the refusal corpora's cases with their states, the forecast-horizon
  cases, the pre-Conway UTXO corpus's bodies and crafted cases, under each build and validation policy, both give the
  flat UTXOW's verdicts, failures in order and states. Under the 11.1 build with every check, where the refusal
  corpora were recorded, the refusals made by UTXOW, UTXO, UTXOS or PPUP alone are the reference's byte for byte. The
  node does not run them yet, so neither behaviour nor the persisted format changes.
