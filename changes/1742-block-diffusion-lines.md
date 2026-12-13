### Added (logging, #1742)

- A block's way through the node is logged as the reference traces it, with its fields, severities and namespaces:
  `downloadedHeader`, `sendFetchRequest`, `completedBlockFetch`, `addedToCurrentChain`, `switchedToAFork`,
  `serverHeaderUpdate` and `sendBlock`. `sendFetchRequest` is one line for each range requested, and none is written unless a
  `--log-severity` asks for them (`file:Chain=Info`).
- `resourceStats`, the reference's `Resources`: what the process has used, once a second, written and measured only
  where a `--log-severity` asks for it.
- `python3 scripts/devnet.py pool --observability <tier>` records Scarab's log and the Haskell pools' of one devnet
  and compares them: each line against the benchmarking team's specification and against the reference's own lines,
  and the milliseconds a block spends in each step on either node.

### Changed (logging, #1742)

- In the `cardano` format, `at` always has a fraction of a second.
