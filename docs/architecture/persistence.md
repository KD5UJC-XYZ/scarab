<!-- SPDX-License-Identifier: Apache-2.0 -->
# Persistence

Part of [Architecture](../architecture.md).

## Persistence (`follow --db <dir>`)

Modelled on the ouroboros-consensus ChainDB, as tagless-final algebras in the `storage` module (`ChainStorage` is the
composition and `Follower` the consumer, both in `node`):

| Part | Where | Role |
|---|---|---|
| `ImmutableStore[F]` | `ImmutableStore.scala` (`FileImmutableStore`) | Append-only raw blocks older than `k`: `append`, `sync`, `tip`, `get(point)`, `byBlockNo`, `stream(after)` |
| `LedgerSnapshots[F, S]` | `LedgerSnapshots.scala` (`FileLedgerSnapshots`) | Atomic, checksummed snapshots of the full `MirrorState` at an immutable point; newest valid wins. The file's content is a `SnapshotFormat[F, S]` (`SnapshotV10`: the reference build of the state's layout, a `CheckpointBinding`, then the Haskell ledger state and a `SnapshotSidecar`); a write refusal is a value (`SnapshotRefusal`), while retired/unknown reads refuse restoration |
| `SnapshotMigration[F]` | `SnapshotMigration.scala` | Registered migration structure and read-only version admission; historical V1–V4 payloads are retired, V5, V7, V8 and V9 migrate to V10, the current version |
| `VolatileStore[F]` | `VolatileStore.scala` | Append-only log of the volatile chain's updates (blocks, rollback markers); lets a restart continue at the previous tip |
| `NetworkIdentityFile` | `NetworkIdentityFile.scala`, `NetworkIdentity.scala` | The network the database was created for (`<db>/network-identity`), checked on every open |
| `SnapshotPolicy` | `SnapshotPolicy.scala` | When the immutable tip is snapshotted: `Aligned` (the Haskell node's default, a multiple of 40 k slots and at most one per 10 minutes) or `EverySlots` (`--snapshot-every`); the pure `due` |
| `ChainStorage` | `ChainStorage.scala` | Checks the identity, opens the stores, restores the newest usable snapshot, replays the stored blocks after it, rebuilds the volatile chain (`resume`), hands the follower a `ChainPersistence` hook, and snapshots the immutable tip when it is released |
| `Codec[A]` | `Codec.scala`, `NodeCodecs.scala` | Binary codecs, one per type, composed. Case classes and enums are derived from their `Mirror`, so a field added to a derived type is persisted with no codec change; `ByronVersion` and `Script` are written field by field in the layout they were written in, and persist only the fields their codecs name |
| `StorageError` | `NodeError.scala` | `Corrupt`, `Io`, `VersionMismatch`, `Missing`, `OutOfOrder`, `NetworkMismatch`, `ForeignChain`; raised through `Raise[F, StorageError]`, IO exceptions are mapped at the file boundary only |
| `HaskellImmutableReader[F]` | `storage/haskell/` | Read-only view of a Haskell node's ImmutableDB (see below); `HaskellImport` appends its blocks to our `ImmutableStore` |
| `LeiosStore[F]` | `LeiosStore.scala` (`RocksLeiosStore`) | Leios endorser blocks: announced points, bodies and their transactions, with the reference LeiosDB's operations (see below) |

```sh
follow --genesis-dir <dir> --peer <host>:<port> --db <dir> [--snapshot-every <N|Nslots|Nepochs>] [--keep-snapshots N]
```

Without `--db` nothing changes: the node is in-memory and replays from genesis. With `--db` the
JSON log gains `immutableOpened`, `snapshotRestored`, `snapshotSkipped`, `snapshotWritten`,
`snapshotFailed`, `replayStarted`, `replayProgress`, `replayFinished`, `networkRecorded`,
`volatileOpened`, `volatileResumed`, `shutdownSnapshot`, `snapshotRefused` (`file`, `anchor`, `reason`: the
format refused the state, nothing was written) and, the first time an older database is opened,
`formatMigrated` (`kind`, `from`, `to`, `count`; see "Format versions and migration").

**Immutable store format** (`<db>/immutable/`). `format` names the version and chunk size
(`chunkSlots`, 21600); a different chunk size is a `VersionMismatch`. Blocks of slots
`[c * chunkSlots, (c + 1) * chunkSlots)` go to `<c>.chunk` (concatenated raw blocks) and
`<c>.index`: the magic `SCRBIDX2` (`CSLIDX01` in format 1) then 68-byte big-endian entries
`offset u64 | length u32 | crc32 u32 | slot u64 | blockNo u64 | hash[32] | flags u8 | zero[3]`
(`flags` bit 0 marks a Byron epoch-boundary block). Appends write data then index without syncing;
`sync` (before every snapshot, at chunk roll-over and on close) forces both and the directory.
On open the newest chunk is validated entry by entry (contiguous offsets, data in bounds, CRC) and
both files are truncated to the last good entry; a chunk left with no good entry is removed, and
data files without an index are deleted. Older chunks were synced at roll-over and are trusted, unless the Leios store holds no mark that the chain was checked against it: then every chunk is checked, oldest first, and the chain cut before the first block that fails, each later chunk removed and forced to disk before the next (see the Leios store below).

**Haskell ImmutableDB reader** (`storage/.../haskell/`, reader only; our store keeps its own
format, and writing the Haskell layout is not implemented: it belongs to the Haskell-format adoption of M11). `HaskellImmutableDb.scala` holds the pure parts: the opaque `ChunkNo`,
`ChunkSlots` (10 x k of the first era: 4,320 on Preview, 21,600 on mainnet and preprod) and
`ByteOffset`; `PrimaryIndex` (version byte 1, big-endian `u32` offsets, one per relative slot plus
one, a step of 56 for a filled slot; relative slot 0 is the EBB slot) and `SecondaryIndex` (56-byte
entries: block offset u64, header offset u16, header size u16, CRC32 u32, header hash, slot or, for an
EBB, epoch u64); `ChunkValidator` (offsets contiguous, block sizes from the next offset or, for the
last block, from the CBOR item length, CRC32 of the block bytes, the Blake2b-256 of the header slice
equal to the indexed hash for Shelley-based blocks, the slot equal to the one the primary index
position implies); and the closed `ChunkFault` and `HaskellImmutableError` ADTs.
`HaskellImmutableReader[F]` lists the chunks (they must be contiguous from 0), and `contents()` /
`blocks()` stream `HaskellBlock(chunk, position, slot, hash, bytes)` in chain order. Every chunk but
the newest must validate completely; the newest is cut back to its valid prefix, as the Haskell node
does with `ValidateMostRecentChunk`, and what was ignored is reported (`ChunkContents.dropped`)
because the node writes the chunk file before its two indexes. The reader never writes. Our chunk `c`
(21,600 slots) holds the blocks of Haskell chunks `5c` to `5c + 4` byte for byte on Preview: the block
bytes are the same `[era tag, block]` items. `import-haskell-db` (`HaskellImport`) additionally
decodes every block, checks its header hash and slot against the index, the predecessor hash and the
block numbering, the protocol magic (`protocolMagicId`) against the configured network and the first
block's predecessor against the configured genesis, then appends to the `ImmutableStore`; it
continues after the tip of a non-empty target. Epoch-boundary blocks (Byron) are covered by tests
built from the upstream encoding rules (`fixtures/eras`); no Byron Haskell database was available.

**Snapshot format** (`<db>/snapshots/snapshot-<slot>-<blockNo>.bin`, the newest `--keep-snapshots`,
default 2, are kept). A file is the content of a `SnapshotFormat` and the SHA-256 of that content;
the store (`FileLedgerSnapshots`) does the framing, the atomic write and the pruning, and the format
decides what the content is. Format version 10 (`SnapshotV10`, #826) is format version 9 with the reference build whose layout its Haskell state bytes are in recorded after the magic (`--reference-build`, `ReferenceBuild`); format version 9 (`SnapshotV9`, #54) is format version 8 with a sidecar schema whose eras include Dijkstra and whose protocol parameters have the fields Dijkstra adds; format version 8 (`SnapshotV8`, #726) is format version 7 (`SnapshotV7`, #395) with a sidecar schema that keeps the Byron update state's installer metadata; version 7 is the body of format version 5
(`SnapshotV5`, J2.9; versions 3 and 4, `SCRBSNP3` and `SCRBSNP4`, had the same layout and sidecars that held the node's chain-dependent state in its former shape and, in version 4, the old rules' flat state) behind the binding of the UTxO checkpoint the snapshot was written with:

```
"SCRBSNPA" | build length u8 | build | binding length u32 | binding | sidecar length u32 | sidecar | Haskell state bytes | SHA-256 of all before
build = the --reference-build name, ASCII ("11.1")
binding = schema fingerprint[8] | Codec of CheckpointBinding
sidecar = schema fingerprint[8] | Codec of SnapshotSidecar
```

A V9 file is the same without the build, under the magic `SCRBSNP9` (its Haskell bytes are in the
11.1 layout, the only one a V9 writer had), a V8 file the same as a V9 one under the magic `SCRBSNP8`, its sidecar in the frozen V8 schema
(`SnapshotSidecarV8`, whose eras are Byron to Conway, `FrozenEra`), a V7 file the same under the
magic `SCRBSNP7`, its sidecar in the frozen V5/V7 schema (`SnapshotSidecarV7`), and a V5 file the same as a V7 one from `sidecar length` on, under the magic
`SCRBSNP5`. The binding
(`CheckpointBinding.Bound`) holds the key layout of the checkpoint and the digest of its directory,
and a restore admits the checkpoint only when both still hold (`StateBacking.admit`,
[ADR 0021](../adr/0021-ledger-state-residency-and-utxo-checkpoints.md)); a V5 file migrates to V7 with
the `Legacy` binding and is restored with a `snapshotUnbound` warning, a V7 file to V8 with its
sidecar rewritten in the V8 schema, a V8 file to V9 with its sidecar rewritten in the V9 one, and a
V9 file to V10 with the 11.1 build recorded, the binding and the Haskell bytes kept byte for byte
and the sidecar rewritten in the V10 schema, which holds the follow state where V9's holds the
bootstrap state (#988), whose kinds of a stored script include PlutusV4 (#85), and whose
chain-dependent states include Praos2's (#826). A V10 file
recorded under a build whose layout is not the configured one is not decoded
(`StorageError.ReferenceBuildMismatch`, or `UnknownReferenceBuild` for a name this build does not
know): there is no conversion between builds, and such a database is refused at start (Recovery, below).

The Haskell state bytes are a `state` file of a Haskell node (`[1, [ledger state telescope, header
state]]`, `HaskellLedgerFile`) of the chain's state `MirrorState.ext`, byte-proven against real files;
the UTxO in it is `map(0)`, as in the reference's `state` file, and its entries stay in the RocksDB
store under the checkpoint of the snapshot. The sidecar (`SnapshotSidecar`, derived `Codec`s, a
fingerprint of its own) holds what the Haskell encoding has no place for: the anchor, the eras the node
saw begin where the configuration does not say, the gaps of the mirror, the node's `Utxo` bookkeeping
(stake by credential and pointer, count, total, stamps, diff), the node's full protocol parameters (they
have every field in every era) and the extras of the mirror (the bootstrap and Byron chain-follow state,
the epoch of the last tick, the TPraos previous epoch nonce, the Plutus statistics). A chain still in
Byron has no Haskell section (the mirror does not model the Byron ledger state): the sidecar holds the
chain-dependent state Shelley starts from and the consensus bookkeeping, the Byron ledger among it. The
chain's state is the mirror itself (`MirrorState`), so the read is `HaskellLedgerFile.decode`, the UTxO
put back and the whole parameter sets put back (the future ones laid over with what the update changed,
`ProtocolParams.overlay`) and nothing converted: the telescopes, the tip and the new-epoch state are
those of the file. A write reads its own content back and refuses (`snapshotRefused`, the snapshot is
skipped, nothing is pruned) what would not restore to that state, and the full check
(`--snapshot-check full`) writes what it read again and compares the bytes: a snapshot is an
optimisation, so a refusal costs a replay at worst. An empty relay list of a pool is `Bytes.empty` after
a read (the Haskell encoding writes both the item as given and none as the empty array).

Versions 1–4 are known retired formats. Their payload readers were used by the historical migration
build at `648aed117f826d06117f616b5c0a3716a50485a7`; verified current V5 replacements and conversion
provenance are the maintained inputs. Historical source remains recoverable for offline conversion.
The runtime retains their identifiers to raise `RetiredVersion` rather than treating them as corrupt
snapshots and silently replaying. [Storage migrations](../storage-migrations.md) describes the conversion
and retirement conditions, and how to add a future migration without inventing state.

Historically, format version 2 (`legacy.SnapshotV2`, magic `CSLSNAP1`) was
`"CSLSNAP1" | format number u32 | schema fingerprint[8] | payload | SHA-256`, the payload the codec of
`StateSnapshot(anchor, NodeState)`; integers are LEB128 varints, `BigInt` is length-prefixed two's
complement, containers are a count then the elements, sums a variant index then the variant. The
fingerprint is the SHA-256 prefix of the codec's `shape` (the names and types of every persisted
field), so changing any state type makes older snapshots fail with `VersionMismatch` rather than
decode wrongly. Version 1 differed in the number and the fingerprint only (written before the
packages were renamed). A write goes to `*.tmp`, is fsynced, renamed (atomic) and the directory is
fsynced; leftover `*.tmp` files are removed on open. Snapshots are written by a background fiber
from the immutable (structurally shared) anchor state, so following does not pause.

**Recovery.** Snapshots are tried newest first, as the reference's `tryNewestFirst` tries them
(ouroboros-consensus 82ecba32 `Storage/LedgerDB/API.hs:599-646`). One that fails its checksum,
decodes badly, is recorded under a build of another layout, names an anchor missing from the
immutable store, or whose checkpoint is not the one it recorded or holds keys that do not decode,
is reported (`snapshotSkipped`), deleted with its checkpoint (`snapshotDeleted`, best effort:
`snapshotNotDeleted` when it fails; every native snapshot is temporary in the reference's sense,
`Snapshots.hs:288-297`) and the next older one is tried; one whose checkpoint has another key
layout or none, or whose binding or sidecar has another schema, is reported and kept
(`LedgerSnapshots.Fallback`). With none usable the stored blocks are replayed from genesis. What the
reference raises stops the start and deletes nothing: a file that cannot be read, an absent
checkpoint, and an unknown or retired format version (ADR 0006). So does a database written under
another reference build (`StorageError.ReferenceBuildChanged`, `SnapshotBuild`): before any store is
opened, `AdmittedDatabase.check` reads the build each snapshot's header records (`11.1` for a file of a
version before V10, which holds only that layout) and refuses the start if any snapshot whose header
names a layout the configured build's does not read passes its checksum, hashed a chunk at a time; a
complete temporary file the writer left (`<name>.tmp`, which the open deletes) counts as the snapshot it
was to become. The check runs after the identity checks and before the format check, so no file is read
past its header before it.
It does not judge which snapshot the restore would use, so no start under a build deletes or rewrites
such a snapshot: at an admitted start there is none for the restore, the migration or pruning to reach.
Every opener and every command that writes into an existing database names its build, so only an
opener that names none, which only tests are, reaches the restore's deletion of such a snapshot
(#1969). The reference, which has no flag that selects a layout,
deletes a snapshot it cannot decode and replays; refusing instead is an approved Deviation (#1969). Checkpoints no snapshot lists are
deleted when the database opens, each best effort (`checkpointNotDeleted` when one cannot be). The
stored blocks after the chosen snapshot are re-applied through the same `MirrorRules` with no
network, then ChainSync resumes with the replayed anchor as the intersection candidate.

**Volatile blocks** (`<db>/volatile/<seq>.log`). The last `k` blocks are kept in memory with their
states, and every update of that chain is also appended to a log, the ouroboros-consensus VolatileDB
as an append-only file instead of a block store with a successor map: a record is
`crc u32 | kind u8 | flags u8 | length u32 | slot u64 | blockNo u64 | hash[32] | payload`, the CRC-32
covering everything after it. `kind` is a block (payload: the raw block) or a rollback to a point
(Origin or a block; no payload), so the chain a log describes is a fold over its records
(`VolatileStore.chainOf`) and forks need no extra structure. A file holds 512 blocks, and the next
one is started as soon as one fills, at the block that fills it, so a full file can be collected at
the next 4,096-block trigger before another record is written to the log.
The store is a hint, not a source of truth, and is built so that it can only be wrong by missing
blocks:

- Opening validates the files in order and cuts the first damaged one at its last good record
  (`volatileOpened` reports the bytes and the files removed); a record is never returned unless its
  checksum matches. Appends are not forced one by one: a crash loses at most the unforced tail, and
  those blocks are fetched again.
- Collection never loses a block the immutable store lacks. Blocks reach the immutable store after
  they age past `k`, copied by the copy runner, a fiber of its own (#1499): the block-selection
  worker logs each block and hands the aged ones over once the chain is published, and the runner
  copies every block handed over so far, then schedules the received log's collection, brings the
  backing store forward and takes a snapshot when one is due, as the reference's
  `copyToImmutableDBRunner` does. Until a block is copied the served chain keeps it. Every 4,096
  copied blocks (`volatileCollectBlocks`) the runner forces the immutable store (`sync`) and the log
  files
  whose blocks are all at or below the new immutable tip are deleted (oldest first, the newest file
  stays). A rollback marker whose target was collected leaves an empty chain, which is where the
  volatile chain starts after the immutable tip anyway.
- On start, after the snapshot is restored and the immutable blocks replayed, `ChainStorage.resume`
  takes the logged chain after the immutable tip (at most `k` blocks; a kill that found the copy
  runner behind leaves more, which startup selection takes again from the received log, all of them
  in Praos mode and at most `k` past the immutable tip with the limit on eagerness, as the
  reference's `initialChainSelection`) and applies each block through
  the node's rules on top of the recovered state (`Verification.warm` first), rebuilding the exact
  `VolatileChain`. A block that does not connect or that the rules refuse ends the chain there, and so
  does a ranking block certifying an endorser block whose closure the store has not completed (the
  acquired set is read from the Leios store first, as the reference's initial chain selection hides
  such a block; it stays in the received log, parked until the closure completes); the
  log is cut back with a rollback marker and the rest is fetched from the peer (`volatileResumed`
  reports `resumed` and `dropped`). The relay's served chain and the mempool start from that tip, so
  the first ChainSync intersection offered to the peer is the previous tip, not the immutable
  boundary. The states are not stored (they are a pure function of the blocks), only re-derived.

**Received blocks** (`<db>/received/<seq>.log`, `ReceivedBlocks`). Every block admitted from a peer or
forged, selected or not, in the volatile log's record format, block records only: the counterpart of
the reference's VolatileDB, which holds the blocks its ChainDB adds, not those older than its
immutable tip, already held, or known invalid (`addBlockSync`, `Storage/ChainDB/Impl/ChainSel.hs`
425-452, ouroboros-consensus 82ecba329). A file holds 1,000 blocks, and the next one is started when
it fills (`volMaxBlocksPerFile`); files an earlier build wrote keep their 512-block boundaries. In
memory there is an index of every block (where its record is and the predecessor its header names)
and a cache of recent bodies; a body is read back from its file. How the log is opened and recovered,
when it is collected, and what it logs as it does are on the
[compatibility page](../compatibility/network-servers-duplex.md) (#1247), which is their one home.

**Leios endorser blocks** (`<db>/leios/`, issue #830). A RocksDB database of its own beside the
immutable store and the UTxO store, and not part of the ledger snapshot: the store of the reference's
LeiosDB (ouroboros-consensus d6856cd1 `Storage/LeiosDB`, `API.hs`), with its SQLite backend's
behaviour. Its layout is a prototype format of the Leios testnet build, unstable as that build's other
layouts are: a store of another magic or version is refused (`LeiosStoreError.UnknownFormat`,
whatever its column families) and left as it is, and nothing migrates it: a store of version 1, which kept
bodies and transactions by hash, is made again by an import or a sync. It holds the reference's two
partitions, `leios.vol.db` and `leios.imm.db`, each with a row per point
(`Impl/SQLite/Schema.hs:24-47` at d6856cd1), in column families of its own (`LeiosStoreLayout.scala`, which holds
all of the layout):

| Family | Key | Value |
|---|---|---|
| `meta` | `format` | the magic `SCRBLEIO`, then the version as a 32-bit big-endian integer (2) |
| `meta` | `chainChecked` | empty: present once every block of the immutable chain was checked against this store: written by the chain database's open after it checked every chunk, removed by an import before it appends a block and by the block rules before the node stops for a certified endorser block the store lacks (`LeiosStore.ChainMark`) |
| `vol.ebs`, `imm.ebs` | slot (u64 big-endian), endorser-block hash (32 bytes) | the body's encoding (`encodeLeiosEb`: a map of each transaction hash to its size) |
| `vol.txs`, `imm.txs` | slot, hash, transaction offset (u32 big-endian) | the bytes of a transaction written there |

A transaction is written when its key is there (the reference's `txWritten` marker), and an endorser
block is whole when every offset of its body is. One announced at two slots has a row at each, with
its own body and transactions, and neither answers for the other.

Opening the store holds an exclusive lock of the operating system on `leios.lock` beside it (not
part of the store), so that opens run one at a time; the opens of one process are serialised in the
process first, since its record locks belong to the process, by the permits of the one
`LeiosStoreLocks` the process makes and gives every open. Missing ancestors of `leios/` are made
and each one's entry in its parent synced. Under the lock, a store found at `leios/` has its
parent directory synced before it is taken; an absent or empty `leios/` gets a new store, made in a
marked staging directory (`leios.staging/<random UUID>/`), its format record synced, published by an
atomic rename and the parent synced: a first open interrupted before the rename leaves nothing at
`leios/`. Marked staging directories earlier opens left are removed. `leios` may be a link to a
directory that holds a store. A link to an empty directory, or to none, is refused (`LeiosStoreError.LinkWithoutStore`) by the
builds that keep the store, as a database is admitted and as the store is opened or replaced, before anything is written. One fiber writes to the volatile partition, from
one queue that holds 29 jobs besides the one it serves, as the reference's writer does
(`Impl/SQLite/WriteQueue.hs:105-180` and `Impl/SQLite.hs:237-351` at ouroboros-consensus ee9649b0): the writes of the fetch
and the forge, the batches of a collection, a flush and the store's end are its jobs. A submission ends
once its job is accepted, and waits, in turn, only while the queue is full; what it gives back waits for the
write's receipt. The first job that fails stops the writer: every job in the queue and every later one is
answered with an error that names the cause, and the node stops, whether or not anyone waited for the write.
As the store is released, the writer first serves every job it accepted or that waits, while a submission made from
then on is refused at once; if one of those jobs fails and nobody was told, the release fails with it. The mark that the
chain was checked is made behind a flush. Promotions and truncations are no jobs of the writer: they
are serialised apart, as the
reference runs them on a connection of their own, so that no write waits for a promotion. Each write is an
atomic RocksDB batch with the write-ahead log on: the store has no checkpoint to be rebuilt from.
A read sees the store at one moment, through a RocksDB snapshot, as the reference reads inside one
SQLite transaction. `LeiosWrite.EbBody` writes
an endorser block's body at its point, once, in one batch with the transactions its writer
gives and the fills whose source holds a transaction of the listed hash. `LeiosWrite.Txs` writes the volatile
partition, and drops everything
where the store holds no body at the point, and a transaction that is not in the body or of another
size than declared. Neither writes at another point of the same endorser block. No write says which closures it completed: what is acquired, and at which point,
the fetch logic knows (#1688).

Each write answers with a receipt, as the reference's does since rc-2026w50 (`BodyWriteReceipt` and
`TxWriteReceipt`, `API.hs:195-214` at ouroboros-consensus ee9649b0). It is read back after the commit, from the
partition the point's reads go to at that moment: `BodyUnavailable` where that partition has no body at the
point, since a promotion retired it or no body was written, and otherwise which transactions it holds, with
those refused for their size apart. So a write at a point older than the promoted slot, which is dropped, is
still confirmed if the immutable partition holds the endorser block. A receipt is read under a lock of its own
(`confirmationVar`, `Impl/SQLite.hs:127-130, 285-299` at ee9649b0), which excludes only the moves of the promoted
slot and a truncation's deletion. A promotion takes it to move the slot, not while it copies: a receipt may be read
after a promotion's immutable copies commit and before its slot is published, and it follows the old boundary,
reading the partition the point's reads still go to (`Impl/SQLite/Maintenance.hs:134-143` at ee9649b0). A truncation holds it
across both its deletion of the immutable rows and the move of the slot, so no receipt is read between the two
(`Impl/SQLite/Maintenance.hs:185-211` at ee9649b0). A receipt says what was held when it was read, and a later promotion can still retire the point.

The fetch of the `12.0` build writes the same rows and reads no receipt, as cardano-node 12.0.0 does
(`Impl/SQLite.hs:272-279` at ouroboros-consensus ea09ca5b): `LeiosWrite.EbBodyOffsets` answers with the offsets the
write itself found or left, and `LeiosWrite.TxsLanded` with nothing, once the write has committed.

`promoteToImmutable` promotes the endorser blocks it is given, all of them or none, in one batch, as the
reference's does (`sqlPromoteToImmutable`, `Impl/SQLite/Maintenance.hs:104-168` at d6856cd1). One the
immutable partition has a row of is left as it is; any other is copied from the volatile partition at its
point. If that does not hold one whole there, nothing is written and `IncompleteClosures` names each such
point. It is also given the slot of the last promoted block, the promoted slot, which the store keeps in
memory. A write at an older point is dropped from then on (`isPromoted`, `Impl/SQLite.hs:287-290` at
d6856cd1), and that slot alone decides which partition a read goes to: the immutable one for a point
older than it, the volatile one for any other (`readPartition`, `Impl/SQLite/Read.hs:115-139` at
d6856cd1). `garbageCollect` deletes the volatile rows older than it, 16 a write, with other writes in
between. An open takes the slot after the newest immutable point, and the chain database then calls
`truncateImmutable` with its immutable tip's slot, which deletes the immutable rows at or after that slot
and sets the promoted slot to it.

Under `--reference-build leios` and `12.0`, the node opens its persistent endorser-block store after
checking database ownership and network identity and releases it after the run. The pinned reference
opens its two SQLite files directly (`Ouroboros/Consensus/Node.hs:1315-1321`, ouroboros-consensus
d6856cd1). The former `LeiosDbConfig` selector has no effect. `11.1` and `11.2` open no endorser-block
store. Scarab's `follow` requires a database directory from `--db` or `DatabasePath` under these two builds so it
can apply a certifying block from its stored closure (`LeiosStorage.follows`). A failed open stops the start with `StorageError.LeiosStore`
and the store's typed cause.

The chain database drives the open store as the reference's ChainDB background drives its LeiosDB
(`ChainDB/Impl/Background.hs` at ouroboros-consensus d6856cd1). Each copy of blocks to the immutable
store first promotes, in one `promoteToImmutable` call before any of the blocks is appended, the
endorser block each of them certifies: the one its predecessor announced, at the predecessor's slot,
read from the blocks to copy and the immutable tip (`copyToImmutableDB` and `certifiedEbs`, 221-302).
So a ranking block is in the immutable store only with its endorser block promoted, a promotion that
fails appends nothing, and a run that stops in between copies the same blocks again, once the volatile
partition lists their endorser blocks whole. A promotion that copies anything is forced to disk before
it returns, so a block appended after it never outlives its endorser block on disk.

The open checks the immutable store against the Leios store before anything reads either, as the
reference's does (`certifiesPromotedEb`, `ChainDB/Impl/Leios.hs:234-246`; `ChainDB/Impl.hs:178-193` at
d6856cd1): each block that carries a certificate must find the endorser block its predecessor announced
whole in the immutable partition, at the predecessor's slot, and a block whose predecessor announced
nothing fails. The immutable store is cut before the first block that fails, with every block after it,
and logged (`immutableIncomplete`); those blocks are fetched and promoted again. How far the check reaches
is Scarab's own, as it keeps no clean-stop marker ([decisions register](../decisions.md#genesis-storage-and-keys),
2026-11-15 and 2026-12-13): a Leios store without the mark that the chain was checked against it has
every chunk checked, oldest first, and records the mark once that check and its cut are on disk; with the
mark only the newest chunk is checked, its first block against the last of the chunk before, since every
promotion reached the disk before its blocks were appended (`ImmutableStoreSuite`,
`LeiosBackgroundSuite`). A block's application that finds the endorser block a block of the
chain certifies missing removes the mark before the node stops, so the next open checks every chunk, as the reference's
next start does after `ChainDbMissingEndorserBlock` (`MirrorRules`; `ChainDB/Impl/Query.hs:562-576`). The open then drops the immutable rows from the immutable tip on
(`truncateImmutable`; `ChainDB/Impl.hs:192`), so an endorser block whose volatile row was lost with the
last writes is fetched again. Each collection of the received log then collects the store
(`garbageCollectBlocks`; `LeiosBackgroundSuite`). The in-memory LeiosTxCache is pruned apart from it,
with the fetch state, as the ledger's immutable tip moves (`pruneLeiosFetchToImmTip`,
`MiniProtocol/LeiosFetch/Kernel.hs` 643-670 at d6856cd1), and before each promotion, by the store the chain
database is given (`LeiosCacheRetirement`; `withCacheRetirement`, `Storage/LeiosDB/Cache.hs:9-21` at ee9649b0),
so that the cache names no point the promotion retires for a later fill. The `12.0` build promotes without that step, as cardano-node 12.0.0 does. That deletes no stored bytes: a fill
captured before it still copies from the retired point until a collection takes it (`LeiosDbCasesSuite`). A failure of either stops the node, as the
collection's failure does. The copies of earlier builds appended before they promoted, as the
reference's did at 2416493b; the open's promotion of what the immutable blocks certify, which closed that
window from 2026-11-21, is withdrawn, as the check cuts such a block instead
([decisions register](../decisions.md#genesis-storage-and-keys), 2026-12-13).

`import-haskell-db` reads a Leios node's `leios.imm.db` and `leios.vol.db` in the W49 schema, when
the database has them, into this store before it imports the blocks (`leiosPoints`, `leiosBodies` and
`leiosTransactions` on its `done` line), into a new store in `leios.import/` beside it that replaces
the previous one, under its lock, only once both files are read and what was written is forced to disk,
so an import again never merges into what an earlier one left, and a power loss after it loses none of
it. `leios.import/` holds a marker file while nothing in it is
needed: an import removes what an earlier one left there with the marker, and refuses to start on one
that holds anything without it, or anything not an import's (`LeiosStoreError.StageOccupied`): a store
moved out of the way, or the stores of an import cut short while it put the new one in place. A previous store of another version is not replaced: the import ends with `UnknownFormat` before it stores a block. The files are opened as immutable, so nothing is written beside them,
unless a write-ahead log beside one holds frames, which are then read through SQLite's shared memory
file. Stop the source first or supply a filesystem snapshot taken atomically across the database
and its WAL files. SQLite opens a file with no WAL frames in immutable mode, which disables locking
and change detection. A running writer can invalidate even a single partition's read transaction.

The W49 SQLite schema stores each point's body, bounds, closure and written-offset markers together
(ouroboros-consensus d6856cd1, `Storage/LeiosDB/Impl/SQLite/Schema.hs:21-47`). Import keeps each row as
it is, at its point and in its partition: the body, and each marked transaction at its offset, including
one that begins with a zero byte. Points of one endorser block may hold different transactions
(`LeiosImportByPointSuite`). The remaining differences in crash recovery are tracked in
[#1690](https://github.com/KD5UJC-XYZ/scarab/issues/1690).

Only the W49 schema is read, and nothing writes the reference's files
([decisions register](../decisions.md#genesis-storage-and-keys), 2026-12-09). A file whose `ebs` has no
`txWritten` column, such as one of rc-2026w47's three-table schema, is refused
(`LeiosReferenceDb.Error.UnsupportedSchema`), and one without another column the import reads (`Error.Sql`), when the database is found, before anything is staged
beside the store. The import uses `sqlite-jdbc`, only offline: the node never opens SQLite.

**Shutdown.** Releasing the storage resource (SIGTERM or SIGINT through the IOApp's cancellation,
`--seconds`, or a fatal error) first waits for a snapshot in flight and then, unless the newest
snapshot already is at the immutable tip, forces the immutable store and writes a snapshot with its
UTxO checkpoint at the tip (`shutdownSnapshot`). The stores are released after that. Persisting one
block (log, pending list, immutable append, backing store, tip bookkeeping) is uncancelable, so
cooperative cancellation waits for that sequence. This is not a transaction across the stores;
storage failure and abrupt process termination still require recovery. After a successful shutdown
snapshot, the next start restores it, replays no immutable block
(`replayFinished` with `replayed` 0) and resumes the volatile chain from the log. After `kill -9`
nothing of this runs: the start restores the newest periodic snapshot, replays the stored blocks after
it, and resumes the volatile chain from whatever the log holds.

**Format versions and migration.** The files whose first bytes name their format are the network
identity, the immutable store's `format` file, every chunk `.index` and every ledger snapshot. Their
identifiers, per version (`FileKind.identifier`, `ledger/.../PersistedFormat.scala`); a kind has a
new identifier only at a version at which its layout changed, and `FileKind.current` is the newest:

| file | format 1 (until the rename) | format 2 | format 3 | format 4 | format 5 | format 6 | format 7 | format 8 | format 9 |
|---|---|---|---|---|---|---|---|---|---|
| `network-identity`, first line | `cardano-scala-lab network identity v1` | `scarab network identity v2` | (as 2) | (as 2) | (as 2) | `scarab network identity v6` | (as 6) | (as 6) | `scarab network identity v9` |
| `immutable/format`, before ` chunkSlots=<n>` | `cardano-scala-lab immutable store v1` | `scarab immutable store v2` | (as 2) | (as 2) | (as 2) | (as 2) | (as 2) | (as 2) | (as 2) |
| `immutable/<c>.index`, 8-byte magic | `CSLIDX01` | `SCRBIDX2` | (as 2) | (as 2) | (as 2) | (as 2) | (as 2) | (as 2) | (as 2) |
| `snapshots/snapshot-*.bin`, 8-byte magic | `CSLSNAP1`, number 1 | `CSLSNAP1`, number 2 | `SCRBSNP3` | `SCRBSNP4` | `SCRBSNP5` | (as 5) | `SCRBSNP7` | `SCRBSNP8` | `SCRBSNP9` |

The immutable format and index layouts are unchanged after the V2 rename. V6 extends the identity
record with Alonzo/Conway bindings and adoption provenance, and V9 with the Dijkstra genesis binding. Formats 3 to 5 are the snapshot as the
Haskell ledger state plus a sidecar (see
"Snapshot format"; 4 and 5 changed the sidecar), and format 7 puts the checkpoint binding in front
of the V5 body. The versions are a closed `enum FormatVersion` (a version this build does not
know cannot be represented) and each kind of file is a `FileKind` with its history of identifiers.
On open, `Migrate` (storage) runs a `Migration[F]` over the files of a kind: it reads the version of
every file first (so an unknown version raises `StorageError.UnknownVersion` and nothing has been
rewritten), then steps each stale file to the next version until it is at the current version of its
kind (or directly to the current version when a registered converter supports that transition).
Snapshot V1–V4 conversion is historical tooling recovered from pinned source, not a migration
offered by the current runtime. A kind unchanged at global V6 is not rewritten, so a V6 identity update
does not touch the 29,031 chunk indexes of a Preview database. A step is `AtomicFile.replace`: a
temporary file in the same directory, fsync, rename
over the original, fsync of the directory; so a crash leaves every file whole at one version, and the
next open finishes. The chunk indexes are migrated first and the `format` file last. Each kind
migrated is reported once (`formatMigrated`); the second open reports nothing. Reading accepts each
kind's supported versions (`readableFrom` through `current`); old identity/index spellings remain
supported, while snapshot V1–V4 identifiers are recognized as retired. The per-entry index read path
never looks at the magic. The migration is one way: an older build does not
know the newer formats (keep a copy of a database to run an older build on it).

`SnapshotMigration` retains the generic `Migration` / `Migrate` registration for versioned
conversions. V5, V7, V8, V9 and V10 snapshot payloads are supported: V5 files are migrated to V7 on open
(`SnapshotV7.fromV5`, the body copied unchanged behind a `Legacy` binding), V7 files to V8
(`SnapshotV8.fromV7`, the sidecar read in the frozen V7 schema and written in the V8 one), V8 files
to V9 (`SnapshotV9.fromV8`, the sidecar read in the frozen V8 schema and written in the V9 one) and
V9 files to V10 (`SnapshotV10.fromV9`, the 11.1 reference build recorded, the sidecar read in the
frozen V9 schema and written in the current one). A V5
or V7 file whose Byron update state holds a software proposal or an application version, whose
installer metadata it did not keep, is refused before any store opens with `ResyncRequired`
(ADR 0006, amendment of 2026-11-03). A read-only identity verification
precedes snapshot version preflight; `Main` holds database ownership and performs this before opening
RocksDB, and `ChainStorage.open` repeats it before identity migration or immutable/volatile recovery.
A mismatch of network identity takes precedence. Retired and unknown formats refuse admission without
rewriting another file or resetting backing state. Direct migration entry points verify support too;
`step` probes the real file before accepting a caller's claimed current version. Corrupt current files
retain their existing recovery policy. Generic `FileLedgerSnapshots.open` tidies temporary files, so
callers needing the full no-mutation admission guarantee first use `AdmittedDatabase.check`; direct
restore propagates typed incompatible-version errors rather than skipping them. The RocksDB
checkpoint-key conversion remains independent. `scripts/oracle/export.py` still reads both index
magics.

**Snapshot reader retirement (D10).** Current data uses V10 (V5, V7, V8 and V9 migrate to it); historical V1–V4 identifiers stay in
`FileKind` so startup can distinguish a known retired format from an unknown one. Retirement requires
verified current-format replacements for every active local and repository input and transition of
local old writers. Originals and pinned historical conversion evidence remain recoverable outside
the runtime reader path. A separately pinned older deployment keeps its compatible binary until an
explicit upgrade converts and verifies its final database copy; source landing does not perform that
operational transition (#37/#115 for preprod). The procedure and required checks are in
[Storage migrations](../storage-migrations.md); genesis conversion (#134) and RocksDB checkpoint-key
migration have separate dependencies.

**Network identity** (`<db>/network-identity`). A plain-text file, written atomically when the
database is created. V9 is complete; V6 is complete up to Conway and gets its Dijkstra binding at
its first open; V1 and V2 are retained as explicitly incomplete legacy records:

```
scarab network identity v9
magic 2
shelley-genesis <blake2b-256 of the Shelley genesis file as read>
byron-genesis <hash, or none for a chain that starts in Shelley>
alonzo-genesis file:<blake2b-256 of the exact loaded file bytes>
conway-genesis file:<blake2b-256 of the exact loaded file bytes>
dijkstra-genesis file:<blake2b-256 of the exact loaded file bytes, or none without a Dijkstra genesis>
provenance fresh
```

The Dijkstra binding is the configured `DijkstraGenesisFile` (read with `ExperimentalHardForksEnabled`),
whose bytes node setup checks against `DijkstraGenesisHash` when the configuration lists one. A
configuration without a Dijkstra genesis records `none`, which is its complete identity, not a gap.
A V6 file is migrated when `ChainStorage.open` runs `NetworkIdentityFile.migrate` with the configured
identity (the registered migration is `NetworkIdentityFile.migration`): when its other fields equal the
configured identity it is rewritten as V9 with the configured binding and its provenance unchanged,
otherwise the open is refused with `NetworkMismatch` (whose recorded side shows the V6 fields with the
configured binding) and the file is left as it is. `verify` and the read-only preflight accept a
matching V6 file without writing it (OD-2 of #54, [decisions](../decisions.md)). A
recorded `none` adopts a configured Dijkstra genesis once: `ChainStorage.open` rewrites the identity with
the configured binding, its provenance and other fields unchanged (`NetworkIdentityFile.adoptDijkstra`),
and logs `networkRecorded` with `adoptedDijkstraGenesis: true`; `verify` and the read-only preflight
accept that case without writing. The `12.0` build, which records its Dijkstra genesis in every database it makes, adopts
it into a V6 file or a recorded `none` as it is admitted, before any store opens, and only in a database whose stores are all empty (`DatabasePlace` lists them; a linked one is looked into where it is), or with
`--adopt-legacy-network-identity`; otherwise `AdmittedDatabase.check` refuses the start or the import before anything is written
(`StorageError.DijkstraBindingNeedsConfirmation`), as another build wrote the database (#1979). Before it records the genesis, `12.0` also refuses
a linked `utxo` or `utxo/live` (`StorageError.Io`), which the node's clean-up of the live store refuses later, an endorser-block store its open would refuse
(`StorageError.LeiosStore`), and an immutable store with an index that is cut short or a chunk that holds bytes and that none lists
(`StorageError.FirstImmutable`), which the open of a database already bound recovers. A request of `12.0` whose network names no Dijkstra genesis is refused
(`StorageError.DijkstraGenesisNotConfigured`). A recorded binding is compared like every other field: one that
differs from the configured one, or that the configuration no longer names (as a recorded Byron
genesis), is a `NetworkMismatch`.

A build is admitted to a database once per start (`AdmittedDatabase`): the read-only check above, then the record of the
identity. `run`, `follow` and the imports all go through it, and the chain database, the UTxO and endorser-block stores
and the publication of an imported ledger snapshot take the admitted value, not a path.

The check compares the complete record with the identity built from the files node setup
loaded; a mismatch raises `StorageError.NetworkMismatch` (use the matching `--genesis-dir` or
another `--db`). V1/V2 records do not contain Alonzo or Conway bindings and are never upgraded
automatically. A populated legacy identity or an identity-less database requires the explicit
`--adopt-legacy-network-identity` option. Before it writes a current identity, the node checks every
known legacy field, checks the first immutable block's predecessor when available, and preflights
snapshot and immutable-format headers read-only. The original legacy identity bytes are retained
beside the new file; the record keeps operator confirmation separately from identity equality and does
not claim that adoption proves the database's historical genesis. A Shelley-start chain's first
block has no Byron predecessor, so that check cannot distinguish historical Shelley-start networks.
Fresh databases receive V9 immediately. Global V6 changes no snapshot or immutable layout, so
unchanged file kinds are not rewritten.

Tests (`storage/src/test/.../storage`, and `ChainStorageSuite` in `node/src/test`): round-trip properties for every persisted type from generators
derived by the same `Mirror`s (so new fields are covered automatically), prefix/trailing/random-byte
rejection, golden encodings and a golden digest and schema fingerprint, the store's crash cases
(torn data, torn index entry, garbage, flipped bytes, lost chunk, every cut point of the newest
chunk), snapshot corruption at many points and fallback, and restart equivalence over the Byron to
Conway capture (`fixtures/eras`) through the real follower. `VolatileStoreSuite` checks the log against
its pure model over random appends, rollbacks, collections and reopens, every crash cut point of the
newest file, and damage in an older file. `ChainStorageSuite` adds restart equivalence with and
without the volatile log, a graceful stop followed by a start that replays 0 blocks, copies of the
database taken at 12 points of a run (standing in for a crash there) that all restart to the same
final state, the volatile log torn at every record boundary, a logged block that does not apply, and
the identity cases (created, reopened, four kinds of mismatch, adoption, refusal).
