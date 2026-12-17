### Changed (reference build 11.2, #1002)

- Under `--reference-build 11.2` the side that offers transactions checks each TxSubmission2 request for bodies
  as cardano-node 11.2.4 does: each entry of the unacknowledged window is served once, the oldest first, and a
  request for an id whose entries have all been asked for ends the connection with `ProtocolErrorDuplicateTxIds`.
  The `11.1` build keeps the approved rule, which refuses such a request with `AlreadyRequested`, and so does the Leios build until its network catches up with rc-2026w50 (#1813).
