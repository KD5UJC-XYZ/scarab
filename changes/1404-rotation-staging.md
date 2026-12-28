### Fixed (pool tooling, #1404)
- **The KES rotation driver (`scripts/pool/rotate_kes.py`) itself no longer reaches a file outside through a hard
  link or an exchanged staging directory.** A file with a second name is removed with a `warning` line and not
  overwritten, so a backup of the key directory made with hard links is no longer zeroed with the old generation; a
  staged file with a second name is refused. The staged files are read, removed and completed through a descriptor of
  the staging directory. A run whose staging directory was exchanged for something else ends with exit status 4 before
  the next command, the one that signs included, and erases the new key wherever the directory was moved.
  `docker run -v` still takes that directory by path: a node that exchanges it while a container starts can have the
  container write its new files elsewhere (`docs/running/forging.md`).
- **A FIFO or a device in the key directory no longer holds the driver.** In place of `.lock`, `rotation.json`,
  `last-counter`, a certificate or `--log-file` it ends the run with exit status 4; so does a file over 1 MiB in place
  of any but the log and the lock. A directory left as `current.tmp` is removed instead of failing every later rotation.
