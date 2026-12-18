### Changed (LeiosFetch at rc-2026w50, #1808)

- Under the Leios build, the LeiosFetch client refuses an endorser block's body that references a transaction more
  than one percent above the slot's `maxTxSize`, and ends the connection, as rc-2026w50 does
  (`ExnLeiosTxDefinitelyTooBig`). The margin covers the encoding's size differences for a `maxTxSize` of at least
  1 kB, as the reference assumes, so such a transaction must fail the ledger's size check. The body is refused
  before it is cached, written or offered onward, so a w50 peer no longer disconnects Scarab for relaying it. The
  Leios ledger view carries `maxTxSize`, taken across the Conway-to-Dijkstra crossing from Conway's parameters.
