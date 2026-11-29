### Fixed (ledger, #1562)

- A Shelley-to-Babbage block body whose auxiliary data map names a transaction's index twice has each entry the map
  drops read as the era's auxiliary data, in wire order, as the reference's `decodeIntMap` reads every entry before
  it keeps the last of an index: a block whose overwritten entry is no auxiliary data of its era is refused at
  decoding with that entry's typed refusal, where it was accepted before. Two valid entries still keep the last.
- The entry kept is read with the transaction, after its body and witness set, as before, so a block whose map
  names each index once is read and refused as before.
- From Conway (decoder version 9) an index named twice is refused as before.
