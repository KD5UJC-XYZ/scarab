### Changed (Leios, #1865)

- The Leios build reads `PreparedForging`, the boolean that replaced `PreparedForgingLeadSlots` in rc-2026w50: true, the
  default, prepares a led block one slot ahead, and false forges every block at its slot, without an endorser block.
  `PreparedForgingLeadSlots` is no longer read: a configuration that set it to zero needs `PreparedForging: false`.
