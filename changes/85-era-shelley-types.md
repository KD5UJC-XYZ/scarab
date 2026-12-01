### Added (era types, #85)

- Shelley has its era tag on the era types: its value, output and MultiSig script in the families, with the
  output and script classes' instances. Its native-script evaluation (`evalMultiSig`, and `validateMultiSig` for
  an era whose native script is Shelley's) stops where cardano-ledger's does: all of a list at the first script
  that fails, any at the first that holds, and `m` of a list once `m` hold. It gives the flat evaluation's
  verdicts.
- Shelley's, Allegra's and Mary's outputs are read from the store and written back to it unchanged, but for a Mary
  value with a zero quantity or an empty policy, which Mary's canonical value drops. Each read refuses a coin
  outside `Word64`, as an output's compact coin cannot hold one.
- Allegra's output is upgraded from Shelley's with its bytes. Its script is upgraded through the reference's
  `upgradeMultiSig`, which writes the script anew, so a script read in another encoding gets new bytes and a new
  hash. An output read in Shelley, Allegra or Mary and carried into Alonzo equals the output read in Alonzo.
- Nothing is wired into the node yet: Shelley, Allegra and Mary blocks still run on the flat rules.

### Changed (era types design, #85)

- The design's stage table is brought up to date. Stage 4b is done, and the block side's refusal on its first
  failure is #829. The mempool, local submission and failure encoders before Conway move into stage 5, together
  with stage 4's transaction translations into Babbage and Conway and the mempool's injection of a Babbage
  transaction into Conway. The list of era comparisons stage 5 removes now names only the `ledger` sites left.
  Transaction translations re-decode through CBOR from Allegra on, as the reference's do, reading the value
  serialised again rather than the bytes received.
