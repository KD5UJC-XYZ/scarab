### Fixed (genesis start, #1832)

- The files a node starts from are read in the reference's order: the Byron, Shelley, Alonzo, Conway and Dijkstra
  genesis files and then the checkpoints file are each read, checked against the configured hash and decoded before the
  next is opened; the Byron genesis is decoded before its hash is compared. With faults in two of them that both nodes
  refuse while decoding, the first file's is reported, as the reference reports it. A slot length that is not whole
  milliseconds, which only Scarab refuses, is refused after every file is read. Cases where the two still name
  different files are listed in `docs/compatibility/native-genesis-start.md`.
- A DRep of the Conway genesis whose anchor has a data hash of other than 32 bytes is refused, as the reference
  refuses it.
