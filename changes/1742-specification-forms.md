### Changed (logging, #1742)

- Where the benchmarking team's draft observability specification and cardano-node write a field differently, the
  log now writes the specification's form: `genesis` for a point or a block hash at genesis, a transaction's whole
  id in the mempool's lines, and a snapshot's tip as `<hash>@<slot>`. `blockContext` also writes `slot`, `prev` and
  `blockNo` beside the reference's `current slot`, `tip` and `tipBlockNo`; `locli` reads `current slot` and
  `tipBlockNo`.
