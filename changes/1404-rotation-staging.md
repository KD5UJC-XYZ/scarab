### Fixed (pool tooling, #1404)
- **The KES rotation driver (`scripts/pool/rotate_kes.py`) no longer reaches a file outside through a hard link or an
  exchanged staging directory.** A file with a second name is removed with a `warning` line and not overwritten, and
  the modes of a staged file are not set when it has one. The staged files are read, removed and completed through a
  descriptor of the staging directory, and a run whose staging directory was exchanged for something else ends with
  exit status 4 before the next command, the one that signs included. A backup of the key directory made with hard
  links is no longer zeroed with the old generation.
- **A FIFO, a device or an oversized file in the key directory no longer holds the driver**: in place of `.lock`,
  `rotation.json`, `last-counter` or a certificate it ends the run with exit status 4. A directory left as
  `current.tmp` is removed instead of failing every later rotation.
