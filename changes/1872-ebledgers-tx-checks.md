### Changed (Dijkstra EBLEDGERS reference checks, #1872)

- Under the Leios build (`leios-rc-2026w51`, cardano-ledger `8261c3ff`, cardano-ledger#6341), Dijkstra's `EB` and
  `EBLEDGERS` rules (`DijkstraEb.dijkstraEbTransition`, `DijkstraEb.ebLedgersTransition`,
  `DijkstraBlockRun.applyEndorserBlock`) check an endorser block's transactions against its announced references in
  the reference's exact order: first transaction count (`EbLedgersEbTxsCountMismatch`), then for each transaction its
  annotated hash (`EbLedgersEbTxHashMismatch`) and original byte length (`EbLedgersEbTxSizeMismatch`) before applying
  it, stopping at the first failing transaction under `whenFailureFreeDefault`.
- `DijkstraTx.TopTx` retains its original decoded block-format bytes (`DijkstraTx.originalBytes`, `hashAnnotated`,
  `originalBytesSize32`), and `LeiosClosureCheck.snoc` reuses `DijkstraEb.validateEbTxHash` and
  `DijkstraEb.validateEbTxSize` as `ReBuilder.hs` does at `8261c3ff`.
- Added `EncCBOR` and `DecCBOR` instances for `EbLedgersPredFailure` (tags 0 to 6, including `EbTxHashMismatch` and
  `EbTxSizeMismatch`) and `EbPredFailure` (tags 0 to 6), matching cardano-ledger `8261c3ff`.
- Releases `11.1` (`f649f975`) and `11.2` (`29a7d656`) do not have endorser blocks or `EB`/`EBLEDGERS` and are
  unaffected.
