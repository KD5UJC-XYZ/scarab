### Fixed (mempool, #1002)

- Under `--reference-build 11.2`, a submitted or relayed transaction tagged Dijkstra is read as cardano-node 11.2.4
  reads it: decoded as Dijkstra, then decoded again in the era of the ledger, and held there if it is valid. One that
  the ledger's era does not read still gets the era mismatch, and one that Dijkstra's decoder refuses now ends a local
  client's connection without a reply. Before, every such transaction got the era mismatch. The `11.1` build is
  unchanged.
