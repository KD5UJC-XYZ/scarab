### Fixed (Leios endorser blocks, #1573)

- When a producer receives repeated transaction references, it keeps the first occurrence and its
  declared size, matching the W49 ledger's endorser block encoding. The forge trace reports that
  body's reference count and the total transaction bytes it declares.
- The W49 producer checks the ranking body against its ledger maximum. An endorser block selected
  under its own ledger budget no longer vetoes the ranking block at signing. Native RocksDB reads these stored references under the ledger decoder, including
  when completing the locally forged closure. The peer receive limit stays at 600,000 bytes.
