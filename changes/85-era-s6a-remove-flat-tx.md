### Removed (era types, Stage 6a, #85)

- The flat transaction types (`Tx`, `TxBody`, `Witnesses`), `Purpose`, `ScriptContexts`, `CollectError`,
  flat `Phase2.{collect,evaluate,Observation}`, the flat `StAnnTx` (`era.StAnnTx` remains), `TxChecks.{scriptsNeeded,redeemersNeeded,providedScripts}`,
  `TxDependencies.{levels,Footprint.of}`, `Conway*.{decodeByFlat,fromEnvelopeByFlat}`, `*TxCert.fromFlat`,
  certificate and purpose `toStored` projections, `MempoolState.parse{,In,Parts}`, `InEra.Flat`, `node.mempool.EraTx`,
  `UtxoStore.readSet`, and `FlatEntries`.
- All rules, mempool admission, block application, tools, fuzz targets, and test suites decode and judge
  transactions solely through per-era types (`ShelleyTx`..`DijkstraTx`), with `TxEnvelope` splitting wire
  transaction segments and `EraTxError` propagated cleanly across `MempoolState`, `RelayedTransactions`,
  and `BlockTransport`.
- Under the storage format freeze (FMT-1), `ConwayCodecs.scala` and all persisted §3.6 storage codecs remain
  byte-identical; `enum Certificate` and `enum Pot` stay in `Tx.scala` solely for `ConwayCodecs.scala` with
  zero callers in rules, tools, fuzzers, or general tests (only the dedicated frozen-codec compatibility
  suite `ConwayCertificateCodecCompatSuite` exercises `ConwayCodecs.certificate` and `.certificates`).
