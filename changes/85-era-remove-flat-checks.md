### Removed (era types, #85)

- The flat transaction checks of UTXO and UTXOW in `TxChecks` (`minUTxO`, `collateral`, `datumChecks`,
  `redeemerChecks`, `auxiliaryChecks`, `scriptsWellFormed`, `verifiedWits`, `neededWitnesses`,
  `failedNativeScripts`, `phase2`, `checkedPhase2` and the rest no era rule called), the flat phase-2
  collections made ahead (`Phase2.Inputs`, `Phase2.Kept`, `Phase2.Ahead`, `Phase2.collected` and flat
  preparation jobs), the unbuilt flat defects (`LedgerFailure.NativeScriptUnread`, `TxDefect.AuxiliaryData`,
  `TxDefect.PlutusFieldsBeforeAlonzo`), and the pool's flat first measure (`Capacity.phase1`).
  The suites that compared an era predicate with one of them are held to a recording of what the era predicate gave
  where the flat check gave the same (`fixtures/flat-tx-checks`); the reference-case suites that ran a flat check
  alone run the era's predicate on the transaction its decoder reads. Nothing the node does or stores changes.
