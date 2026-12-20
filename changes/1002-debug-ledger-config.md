### Changed (reference build 11.2, #1002)

- Under `--reference-build 11.2`, `DebugLedgerConfig` is answered to a client at node-to-client V23 in cardano-node
  11.2.4's form: Dijkstra's era parameters with the Peras round length (90), the trigger of the fork into Dijkstra
  (protocol version 12, or the epoch `TestDijkstraHardForkAtEpoch` sets with `ExperimentalHardForksEnabled`), and all
  24 fields of the Dijkstra genesis. At V20 to V22 it keeps cardano-node 11.1.3's form, and below V20 it is refused as
  before. The 11.1 and Leios builds answer as before. The 11.2 build does not run yet, so nothing changes in a running
  node.
