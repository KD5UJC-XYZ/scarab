### Changed (node, #1401)

- The recovery of an interrupted KES key write-back never takes the key back a period, and installs only the key the
  operational certificate names. Beside a `kes.skey` that cannot be read, `kes.skey.next` replaces it only when its key
  is the certificate's and the damage is the node's own unfinished erasure; before, any valid stage did, among them
  the predecessor an exchange leaves there and a key of another certificate. Otherwise the start or the reload is
  refused with the key file's error and both files are left (`docs/running/forging.md`).
- A stage that cannot be erased is a typed failure (`KesFileFailure`, exit code 5), and stays in place for the next start to
  erase. Before, it was removed without its erasure, and nothing said so.
- The operational certificate is read before the KES key, as the reference reads them; with both missing, the
  certificate is the one named.
