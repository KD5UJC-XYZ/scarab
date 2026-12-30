### Changed (devnet, #1002)

- `pool` refuses two Haskell pools of which one runs cardano-node 11.1 and the other 11.2, and says why: the two
  releases pay different rewards on this cluster's genesis stake, so they split when one is withdrawn.
- `e2e` records the epochs in which a complete same-point state matched and fails when an epoch after Byron has none.
