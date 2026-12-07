### Changed (era types, #85)

- `TxSubmission2` (`TxSubmission2.eraCodec` including incremental chunked Dijkstra `GenTxId` decoding via
  `ProtocolWire.Reader.bytesOrChunked`/`ChunkedBytes`, `TxSubmission2.eraBodyId`, and
  `TxSubmission2.TransactionReader.{of, body(original, era), read(original, era)}`),
  `TxSubmission2Runtime`/`TxSubmissionClient.Source` (snapshot-atomic ticket-tracked outbound offer lookup
  via abstract `bodies`, with explicit `immutableBodies` for static inventories), `LocalTxMonitorServer` and `LocalMonitor` (ticket-ordered snapshot identity across
  `AwaitAcquire`) are verified and documented across every Shelley-based era (`Shelley`, `Allegra`, `Mary`,
  `Alonzo`, `Babbage`, `Conway`, `Dijkstra`) and across hard-fork era crossings, while preserving
  `TxSubmission2.{codec, encode, decode, decodePrefix, bodyId}` and
  `ProtocolError.ExpectedConway{GenTx,TransactionID,TransactionMembers}` as the Conway upstream-mock facade.
- `Mempool.add(raw, source)` reports `Rejection.NoLedger` when the pool holds no ledger instead of defaulting
  to Conway's era index, and the unused `LocalSubmission.ConwayEra` constant is removed.
- Multi-era tests in `TxSubmission2Suite`, `ServerSuite`, `ResponderLifetimeSuite`, `TxSubmissionLimitsSuite`,
  `LocalTxMonitorServerSuite`, `LocalMonitorSuite`, and `EraMempoolSuite` cover `TxSubmission2`,
  `LocalTxMonitor`, and mempool relay across all seven Shelley-based eras and era transitions.
