### Fixed (network, #1742)

- Without Genesis, the BlockFetch loop wakes when a peer's candidate or fetch status changes, when the node's own chain
  changes, or when the 10 s grace expires, as cardano-node's does, instead of deciding every 10 ms whether or not
  anything changed; each of its iterations lasts at least 10 ms, its wait included. It asks for a new block sooner and
  uses less CPU when idle.
