### Fixed (networking, #1002)

- Under the `11.1` and Leios builds an accepted connection's ChainSync ingress limit follows `--chain-sync-high`, as a
  dialled one's does. Before, it kept the default, so with a window above 300 a full burst of valid replies on an accepted
  connection the node also syncs from could end it with `IngressLimit`. With the default window nothing changes.
