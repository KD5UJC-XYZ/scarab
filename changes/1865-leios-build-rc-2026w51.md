### Changed (the Leios reference build's re-pin to rc-2026w51, #1865)

- The Leios testnet's reference build is `--reference-build leios-rc-2026w51` (or `leios`), pinned at the release
  of 2026-12-18: cardano-node 644be620 (11.3.0.164), cardano-ledger 8261c3ff, ouroboros-consensus ee9649b0,
  ouroboros-network b658ab88 and cardano-base f779339b. It replaces `leios-rc-2026w50`, which is no longer a flag
  value. The start logs the new name and pins (`referenceBuild`).
- The build's ledger state layout is rc-2026w50's, unchanged: a `state` file a rc-2026w51 node wrote is read and
  written back byte for byte. A snapshot recorded under `leios-rc-2026w50` or `leios-rc-2026w49` is read as the
  new build's, with no import. This is a storage format change approved by the owner (FMT-1): V10 records the new
  name, with no new version and no migration.
- The devnet's Leios clusters run the rc-2026w51 image. `leios-traffic` reads whether a block could certify from
  the chain, as for rc-2026w50, until rc-2026w51's `Leios.AdaptiveEndorsements` trace is translated. Until then
  `leios-regimes`, which needs each producer's measured capacity scale from those samples, cannot pass on its
  defaults (#1865).
- rc-2026w51 requires a respin of the Leios testnet: its ledger reads byte strings and text in definite-length form
  only (cardano-ledger#6326), so the earlier chain does not replay on it.
- What rc-2026w51 changes beyond that is not yet mirrored, each tracked: definite-length byte strings and text at
  every version (#1871), EBLEDGERS's checks of an endorser block's transactions against its references (#1872), the
  node-to-client LocalTxMonitor answer, which in Dijkstra carries the transaction with its phase-2 validity (#1873),
  and the configuration keys, the topology and BLS key-file refusals' wording on #1865. The pool-state and
  Leios-committee answers keep their CBOR. It also adds to #1809 (certified endorser blocks fetched first), #1812
  (votes batched in one message, judged at arrival) and #1813 (LeiosFetch's limits per direction, the mux write
  lock, the pool allowance, pool-relay polling and keep-alive).
