### Fixed (tools, #1813)

- `TxSubmitPeer` offers the node-to-node versions of the build it is given, with that build's handshake: under
  `leios-rc-2026w51` versions 14 to 17, whose version data carries the Peras flag from 17 only, where it offered
  the release table's 14 to 16 and so was refused by an rc-2026w51 peer that agreed 16. It answers a request for
  transaction ids past the window as that build does at the version agreed (with what fits, from 16 under the
  Leios build). Under 11.1 and 11.2 it offers what it did.
- The connection the hand-run tools dial installs its mini-protocols' responders only when the peer agreed a
  duplex connection, as the reference registers no responder direction on a unidirectional one, and refuses
  an SDU first by whether the version agreed has its mini-protocol and only then by the side that sent it,
  as the reference's demultiplexer does: an SDU on a mini-protocol the version lacks is an unknown
  mini-protocol from either side. `LeiosProbe listen` reports at once that the peer agreed initiator-only,
  where it waited out its time and reported that nothing was received.

### Fixed (tools, #1573)

- `LeiosProbe` and `LeiosChainProbe` install LeiosNotify and LeiosFetch only when the version agreed has
  them, from 16 as rc-2026w51 does, and below it report that the version has no Leios mini-protocols
  instead of a connection error from the peer: a probe that pulls, `listen`, and `LeiosChainProbe`'s
  `notify` and `fetch` steps stop there; a `ping-only` probe runs at any version.
