### Added (observations for the LeiosFetch progress driver of rc-2026w51, #1809)

- A mux channel can receive a reply under observation, as rc-2026w51's progress driver does: the reply's scope is
  told each wait for input, each chunk the channel takes from its ingress queue (before its read time is taken and
  before the decoder sees it) and the reply's receipt, its size and the read time of the chunk that held its last
  byte, which a reply decoded from input an earlier reply left over keeps. A chunk above the bound of one read and a
  reply that does not end in the last chunk end the connection with a protocol violation. The LeiosFetch client receives its
  replies this way, for the deadlines of its requests. Other receives are unchanged.
- Each warm node-to-node connection keeps the raw round trip of its latest KeepAlive exchange and the time it
  completed, beside the GSV estimate; it reads as absent before the first exchange and from the moment the
  KeepAlive client ends. The LeiosFetch client times its requests by it.

### Changed (#1809)

- A KeepAlive exchange is timed from before its request is built, as the reference times it, and the GSV estimate
  is sampled from that exchange's own start and end, rather than from a second reading of the clock after it.
