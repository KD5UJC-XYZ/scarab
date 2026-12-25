### Added (ledger, #1979)

- The ledger rules of the planned `12.0` reference build follow cardano-ledger 12.0.0 where it differs from
  11.2 and from the Leios build: the committee's seats, the votes of retired pools, withdrawals of zero in legacy
  mode, starting balance intervals in the contexts of Plutus V1 to V3 with their failure tags, the size of a
  multi-asset value, the collateral inputs before Conway, the transactions in a block, and Conway's limits on a
  block's units and reference scripts, which its LEDGERS checks. The other builds are unchanged, and
  `--reference-build` does not take `12.0` yet.
