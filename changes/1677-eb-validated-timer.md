### Changed (Leios, #1677)

- `leiosEbValidated`'s `duration` times what the reference's `EbValidated` times: the check of the endorser block,
  from after its body and closure are read from the store to its verdict. Before, it also covered those reads, the
  tick of the ledger state and the voter's check of its tip, so it read longer than the reference's for the same
  work. The voter now reads the body and the closure before it checks that the selection is still at the
  announcing block, as the reference does, so a missing body or closure is told as `BodyUnavailable` or
  `TxsUnavailable` even where the selection has since moved on. It checks the closure on the announcing block's own
  ledger state, as the reference does, without ticking that state to its own slot again.
