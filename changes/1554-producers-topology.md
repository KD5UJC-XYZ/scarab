### Fixed (node, #1554)

- A topology file with a legacy `Producers` key is no longer refused as unsupported: the key is
  ignored, as `networkTopologyFromJSON` ignores every key it does not read under the three builds
  (ouroboros-network c45735a5, 4646039f and 2f1c154f, read by cardano-node 11.1.3, 11.2.1 and
  b9c1dbea). Under the builds the node runs (11.1 and Leios), a file with `Producers` and
  `localRoots` and `publicRoots` now starts the node as it starts the reference; one with
  `Producers` alone is refused for its missing `localRoots`, as the reference refuses it, and the
  start stops.
- `ConfigProblem.UnsupportedTopology`, which nothing raises any more, is gone.
