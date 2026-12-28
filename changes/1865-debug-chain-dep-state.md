### Fixed (the Leios build's debug answers, #1865)

- Under the Leios build `DebugChainDepState` (`cardano-cli query protocol-state`) is answered in rc-2026w51's form in
  every era from Shelley to Conway: the TPraos or Praos state without a version around it, and Praos's last slot
  without its constructor (ouroboros-consensus ee9649b0). It was written in the release builds' form, which
  rc-2026w51's `cardano-cli` does not read. Dijkstra's answer already had the build's form.
- Under the Leios build `DebugLedgerConfig` gives Dijkstra's era parameters the Peras round length (90 slots), as
  rc-2026w51 does.
- The 11.1 and 11.2 builds answer both as before.
