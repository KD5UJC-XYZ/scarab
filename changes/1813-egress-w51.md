### Changed (Leios, #1813)

- The Leios build schedules what it sends as rc-2026w51 does: in the share kept for peers with credit, a class of peers
  that was idle between two of its batches makes up for it; a sender that waits for the shared budget asks again when the
  budget's rate changes; and after a write that failed nothing else is written to that connection.
