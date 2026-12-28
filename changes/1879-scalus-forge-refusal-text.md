### Changed (node, #1879)

- The message that refuses `--forge` with `--plutus-vm scalus` now says that block production with Scalus waits for the full Scalus mode, in which Scalus's ledger rules and VM run together. It no longer says that genesis replays lift the refusal. The refusal itself and its exit status 2 are unchanged.
