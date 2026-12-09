### Fixed (ledger, #1573)

- Under the Leios build Dijkstra's epoch boundary adopts a re-registered pool's new parameters as the respun
  testnet's build does (cardano-ledger 7e72138b): POOLREAP adopts only those of the pools retiring at the boundary,
  and the new POOLUPDATE adopts every other pool's after SNAP. The mark snapshot taken at that boundary keeps the
  pool's old parameters, the DRep pulser started there sees the new ones, and a new voting key is registered at the
  next epoch. The 11.1 and 11.2 builds are unchanged.
