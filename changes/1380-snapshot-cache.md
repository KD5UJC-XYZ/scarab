### Changed (Leios forging, #1380)

- A Dijkstra block forged at its slot without a preparation, and certifying nothing, takes the pool's own revalidated transactions when the pool is at its parent and the slot is the one after it, at which the pool judged them, as rc-2026w49's `getSnapshotFor` reads its cache; at any other slot or tip the pool is revalidated, within the time limit of #1689. Before, the forger revalidated the whole pool at every led slot. A certifying block takes no snapshot.
