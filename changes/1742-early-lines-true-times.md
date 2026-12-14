### Changed (devnet, #1742)

- `devnet.py pool --observability` no longer fails a run whose leadership check comes before its slot: a release
  build of Scarab builds a block up to 50 ms ahead, and its lines say when each step ran. It fails a run in which
  anything leaves a node before its slot instead: an `AdoptedBlock`, or a block it forged (or forged and discarded at
  the onset) adopted, offered to a peer by ChainSync or sent, before the slot starts, or a leadership check more than
  50 ms before it.
