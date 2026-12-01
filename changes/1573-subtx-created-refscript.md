### Added (Leios testnet, #1573)

- A Dijkstra UTXOW test of a batch whose sub-transaction gives a script as a witness while an output of the same
  batch holds that script as its reference script: in the same sub-transaction, in another sub-transaction and at
  the top level. Scarab's UTXOW admits all three, as the Leios testnet build rc-2026w47 (cardano-ledger
  `9df9f98c`) does, which takes the reference scripts from the UTxO alone. rc-2026w48 (cardano-ledger `2db03976`,
  CIP-0172) also counts the scripts of the outputs a batch creates and refused such a batch on the testnet (block
  169151) with `ExtraneousScriptWitnessesUTXOW`.
