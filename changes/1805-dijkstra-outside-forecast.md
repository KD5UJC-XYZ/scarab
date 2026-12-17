### Changed (Dijkstra's forecast of a validity interval's end at rc-2026w50, #1805)

- Under the Leios build, Dijkstra's UTXO and SUBUTXO check a transaction with redeemers whose validity interval ends
  at or past the forecast horizon with their own check, as rc-2026w50's ledger does (cardano-ledger df9c5805):
  UTXO refuses it as `OutsideForecast`, SUBUTXO a sub-transaction as `SubOutsideForecast`. The end's time is read
  from the era history at the ledger's tip as it is, where Alonzo's check extended it linearly from the current slot
  and let such an end pass while that slot was within the history. For the tested transaction, whose Plutus V3
  script's context translates the end, a fresh validation's verdict does not change, because building that context
  already refused it (`TimeTranslationPastHorizon`); the refusal now lists `OutsideForecast` first, then that
  failure, as the reference lists them.
