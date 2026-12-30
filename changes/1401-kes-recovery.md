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
  300 slots later, and at once in a new KES period or after a SIGHUP that takes the same file and key, until the key
  file holds the key, on disk, with nothing at `kes.skey.next`. A SIGHUP whose recovery of the key file fails on
  a file operation is logged and counted the same way and refused, with the credentials in force kept; before, it
  stopped the node. The line's new field `retry` says whether the node tries again (`node`) or another SIGHUP is needed
  (`sighup`); the `PoolKesPersistFailed` alert says to read it there.
- Another key at `kes.skey.next`, a KES key or another file of the pool (a VRF key, a certificate, a file of voting
  keys), is no longer erased, by a write-back, a start or a SIGHUP; every write-back that meets it fails until it is
  moved away, with that cause or another met first. Nor does a write-back replace such a file at `kes.skey`. Another KES
  key there ends the write-back without a failure, as before; a file of another type is a failure with that file's
  error (`kesPersistFailed`), tried again every 300 slots. A write-back no longer erases a key put over `kes.skey`
  while it was replacing the file either: it fails and keeps it. Without the atomic exchange an instant remains in which such a key is
  lost, so publish a new pair in a directory of its own (`docs/running/forging.md`).
- The key is written back to the very file it was read from, at a start too; a link that moved between two lookups could
  direct it to another file.
- `kesWrittenByRename` is logged for a write-back that was retried, and for one that failed after the rename.
- Once a write-back without the atomic exchange has begun to erase the key file, the new key at `kes.skey.next` stays
  until it is in place, whatever is found meanwhile.
- A write-back never replaces a key file or a stage that holds the key at a later period than the key in memory: it fails
  until the key in memory has evolved as far. Before, it reported the key as saved.
- A `--kes-skey` path that ends in a link to a missing file is a missing key file. Before, the link itself could be written
  back to.
- A key file or a stage whose lookup fails is not taken for absent: a start or a SIGHUP is refused, and a write-back
  fails, with both files as they were. (A credential file whose lookup fails at a SIGHUP's first check still
  disables forging, as in the reference.) A stage that is a hard link to the key file loses that name, and the key
  file is not erased.
- A symbolic link at `kes.skey.next`, or at the file `--kes-skey` was found to lead to when it was read, is refused
  (`SymbolicLink`) wherever it leads: one at the stage's name refuses a start or a SIGHUP and fails a write-back, one
  put at the key file later fails a write-back, and neither the link nor any file is changed. Before, what it led to
  could be read as the key or erased. `--kes-skey` itself may still lead through links.
- A stage or a key file that was there before is written over itself, the same bytes, before it is forced to disk and
  the other copy erased: after a force that failed, a later one can succeed without having written the bytes. The node
  therefore needs write access to `kes.skey` to erase a stage beside it at a start, as it does to write a key back. A
  documented limit: a loss of power during that write relies on the disk not damaging a sector it is writing over
  (`docs/running/forging.md`).
- A write-back that cannot read the key file or its stage changes neither, and fails; before,
  it could replace or erase the file it had not read, or report success beside it.
- The recovery forces the directory before it erases the predecessor an exchange left, and the key file and its directory
  before it takes a key it found in place; a failure of the latter refuses nothing and is not reported. The directory is forced after the
  name `kes.skey.next` is removed too.
- A start or a SIGHUP refuses a key at an earlier period than the one it had just put in order, if one is put in the key
  file from outside meanwhile (`KeyFileReplaced`). Before, it took that key.
- A documented limit: if another program changes the KES key files at the very moment the node saves or loads the key,
  the key file can be lost, or in very rare cases an older copy of it loaded (`docs/running/forging.md`).
- The operational certificate is read before the KES key, as the reference reads them; with both missing, the
  certificate is the one named.
