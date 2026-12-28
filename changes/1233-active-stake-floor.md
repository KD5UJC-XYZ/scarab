### Fixed (consensus, #1233)

- The leader check takes each pool's share as the ledger stores it, and the `stakeDistrib` query the total it holds, as in the reference. Both came from the sum of the pools' stakes before. The two differ where no stake is active, whose total is one lovelace: a private network with an active slot coefficient of 1 then accepts a registered pool's header, which Scarab refused. No public network is affected.
