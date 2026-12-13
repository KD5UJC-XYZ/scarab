### Added (the command line of `cardano-node run`, #222)

- `run` starts the node with the flags of `cardano-node run` that a tool starting the reference node passes
  (`--config`, `--topology`, `--database-path`, `--socket-path`, `--host-addr`, `--port` and the three Shelley
  credentials), with the reference's defaults, and any flag of `follow` besides. The credentials make the node
  forge, as they make the reference's. Each of these options is taken once, as the reference takes it, and a value may
  follow `=` (`--port=3001`); `run` opens no HTTP query server unless asked. Its stdout writes the reference's format, and the configuration file's
  `TraceOptions` choose its lines by severity, as cardano-node's choose them.
- `--shutdown-on-slot-synced` and `--shutdown-on-block-synced`, of `run` and `follow`, end the run with exit code
  0 once the tip of the node's chain reaches the slot or block number, written as the reference's
  `Shutdown.ArmedAt` and `Shutdown.Requesting`.
