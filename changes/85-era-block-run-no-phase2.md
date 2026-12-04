### Changed (era types, #85)

- The era rules' run of a block, the reference's `applyBlock`, is split from the node's phase-2 observations of a
  block's scripts, which the reference has none of: what every era's run has (the governance state held of the
  node's record, the stored outputs read once a run, the refusal with every failure accumulated, the context of the
  transactions' rules) is one base, and the run of Alonzo, Babbage and Conway adds the observations, counters and
  parallel evaluation on it, its behaviour unchanged.
- Shelley, Allegra and Mary, whose block body has no phase 2, get a run with none: no script evaluator, no
  observer, no counters, its defects holding no script without a verdict, and only these three eras can have one.
  Shelley's BBODY, which it will run, is not yet written; nothing in the node runs it, and the flat rules still
  apply these eras' blocks.
