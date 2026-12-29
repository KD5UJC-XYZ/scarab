### Fixed (header validation, #2024)

- Where two eras are configured to start in the same epoch after the first, a header is checked against the first of them,
  as the reference's forecast enters one era. The node took every era that was due, and refused the first era's header.
- A header of the next epoch, and the leader check of a slot there, use a predicted parameter update only once it is
  definite, or from the entered epoch's slot of no return, as the reference's TICKF does. The node used the prediction
  earlier when the epoch's only block came after its own slot of no return.
- Where Shelley and a later era are configured to start in the same epoch after a Byron one, the first block enters the
  later era too, as the reference's `extendToSlot` does. The ledger's tick stopped in Shelley. That block's Plutus counters are kept.
