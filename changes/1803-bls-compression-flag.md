### Changed (BLS keys and proofs of rc-2026w50, #1803)

- A Leios BLS verification key (192 bytes) or proof of possession (96 bytes) whose first byte has the compression
  flag is refused at decode, as rc-2026w50's cardano-base (`0e095885`) refuses it. Under rc-2026w49 the flag made
  blst read a compressed point from the buffer's first half and ignore the rest, so a pool registration or a
  genesis key in that form was accepted. A w50 node refuses such a registration, so a node that admitted it would
  part from the chain.
