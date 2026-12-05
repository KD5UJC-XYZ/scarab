### Fixed (forging, #1573)

- Under the Leios build a pool forges no endorser block, and its mempool reserves no room for one, while the
  committee of the epoch cannot reach a quorum: the seats with a voting key must weigh at least
  `leiosQuorumStakeThreshold`, as the Leios build's `ebCapacityTxMeasure` requires (since rc-2026w47). Before,
  Scarab forged endorser blocks that no committee could certify, and each could reduce the reference nodes'
  adaptive endorser-block capacity, which shrinks for an announcement that could have certified and missed its
  quorum.
