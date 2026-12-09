### Changed (the Leios reference build's re-pin to rc-2026w49, #1573)

- The Leios testnet's reference build is `--reference-build leios-rc-2026w49`, pinned at the release the respun
  testnet runs: cardano-node 2d43d1c5, cardano-ledger 7e72138b and ouroboros-consensus d6856cd1. It replaces
  `leios-rc-2026w47`, which is no longer a flag value. The start logs the new name and pins (`referenceBuild`).
- The build's ledger state layout is rc-2026w49's: the snapshot's outer version 2; a Shelley ledger state of
  `[tip, state, transition]`, with no cumulative transaction bytes; Praos2's record of why nothing is certifiable;
  a `NewEpochState` with the slot of its last tick first; a `LedgerState` with the last endorser block
  announcement; a `PState` with the pools' BLS key hashes; the reward update's pool minimums; and voting keys kept
  as their 192-byte uncompressed points. This is a storage format change approved by the owner (FMT-1): V10
  records the new name, with no new version and no migration.
- A snapshot recorded under a former name of the build, `leios-rc-2026w47` or `leios-b004fe0c`, is no longer read:
  its layout is not rc-2026w49's, so it is unknown and deleted at restore. Import the database of a node of the new
  build instead (`import-haskell-db`, then `import-ledger-snapshot --reference-build leios-rc-2026w49`). The
  refusal corpus recorded under `leios-b004fe0c` is refused by that name until it is recorded again.
- The devnet's Leios clusters run the rc-2026w49 image.
- W49 ignores the old `LeiosDbConfig` selector. A run configured with `InMemory` now opens its persistent
  endorser-block store under the database directory. Both release builds retain their previous parsing.
