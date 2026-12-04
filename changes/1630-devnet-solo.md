### Added (devnet, #1630)

- `devnet.py solo` makes a one-pool network with the reference's own generator (`cardano-testnet create-env
  --num-pool-nodes 1 --testnet-magic 42`, Conway from the start) and runs only the Scala node, with that pool's
  keys and no peer. It passes when every block of the node's chain is one the node forged, linked from the genesis,
  the tip read through the node's socket grows, and a 5 ADA transfer built, signed and submitted with `cardano-cli`
  through that socket reaches a block the node forged.
