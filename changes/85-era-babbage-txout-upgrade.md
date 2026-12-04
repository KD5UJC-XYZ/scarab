### Added (era types, #85)

- Babbage's output is upgraded from Alonzo's on the era types, as cardano-ledger's `upgradeAlonzoTxOut` does: the
  address, value and bytes are kept, a datum hash becomes the datum that names it, and the output has no reference
  script.
- An output read in its era and carried to the tip, through Babbage, Conway and Dijkstra, equals at each era the
  output read there: the recorded outputs of every era from Shelley to Conway, outputs holding native and Plutus
  reference scripts, and generated outputs of Shelley to Alonzo. At Dijkstra it is the output as the crossing
  rewrites it, which writes a native reference script anew.
- Nothing is wired into the node.
