### Added (correspondence map, #1664)

- The node module is an area of the correspondence map: `scripts/check_correspondence.py` now refuses a new
  definition of the forger, the mempool, transaction submission, the Leios notify and fetch servers and clients,
  the chain sync and block fetch servers and the rest of the module that is neither mapped nor glue. Its 3,704
  definitions start in the baseline, 46 with the counterpart their own doc comment cites.
- The mempool's capacity and the endorser block's measure and scale are mapped at the pins of each build. The
  approved deviation of the exact capacity (#845) is recorded on its definitions, its clamp at 0 below 1,024 bytes
  of body and its count of one block where the reference divides by zero included, and so is the guard Scarab
  lacks at the Leios build's consensus, an endorser-block capacity of zero while the epoch's committee cannot reach
  a quorum (a Gap, #1573). The endorser block's measure adds its bytes exactly where the reference's wrap at 2^32,
  also within #845's approved exact arithmetic (#1664).
- The guard admits a new area's first baseline, over roots that no area of the target branch held. Renaming an
  area, moving a root or moving a module admits no key and discards no reviewed entry or glue line, and a root
  written otherwise than in its one form (no `.`, `..` or empty segment, trailing slash or symbolic link) is
  refused.
