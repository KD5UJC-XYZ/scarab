### Fixed (forging from a leader schedule, #1101)

- An epoch's `leaderSchedule` line said with `settled` false is said once more, settled, when the epoch begins if
  its nonce is settled by then, or else when the chain settles it during the epoch. Before, the settled schedule
  was logged only after a restart.
