### Changed (Leios endorser-block store, #1688)

- **The store of endorser blocks (`leios/` in the database of a node of the Leios testnet build) keeps each one by slot and
  hash, as the reference's LeiosDB does, in a new format, version 2.** An endorser block announced at two slots has its own
  body and transactions at each. A store an earlier build made is refused with `UnknownFormat` and left as it is; nothing
  converts it. Move `leios/` away and run
  `import-haskell-db` on a reference node's database, or sync from an empty database directory. Ledger
  snapshots and the databases of mainnet, preprod and preview are not affected.
- `import-haskell-db` refuses to start when `leios.import/`, where it works, may hold a store to keep (`StageOccupied`): one
  moved there, or those of an import cut short while it put the new one in place. It deleted whatever was there before.
- Opening the chain database deletes the promoted endorser blocks from the immutable tip's slot on, as the reference does.
- The start does not yet repair a chain whose certified endorser block the store lacks, or holds in part, which it now
  reports only. Until it does, do not start a build
  with this format on a Leios database you want to keep.
