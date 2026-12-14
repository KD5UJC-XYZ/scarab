### Added (devnet, #1742)

- `pool`, `kes-rotate` and `dynamic-forging` take `--node-image [N=]IMAGE`, as `up` does: the Haskell pools run
  another reference image's `cardano-node`, so Scarab forges among cardano-node 11.2.1 pools.
  `pool-summary.json` names each Haskell pool's release under `nodes`.
