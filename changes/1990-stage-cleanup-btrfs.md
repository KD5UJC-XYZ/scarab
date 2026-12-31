### Fixed (storage, #1990)
- **An import on btrfs removes its staging directory.** The ledger snapshot and SCLS imports and the Mithril bootstrap listed
  their stage, when they removed it, through the descriptor opened while it was still empty. btrfs, and Docker's overlay on it,
  lists none of the entries created since, so the removal failed with `DirectoryNotEmptyException` and the stage stayed behind.
  The stage is now listed through a fresh descriptor of the same, verified directory.
