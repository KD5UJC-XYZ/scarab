### Fixed (storage, #1155)

- RocksDB UTxO checkpoints now run `RocksDB.verifyChecksum()` read-only during snapshot admission, catching damaged
  `.sst` / `.blob` table blocks before they are hard-linked into `utxo/live`; a failed checksum maps to
  `CheckpointProblem.ChecksumFailed` and deletes the damaged snapshot and checkpoint so startup falls back to an older
  valid snapshot or genesis replay instead of entering a restart crash loop.
