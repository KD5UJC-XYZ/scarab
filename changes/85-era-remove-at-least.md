### Removed (era types, #85)

- `ShelleyBasedEra.atLeast`, the run-time era-order comparison (ADR 0007, amendment of 2026-12-07).
  Its last remaining caller in `ProtocolParams.update` (key 17) now matches exhaustively on
  `ShelleyBasedEra[E]`. Decoder-version comparisons (`DecoderVersion.atLeast`) are unchanged.
  Nothing the node does or stores changes.
