### Added (conformance reports, #1854)

- A hand-run report of Scarab's Conway certificate rules (`CERT`, `CERTS`, `DELEG`, `POOL`, `GOVCERT` and
  `PRE-CERT`) against r2rationality/cardano-ledger-dataset (`tools/runMain
  xyz.kd5ujc.scarab.ledger.conformance.LedgerDatasetMain <dataset/conway> <results-dir>`), whose results the
  dataset's `verify.py` scores. The dataset's spec-shaped inputs are realised in the era types as its own Haskell
  replay realises them, and a value Scarab's types cannot hold is reported unsupported, never as a pass. The
  expectations follow the Agda specification, not the reference Scarab follows: a difference is an observation,
  and the report is not part of CI or any gate.
