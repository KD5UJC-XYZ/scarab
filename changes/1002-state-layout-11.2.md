### Added (storage, #1002)

- `--reference-build 11.2` reads and writes cardano-node 11.2.4's ledger state layout: `import-ledger-snapshot`
  imports its `state` files, `export-ledger-snapshot` exports them, and a V10 snapshot recorded as `11.2` holds
  them. Every place of a BLS key is read and written empty; a state that holds a key or
  a Leios committee is refused, typed, and so is a genesis pool's key. The snapshot format version does not change.
- `run` and `follow` still refuse `11.2` at start, now because its rules are not followed yet
  (`ReferenceBuildNotYet.Rules`), and the import refuses a chain under it that starts after Byron, whose
  genesis state 11.2.4 builds by rules not mirrored yet.
