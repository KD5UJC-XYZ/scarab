### Changed (Leios forging, #1811)

- The Leios build's forger certifies only an endorser block whose closure the node holds and can apply, as rc-2026w51's
  does. Without the closure, or if it does not apply, the forged block is an ordinary one with the pool's transactions;
  it used to carry the certificate and nothing else. If the slot begins while the closure applies, the block still
  certifies, with no transactions, and is no longer delayed until the application ends.
- New log lines say why: `noEndorserBlock`, `endorserBlockNotApplicable` and `endorserBlockCutShort`.
- The Leios build's forger validates the header of each block it forges as a peer would, before it sends anything. A
  block with an invalid header is logged `forgedInvalidBlock` and dropped, and its transactions stay in the mempool.
- The Leios build's forger no longer loses a slot it leads when preparing the block runs past that slot: it forges the
  block late, as rc-2026w51 does, unless forging was disabled or its credentials were replaced meanwhile. It prepares
  a block once: if the block's predecessor at the slot is another tip, the block is an ordinary one, which certifies and announces nothing, where the node used to prepare again on the new tip.
