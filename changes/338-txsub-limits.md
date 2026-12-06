### Fixed (TxSubmission2, #338)
- **A peer that asks for nine or ten transaction ids or bodies at once is answered, not disconnected.** Every
  TxSubmission2 list was refused past eight items, and the whole connection (chain-sync, block-fetch and the Leios
  protocols with it) ended with `tx-submission-2 decode: batch limit exceeded`. A node running
  `TxSubmissionLogicVersion: TxSubmissionLogicV2`, as the Leios testnet's do, asks for up to ten. A message's lists now
  have no bound on their length but the byte limit of its state, as the reference's codec reads them: 65,535 bytes for a
  request and 2,500,000 for a reply (`byteLimitsTxSubmission2`; the replies were held to 524,400 bytes before). A request
  for more ids than the unacknowledged window of ten still ends the connection, as it does in the reference.
- **A transaction a peer sends twice in one reply is taken once.** Both copies went to the mempool; the reference's
  default (`TxSubmissionLogicV1`) inbound side keys a reply by transaction id and takes the last copy, keeping the peer.

### Changed (TxSubmission2, #338)
- **A peer's request that breaks the protocol is refused for the reference's reason, presented as the reference does.** The
  side that offers transactions refuses with the reference's `TxSubmissionProtocolError`, one case per constructor with
  its fields, and the log line gives it as the reference's traces do (`ProtocolErrorRequestedTooManyTxids (NumTxIdsToReq
  11) 0 (NumTxIdsToAck 10)`, for example). A window passed is counted, as the reference counts it, on the ids
  unacknowledged before the request's acknowledgement, and a request for bodies is checked from its last id to its first,
  so a request with both an unknown and a repeated id is refused for whichever comes last.

### Added (logging, #338)
- **`reconnecting` says when a lost connection is the firing of an approved deviation.** Its new `approvedDeviation`
  field (`record`, `rule`, `txId`) is present only then; today for a body asked for again under the same advertisement
  (`AlreadyRequested`, ADR 0008), whose `reason` is the reference's `ProtocolErrorRequestedUnavailableTx`. Counting these
  lines checks that no honest peer is refused.
