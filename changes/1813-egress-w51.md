### Changed (Leios, #1813)

- The Leios build schedules what it sends as rc-2026w51 does: in the share kept for peers with credit, a class of peers
  that was idle between two of its batches makes up for it; a sender that waits for the shared budget asks again when the
  budget's rate changes; and after a write that failed nothing else is written to that connection.
- The lookups of the pools' relays follow rc-2026w51 too: a change of `useLedgerAfterSlot` ends a round of lookups at once
  and the next one follows, and a name that does not exist loses its IPv4 and its IPv6 addresses together.
