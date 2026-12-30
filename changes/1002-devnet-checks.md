### Changed (devnet, #1002)

- `pool` and `relay` refuse Haskell pools of which some run cardano-node 11.1 and others 11.2, and say why: the two
  releases pay different rewards on this cluster's genesis stake, so they split when one is withdrawn.
- `e2e` records the epochs in which a complete same-point state matched and fails when an epoch after Byron has none.
- `relay --node-image` runs the pools and the Haskell relay on the `cardano-node` of another reference image.
