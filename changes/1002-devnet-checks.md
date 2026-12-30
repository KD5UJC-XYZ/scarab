### Changed (devnet, #1002)

- `pool` and `relay` refuse Haskell pools of which some run cardano-node 11.1 and others 11.2, and say why: the two
  releases pay different rewards on this cluster's genesis stake, so they split when one is withdrawn.
- `e2e` records the epochs in which a complete same-point state matched and fails when an epoch after Byron has none.
- `e2e` re-registers a running pool beside an 11.2 node too, whose ledger state has one more field per pool, and is
  incomplete, not passed, when an error cuts a batch of its load short or a case before Conway is left out.
- `relay --node-image` runs the pools and the Haskell relay on the `cardano-node` of another reference image.
