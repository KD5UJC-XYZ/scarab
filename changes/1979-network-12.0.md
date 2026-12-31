### Added (connections and configuration of cardano-node 12.0.0, #1979)

- Under the `12.0` reference build the node offers node-to-node 16 and node-to-client 23 and 24 without experimental
  protocols, as cardano-node 12.0.0 does, and promotes endorser blocks without evicting them from its transaction
  cache. The other builds do not change.
- Under the `12.0` build a connection has LeiosNotify and LeiosFetch only where it agreed on node-to-node 16 or later,
  as in cardano-node 12.0.0, so a peer of an earlier version never gets a message of a protocol it does not know.
- Under the `12.0` build the handshake refuses version data of another network, and node-to-client data it cannot read,
  with the texts of cardano-node 12.0.0.
- The `12.0` build requires the Dijkstra genesis and reads `TestDijkstraHardForkAtEpoch` without experimental hard
  forks, its greatest major protocol version is 12, and in Dijkstra its mempool refuses a local transaction whose
  validation took too long with the ledger's `MempoolFailure`.
- Under the `12.0` build `GetPoolDistr2` and `GetStakeDistribution2` report the epoch a voting key was registered in,
  and `GetLeiosCommittee` the pool of each seat, as cardano-node 12.0.0 does.
- Under the `12.0` build a pool whose metadata URL is chunked text is refused in the pool queries, as cardano-node 12.0.0
  reads only definite text there.
- Under the `12.0` build `--config` reads the cardano-config envelope in format 5, as cardano-node 12.0.0 reads it:
  the Dijkstra genesis is required, and `PreparedForging` and the Leios announcement age limits are taken from it.
  `--network` reads each network's published configuration for cardano-node 12.0.1, now built in with its Dijkstra
  genesis, whose `minPoolMargin` that release corrected from 0.015 to 0. A database made with the uncorrected file is refused
  (`NetworkMismatch`), as one made with any other genesis file is: sync a new one. The other builds read the files they did.
- Under the `12.0` build a node-to-node connection's writer sends what is queued in batches; `EgressPollInterval` sets
  how long it waits once the queue is empty, at most 200 ms and none by default. The writers of the local socket batch
  too and never wait.
- Under the `12.0` build the node takes `ProtocolIdleTimeout`, `TimeWaitTimeout`, `ChainSyncIdleTimeout` (0 is none) and
  `TxSubmissionInitDelay` from both forms of the configuration, as cardano-node 12.0.0 does, and so waits 60 seconds by
  default before it asks a new peer for transactions. `ResponderCoreAffinityPolicy` is read and reported as unused, and
  so is `PerasEnabled` where it is true. A flat file with several bad fields is refused for the one cardano-node 12.0.0
  names. Its `TxSubmissionLogicVersion`, `ResponderCoreAffinityPolicy`, `DiffusionMode`, `Protocol` and the names of its
  genesis and checkpoints files are checked and refused in cardano-node's words, any value of the keys cardano-node 12.0.0 no longer reads is accepted, and a transaction
  submission window it would stop at is refused at start.
- Under the `12.0` build the node asks a peer for at most two transactions in one request, and takes the last value of a
  key that a configuration envelope repeats, both as cardano-node 12.0.0 does.
