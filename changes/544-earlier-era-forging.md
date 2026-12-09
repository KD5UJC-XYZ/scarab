### Added (block production, #544)

- A pool can forge in Shelley, Allegra, Mary, Alonzo and Babbage with its Shelley credentials. The Shelley-start `pool-eras` devnet checks adoption of its blocks on a Haskell node’s chain in every era. A Byron slot with these credentials reports `nodeNotLeader`.
