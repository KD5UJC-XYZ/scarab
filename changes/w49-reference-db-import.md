### Added (Leios database import)

- Read W49 Leios SQLite partitions during offline Haskell database import, preserving written
  transaction offsets and refusing point states that the native store cannot represent.
