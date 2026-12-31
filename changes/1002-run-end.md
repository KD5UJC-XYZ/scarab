### Changed (the end of a mini-protocol's run, #1002)

- Under `--reference-build 11.2` a mini-protocol's run, on the side the node starts and, on node-to-node connections, on
  the side it answers, ends once the writer has taken its last bytes, as in cardano-node 11.2.4, where it waited until
  they were written. It shows only while a peer does not read: the run that sent those bytes ends, the node takes the
  peer's next run of a mini-protocol it answers, and data the peer sends to an initiator whose run has ended ends the
  connection. A demotion can still wait for the peer to read, when a later mini-protocol's last message is queued behind
  the write.
