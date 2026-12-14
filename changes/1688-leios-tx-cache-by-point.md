### Changed (Leios transaction cache, #1688)

- Under the Leios build a transaction that landed with one endorser block is copied into a later one that lists it,
  while the transaction cache keeps the earlier one and the store still holds it. Before, it was fetched again, unless
  the mempool held it.
- The transaction cache keeps the endorser blocks at the 128 youngest points whose body arrived, as rc-2026w49 does.
  Before, it kept those of the 128 youngest announcements, so the transactions of one fetched for a certificate alone
  were validated again with a later endorser block.
- The cache is pruned as the ledger's immutable tip moves. Before, it was pruned when the endorser-block store was
  collected.
