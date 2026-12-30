### Fixed (mempool, #1002)

- Under `--reference-build 11.2`, a submitted or relayed transaction tagged Dijkstra is read as cardano-node 11.2.4
  reads it: decoded as Dijkstra by the decoder of 11.2.4's ledger, then, when the ledger is of an era from Shelley to
  Conway, decoded again in that era and held there if it is valid. One that the ledger's era does not read still gets
  the era mismatch, and one that Dijkstra's decoder refuses now ends a local client's connection without a reply.
  Before, every such transaction that reached a pool with a ledger got the era mismatch. At a tip in Byron the pool still has no ledger and, for that,
  refuses every transaction it can read.
- Under the default build (`11.1`) and under `11.2`, the Dijkstra decoder now takes what the ledgers of cardano-node
  11.1.3 and 11.2.4 take and later ones do not: an empty set of guards, and a redeemer purpose named twice (the last
  counts). A peer that relays such a transaction is no longer disconnected for it. From Shelley on, the default
  build still answers every transaction tagged Dijkstra with the era mismatch, as 11.1.3 answers each one that it
  reads; at a tip in Byron the pool has no ledger and refuses it for that.
- Under `11.2` that decoder reads a pool's voting key and proof in their compressed forms, as 11.2.4's does, and
  refuses the uncompressed ones.

### Changed (mempool, #1002)

- The mempool reads a transaction's inputs from the UTxO store only after its size is accepted and, except under the
  default build (`11.1`), after it is read in the ledger's era, as the reference does. One refused before that costs no
  read of the store.
