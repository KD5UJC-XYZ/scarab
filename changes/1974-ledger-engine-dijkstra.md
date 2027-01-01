### Added (ledger engine)

- `ledger-engine` covers Dijkstra ([#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974)), under the Leios testnet's build and 12.0:
  `LedgerEngine.submit` gives MEMPOOL's verdict and `LedgerEngine.inBlock` LEDGER's. So the module has every era from Byron on.

### Fixed (Dijkstra ledger)

- The text of a transaction refused for a slot past the era history's end prints the Peras rounds, as the reference's does
  ([#1865](https://github.com/KD5UJC-XYZ/scarab/issues/1865)).

### Fixed (ledger engine)

- `ledger-engine` calls bytes malformed that declare more items, pairs or string bytes than any input holds, as the reference
  does. In the eras from Shelley on it gave no verdict.
