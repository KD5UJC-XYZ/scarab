### Changed (Leios voting, #1380)
- **The vote-time closure check reads each transaction's spent outputs once, and hashes each Dijkstra
  reference script once.** It read the outputs from their stored form twice per transaction, once to size the
  reference scripts and once for the re-build, and the ledger rules hashed the same scripts again. On a replayed
  Musashi closure of 134 script transactions, every one reapplied, the check went from 101.5 ms to 85.0 ms.
  Verdicts are unchanged.
