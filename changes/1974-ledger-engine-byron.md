### Added (ledger engine)

- `ledger-engine` covers Byron ([#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974)): `ByronEngine.submit` gives the ledger's
  verdict on a payment, a delegation certificate, an update proposal or a vote as a client submits it, and `ByronEngine.inBlock` on a
  block's payment. As in the reference, a submission is judged on its canonical encoding and not on the bytes sent.

### Fixed (Byron ledger)

- Byron's version steps, and the slots of its delegation, updates and end, wrap or stop where the reference's machine words do
  ([#1974](https://github.com/KD5UJC-XYZ/scarab/issues/1974)): the script version after 65,535 and the software version after 2^32 − 1 are 0,
  an activation slot stops at the greatest slot, and the slot from which an update can start Shelley wraps. No public network is near these values.
