### Changed (logging, #1742)

- `txSubmissionCollected`'s `count` and `txSubmissionProcessed`'s `rejected` count the bodies of a peer's reply, a
  body sent twice counted twice, as cardano-node does, no longer the batch handed to the mempool.

### Changed (devnet, #1742)

- `devnet.py pool --observability` reports a line's differences from the draft observability specification's schemas
  and no longer fails on them; the other checks of `observability.failures` still fail the run. A value's form, such
  as a transaction id's spelling, is compared with neither.
