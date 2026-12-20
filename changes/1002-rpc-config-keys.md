### Changed (configuration, #1002)

- The gRPC keys of the configuration (`EnableRpc`, `RpcSocketPath` and, under `11.2` and the Leios build, the
  listener's address, port and TLS files) are read, and a configuration cardano-node refuses to start on for them is
  refused with its words: a value of another type, a combination that names no single listener, and `EnableRpc` without
  a `--local-socket`. The node still runs no gRPC server.
