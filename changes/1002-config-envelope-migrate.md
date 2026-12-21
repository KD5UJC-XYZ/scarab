### Added (reference build 11.2, #1002)

- Under `--reference-build 11.2` the node runs on a cardano-config envelope configuration given with `--config`,
  as cardano-node 11.2.4 does: cardano-config 2.2.3's `migrate`, its sections' reader and its resolution against
  the role's defaults and the command line, then 11.2.4's adapter to the node's configuration and its tracing
  options. At start the node prints the reference's `cardano-config:` lines. Checked against 11.2.4's
  `config resolve` on 828 recorded documents and command lines. A split `DatabasePath` is refused, and the
  reference's own command-line parse is not run (#1002 lists these and the other remaining differences).
  Under `11.1` and `leios-rc-2026w51`, and in a `--genesis-dir` directory, an envelope is refused as before.
