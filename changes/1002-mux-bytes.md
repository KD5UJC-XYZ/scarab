### Added (reference build 11.2, #1002)

- Under the `11.2` build the node also counts the bytes its multiplexers send and read, by mini-protocol and our
  side of it, SDU headers included and the handshake's not, as cardano-node 11.2.4 does. They are exported every
  7 seconds with the failures, as `cardano_node_metrics_mux_egress_bytes_int`, `..._ingress_bytes_int` and their
  series by mini-protocol, and `localMux` for the local socket. The same snapshot is the reference's
  `Net.Mux.Counters.Remote` and `Net.Mux.Counters.Local` line, written where a `--log-severity` or the
  configuration's `TraceOptions` admits it, as the reference's default configuration does not.
