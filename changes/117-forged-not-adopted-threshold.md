### Fixed (pool monitoring, #117)

- `PoolForgedBlockNotAdopted` compares the forge counters' totals (forged minus adopted minus lost), not their `increase()` over 30 minutes: `increase()` extrapolates each counter by its own samples, so a lost block left 3.05 - 2.03 - 1.007 > 0 and fired the alert with every block accounted for.
