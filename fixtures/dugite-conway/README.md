<!-- SPDX-License-Identifier: Apache-2.0 -->
# Dugite Conway PV 11 ledger and epoch-boundary vectors

Sampled Haskell `cardano-ledger` Conway Imp test conformance dumps used by the downstream
evaluation-only module `scalus-ledger-eval` to cross-check Scarab's Conway rules and Scalus's
`scalus-cardano-ledger` against Haskell reference transitions.

## Source and provenance

- **Upstream project:** Dugite (<https://github.com/michaeljfazio/dugite>), licence **Apache-2.0**.
- **Release:** `conformance-corpus-v20261101-084724`, asset `ledger-rules.tar.gz`
  (SHA-256 `018c480caad1abf311b7203998d0e905b743d17ee26213edc4575d027faab996`).
- **Sampled archives fetched from:** `scalus3/scalus` at commit
  `86b3bfa6b24e6023f8a36747617dbd0df2be8caf` (`scalus-cardano-ledger/jvm/src/test/resources/`),
  each verified against Dugite's `corpus-manifest.json`:
  - `ledger-vectors-pv11.tar.gz` — **932 `LEDGER` transitions** (93 rejected + 839 distinct small
    accepted cases, 637,123 bytes, SHA-256
    `3c312fcaea10021831dbaf14f12262071d3d9950603deb0d8f0a6c7c0ed03382`).
  - `newepoch-vectors.tar.gz` — **533 `NEWEPOCH` transitions** (723,954 bytes, SHA-256
    `56e1834c0ab3ff7a30e181c455733f7780932256d9cb05b441d8c308bf97bdb6`).
- **Generator:** `cardano-ledger` `CONFORMANCE_CBOR_DUMP_PATH` hook on `cardano-ledger` commit
  `a88b60bd` (`cardano-ledger-conway` `1.23.0.0`, protocol version `11.0`).

## Consuming tests and assertions

- `tools/scalus-ledger-eval/src/test/scala/xyz/kd5ujc/scarab/scalus/ledger/DugiteConwayCrossCheckSuite.scala`:
  streams all 932 `LEDGER` cases (comparing Scarab and Scalus's `scalus-cardano-ledger` three-way
  against the dumped Haskell `st_out` on bridged cases) and all 533 `NEWEPOCH` cases (comparing
  Scarab's native Conway epoch transition against the dumped Haskell `st_out`), asserting
  non-regression floors.
- `ledger-engine/src/test/scala/xyz/kd5ujc/scarab/ledger/engine/LedgerEngineDugiteSuite.scala`: puts
  the original bytes of all 932 `LEDGER` transactions to `LedgerEngine.inBlock` and compares the
  verdict, and the whole state after an accepted one, with the dump.

## Limitations

- These vectors were dumped from `cardano-ledger` `a88b60bd` (`cardano-ledger-conway` `1.23.0.0`,
  matching Scarab's pinned `cardano-node` `11.1.3` Conway package version and earlier than
  `11.2.4`'s `1.24.0.2`), which is newer than Scalus's `1.22.1.0` target; differences attributable
  to `1.23.0.0` schema/rule changes are reported explicitly and never silently skipped.
- Rejected `LEDGER` cases omit `st_out` and do not carry expected predicate failure names; the
  cross-check compares accept/reject agreement and logs the first reported failure from each
  implementation.
