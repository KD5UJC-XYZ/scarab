### Changed (Leios store, #1688)

- The chain database's open checks the immutable chain against the Leios store, as the reference's does: a block
  whose certified endorser block the store's immutable partition does not hold is cut, with every block after it, and
  fetched again (`immutableIncomplete`).
- A Leios store without the mark that the chain was checked against it has every chunk checked once, and then the
  newest at each open. An import, and a stop for a missing endorser block, remove the mark.
- Each promotion is forced to disk before its blocks are appended, and the store syncs its log when it closes.
- An open refuses a `leios.import/` directory that an import left without its marker, where it made an empty store
  before.
- The promotion at open that earlier builds ran, and its `endorserBlocksIncomplete` line, are gone.
