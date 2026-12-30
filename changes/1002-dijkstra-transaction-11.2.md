### Fixed (mempool, #1002)

- Under `--reference-build 11.2`, a submitted or relayed transaction tagged Dijkstra is read as cardano-node 11.2.4
  reads it: decoded as Dijkstra by the decoder of 11.2.4's ledger, then, when the ledger is of an era from Shelley to
  Conway, decoded again in that era and held there if it is valid. One that the ledger's era does not read still gets
  the era mismatch, and one that Dijkstra's decoder refuses now ends a local client's connection without a reply.
  Before, every such transaction got the era mismatch. At a tip in Byron the pool still has no ledger and refuses
  every transaction for that. The `11.1` build is unchanged.
- That decoder now takes, under the 11.2 build only, what 11.2.4's takes and later ledgers do not: an empty set of
  guards, a redeemer purpose named twice (the last counts), and a pool's voting key and proof in their compressed
  forms, whose uncompressed forms it refuses. A peer that relays such a transaction is no longer disconnected for it.

### Changed (mempool, #1002)

- The mempool reads a transaction's inputs from the UTxO store only after the transaction is read in the ledger's era
  and its size is accepted, as the reference does, so one refused before that costs no read of the store.
