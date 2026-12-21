### Changed (Leios endorser-block store, #1688)

- **Under the Leios build, a write to the store of endorser blocks is confirmed before anything is reported as held, as
  rc-2026w51 does.** A body or transactions that arrive for a slot the immutable chain has passed are dropped by the
  store. The node took them as acquired, and reported them so to chain selection, the voter and the LeiosNotify
  servers. Now it reports nothing there and stops fetching that endorser block. If the immutable part of the store holds
  it, it counts as held.
- A transaction the store did not confirm is asked for again, and only a confirmed one is recorded as a source to copy
  from. If the store refuses transactions for their size, the peer that sent them is disconnected and that closure is not
  fetched any more.
- The node stops if the store holds only part of an endorser block the node forged itself.
- An endorser block the node forged is neither cached nor written once its slot has been pruned.
- The announcement of an endorser block the node forged takes its election's focus before the block is written, as a
  peer's would, so the election stays focused when the store says the block is unavailable.
- The cache of Leios transactions forgets the slots before a promotion's before the promotion starts.
- The format of the store does not change.
