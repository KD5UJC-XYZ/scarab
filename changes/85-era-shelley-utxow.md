### Added (era types, #85)

- Shelley's UTXOW (`transitionRulesUTXOW`) for Shelley, Allegra and Mary on the era types, each era running its
  own UTXO under it, as the reference writes it: the native scripts provided that do not hold (Shelley's MultiSig,
  Allegra's and Mary's Timelock), the missing and the extraneous scripts, the signatures of the key and bootstrap
  witnesses, the witnesses needed, the auxiliary data and the genesis delegates' quorum a MIR certificate needs, in
  its order, with Shelley's failure type in the three eras and each era's injections. UTXO's events are the era's
  own in every era. It gives the flat rule's judgments on every recorded Shelley, Allegra and Mary refusal and its
  changed forms, and the reference's refusal bytes where UTXOW, UTXO or PPUP alone refused. Nothing in the node
  runs it yet; the flat rules still apply these eras' blocks.
