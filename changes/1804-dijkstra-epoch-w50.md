### Changed (Dijkstra's epoch boundary at rc-2026w50, #1804)

- Under the Leios build, Dijkstra's EPOCH, POOLREAP and POOLUPDATE follow rc-2026w50's ledger (cardano-ledger
  df9c5805):
  - A pool that re-registered and retires at the boundary retires with its active parameters. Its deposit goes
    back to its active reward account, not to the account of the parameters it never adopts.
  - POOLREAP releases the VRF and BLS key hashes that pools stop using, and POOLUPDATE then only adopts the future
    parameters of the pools still registered. The key hashes left after the boundary are unchanged.
  - The DRep pulser started at the boundary takes its copy of the pools before they adopt their new parameters. A
    pool's default vote follows its new reward account from the boundary after the next one.
