### Changed (era types, #85)
- **Conway's EPOCH enacts on Conway's typed proposals.** At the epoch boundary the node reads Conway's proposals,
  and the actions the DRep pulser enacted, into the era's `Proposals` and applies the reference's
  `proposalsApplyEnactment`, `returnProposalDeposits`, `updateNumDormantEpochs` and `updateCommitteeState` to them,
  the functions Dijkstra's EPOCH applies; the deposits are counted again from the proposals' `gasDeposit`. The flat
  record's own enactment no longer runs on the node's path, and the record is written back unchanged in form. The
  same proposals are enacted and removed, the same deposits returned and counted, and the same dormant epochs
  counted.
