### Added (Leios database import)

- Read W49 Leios SQLite partitions during offline Haskell database import, preserving written
  transaction offsets and refusing point states that the native store cannot represent.

### Removed (Leios database import)

- The rc-2026w47 LeiosDB SQLite schema is no longer supported in either direction:
  `import-haskell-db` no longer reads its three-table `leios.vol.db` and `leios.imm.db`, and
  `LeiosReferenceDb.exportFrom`, which wrote them from the Leios store, is gone. A database whose
  files lack W49's written-transaction markers (`txWritten`) is refused with
  `UnsupportedSchema` before anything is staged.
