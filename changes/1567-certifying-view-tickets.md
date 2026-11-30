### Changed (mempool performance, #1567)

- The certifying view asks the pool whether each transaction it kept is still held by a binary search over the pool's ticket order, instead of building a set of every held ticket on each change of the pool: under the Leios testnet's transaction load that set was about 9% of the node's CPU and 6% of its allocation.
