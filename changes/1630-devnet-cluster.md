### Added (devnet, #1630)

- `docker/devnet/cluster.yaml`, a local devnet in which Scarab is one pool of three beside two pools of the official
  `cardano-node` 11.1.3 image, run with `docker compose -f docker/devnet/cluster.yaml up` from published images
  only. The official image makes a three-pool network with `cardano-cli conway genesis create-testnet-data --pools 3`
  (network magic 42, Conway from the start, slot 1 s, f 0.4, epoch 600 slots, k 24, equal stake, fresh keys); Scarab
  forges with pool 1's keys and the two pools as peers, and each pool has the other pool and Scarab in its topology.
  Like `docker/devnet/compose.yaml` it stands alone, interpolates no variable, pins its images by digest, and makes a
  new devnet at each `up` unless `SCARAB_DEVNET_KEEP=1` asks to resume the one in the volume. Where the kernel has no
  `/proc/self/io`, the pools run without resource statistics.
- `scripts/devnet_compose_check.py` runs both files, and the Devnet Compose workflow both with one image of the
  commit: in the cluster, each cardano-node pool's chain holds a block Scarab forged and Scarab's chain a block of
  each pool, and the faucet's transfer is seen through every node's socket.
