### Changed (the Leios build's requests for transaction bodies, #1813)

- Under the Leios build the side that offers transactions checks each TxSubmission2 request for bodies as
  rc-2026w51 does, and as the `11.2` build already did: each entry of the unacknowledged window is served once, the
  oldest first, so a transaction offered again is served again. A request for an id whose entries have all been
  asked for still ends the connection, now reported as the reference's `ProtocolErrorDuplicateTxIds` where it was
  the approved deviation `AlreadyRequested`, and also, in a request that names an unknown id before such an id,
  where it was `ProtocolErrorRequestedUnavailableTx`. The same requests are served and refused as before; the `11.1` build
  keeps the approved rule.
