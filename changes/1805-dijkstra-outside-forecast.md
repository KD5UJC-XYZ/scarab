### Changed (Dijkstra's forecast of a validity interval's end at rc-2026w50, #1805)

- Under the Leios build, Dijkstra's UTXO and SUBUTXO refuse a transaction with redeemers whose validity interval
  ends past the forecast horizon (`OutsideForecast`), as rc-2026w50's ledger does (cardano-ledger df9c5805). The
  end's time is read from the era history at the ledger's tip as it is. Before, the history was extended linearly
  from the current slot, as Alonzo does, so such an end passed, in a block or in the mempool, where a rc-2026w50
  node refuses it.
