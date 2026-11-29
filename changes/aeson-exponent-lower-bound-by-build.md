### Fixed (ledger, #1544)

- Under `--reference-build 11.2` and `leios`, the readers that mirror aeson's `parseIntegral` refuse a
  JSON number whose exponent, as written, is below -1024, as aeson 2.2.5.1, which those builds link,
  refuses it: the genesis check and readers (the `Integer`, `Natural` and `Coin` fields, the
  components of a ratio's object form, the genesis pools), the Dijkstra genesis, the configuration's
  snapshot durations and the `GetGenesisConfig` and `DebugLedgerConfig` answers. The configuration's
  `DiffTime` s (the mempool timeouts, the accepted connections' delay) take the same bound. Under
  `11.1` (aeson 2.2.5.0) such a number is read as before. The refusal is
  `NumberError.ExponentBelowBound`, rendered as aeson words it for an `Integer`.
- The genesis check reads the Shelley `slotLength`, a `Fixed`, with aeson's exponent bounds: above
  1024 refused under every build, below -1024 under 11.2 and Leios.
- The readers of bounded words and `Int64` take no exponent bound under any build, as before.
- The 11.2 and Leios builds' aeson 2.2.5.1 is registered in `docs/data/reference-pins.json`.
