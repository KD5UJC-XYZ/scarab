### Fixed (Plutus evaluator, #1215)
- **`bls12_381_G1_hashToGroup` and `bls12_381_G2_hashToGroup` run on blst's own hash-to-curve**, called with the domain
  separation tag as bytes, where Bouncy Castle's took many times the builtins' price: a valid block of G2 hashes could
  take most of a slot to validate. Results, failures and costs are unchanged.
- **The start-up check of the BLS12-381 library** computes a known answer for each of the two hashes, and the node
  refuses to start with a library that lacks them.
