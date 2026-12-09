### Changed (era types, #85)

- `TxSubmission2` (`TxSubmission2.eraCodec` including incremental chunked Dijkstra `GenTxId` decoding via
  `ProtocolWire.Reader.bytesOrChunked`/`ChunkedBytes`, `TxSubmission2.eraBodyId`, and
  `TxSubmission2.TransactionReader.{of, body(original, era), read(original, era)}`),
  `TxSubmission2Runtime`/`TxSubmissionClient.Source` (snapshot-atomic ticket-tracked outbound offer lookup
  via abstract `bodies`, with explicit `immutableBodies` for static inventories), `LocalTxMonitorServer` and `LocalMonitor` (ticket-ordered snapshot identity across
  `AwaitAcquire`) are verified and documented across every Shelley-based era (`Shelley`, `Allegra`, `Mary`,
  `Alonzo`, `Babbage`, `Conway`, `Dijkstra`) and across
  hard-fork era crossings. Each build reads Dijkstra replies with its own ledger decoder, preserving
  `TxSubmission2.{codec, encode, decode, decodePrefix, bodyId}` and
  `ProtocolError.ExpectedConway{GenTx,TransactionID}` as the Conway upstream-mock facade
  (`ProtocolError.ExpectedConwayTransactionMembers` can still be returned for pre-Alonzo envelopes in `Allegra` and `Mary`).
- `Mempool.add(raw, source)` reports `Rejection.NoLedger` when the pool holds no ledger instead of defaulting
  to Conway's era index, and the unused `LocalSubmission.ConwayEra` constant is removed.
- Multi-era tests in `TxSubmission2Suite`, `ServerSuite`, `ResponderLifetimeSuite`, `TxSubmissionLimitsSuite`,
  `LocalTxMonitorServerSuite`, `LocalMonitorSuite`, and `EraMempoolSuite` cover `TxSubmission2`,
  `LocalTxMonitor`, and mempool relay across all seven Shelley-based eras and era transitions.

### Gaps (era types, #85)

- Standalone `TxSubmission2Engine.{decodePrefix,incremental}` bounds buffered input to `maxMessageBytes + 65,535`
  (`MaxFinalSduBytes`) so direct prefix calls cannot scan unbounded buffers, whereas live `Mux` drains all
  already-queued SDUs from the ingress buffer before decoding (`Network/Mux.hs:712-723`), so malformed elements past
  `maxMessageBytes + 65,535` within one queued mux receive report their decode error on the live wire while standalone
  `decodePrefix`/`incremental` report `MessageByteLimitExceeded` (#934).
