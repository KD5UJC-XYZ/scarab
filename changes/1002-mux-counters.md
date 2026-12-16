### Added (reference build 11.2, #1002)

- Under the `11.2` build the node counts, across all its connections, how its multiplexers fail, as cardano-node
  11.2.4 does. Each connection is counted once, by its end: a timeout, an overrun, a protocol error, a read or write
  error, the peer's close while a mini-protocol runs, or a mini-protocol's own failure, by its number and our side.
  Every 7 seconds the counts are exported under the reference's names, `cardano_node_metrics_mux_*` for node-to-node
  connections and `cardano_node_metrics_localMux_*` for the local socket's. The bytes per mini-protocol and the
  `Net.Mux.Counters` trace are not written yet. A reset or a broken pipe counts as a read or write error, because
  the JVM reports no errno.
