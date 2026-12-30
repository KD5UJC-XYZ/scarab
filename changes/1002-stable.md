### Changed (the 11.2 build is named stable, #1002)

- `--reference-build 11.2` is `stable` in the help, in the start log's `stability` field and in error messages, where it
  was `pre-release`: upstream publishes cardano-node 11.2.4 as a stable release recommended for mainnet. The default
  stays `11.1`, and what a database records does not change.
