### Removed (era types, #85)

- The flat block path, which no block has run since every Shelley-based era's blocks moved to their era rules:
  the flat BBODY (`ShelleyBbody`) and its body program (`EraBlock.Body`, `EraBlock.Plan`, `EraBlock.body`,
  `EraBlock.decode`), the flat reading of a block (`Prepared.Flat`), and the scripts made ahead for the flat
  rules' transactions (`ScriptsAhead.flat`, the flat collections, `MirrorRules.Ahead.flat`). `EraBlock` keeps the
  tick of a block to its slot, its context the network's constants, the era transition and the blocks after the
  voting deadline. Nothing the node does or stores changes.
- The suites that held the era runs of Shelley to Babbage to the flat block path hold them to its judgments,
  recorded before its removal (`fixtures/pre-conway-flat-blocks`); the Babbage block controls of the script
  results and auxiliary data run on Babbage's era run at protocol version 8, and the suites of the body
  programs, the node's workers and the scripts made ahead on Conway's.
- The `keys` mode of `ScriptsAheadHitBench`, which measured the flat collections only; its `contention` mode
  measures an era run's preparation.
