### Fixed (network, #1742)

- Without Genesis, the node decides what blocks to fetch as soon as a header arrives or a peer's state changes, as
  cardano-node does, instead of every 10 ms. It asks for a new block sooner and uses less CPU when idle.
