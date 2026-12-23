### Changed (logging)

- The `mempoolAdded` and `mempoolRejected` lines say who offered the transaction: `origin` `local` for a local
  client, or `peer` with the peer's `remote` address as the `connection` lines write it (null on a bearer that is
  not a TCP socket). Admission is unchanged.
