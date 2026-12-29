### Added (tools, #1403)

- `BuiltinTimeMain budget` spends a transaction's and a block's whole budget on each Plutus builtin and prints the time,
  the CPU time and the allocation, `heap` the most heap the programs hold, and `export` writes them for a timer of the
  reference's evaluator (`scripts/oracle/plutus/timing`). `MempoolTimeMain` times the mempool's validation of valid
  transactions near the limits, alone and beside block application. The first results are section 79 of
  the performance log.
