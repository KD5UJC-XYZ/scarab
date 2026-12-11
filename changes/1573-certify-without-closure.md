### Fixed (Leios forging, #1573)

- Under the Leios build, the forger certifies the endorser block its parent announced when the vote state holds a
  certificate for it at the time it is read, as rc-2026w49's forge does, with or without the closure. The vote state
  is read once for a slot prepared ahead, when the preparation is made, and at the slot otherwise; a certificate
  assembled after that read is not used
  ([prepared forging](https://github.com/KD5UJC-XYZ/scarab/blob/main/docs/compatibility/relay-and-mempool.md#validation-time-limits)).
  Without the closure the certifying block carries no transaction and announces no endorser block, and chain
  selection parks it until the closure is acquired. A missing certificate is traced as `forgeNoLeiosCert`, against
  the announcing block.
- The acquired endorser blocks are points, kept with the slot they were last pruned to, and a certifying block is
  parked until the point its predecessor announced, at the predecessor's slot, is acquired, as rc-2026w49's chain
  selection parks it.
