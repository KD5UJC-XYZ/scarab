### Changed (devnet, #1002)

- `pool` and `relay` refuse Haskell pools of which some run cardano-node 11.1 and others 11.2, and say why: the two
  releases pay different rewards on this cluster's genesis stake, so they split when one is withdrawn.
- `e2e` records the epochs in which a complete same-point state matched and fails when an epoch after Byron has none.
- `e2e` re-registers a running pool beside an 11.2 node too, whose ledger state has one more field per pool.
- `e2e` has one list of the cases its load owes in each era its chain went through, refusals with their whole list of
  failures included, and judges an accepted one by the era of the block that holds it. A case the reference decides
  otherwise fails the run; one left out makes it incomplete, and it then exits 1. The nightly job
  still passes on the known unanswered queries alone. Two cases that no run had sent now are: Allegra's spend from a
  time lock and Alonzo's transaction with collateral.
- `relay` fails when the Haskell relay's tip was not read, and counts a sample without its answer as behind.
- `e2e` removes a container that an interrupted run was copying a node out of, and `e2e` and `relay` remove the copied
  binaries, `relay` also when its cluster did not start.
- A LocalTxMonitor check of `e2e` fails when a node refuses its payment, unless for spent inputs alone and with the
  payment in its mempool or on its chain.
- `relay --node-image` runs the pools and the Haskell relay on the `cardano-node` of another reference image.
- `ntc` under `--reference-build 11.2` submits transactions tagged Dijkstra to both nodes: one that both must take, and
  one its decoder refuses, on which both must end the connection. It needs an 11.2 node as pool 1 and refuses another.
