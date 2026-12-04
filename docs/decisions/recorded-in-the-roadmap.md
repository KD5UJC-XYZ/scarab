<!-- SPDX-License-Identifier: Apache-2.0 -->
# Recorded in the roadmap

[Decisions register](../decisions.md#recorded-in-the-roadmap)

| Date | Issue | Decision | Invariant | Reopen when | Record |
|---|---|---|---|---|---|
| 2026-10-16 | [#20](https://github.com/KD5UJC-XYZ/scarab/issues/20) | Accounts, pools, DReps and stake snapshots stay in memory; only the UTxO set is behind a store. | As the reference, which keeps this state in memory. | mainnet memory (D6) shows this state dominating the heap | [#20 comment, 2026-10-16](https://github.com/KD5UJC-XYZ/scarab/issues/20#issuecomment-6225011789), [roadmap D1](../roadmap.md#d-scale-p1) |
| 2026-10-18 | [#143](https://github.com/KD5UJC-XYZ/scarab/issues/143) | Stored UTxO values stay CBOR; MemPack is the import and export format. | No persisted format change for the codec. | MemPack shows a demonstrated benefit | [roadmap D16](../roadmap.md#d-scale-p1), [design/haskell-snapshots.md](../design/haskell-snapshots.md) |
| 2026-10-18 | [#143](https://github.com/KD5UJC-XYZ/scarab/issues/143) | The nine decisions D1 to D9 of the Haskell snapshot design: the Mem backend only, V5 stays beside import/export, stored values stay CBOR (D3), the Mithril ancillary manifest is verified, the node's `tables` framing, no export while the node runs, no Byron snapshots, the `_scarab` suffix, preprod as the acceptance network. | Snapshot interchange happens at import and export boundaries; validation does not change. | as each decision states | [design/haskell-snapshots.md](../design/haskell-snapshots.md#0-summary-and-accepted-decisions) |
| 2026-10-19 | [#65](https://github.com/KD5UJC-XYZ/scarab/issues/65) | The one-CPU scheduling limitation is accepted; no hard real-time guarantee is claimed. | No document claims a scheduling bound that is not established. | none recorded | [roadmap D8](../roadmap.md#d-scale-p1), [performance.md](../performance/sync-and-scheduling.md#scheduling-d8) |
| 2026-10-22 | [#223](https://github.com/KD5UJC-XYZ/scarab/issues/223) | No Byron (PBFT) block production. | Scarab validates Byron history and forges Praos only. | a live network again requires Byron production | [PR #357, merged 2026-10-22](https://github.com/KD5UJC-XYZ/scarab/pull/357), [roadmap H7](../roadmap.md#h-block-production-p1p2) |
