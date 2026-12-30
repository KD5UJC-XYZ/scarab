### Added (tests of the storage format, #1016)

- Golden tests hold the bytes of the stores the storage format check did not see: whole directories of the immutable
  store and the volatile log, the rows of the RocksDB UTxO store and of the Leios endorser-block store, the digest of a
  checkpoint, the names in a database directory, and the names snapshots record their reference build by. The check pins
  these suites. The tests of the snapshot migrations now compare the amounts of rewards too. No byte Scarab reads or
  writes changes.
