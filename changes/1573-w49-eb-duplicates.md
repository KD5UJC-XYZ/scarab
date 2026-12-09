### Fixed (Leios endorser blocks, #1573)

- When a producer receives repeated transaction references, it keeps the first occurrence and its
  declared size, matching the W49 ledger's endorser block encoding.
