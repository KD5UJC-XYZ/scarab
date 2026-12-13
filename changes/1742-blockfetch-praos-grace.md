### Fixed (network, #1742)

- Without Genesis, the node decides what blocks to fetch when a peer announces a new candidate, a peer's fetch status
  changes or its own chain changes, at most once every 10 ms, as cardano-node does, instead of every 10 ms whether or
  not anything changed. It asks for a new block sooner and uses less CPU when idle.
