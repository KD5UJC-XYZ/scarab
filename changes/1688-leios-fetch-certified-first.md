### Changed (Leios fetch, #1688)

- Under the Leios build the node asks each peer first for the endorser blocks that a verified certificate names, the
  oldest first, as rc-2026w51 does: a block that certifies one cannot be selected before its transactions are held.
  Before, one too old to vote on was asked for last.
