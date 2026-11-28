### Fixed (node, #1542)

- `GetGenesisConfig` and `DebugLedgerConfig` read every whole number of the Shelley, Alonzo and
  Conway genesis files as the reference's `FromJSON` instances of their types read it, through the
  ledger's readers: a spelling the reference reads, such as `5e18446744073709551616` (whose 64-bit
  exponent wraps to 0), is answered as the plain number, where the answer was refused.
- A number outside its type, or one the reference's reader refuses, is the typed reason the answer
  has none, naming the field.
