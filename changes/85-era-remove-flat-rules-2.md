### Removed (era types, #85)

- The flat transaction rules of Shelley to Babbage: LEDGER, UTXOW, UTXO, UTXOS, PPUP, DELEGS, DELPL and DELEG
  (`rules.ShelleyLedger`, `ShelleyUtxo`, `ShelleyCerts`, `Utxo`, `UtxoTests`) and the evidence that grouped their
  eras (`PreConway`). The suites that tested them alone judge each transaction by its era's LEDGER as the pool
  does, every refusal as the era's typed failures in the reference's order. The instant-stake updaters and the
  Shelley certificate-state changes the genesis registers with stay (`InstantStake.scala`, `ShelleyCertOps.scala`).
  The hand-run benchmark of the flat rules' checks (`ApplyBenchMain`) goes with them. Nothing the node does or stores
  changes.
