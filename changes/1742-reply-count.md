### Changed (logging, #1742)

- `txSubmissionCollected`'s `count` and `txSubmissionProcessed`'s `rejected` count the bodies of a peer's reply, a
  body sent twice counted twice, as cardano-node does, no longer the batch handed to the mempool.

### Changed (devnet, #1742)

- `devnet.py pool --observability` reports a difference from the draft observability specification's schemas that
  the Haskell pools' lines show too as the reference's form (`asReference`); only one they do not show fails the run.
