### Changed (reference build 11.2, #1002)

- Under `--reference-build 11.2` each node-to-node mini-protocol has the ingress limits of cardano-node 11.2.4,
  one for what the local initiator receives and one for what the local responder receives (ChainSync 464,640
  bytes and 72,141, BlockFetch 23,083,962 and 78,586, TxSubmission2 101,926 and 722,084), and each
  SDU's 8-byte header counts toward them. Accepted connections follow `--chain-sync-high` as
  outbound ones do. The `11.1` and Leios builds keep their limits. The `11.2` build is
  still refused at start until its state layout exists.
