### Changed (Dijkstra's forecast of a validity interval's end at rc-2026w50, #1805)

- Under the Leios build, Dijkstra's UTXO and SUBUTXO check a transaction with redeemers whose validity interval ends
  at or past the forecast horizon with their own `OutsideForecast`, as rc-2026w50's ledger does (cardano-ledger
  df9c5805). The end's time is read from the era history at the ledger's tip as it is, where Alonzo's check
  extended it linearly from the current slot and let such an end pass. On a fresh validation the verdict does not
  change, because building the transaction's script context already refused it (`TimeTranslationPastHorizon`); the
  refusal now lists `OutsideForecast` first, then that failure, as the reference lists them.
