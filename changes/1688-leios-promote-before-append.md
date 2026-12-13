### Fixed (Leios, #1688)

- A copy to the immutable store promotes the endorser blocks its blocks certify before it appends any of them, as
  rc-2026w49 does. Before, a node that stopped in between could lose an endorser block of its immutable chain.
- An endorser block that the store does not hold whole is no longer taken as promoted: a copy that needs it stops the
  node, and one found when the database opens is logged (`endorserBlocksIncomplete`).
