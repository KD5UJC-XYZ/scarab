### Changed (reference build 11.2, #1002)

- Under `--reference-build 11.2` data a peer sends to one of the node's initiators while it is not running, or that
  an initiator's run leaves unread, ends the connection with `UnexpectedIngress`, as cardano-node 11.2.4 does. The
  `11.1` and Leios builds queue such data as before.
