### Fixed (TxSubmission2, #338)
- **A peer that asks for nine or ten transaction ids or bodies at once is answered, not disconnected.** Every
  TxSubmission2 list was refused past eight items, and the whole connection (chain-sync, block-fetch and the Leios
  protocols with it) ended with `tx-submission-2 decode: batch limit exceeded`. A node running
  `TxSubmissionLogicVersion: TxSubmissionLogicV2`, as the Leios testnet's do, asks for up to ten. A message's lists now
  have no bound on their length but the byte limit of its state, as the reference's codec reads them: 65,535 bytes for a
  request and 2,500,000 for a reply (`byteLimitsTxSubmission2`; the replies were held to 524,400 bytes before). A request
  for more ids than the unacknowledged window of ten still ends the connection, as it does in the reference.
