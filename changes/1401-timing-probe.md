### Changed (tools, #1401)

- `TimingProbeMain`, the hand-run timing probe for the crypto math, is in the `tools` module, no longer in the
  `crypto` jar the node ships: `sbt "tools/runMain xyz.kd5ujc.scarab.crypto.vrf.TimingProbeMain"`. What it measures
  and prints is unchanged.
