### Fixed (Leios, #1690)

- Under the Leios build a node opened on a database without received blocks, as `import-haskell-db` leaves one, keeps the
  block at its immutable tip for chain selection, as rc-2026w49 does. Before, if the next block certified the endorser
  block that tip announced, the node hid it for good and followed the chain no further, also after a restart.
