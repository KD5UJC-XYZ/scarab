### Added (node, ledger, #1923)

- `node`: Dijkstra `MissingRedeemers`, `SubMissingRedeemers` (all seven `DijkstraPlutusPurpose` tags and all `DijkstraTxCert` variants including v12 10/11-field `RegPool` with optional `BlsKey`) and UTXOS `CollectErrors` (`CollectError` and v12 `DijkstraContextError` / `ConwayContextError` / `BabbageContextError` / `AlonzoContextError` with stack-safe `SubTxContextError`) now encode to reference CBOR and answer with `MsgRejectTx` instead of closing the local submission connection (#1923).
- `node`: pinned `DijkstraRejectionSuite` goldens for SUBUTXOW tags 1–17 and SUBUTXO tags 1–10, `MissingRedeemers`, `SubMissingRedeemers`, and `CollectErrors` (#1923).
- `ledger`: `EbLedgersPredFailure`, `EbPredFailure`, and `DijkstraLedgerPredFailure` decode detached `RecD` `Mismatch` records (`9f ff <supplied> <expected>`) through `CborRead.record` and `DetachedRecords` (#1923).
