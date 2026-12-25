### Added (ledger engine)

- The module `ledger-engine` gives the ledger's verdict on one transaction to programs that run no node: a `Session` is a
  whole ledger state at one slot, `LedgerEngine.submit` gives the ledger's part of the judgment on a client's submission, and
  `LedgerEngine.inBlock` a block's transaction at its index. What this build could not decide is a `NoVerdict`, never a
  refusal. It adds no rule and changes no behaviour of the node
  (`docs/design/ledger-engine.md`).
