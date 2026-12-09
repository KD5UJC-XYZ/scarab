### Changed (Leios, #1677)

- `leiosEbValidated`'s `duration` times what the reference's `EbValidated` times: the check of the endorser block,
  from after its body and closure are read from the store to its verdict. Before, it also covered the voter's check
  of its tip, those reads and a tick of the ledger state, none of which the reference's times. As in the reference,
  the voter now reads the body and the closure before it looks up the announcing block's ledger state, which it
  takes while that block is still the selection's tip, so a missing body or closure is told as `BodyUnavailable` or
  `TxsUnavailable` even where the selection has since moved on. It checks the closure on the announcing block's own
  ledger state, as the reference does, without ticking that state to its own slot again.
