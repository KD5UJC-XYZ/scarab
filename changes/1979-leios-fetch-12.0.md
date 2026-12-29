### Added (Leios fetch of cardano-node 12.0.0, #1979)

- The LeiosFetch policy of cardano-node 12.0.0 stands beside that of `leios-rc-2026w51`, chosen by the reference
  build: a budget of bytes in flight for each peer, larger for a big ledger peer, without rankings by round trip, deadlines or penalties. The `12.0`
  build is still refused at start; the fetch of `leios-rc-2026w51` does not change.
