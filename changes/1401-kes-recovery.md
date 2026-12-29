### Changed (node, #1401)

- The recovery of an interrupted KES key write-back does not take the key back a period, but for damage from outside
  that looks like the node's own erasure (the first limit of ADR 0015's amendment of 2026-12-28), and installs only the
  key the operational certificate names. Beside a `kes.skey` that cannot be read, `kes.skey.next` replaces it only when its key
  is the certificate's and the damage is the node's own unfinished erasure; before, any valid stage did, among them
  the predecessor an exchange leaves there and a key of another certificate. Otherwise the start or the reload is
  refused with the key file's error and both files are left (`docs/running/forging.md`).
- A key file whose key the certificate does not name is refused before either file is touched, and two files that are
  both damaged stay as they are; before, the stage was installed or erased first.
- A stage that cannot be erased is a typed failure (`KesFileFailure`), and stays in place for a later write-back or the next start to erase.
  Before, it was removed without its erasure, and nothing said so. A start ends with exit code 1.
- A running node no longer stops when it cannot write its evolved KES key back or erase the old one. It logs
  `kesPersistFailed`, counts `scarab_kes_persist_failures_total` and signs on with the key in memory; it tries again
  300 slots later, and at once in a new KES period or after a SIGHUP that takes the same file and key. A SIGHUP whose recovery of the key file fails on
  a file operation is logged and counted the same way and refused, with the credentials in force kept; before, it
  stopped the node. The line's new field `retry` says whether the node tries again (`node`) or another SIGHUP is needed
  (`sighup`), and so does the `PoolKesPersistFailed` alert.
- A write-back no longer erases a whole key of another KES key at `kes.skey.next`, nor a key put over `kes.skey` while it
  was replacing the file: it fails and keeps them. Without the atomic exchange an instant remains in which such a key is
  lost, so publish a new pair in a directory of its own (`docs/running/forging.md`).
- The key is written back to the very file it was read from, at a start too; a link that moved between two lookups could
  direct it to another file.
- A write-back retried by the rename logs `kesWrittenByRename`.
- A key file or a stage whose lookup fails is not taken for absent: a start or a SIGHUP is refused, and a write-back
  fails, with both files as they were. (A credential file whose lookup fails at a SIGHUP's first check still
  disables forging, as in the reference.) A stage that is the key file under a second name loses that name, and
  the key file is not erased.
- A write-back that cannot read the key file or its stage changes neither, and fails; before,
  it could replace or erase the file it had not read, or report success beside it.
- The recovery forces the directory before it erases the predecessor an exchange left.
- The operational certificate is read before the KES key, as the reference reads them; with both missing, the
  certificate is the one named.
