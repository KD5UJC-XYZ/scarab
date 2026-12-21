### Fixed (tools, #1813)

- `TxSubmitPeer` offers the node-to-node versions of the build it is given, with that build's handshake: under
  `leios-rc-2026w51` versions 14 to 17, whose version data carries the Peras flag from 17 only, where it offered
  the release table's 14 to 16 and so was refused by an rc-2026w51 peer that agreed 16. It answers a request for
  transaction ids past the window as that build does at the version agreed (with what fits, from 16 under the
  Leios build). Under 11.1 and 11.2 it offers what it did.
