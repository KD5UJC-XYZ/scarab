### Fixed (node, #1542)

- `GetGenesisConfig` and `DebugLedgerConfig` read every number of the Shelley, Alonzo and Conway
  genesis files they answer with as the reference's `FromJSON` instance of its type reads it: the
  words, the coins, the Conway committee's sizes, members and thresholds, the voting thresholds and
  the cost models' values. A spelling the reference reads, such as `5e18446744073709551616` (whose
  64-bit exponent wraps to 0), is answered as the plain number, where the answer was refused. This
  is the 11.1 build's reading; the 11.2 and Leios builds' aeson also refuses an exponent below
  -1024, which #1544 follows. The slot length, a decimal, is read as before, and the Conway
  genesis's injections (`delegs`, `initialDReps`) by their own reader, as before.
- The node's readers of the Conway genesis's voting parameters and committee, and of the cost
  models, read those numbers the same way, so the node starts with such a spelling of them.
- A number outside its type, or one the reference's reader refuses, is the typed reason the answer
  has none, naming the field: among them a security parameter of zero and a major protocol version
  above 13, which the reference reads as a `NonZero Word64` and a `Version`.
