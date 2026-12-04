### Added (configuration, #1635)

- `follow --network preview|preprod|mainnet` reads the network's official configuration, topology, peer snapshot,
  checkpoints and genesis files from copies built into the node's JAR and image, so a node is started by naming the
  network instead of fetching the files and passing their paths. The files are read where they are built in, as
  `--config` and `--topology` read files on disk, every genesis hash verified; nothing is written for them. The flag
  excludes `--config`, `--topology` and `--genesis-dir`, which keep working as before. The node logs which set it
  read (`officialConfiguration`: the network, the page, and the revision and date of the copies). An Improvement:
  cardano-node always takes the files.
- The copies are the files the environment pages publish, byte for byte, from a pinned revision of
  input-output-hk/cardano-playground, each file's SHA-256 recorded and checked; a new playbook refreshes them before
  each release, and the configuration guide says how to run on the files as currently published instead.
