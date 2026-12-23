### Changed (Leios forging, #1811)

- The Leios build's forger takes the mempool's transactions once for each block, as rc-2026w51's does, in steps of 100
  that apply them again in order, until the block and its endorser block are full or the time is up. A block prepared
  ahead of its slot has the time left until the slot; one forged without preparation has 0.1 s. Under rc-2026w49's
  rules a prepared block kept taking transactions in until its slot: one that arrives after the snapshot now waits for
  the next block.
- `MempoolTimeoutCapacity` no longer sets how long a forged block may spend on its transactions, and the pool's own
  transactions are applied again even at the same tip and slot.
- The `Mempool.GetSnapshotFor` debug event always has `steps` and `done`, and no longer has `cached`.
