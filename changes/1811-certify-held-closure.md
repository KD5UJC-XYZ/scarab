### Changed (Leios forging, #1811)

- The Leios build's forger certifies only an endorser block whose closure the node holds and can apply, as rc-2026w51's
  does. Without the closure, or if it does not apply, the forged block is an ordinary one with the pool's transactions;
  it used to carry the certificate and nothing else. If the slot begins while the closure applies, the block still
  certifies, with no transactions, and is no longer delayed until the application ends.
- New log lines say why: `noEndorserBlock`, `endorserBlockNotApplicable` and `endorserBlockCutShort`.
