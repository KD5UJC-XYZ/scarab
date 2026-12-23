### Added (observations for the LeiosFetch progress driver of rc-2026w51, #1809)

- A mux channel can receive a reply under observation, as rc-2026w51's progress driver does: the reply's scope is
  told each wait for input, each chunk the channel takes from its ingress queue (before its read time is taken and
  before the decoder sees it) and the reply's receipt, its size and the read time of the chunk that held its last
  byte, which a reply decoded from input an earlier reply left over keeps. A chunk above the bound of one read and a
  reply that does not end in the last chunk end the connection with a protocol violation. Nothing receives this
  way yet: the LeiosFetch client takes it up when it moves to rc-2026w51's fetch policy. Other receives are
  unchanged.
- Each warm node-to-node connection keeps the raw round trip of its latest KeepAlive exchange and the time it
  completed, beside the GSV estimate; it reads as absent before the first exchange and from the moment the
  KeepAlive client ends. Nothing reads it yet.

### Changed (#1809)

- A KeepAlive exchange is timed from before its request is built, as the reference times it, and the GSV estimate
  is sampled from that exchange's own start and end, rather than from a second reading of the clock after it.
