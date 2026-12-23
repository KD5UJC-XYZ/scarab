<!-- SPDX-License-Identifier: Apache-2.0 -->
# Persistence: the Leios endorser-block store

Part of the [compatibility matrix](../compatibility.md); the register entry is `persistence-leios-store` in [compatibility.json](../data/compatibility.json). The layout itself is in [persistence](../architecture/persistence.md).

## Status as recorded

partial: the store of endorser blocks that a node of the Leios testnet build keeps at `leios/` in its database directory
holds what the reference's LeiosDB holds, point by point: each partition has a row per (slot, hash), with the body and
the transactions written there (ouroboros-consensus `d6856cd1` `Storage/LeiosDB/Impl/SQLite/Schema.hs:24-47`). A point
older than the slot of the last promoted block is read from the immutable partition and any other from the volatile one,
neither standing in for the other; a write at an older point is dropped, and its receipt says what the immutable
partition holds there; a promotion copies an endorser block at its
point or refuses the whole batch; a collection deletes the volatile rows older than that slot, 16 a write; and the chain
database deletes the immutable rows from its immutable tip on as it opens.

A write's receipt is the reference's of rc-2026w51 (ouroboros-consensus `ee9649b0` `Storage/LeiosDB/API.hs:195-214`,
`Impl/SQLite/Read.hs:152-190`): read after the commit, apart from a promotion's and a truncation's change of the
promoted slot, it tells a point without a body from one with it, and names the transactions held and those refused for
their size. It changes nothing on disk.

The layout is version 2 (#1688). Version 1 kept bodies and transactions by hash: the store of a build that has it is
refused (`LeiosStoreError.UnknownFormat`) and left as it is, and nothing migrates it, since a version 1 store can hold an
endorser block under a slot it was not certified at. It is made again by `import-haskell-db` or by a sync. No ledger
snapshot holds any of it, and a release build opens no such store.

With it went two gaps of [the Leios page](ouroboros-leios.md): one body and one closure per hash, and the scan
of complete endorser blocks, which now lists the volatile points from the promoted slot on and the immutable ones before
it. So does the read of `lookupEbClosure` from the immutable partition while the volatile one held a closure in part, an
Improvement over an earlier revision: the point's slot alone now decides which partition answers, in both. An imported
database can hold a point whole in the immutable partition and in part in the volatile one, and each copy is kept as it
is (`LeiosImportByPointSuite`).

## Evidence

- `LeiosDbCasesSuite`: the reference's own LeiosDB test suite at `ee9649b0`, ported but for three cases about SQLite's
  files and two that hold back or fail a commit from a second SQLite connection (`LeiosStoreSuite` has an adaptation of
  the first, which holds the write once it has committed and before its receipt is read), each case run against this store but one that `LeiosStoreSuite` runs, and a property that the store and an in-memory model of the reference's give
  equal answers over generated sequences of
  writes, promotions, collections, truncations and reads, with one hash at several slots among them.
- `LeiosStoreSuite`: the reference's case of a body kept in the bytes it was received in, a transaction's size there a
  four-byte integer; opening, refusal, staging, reads that a promotion and a collection overtake, writes made during a promotion,
  receipts read while a promotion or a truncation runs, a promotion cut short, and an import that finds its staging directory taken.
- `LeiosWriterSuite`: the writer and its queue, of which the reference has no test of its own: the depth, the order, a full
  queue, a submission stopped while it waits, a failed job, a shutdown and what fails during one. `LeiosStoreSuite` has the queue over the
  store: a release with writes queued and one with a write that fails, a collection between writes, a flush, the mark of
  the checked chain behind a write, and a write that fails.
- `LeiosStoreLayoutSuite`: the bytes of every key and record of the layout.
- `LeiosImportByPointSuite` and `LeiosReferenceDbSuite`: databases in the reference's schema, read back point by point.
- `LeiosBackgroundSuite`: a copy to the immutable store stopped before each of its steps, and reopened; an open that cuts
  the immutable chain before a block whose endorser block the immutable partition lacks, with the mark and without it.
- `ImmutableStoreSuite`: the open's check of the newest chunk and of every chunk, and the cut it makes.
- `LeiosCacheRetirementSuite`: the suite's two cases of the transaction cache, over Scarab's one cache.
- `HaskellImportSuite`: an import removes the mark before it stores a block.

## Explicitly unchecked or unconfirmed

- A certified endorser block that a block's application finds missing removes the mark and stops the node, and the
  next open checks every chunk, as the reference's next start does after `ChainDbMissingEndorserBlock`
  (`Storage/ChainDB/Impl/Query.hs:562-576`, `Node/Recovery.hs:93-143` at `d6856cd1`). No test kills a node at that
  stop and opens it again; `MirrorDijkstraSuite` covers the stop that removes the mark, `LeiosBackgroundSuite` the open
  without it ([#1688 checklist](https://github.com/KD5UJC-XYZ/scarab/issues/1688#issuecomment-7746506769)).
- A slot of 2^63 or more. Keys order slots as the unsigned numbers they are; the reference binds them to SQLite's signed
  integers, so it orders such a slot before every other (`Impl/SQLite/Maintenance.hs:190-245` at `d6856cd1`). No block of a
  chain has one, at a slot a second (#1688).
- The port runs against the model, not against the reference's SQLite implementation.
