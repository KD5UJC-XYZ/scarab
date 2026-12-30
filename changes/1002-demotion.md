### Fixed (the demotion of a hot peer, #1002)

- A demotion decided while the node still waits for the peer's answer about the intersection no longer asks that peer
  for one more header, whose answer at the tip could take until the next block, or until the demotion's time limit
  closed the connection. All reference builds read the stop before they choose the next request.
- When a demotion reaches its time limit, and only the transaction or a Leios client had not ended,
  the log names that one. It named ChainSync always.
