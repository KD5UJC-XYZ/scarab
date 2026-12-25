### Changed (start-up, #1480)

- A Shelley genesis whose `slotsPerKESPeriod` is 0 is refused at start, with a message that names the field. The node used to start and then fail with a division by zero on the first header it checked. cardano-node starts with such a file and fails on the first header too.
