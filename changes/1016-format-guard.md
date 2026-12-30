### Changed (storage format check, #1016)

- `scripts/check_storage_format.py` reads the modules under `tools/` too, and no longer counts an edit of a definition
  no snapshot's body passes through (a pool's relays as the ledger peers and transaction bodies read them, a parameter
  update applied to the parameters) as a storage format change. It now sees the form of byte strings by reference build
  and the reading of cost models, which a stored state passes through, and its docstring names more of what it does not see. A storage format change may also edit the test
  suites of the Haskell state codecs. No byte Scarab reads or writes changes.
