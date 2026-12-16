### Changed (the Leios reference build's re-pin to rc-2026w50, #1799)

- The Leios testnet's reference build is `--reference-build leios-rc-2026w50`, pinned at the release of
  2026-12-15: cardano-node abef1282 (11.3.0.164), cardano-ledger df9c5805, ouroboros-consensus e77b540d,
  ouroboros-network 610b560d and cardano-base 0e095885. It replaces `leios-rc-2026w49`, which is no longer a flag
  value. The start logs the new name and pins (`referenceBuild`).
- The build's ledger state layout is rc-2026w49's, unchanged: a `state` file a rc-2026w50 node wrote is read and
  written back byte for byte. A snapshot recorded under `leios-rc-2026w49` is read as the new build's, with no
  import. This is a storage format change approved by the owner (FMT-1): V10 records the new name, with no new
  version and no migration.
- Under the Leios build, a Babbage or Conway block's header is read as release 11.2.4 reads it: below protocol
  version 12 its body is read as a record (`RecD`), so a populated indefinite-length header body is refused, as
  under 11.1.
- Without `ExperimentalHardForksEnabled`, the Leios build's configured protocol version is 11.6, as rc-2026w50's
  node's (Scarab's was 11.0, where rc-2026w49's node had 11.5); with it, 12.0 as before, and the Leios testnet runs
  with it. A forged header takes only the major of it, beside the producer signal's minor (a Deviation already
  approved), so what the node forges is unchanged.
- The devnet's Leios clusters run the rc-2026w50 image.
- What rc-2026w50 changes beyond that is not yet mirrored, each tracked on its own issue: Dijkstra BBODY's header
  flag (#1802), the BLS compression flag (#1803), Dijkstra EPOCH, POOLREAP and POOLUPDATE (#1804), Dijkstra's
  `OutsideForecast` (#1805), LeiosFetch's refusal of an oversized transaction reference (#1808), its fetch and
  hedge policy (#1809), node-to-client v24 (#1810), the prepared forge (#1811), the vote round (#1812) and
  ouroboros-network 3.0 (#1813).
