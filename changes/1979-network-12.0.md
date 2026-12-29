### Added (connections and configuration of cardano-node 12.0.0, #1979)

- Under the `12.0` reference build the node offers node-to-node 16 and node-to-client 23 and 24 without experimental
  protocols, as cardano-node 12.0.0 does, and promotes endorser blocks without evicting them from its transaction
  cache. The build is still refused at start; the other builds do not change.
- Under the `12.0` build a connection has LeiosNotify and LeiosFetch only where it agreed on node-to-node 16 or later,
  as in cardano-node 12.0.0, so a peer of an earlier version never gets a message of a protocol it does not know.
- Under the `12.0` build the handshake refuses version data of another network, and node-to-client data it cannot read,
  with the texts of cardano-node 12.0.0.
- The `12.0` build requires the Dijkstra genesis and reads `TestDijkstraHardForkAtEpoch` without experimental hard
  forks, its greatest major protocol version is 12, and in Dijkstra its mempool refuses a local transaction whose
  validation took too long with the ledger's `MempoolFailure`.
- Under the `12.0` build `GetPoolDistr2` and `GetStakeDistribution2` report the epoch a voting key was registered in,
  and `GetLeiosCommittee` the pool of each seat, as cardano-node 12.0.0 does.
- Under the `12.0` build `DebugChainDepState` (`cardano-cli query protocol-state`) is written without a version,
  `DebugLedgerConfig` gives Dijkstra's era parameters the Peras round length (90 slots), and Dijkstra's pool
  parameters are answered in the build's own layout, as cardano-node 12.0.0 does.
- Under the `12.0` build `--config` reads the cardano-config envelope in format 5, as cardano-node 12.0.0 reads it:
  the Dijkstra genesis is required, and `PreparedForging` and the Leios announcement age limits are taken from it.
  `--network` reads each network's published configuration for cardano-node 12.0.1, now built in with its Dijkstra
  genesis, whose `minPoolMargin` that release corrected from 0.015 to 0. The other builds read the files they did.
- Under the `12.0` build a node-to-node connection's writer sends what is queued in batches; `EgressPollInterval` sets
  how long it waits once the queue is empty, at most 200 ms and none by default, and `ProtocolIdleTimeout` how long an
  unused connection stays open. A flat file's
  `TxSubmissionLogicVersion` is checked and refused in cardano-node's words, any value of the keys cardano-node 12.0.0
  no longer reads is accepted, and a transaction submission window it would stop at is refused at start.
- A node that finds no common version in a peer's or a local client's handshake reports the versions it offered, those the
  node does not know included, and its own, under every build; it named its own versions as the peer's.
