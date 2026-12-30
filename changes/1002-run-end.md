### Changed (the end of a mini-protocol's run, #1002)

- Under `--reference-build 11.2` a mini-protocol the node started ends its run once the writer has taken its last bytes,
  as in cardano-node 11.2.4, where it waited until they were written. It shows only while a peer does not read: a
  demotion no longer waits for that peer's socket, and data the peer sends in that time ends the connection.
