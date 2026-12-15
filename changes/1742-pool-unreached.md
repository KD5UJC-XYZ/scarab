### Fixed (devnet, #1742)

- `devnet.py pool`, `kes-rotate` and `dynamic-forging` stop comparing ledgers once the Scala node's `/state` has not
  answered for the reference's block within a comparison's retries, and fail the run there, as a node that has left
  the pools' chain or stopped does. Each later comparison used to wait out the same retries, about five and a half
  minutes each on the pool devnet, so a run could pass nearly twenty silent minutes in its closing steps before it
  failed.
