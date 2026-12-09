### Changed (Leios, #1689)

- Under the Leios build the mempool now holds a new transaction back while the held transactions took longer than `MempoolTimeoutCapacity` to validate (default 5 s), as rc-2026w49 does (`NotEnoughSpaceLeft` until the pool changes); rc-2026w44 had no such wait. Under load the node no longer admits, relays and forges transactions a w49 node refuses.
