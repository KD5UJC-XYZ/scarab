### Changed (settling Leios writes, #1809)

- The handler of a LeiosFetch answer, and of an endorser block the node forged, returns once the Leios store's writer
  has accepted its write, as rc-2026w51's does; a receipt task waits for the write to land, settles it and reports
  what was acquired. So a slow disk no longer holds up a peer's next answer, and a peer that disconnects does not lose
  what it sent. Until the write is settled no peer is asked for the same body or transactions, and the same answer
  from another peer is dropped rather than written again. A peer's offer of a body stays until the body is held, so a
  body whose taken answer was given up is asked again of a peer whose own copy was dropped. An endorser block the node
  forged is likewise asked of no peer while it is written. A write that fails still stops the node, and a fault of the
  peer still ends only that peer's connection.
