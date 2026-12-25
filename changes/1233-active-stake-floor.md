### Fixed (consensus, #1233)

- With no active stake, the total a pool's share is taken of is one lovelace, as in the reference, and no longer 0. The leader check of a private network with an active slot coefficient of 1 then accepts a registered pool where it refused the header. No public network is affected.
