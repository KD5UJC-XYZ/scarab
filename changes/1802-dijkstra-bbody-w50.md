### Changed (Dijkstra BBODY at rc-2026w50, #1802)

- Under the Leios build, Dijkstra's BBODY checks the header's certificate flag against the body both ways, as
  rc-2026w50's ledger does (cardano-ledger df9c5805). It refuses a certificate under a header that says there is
  none with `LeiosCertBlockHeaderFlagMismatch`, which replaces `LeiosCertMissing` (tag 5, now with the mismatch).
  With a certificate, a missing announcement and transactions beside it are both reported. After any failure, no
  transaction is checked: LEDGERS runs only on a block nothing refused. A block from a peer whose flag and body
  disagree was already refused before BBODY, by both builds, as not matching its header.
