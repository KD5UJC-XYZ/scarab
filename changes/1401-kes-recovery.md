### Changed (node, #1401)

- The recovery of an interrupted KES key write-back never takes the key back a period, and installs only the key the
  operational certificate names. Beside a `kes.skey` that cannot be read, `kes.skey.next` replaces it only when its key
  is the certificate's and the damage is the node's own unfinished erasure; before, any valid stage did, among them
  the predecessor an exchange leaves there and a key of another certificate. Otherwise the start or the reload is
  refused with the key file's error and both files are left (`docs/running/forging.md`).
- A key file whose key the certificate does not name is refused before either file is touched, and two files that are
  both damaged stay as they are; before, the stage was installed or erased first.
- A stage that cannot be erased is a typed failure (`KesFileFailure`), and stays in place for the next start to erase.
  Before, it was removed without its erasure, and nothing said so. A start ends with exit code 1; a running node stops
  with 5 for an error of the file system, or 6 when the write makes no progress, and a failure at a SIGHUP logs
  `kesPersistFailed` with the operation, as one at a write-back does.
- A write-back that cannot read the key file or its stage changes neither, and is a failure that stops the node; before,
  it could replace or erase the file it had not read, or report success beside it.
- The recovery forces the directory before it erases the predecessor an exchange left.
- The operational certificate is read before the KES key, as the reference reads them; with both missing, the
  certificate is the one named.
