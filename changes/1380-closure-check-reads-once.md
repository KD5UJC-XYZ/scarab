### Changed (Leios voting, #1380)
- **The vote-time closure check reads each transaction's spent outputs once, and the ledger rules reuse the hash
  of a Dijkstra reference script taken when it is read.** It read the outputs from their stored form twice per
  transaction, once to size the reference scripts and once for the re-build, and the ledger rules hashed the same
  scripts again. On a replay of the Musashi closure of EB 674099 (134 script transactions, every one reapplied),
  the check's median went from 101.5 ms to 85.0 ms on one machine. Verdicts are unchanged.
