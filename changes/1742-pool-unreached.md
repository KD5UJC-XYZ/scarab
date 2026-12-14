### Fixed (devnet, #1742)

- `devnet.py pool`, `kes-rotate` and `dynamic-forging` stop comparing ledgers once the Scala node has not reached the
  reference's tip within a comparison's retries, and fail the run there. Such a node has left the pools' chain or
  stopped. Each later comparison used to wait out the same retries, about five and a half minutes each on the pool
  devnet, so a run could pass nearly twenty silent minutes in its closing steps before it failed.
