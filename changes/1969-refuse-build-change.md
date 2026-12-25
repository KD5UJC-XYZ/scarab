### Changed (storage, node, #1969)

- A start whose `--reference-build` is not the build the database was written under is refused with exit status 1
  and an `error` of kind `ReferenceBuildChanged`, before any store is opened. It names the snapshot, the recorded
  build and the configured one. Until now such a start deleted every ledger snapshot and its checkpoint and
  replayed the chain from genesis: since the `11.1`, `11.2` and Leios builds have layouts of their own, one restart
  of an `11.2` or Leios node without the flag did that. Start with the recorded build to keep the database. To
  change the build on purpose, stop the node, remove `<db>/snapshots` and `<db>/utxo`, and start it with the new
  build ([troubleshooting](https://github.com/KD5UJC-XYZ/scarab/blob/main/docs/running/troubleshooting.md#the-node-stops-at-start-the-database-was-written-under-another-reference-build)).
  This also covers a snapshot under a name this build does not know, such as a former Leios name of another
  layout, and a pre-V10 file, which holds `11.1`, under another build. A corrupt snapshot is still deleted and the
  next older one used. The reference deletes a snapshot it cannot decode, so this is an approved Deviation.
