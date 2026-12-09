### Added (devnet, #1664)

- `devnet.py leios-regimes`: the Leios devnet with the Scala node as one forging pool next to reference pools, driven
  through the regimes the default cluster never reaches: a committee that cannot reach a quorum (BLS keys registered
  in two waves, the first below `leiosQuorumStakeThreshold`), adaptive endorsements set explicitly, and a load that
  makes ranking blocks overflow soon after the chain enters Dijkstra. Judged from every producer's log, it fails
  when any producer announces an endorser block while no quorum is possible, is incomplete unless ranking blocks
  overflowed there and every producer's log can be read whole, and requires the Scala node and the reference
  producers to announce endorser blocks once the committee is quorate. `--rejudge RUN_DIR` judges a finished run's
  logs again.
  The Scala producer trusts its selected private reference peer. With adaptive endorsements enabled,
  a completed comparison requires a measured capacity scale from each producer during the quorate window.
  The judge uses the recorded node revision to determine when re-registered keys reach the committee.
  A Scarab mempool removal leaves its measured size unknown until the next reported total.
