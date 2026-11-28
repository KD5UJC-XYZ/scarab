### Fixed (ledger, #1540)

- The Shelley genesis's `updateQuorum` is kept a `Word64`, as the reference keeps it, from the
  genesis reader through the ledger's constants; it was clamped to the largest `Int`.
- The MIR certificate check of the eras before Conway compares the genesis delegates' signatures
  with the quorum narrowed to a 64-bit `Int`, as the reference does: a quorum of 2^63 or more wraps
  negative, so a MIR certificate needs no genesis delegate's signature there, where the node refused
  it.
- PPUP compares its vote counts with the `Word64` quorum, so a quorum from 2^63 up is never reached,
  as before.
