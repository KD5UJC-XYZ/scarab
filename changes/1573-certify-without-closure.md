### Fixed (Leios forging, #1573)

- Under the Leios build, the forger certifies the endorser block its parent announced whenever the vote state holds a
  certificate for it, as rc-2026w49's forge does, with or without the closure: without it the certifying block carries
  no transaction and announces no endorser block, and chain selection parks it until the closure is acquired. A missing
  certificate is traced as `forgeNoLeiosCert`, against the announcing block.
- The acquired endorser blocks are points, kept with the slot they were last pruned to, and a certifying block is
  parked until the point its predecessor announced, at the predecessor's slot, is acquired, as rc-2026w49's chain
  selection parks it.
