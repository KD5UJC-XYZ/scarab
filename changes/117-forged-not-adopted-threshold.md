### Fixed (pool monitoring, #117)

- `PoolForgedBlockNotAdopted` fires on a whole missing block (`> 0.5`), not on the fraction `increase()` leaves when a forged block is lost: a lost block's counter starts the window at zero and extrapolates less than the forged and adopted counters, so 3.05 - 2.03 - 1.007 fired the alert with every block accounted for.
