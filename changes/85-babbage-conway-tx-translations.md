### Added (ledger era types, #85)

- Babbage's transaction from Alonzo's and Conway's from Babbage's, as the reference translates them through
  CBOR (`TranslateEra BabbageEra (Tx TopTx)` and `TranslateEra ConwayEra (Tx TopTx)`, cardano-ledger
  f649f975): the body, the witness set and the auxiliary data, each as the bytes it was read from, read by the
  next era's decoder at that era's lowest version, the phase-two flag kept and the first part refused named.
  Nothing calls them yet; the mempool's injection of an earlier era's transaction will.
