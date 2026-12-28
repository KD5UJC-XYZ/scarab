### Changed (storage, node, #1969)

- A start on a database holding a ledger snapshot of another reference build than `--reference-build` is refused
  with exit status 1 and an `error` of kind `ReferenceBuildChanged`, before any store is opened, and so is
  `import-haskell-db` into such a target. A snapshot counts when its checksum holds and its header names a build
  whose layout the configured one does not read; a file of a version before V10 holds `11.1`, and a complete
  temporary file the writer left counts as the snapshot it was to become. The message names
  each such file and its build. No start deletes such a snapshot. Until now such a start deleted every ledger
  snapshot and its checkpoint and replayed the chain from genesis: since the `11.1`, `11.2` and Leios builds have
  layouts of their own, one restart of an `11.2` or Leios node without the flag did that. Start with the recorded
  build to keep the database. If it holds snapshots of more than one build, or a named file is known to be bad,
  move the files not wanted out of `<db>/snapshots`, with their checkpoints from `<db>/utxo/checkpoints`. To change
  the build on purpose, stop the node, remove `<db>/snapshots` and `<db>/utxo`, and start it with the new build
  ([troubleshooting](https://github.com/KD5UJC-XYZ/scarab/blob/main/docs/running/troubleshooting.md#the-node-stops-at-start-the-database-was-written-under-another-reference-build)).
  This also covers a snapshot under a name this build does not know, such as a former Leios name of another
  layout. A snapshot whose checksum fails is handled as before: the restore deletes it and tries the next older
  one, and a file of an unknown or retired format version stops the start at the format check. Under `11.1` the migration converts a pre-V10 file as before: it deletes one whose framing or sidecar does
  not decode, keeps one of another sidecar or format version unconverted for the restore to skip, and stops the
  start on any other failure. The reference deletes a snapshot it cannot decode, so this is an approved Deviation.
