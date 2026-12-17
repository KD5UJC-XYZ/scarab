### Changed (reference build 11.2, #1002)

- Under `--reference-build 11.2` a PeerSharing message may be 5752 bytes, as in cardano-node 11.2.4, which
  leaves room in four TCP segments for the header of the mux SDU that carries it: a longer one from a peer
  is refused, and the node cuts its own answers to fit. The `11.1` and Leios builds keep 5760 bytes.
