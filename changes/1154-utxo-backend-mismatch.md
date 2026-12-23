### Fixed (storage, #1154)

- Switching `--utxo-store` on an existing database (`rocksdb` to `memory` or `memory` to `rocksdb`)
  no longer restores a snapshot over an empty UTxO set or fails with a RocksDB I/O error. Both
  directions now report a typed `CheckpointProblem.BackendMismatch`, which the snapshot fallback
  keeps on disk without using (matching `ouroboros-consensus`'s `MetadataBackendMismatch`), falling
  back to an older compatible snapshot or replaying from genesis.
