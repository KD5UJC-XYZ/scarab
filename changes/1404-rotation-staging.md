### Fixed (pool tooling, #1404)
- **The KES rotation driver (`scripts/pool/rotate_kes.py`) itself no longer reaches a file outside through a hard
  link or an exchanged staging directory.** A file with a second name is removed with a `warning` line and not
  overwritten, so a backup of the key directory made with hard links is no longer zeroed with the old generation; a
  staged file with a second name is refused. The staged files are read, removed and completed through a descriptor of
  the staging directory. A run whose staging directory was exchanged for something else ends with exit status 4 before
  the next command, the one that signs included, and erases the new key wherever the directory was moved; what was put
  in its place is kept as `.exchanged-<random>` with a `warning` line. So is a staging directory left by a stopped run when
  it holds anything but the files of a generation, and a file over 1 MiB in what is erased.
  `docker run -v` still takes that directory by path: a node that exchanges it while a container starts can have the
  container write its new files elsewhere (`docs/running/forging.md`).
- **The new key and certificate are forced to disk before the generation counts as complete**, so a power cut cannot
  leave an empty pair in the place of the one it replaced.
- **Only a lock that another run holds is "busy" with exit status 0**; a file system that cannot lock ends the run with 4.
- **A FIFO or a device in the key directory no longer holds the driver.** In place of `.lock`, `rotation.json`,
  `last-counter` or the certificate in use it ends the run with exit status 4, and in place of `--log-file`, or while a
  recorded rotation is being finished, with 2; so does a file over 1 MiB in place
  of any but the log and the lock. The temporary link of a switch has a new name each time, so nothing left as
  `current.tmp` fails a rotation.
- **A malformed `rotation.json` ends the run with exit status 4 before anything is changed**, not with 1, the status of a
  refused reload. One whose `old` is the `current` link, another file of the driver's or no directory is malformed too;
  before, the end of the rotation removed what it named, and the node then had no key to start with.
- **Exit statuses say what to do.** A missing or malformed certificate or genesis file, or no `docker`, ends the run with
  4, not with 1. A signal that cannot be sent, or a log that cannot be read, after the link moved ends it with 2 (run
  again), not with 3 or 4, which say that the link was not moved.
- **`last-counter` is read only when the node does not report the pool's counter**, and a value below the certificate in
  use is ignored. When it cannot be written, a finished rotation warns and ends with 0.
- **The pool's counter is asked for with a copy of the certificate in use.** When `node.cert` of the first generation is a
  link out of the key directory, the `cardano-cli` container could not read it, and the driver counted from the last
  counter issued here instead of the chain's.
