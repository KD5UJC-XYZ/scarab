### Fixed (node, #1558)

- A topology's or a peer snapshot's relay address is told from a domain as the reference tells
  them apart, with `readMaybe` of iproute-1.7.15's `Read IP` over appar-0.1.8, which cardano-node
  11.1.3, 11.2.1 and b9c1dbea all link (`ReadIp`), not with ip4s: `1.2.3.4.`, `01.2.3.4`,
  `+1.2.3.4`, `\t1.2.3.4` and `fe80::1%eth0` are domains, and `0.0.0.0.` is no longer refused as
  the unspecified address, so the start under 11.1 and Leios goes on with it as a domain, as the
  reference's does (11.2's stops on its state layout before it reads the topology); spaces around an
  address, `::1:` and `:1:2:3:4:5:6:7:8` are addresses, as there. The reader is the same under every
  build.
- appar-0.1.8 is recorded as what the three builds link; `scripts/oracle/iproute-read` prints the
  reference's reading of an input.
