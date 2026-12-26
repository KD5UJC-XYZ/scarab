### Fixed (Leios mini-protocols by version, #1865)

- Under the Leios build a connection has LeiosNotify and LeiosFetch only where it agreed on node-to-node version 16
  or later, as in cardano-node rc-2026w51. A peer that agreed on 14 or 15, such as a node of an 11.x release, got a
  message of a protocol it does not know and ended the connection. A node without `ExperimentalProtocolsEnabled`
  offers no version above 15, so it has the two protocols with no peer.
