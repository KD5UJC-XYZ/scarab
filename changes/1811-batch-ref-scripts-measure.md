### Changed (Leios build rc-2026w50, #1811)

- The Dijkstra mempool measures a transaction's reference scripts as rc-2026w50 does: the top level's and each
  sub-transaction's, added up as LEDGER adds them, against `maxRefScriptSizePerTx`. Until now it counted the top
  level's alone, so the pool's capacity and a forged ranking or endorser block could take in more reference-script
  bytes than the block's limit allows.
