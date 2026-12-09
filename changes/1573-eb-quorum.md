### Fixed (forging, #1573)

- Under the Leios build a pool forges no endorser block, and its mempool reserves no room for one, while the
  committee of the epoch cannot reach a quorum: the seats with a voting key must weigh at least
  `leiosQuorumStakeThreshold`, as the Leios build's `ebCapacityTxMeasure` requires (since rc-2026w47). Before,
  Scarab forged endorser blocks that no committee could certify, and each could reduce the reference nodes'
  adaptive endorser-block capacity, which shrinks for an announcement that could have certified and missed its
  quorum.
- A quorate Dijkstra pool now accepts a configured EB reference budget above one LeiosFetch message. W49 applies
  that budget when selecting transactions. W49 rejects a serialized EB larger than 600,000 bytes both in a fetch
  reply and when decoding a stored or imported body.
- W49 mempool byte totals in the operator gauge and admission/sync events include the ledger transaction overhead.
