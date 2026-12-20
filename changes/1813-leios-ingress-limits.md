### Changed (the Leios build's ingress limits are rc-2026w51's, #1813)

- Under the Leios build each node-to-node mini-protocol has the ingress limits of rc-2026w51, one for what the local
  initiator receives and one for what the local responder receives: ChainSync 464,640 bytes and 72,141, BlockFetch
  23,083,962 and 78,586, TxSubmission2 101,926 and 722,084, KeepAlive 1,416, PeerSharing 5,760 and 1,584,
  LeiosNotify 1,689,600 for both, LeiosFetch 66,000,000 of replies and 1,000,000 of requests. Each SDU's 8-byte
  header counts toward them.
- Under the Leios build data a peer sends to one of the node's initiators while it is not running, or that an
  initiator's run leaves unread, ends the connection with `UnexpectedIngress`, as a rc-2026w51 node does. The `11.1`
  build queues such data as before.
- `tools`: `TxSubmitPeer` reports a handshake refusal of up to the handshake's 5,760 bytes as the peer gave it; under
  the `11.2` and Leios builds one within 8 bytes of that size ended in an ingress limit. `LeiosProbe` and
  `LeiosChainProbe` run under the Leios build's ingress limits, not the `11.1` build's.
