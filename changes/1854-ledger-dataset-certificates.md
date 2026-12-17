### Added (conformance reports, #1854)

- A hand-run report of Scarab's Conway certificate rules (`CERT`, `CERTS`, `DELEG`, `POOL`, `GOVCERT` and
  `PRE-CERT`) against r2rationality/cardano-ledger-dataset (`tools/runMain
  xyz.kd5ujc.scarab.ledger.conformance.LedgerDatasetMain <dataset/conway> <results-dir>`), whose results the
  dataset's `verify.py` scores. The dataset's spec-shaped inputs are read as strictly as its own reader reads
  them and realised in the era types as its own Haskell replay realises them, but for key hashes, which are
  derived from the numeric identifier byte by byte as the replay's script hashes are rather than from its fixture
  signing keys; an input outside the replay's profile, or one Scarab's types cannot hold, is reported
  unsupported, never as a pass. The
  expectations follow the Agda specification, not the reference Scarab follows: a difference is an observation,
  and the report is not part of CI or any gate.
