### Changed (network settings of the configuration, #1002)

- Under `--reference-build 11.2` the node waits 60 seconds before it asks a peer for transactions, as cardano-node
  11.2.4 does; it asked at once. The wait starts when the peer starts TxSubmission2, which it does on every connection
  it uses for more than keeping it open, and again whenever it takes the node up anew, and is the same in Praos and in
  Genesis mode. For the first minute of each connection the node therefore gets no transactions from that peer, so after
  a restart its mempool stays empty of other nodes' transactions for about a minute. Transactions submitted to the node
  itself, and those it offers to its peers, are not delayed. `TxSubmissionInitDelay` sets the wait, in seconds.
- Under `11.2` the node takes `ProtocolIdleTimeout`, `TimeWaitTimeout` and `ChainSyncIdleTimeout` (0 is none) from both
  forms of the configuration; it ignored them.
- Under `11.2` a `TxSubmissionLogicVersion`, `ResponderCoreAffinityPolicy` or `ForkPolicy` that cardano-node 11.2.4
  cannot read is refused in its words. The node does not run the second submission logic and binds nothing to a core, so
  it names the keys at start as recognised but unused, and starts.
