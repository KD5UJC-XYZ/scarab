### Fixed (ledger, #1691)
- **A Conway native script keeps its original bytes when the Leios build's chain crosses into Dijkstra, as rc-2026w49
  does.** The translation encoded each native reference script in the UTxO anew, as rc-2026w47's `upgradeTimelock` did.
  rc-2026w49's `upgradeNativeScript` keeps the bytes the script was read from. Where those bytes were not the canonical
  encoding (an indefinite list, an integer or a length in a longer head than needed), the script's bytes, size and hash
  changed. After the crossing a transaction spending an output locked by the original hash, with that reference script,
  was refused, and reference-script sizes in fees and limits differed from the reference's. The translation now keeps
  every output as it was. The live Leios testnet crossed at epoch 9 with no native reference script in its UTxO, so its
  pools' stored outputs are unaffected.
