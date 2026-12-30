### Changed (how a peer is asked for transactions, #1002)

- Under every reference build, the default `11.1` and the Leios build included, the node asks a peer for at most two
  transaction bodies in one request, as each build's cardano-node does. Under `11.1`, `11.2` and the Leios build it asked
  for up to eight. A window of three offered transactions now takes two requests, one after the other.
