### Added (era types, #85)

- Shelley has its transactions on the era types: the body, with its time to live a class of Shelley's alone, its
  certificates (genesis delegations and moves of instantaneous rewards among them), its witness set, its auxiliary
  data (metadata alone) and the whole transaction, each with the class instances of its family, and Shelley's block
  body. Each is read from the bytes it arrived as and keeps them, so a transaction's id, its size and its witnesses'
  key hashes are those of the flat decoder.
- Each reader accepts and refuses what the flat decoder does on every recorded Shelley transaction and block, on
  the reference's decoder corpora and on byte mutants of them. It refuses in the reference's order: the keys of a
  body or witness set are read in the order they are written, and a block body's bodies are all read before its
  witness sets, and those before its auxiliary data.
- A Shelley native script is evaluated for the transaction's address witnesses alone, not its bootstrap witnesses,
  as the reference evaluates it.
- None of this is wired into the node yet: Shelley blocks still run on the flat rules.
