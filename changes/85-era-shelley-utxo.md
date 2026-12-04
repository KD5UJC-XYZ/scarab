### Added (era types, #85)

- Shelley's UTXO (`utxoInductive`, with PPUP under it) and Allegra's (`utxoTransition`, which Mary runs) on the
  era types, as the reference writes them: their predicates in its order, the time to live, the validity interval,
  the least lovelace (an output holding an asset is never too small, as `pointwise (<)` has it) and Allegra's limit
  of 4,000 bytes on an output's value, with each era's failure types and Shelley's failures injected into Allegra's
  and Mary's as each reference build injects them. They give the flat rule's judgments on every recorded Shelley,
  Allegra and Mary refusal and its changed forms, and the reference's refusal bytes where UTXO or PPUP alone
  refused. Nothing in the node runs them yet; the flat rules still apply these eras' blocks.
