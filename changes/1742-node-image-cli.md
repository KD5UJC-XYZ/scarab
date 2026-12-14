### Changed (devnet, #1742)

- With `--node-image`, a `cardano-cli` command that names the socket of a pool running another image's node runs that
  image's `cardano-cli`, so the scenarios query an 11.2.1 pool, the `pool` scenario's leadership oracle among them,
  with 11.2.1's tools.
