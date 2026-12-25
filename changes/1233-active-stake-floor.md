### Fixed (consensus, #1233)

- The leader check and the `stakeDistrib` query take a pool's share of the total active stake the ledger holds, as in the reference, and no longer of the sum of the pools' stakes. The two differ where no stake is active, whose total is one lovelace: a private network with an active slot coefficient of 1 then accepts a registered pool's header, which Scarab refused. No public network is affected.
