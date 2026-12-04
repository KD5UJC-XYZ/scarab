### Added (devnet, #1630)

- `docker/devnet/compose.yaml`, a local devnet in which Scarab produces every block alone, run with
  `docker compose -f docker/devnet/compose.yaml up` from published images only: the official `cardano-node` 11.1.3
  image makes the network with `cardano-cli conway genesis create-testnet-data` (network magic 42, Conway from the
  start, slot 1 s, f 1.0, epoch 600 slots, k 60, fresh keys) and prints the faucet's address; the Scarab release
  image forges with the pool's keys and no peer; a `cli` container runs `cardano-cli` against the node's socket.
  Each `up` makes a new devnet unless `SCARAB_DEVNET_KEEP=1` asks to resume the one in the volume. Both images
  are pinned by digest, and the file interpolates no variable, so it runs unchanged once published.
- `scripts/devnet_compose_check.py` runs the file end to end, as `.github/workflows/devnet-compose.yml` does with
  an image of the commit on pull requests that change it, every night and on version tags: the node forges, the
  faucet's transfer is paid, a second `up` leaves the devnet alone, the node stops as a SIGTERM ends it, and
  `SCARAB_DEVNET_KEEP=1` resumes the devnet while a plain `up` makes a new one.
