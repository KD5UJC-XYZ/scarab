### Changed (reference build 11.2, #1002)

- Every reference build has a ledger state layout, so the refusal of a build whose layout was not implemented
  (`ReferenceBuildNotYet.Layout`) is removed and `StateLayout.of` and `ReferenceLayout.of` give a layout for every
  build; the fallbacks that stood in for a missing layout are gone with it. `run` and `follow` still refuse `11.2`,
  whose rules are not followed yet. No behaviour changes under any build.
