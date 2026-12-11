### Added (Leios certifying, #54)

- Under the Leios build the forger certifies: a block forged on a parent that announced an endorser
  block at least the certification gap earlier, for whose parent the vote state holds a certificate
  when it is read, carries the certificate and no transaction of its own. The endorser block it
  announces, if any, is made of the pool's transactions revalidated on the parent with the certified
  closure applied, where the slot's preparation applied that closure ahead of the slot; otherwise it
  announces none (#1573, #1689).
- The log lines `leiosBlockCertified`, `leiosBlockForged`, `leiosBlockAnnounced` and
  `leiosCertifiedAndAnnounced`; a certification that cannot be carried out stops the node.
- `devnet.py leios-traffic --follow --follow-forge POOL`: the Scala node is pool POOL of the
  reference Leios cluster, forging and voting, with that pool's reference node not started.
