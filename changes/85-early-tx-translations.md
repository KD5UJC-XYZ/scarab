### Added (ledger era types, #85)

- Allegra's transaction from Shelley's, Mary's from Allegra's and Alonzo's from Mary's, as the reference
  translates them through CBOR (`TranslateEra AllegraEra (Tx TopTx)`, `TranslateEra MaryEra (Tx TopTx)` and
  `TranslateEra AlonzoEra (Tx TopTx)`, cardano-ledger f649f975). Allegra and Mary write the whole transaction, a
  list of three of the parts as the bytes they were read from, and read it with the next era's decoder at that
  era's lowest version; Alonzo reads the body, the witness set and the auxiliary data apart, names the first part
  refused, and marks the transaction as passing phase two. Nothing calls them yet; the mempool's injection of an
  earlier era's transaction will.
