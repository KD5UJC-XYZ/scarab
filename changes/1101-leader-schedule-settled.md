### Fixed (forging from a leader schedule, #1101)

- An epoch's `leaderSchedule` line said with `settled` false is said once more, settled, when the epoch begins if
  its nonce is settled by then, or else when the chain settles it during the epoch. Before, the settled schedule
  was logged only after a restart.
- The `leaderSchedule` line of the chain's first epoch says `settled` true: the epoch's nonce is the initial one,
  which no block changes. Before, it said false for ever, as no slot precedes the epoch to freeze a candidate in.
