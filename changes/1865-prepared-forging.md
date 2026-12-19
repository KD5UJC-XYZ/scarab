### Changed (Leios, #1865)

- The Leios build reads `PreparedForging`, the boolean that replaced `PreparedForgingLeadSlots` in rc-2026w50: true, the
  default, prepares a led block one slot ahead, and false forges every block at its slot.
  `PreparedForgingLeadSlots` is no longer read: a configuration that set it to zero needs `PreparedForging: false`.
- A Dijkstra block forged without a matching preparation, because preparation is off or the tip changed since, certifies
  nothing and takes the pool's transactions, as rc-2026w50 and later forge it. It used to carry a certificate the node
  held for its parent, and no transactions, as rc-2026w49 did.
