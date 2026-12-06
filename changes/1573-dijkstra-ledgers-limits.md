### Fixed (ledger, #1573)

- Under the Leios build, Dijkstra's LEDGERS checks the block's units and reference scripts after each transaction and
  stops at the first failure, as Conway's LEDGERS does at cardano-ledger cf400247, and Dijkstra's BBODY runs it last,
  after its Peras and Leios checks, without the two failures that moved to LEDGERS. A valid block's state is unchanged.
