### Added (devnet, #1664)

- `devnet.py leios-regimes`: the Leios devnet with the Scala node as one forging pool next to reference pools, driven
  through the regimes the default cluster never reaches: a committee that cannot reach a quorum (BLS keys registered
  in two waves, the first below `leiosQuorumStakeThreshold`), adaptive endorsements set explicitly, and a load that
  makes ranking blocks overflow from the start of Dijkstra. Judged from every producer's log, it fails when any
  producer announces an endorser block while no quorum is possible, is incomplete unless ranking blocks overflowed
  there, and requires the Scala node and the reference producers to announce endorser blocks once the committee is
  quorate.
