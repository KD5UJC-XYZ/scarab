# Fixture licenses

Upstream licenses and notices for the test vectors under `fixtures/`:

- `network/`: handshake, mux, KeepAlive and BlockFetch byte vectors derived from
  IntersectMBO ouroboros-network, network-mux, cardano-diffusion and
  ouroboros-consensus (`ouroboros-network-*`, `network-mux-NOTICE`,
  `ouroboros-framework-NOTICE`, `cardano-diffusion-NOTICE`, `block-fetch-*`).
  The `scalus-*.hex` vectors come from Scalus-node (`scalus-node-LICENSE`).
- The CDDL under `models/src/main/cddl/upstream/cardano-blueprint` (the Blueprint's LeiosFetch messages) is
  Apache-2.0: `cardano-blueprint-LICENSE` and `cardano-blueprint-NOTICE`.
- `opcert/`, `praos/`, `sum6/`, `vrf/`: header, VRF, KES and operational-certificate
  vectors from public Cardano chain data and IntersectMBO cardano-base and
  cardano-ledger (`cardano-ledger-LICENSE`, `cardano-ledger-NOTICE`).
- `vrf-cardano-base/`: the ECVRF draft-03 test vectors of IntersectMBO cardano-base
  (`cardano-base-LICENSE`, `cardano-base-NOTICE`).
- `vrf-proof-to-hash/`: proofs derived from those vectors (the same licence files).
- `wycheproof-ed25519/`: keeps Wycheproof's licence beside the vectors (`LICENSE`).
- `reference/cardano-config-migrate/`: configuration documents of IntersectMBO cardano-config's tests
  (`cardano-config-LICENSE`; the repository has no NOTICE) and of cardano-node's `configuration/cardano`
  (Apache-2.0, as the repository NOTICE records for cardano-node).
- `reference/cardano-config-resolve/`: what cardano-node 11.2.4 makes of those documents (the same licence files).
- `reference/cardano-config-defaults/`: cardano-config's role defaults (`cardano-config-LICENSE`).
- `reference/cardano-config-migrate-12.0/`, `reference/cardano-config-resolve-12.0/` and
  `reference/cardano-config-defaults-12.0/`: the same of cardano-config 5.0.0.0 and cardano-node 12.0.0 (the same
  licence files).
- `witness/`: the strict Ed25519 corpus. It keeps its own license and provenance
  files under `fixtures/witness/licenses` and `fixtures/witness/provenance`
  (sodium ISC, speccheck/Wycheproof, Cardano Apache-2.0 and the Weavechain
  arithmetic attribution).

All upstream licenses are retained verbatim. No private corpus or native oracle
binary is included.
