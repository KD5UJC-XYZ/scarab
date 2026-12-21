### Added (reference build 11.2, #1002)

- The first part of 11.2's configuration envelope reader: cardano-config 2.2.3's `migrate` and the reading steps
  before the sections (the declared format version, the envelope's split, the warnings), checked against
  cardano-node 11.2.4's `config migrate` on 91 documents. The node does not read an envelope with it yet: under
  `--reference-build 11.2` an envelope is still refused, as before.
