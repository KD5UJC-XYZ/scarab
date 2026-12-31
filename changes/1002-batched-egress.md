### Changed (how a connection is written, #1002)

- Under `--reference-build 11.2` a connection's writer sends what is queued in batches, as cardano-node 11.2.4's does:
  up to 131,072 bytes, an SDU over, or 100 SDUs in one write, where it wrote one SDU at a time. The writers of the local
  socket batch too. The bytes of each mini-protocol and their order are the same.
- Under `11.2` the node takes `EgressPollInterval` from both forms of the configuration: how long a node-to-node writer
  waits once its queue is empty, at most 200 ms and none by default. It ignored the key.
