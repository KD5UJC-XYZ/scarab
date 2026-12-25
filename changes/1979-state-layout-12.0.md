### Added (storage, #1979)

- The reference build `12.0` (cardano-node 12.0.0) and its ledger state layout: version 3 of the `state` file, and the
  packed form of an output's assets in `tables`. Every command refuses `--reference-build 12.0` at start until the
  build's rules are in. The snapshot format version does not change, and the other builds' files keep their bytes.
