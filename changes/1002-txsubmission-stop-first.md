### Fixed (node-to-node transaction submission, #1002)

- A peer the governor takes out of active use ends transaction submission at its next blocking request, also while the
  mempool holds transactions it was not offered yet, as the reference's `timeoutWithControlMessage` does. Before, the
  request to stop raced the new transactions, so under steady traffic the peer often reached the time limit of 300 s
  and its healthy connection was closed.
