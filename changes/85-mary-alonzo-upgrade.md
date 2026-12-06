### Changed (era types, #85)

- A chain entering Alonzo upgrades Mary's protocol parameters with the Alonzo genesis, as the reference
  does (`upgradePParams` with the genesis's `UpgradeAlonzoPParams`, cardano-ledger f649f975): Alonzo's
  fields (the cost per UTxO word, the prices, the largest units of a transaction and a block, the largest
  value, the collateral's percentage and inputs) are the genesis's, and the genesis's PlutusV1 model is the
  only cost model. The ledger's network constants hold the genesis's upgrade, read with the genesis's other
  fields at start. A normal replay from Byron or Shelley translates as before: the replaced step also took
  the cost per UTxO word from the genesis, and the node's record already held the genesis's other Alonzo
  fields. A bare reference Mary record, which holds no Alonzo field, now enters Alonzo with the genesis's.
- On a devnet that starts in Conway, the passing Alonzo and Babbage states hold PlutusV1 alone, as the
  reference's do, where they held PlutusV3 as well; the Conway state the chain starts in is unchanged.
- A Mary parameter record outside Mary's types, which only a damaged record holds, stops the translation
  into Alonzo with the governance record's failure, as one into Dijkstra does; the failure's message names
  the era's record instead of Dijkstra's.
