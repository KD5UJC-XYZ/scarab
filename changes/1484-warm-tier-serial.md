### Changed (UTxO store reads, #1484)
- **A store write no longer spins against reads of the warm tier.** The first step of a write removes from the tier
  every key the write touches; it ran as a compare-and-set update, so each read that changed the tier first made it
  start over, and on mainnet beside the script speculator of #1499 that step took about a quarter of a core and
  delayed the writes. Each step of the tier now runs once, under the tier's own lock. What the tier holds and serves
  is unchanged.
