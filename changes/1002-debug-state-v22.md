### Changed (reference build 11.2, #1002)

- Under `--reference-build 11.2`, `DebugNewEpochState` and `DebugEpochState` (`cardano-cli query ledger-state`) are
  answered to a client at node-to-client V16 to V22 in cardano-node 11.1.3's form, the 11.1 layout, so that its
  decoder reads them, and at V23 in cardano-node 11.2.4's; also inside `GetCBOR`. That form has no place for the
  mark snapshot's epoch, so each such answer is logged as `debugStateInOlderLayout` (`Notice`), Scarab's own line.
  The 11.1 and Leios builds answer as before. The 11.2 build does not run yet, so nothing changes in a running node.
