### Added (Leios certifying, #54)

- Under the Leios build the forger certifies: a block forged on a parent that announced an endorser
  block at least the certification gap earlier, for whose parent the vote state holds a certificate
  when it is read, carries the certificate and no transaction of its own. The endorser block it
  announces, if any, is made of the pool's transactions revalidated on the parent with the certified
  closure applied, where the slot's preparation applied that closure ahead of the slot; otherwise it
  announces none (#1573, #1689).
- The log lines `leiosBlockCertified`, `leiosBlockForged`, `leiosBlockAnnounced` and
  `leiosCertifiedAndAnnounced`. A certificate the forger cannot place stops the node: a certification gap that
  cannot be computed from the slot length and the parameters' periods, a parent hash of the wrong width, or a
  certificate on genesis. A certified closure that does not apply on the parent leaves the certifying block with no
  transaction and no endorser block.
- `devnet.py leios-traffic --follow --follow-forge POOL`: the Scala node is pool POOL of the
  reference Leios cluster, forging and voting, with that pool's reference node not started.
