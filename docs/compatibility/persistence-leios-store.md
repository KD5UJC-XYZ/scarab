<!-- SPDX-License-Identifier: Apache-2.0 -->
# Persistence: the Leios endorser-block store

Part of the [compatibility matrix](../compatibility.md); the register entry is `persistence-leios-store` in [compatibility.json](../data/compatibility.json). The layout itself is in [persistence](../architecture/persistence.md).

## Status as recorded

partial: the store of endorser blocks that a node of the Leios testnet build keeps at `leios/` in its database directory
holds what the reference's LeiosDB holds, point by point: each partition has a row per (slot, hash), with the body and
the transactions written there (ouroboros-consensus `d6856cd1` `Storage/LeiosDB/Impl/SQLite/Schema.hs:24-47`). A point
older than the slot of the last promoted block is read from the immutable partition and any other from the volatile one,
neither standing in for the other; a write at an older point is dropped; a promotion copies an endorser block at its
point or refuses the whole batch; a collection deletes the volatile rows older than that slot, 16 a write; and the chain
database deletes the immutable rows from its immutable tip on as it opens.

The layout is version 2 (#1688). Version 1 kept bodies and transactions by hash: the store of a build that has it is
refused (`LeiosStoreError.UnknownFormat`) and left as it is, and nothing migrates it, since a version 1 store can hold an
endorser block under a slot it was not certified at. It is made again by `import-haskell-db` or by a sync. No ledger
snapshot holds any of it, and a release build opens no such store.

With it go two gaps that [the Leios page](ouroboros-leios.md) still lists: one body and one closure per hash, and the scan
of complete endorser blocks, which now lists the volatile points from the promoted slot on and the immutable ones before
it. So does the read of `lookupEbClosure` from the immutable partition while the volatile one held a closure in part, an
Improvement over an earlier revision: the point's slot alone now decides which partition answers, in both. An imported
database can hold a point whole in the immutable partition and in part in the volatile one, and each copy is kept as it
is (`LeiosImportByPointSuite`).

A promotion copies its endorser blocks in a batch each, where the reference copies them in one transaction, so that one
closure at a time is in memory. No read shows the difference: the slot that sends reads to the copies moves after the last
of them, and the copies a crash cuts short are deleted at the next open.

## Evidence

- `LeiosDbCasesSuite`: the reference's own LeiosDB test suite at `d6856cd1`, ported but for three cases about SQLite's
  files, each case run against this store, and a property that the store and an in-memory model of the reference's give
  equal answers over generated sequences of
  writes, promotions, collections, truncations and reads, with one hash at several slots among them.
- `LeiosStoreSuite`: opening, refusal, staging, reads that a promotion and a collection overtake, writes made during a promotion,
  and a promotion cut short.
- `LeiosStoreLayoutSuite`: the bytes of every key and record of the layout.
- `LeiosImportByPointSuite` and `LeiosReferenceDbSuite`: databases in the reference's schema, read back point by point.
- `LeiosBackgroundSuite`: a copy to the immutable store stopped before each of its steps, and reopened.

## Explicitly unchecked or unconfirmed

- The open does not cut the immutable chain before a block whose endorser block the store lacks, as the reference's does
  (`Storage/ChainDB/Impl.hs:179-193` at `d6856cd1`): it reports it, and what the store holds of it in part is collected
  (#1690). Version 1 kept that part until the rest was written. Nothing writes or reads the layout's mark that
  the chain was checked yet.
- A promotion is not forced to disk before the blocks that need it are appended (#1690), so a power loss can leave such a
  block.
- A slot of 2^63 or more. Keys order slots as the unsigned numbers they are; the reference binds them to SQLite's signed
  integers, so it orders such a slot before every other (`Impl/SQLite/Maintenance.hs:190-245` at `d6856cd1`). No block of a
  chain has one, at a slot a second.
- The port runs against the model, not against the reference's SQLite implementation.
