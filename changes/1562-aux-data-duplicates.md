### Fixed (ledger, #1562)

- A Shelley-to-Babbage block body whose auxiliary data map names a transaction's index twice has every entry
  read as the era's auxiliary data, in wire order, before the last entry of an index is kept, as the reference's
  `decodeIntMap` reads it: a block whose overwritten entry is no auxiliary data of its era is refused at decoding
  with that entry's typed refusal, where it was accepted before. Two valid entries still keep the last.
- From Conway (decoder version 9) an index named twice is refused as before.
