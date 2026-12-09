### Changed (Leios, #1689)

- The forger revalidates the mempool's Conway and Dijkstra transactions for its snapshot within a time limit, as rc-2026w49 does: in steps of 100, the clock read between steps, until all are revalidated or the limit is reached (the larger of 0.1 s and a tenth of `MempoolTimeoutCapacity`, 0.5 s by default), and forges with the prefix reached.

- Ordinary snapshots use the pool directly at the same tip and slot. The `Mempool.GetSnapshotFor` debug event reports the tip, slot, limit and duration, plus the step count and stop reason for computed snapshots.
