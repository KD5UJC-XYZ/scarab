### Fixed (ledger, #1544)

- Under the 11.2 build (`--reference-build 11.2`) and the Leios testnet build, the readers that
  mirror aeson's `parseIntegral` refuse a JSON number whose exponent, as written, is below -1024, as
  aeson 2.2.5.1, which those builds link, refuses it: the genesis check and readers (the `Integer`,
  `Natural` and `Coin` fields, the initial funds, legacy and embedded, the components of a ratio's
  object form, the genesis pools), the Dijkstra genesis, the configuration's snapshot durations and
  the `GetGenesisConfig` and `DebugLedgerConfig` answers. The configuration's `DiffTime` s (the
  mempool timeouts, the accepted connections' delay) take the same bound, on aeson's machine-width
  exponent. Under the 11.1 build (aeson 2.2.5.0) such a number is read as before. The refusal is
  `NumberError.ExponentBelowBound`, rendered as aeson words it for an `Integer`.
- The Shelley `slotLength`, a `Fixed`, is read with aeson's exponent bounds by its first reader at
  start and by `GetGenesisConfig`: above 1024 refused under every build, below -1024 under 11.2 and
  Leios. A slot length of `1e1025`, which stopped the node with an uncaught exception, is a typed
  refusal, and one whose milliseconds a 64-bit integer does not hold is
  `SlotMillisecondsOutOfRange`.
- The readers of bounded words and `Int64` take no exponent bound under any build, as before.
- The 11.2 and Leios builds' aeson 2.2.5.1 is registered in `docs/data/reference-pins.json`.
