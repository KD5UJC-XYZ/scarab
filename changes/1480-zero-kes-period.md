### Changed (start-up, #1480)

- A Shelley genesis whose `slotsPerKESPeriod` is 0 is refused at start, with a message that names the field. The node used to start and then fail with a division by zero when a header check or forging first needed a KES period. cardano-node starts with such a file and fails at the same point.
- `scripts/pool/rotate_kes.py` refuses such a file as a configuration error, where it stopped with a `ZeroDivisionError`.
