// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Ref, Resource}
import cats.effect.std.Mutex
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.Path
import scala.collection.immutable.Queue
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, LeiosCert}
import xyz.kd5ujc.scarab.consensus.leios.AnnouncementFields
import xyz.kd5ujc.scarab.ledger.StorageError

/** Original received bodies, including forks and blocks whose selection LoE postpones.
  *
  * ChainDB writes to VolatileDB before selection (the pinned consensus ChainSel.hs `addBlockSync`).
  * The selected-chain log cannot serve this purpose: appending a postponed fork there would change
  * the chain recovered on restart. This separate log uses the existing VolatileStore record format
  * unchanged and never writes rollback records. Collection is driven by a durable immutable slot,
  * rather than the adoption of an individual receipt. As in native VolatileDB, an LoE stall can
  * retain a growing fork forest on disk until immutable progress permits collection. A file holds
  * [[ReceivedBlocks.DefaultBlocksPerFile]] blocks, and the next one is started when it fills.
  *
  * In memory, as in the reference's VolatileDB, there is an index of every block (its reference and
  * where its record is, [[VolatileStore.Location]]) and a body is read back from its log file when
  * asked for. Opening rebuilds the index from the files a record at a time and keeps no body; each
  * record's block is checked as it is read ([[ReceivedBlocks.Check]]), and each file is validated
  * on its own, a damaged one cut at its last good record or at its first block that is refused or
  * already indexed, and the others kept ([[VolatileStore.openIndexWith]]). A block is logged once:
  * neither a receipt nor a repair writes a block the index holds. In front of the log is a cache of
  * the bodies received since, bounded in bytes ([[ReceivedBlocks.DefaultCacheBytes]]): the oldest
  * bodies leave it first, and its residency is reported ([[residency]]). The bound covers this
  * index's own bodies; the block pool holds a body only until its admission is processed, when it
  * is in this log.
  *
  * A block can be forgotten ([[ReceivedBlocks.forgetLeiosCertsAtStartUpExcept]]): its record stays
  * and the index knows its hash, but every read answers as though the log did not hold it, until it
  * is put again, as the reference's VolatileDB keeps its forgotten blocks (`currentForgotten`,
  * `Storage/VolatileDB/Impl/State.hs:113-115`; `Storage/VolatileDB/API.hs:97-120`,
  * ouroboros-consensus 2416493b).
  */
trait ReceivedBlocks[F[_]]:
  /** Log `raw` unless the index holds its block, which writes nothing; a forgotten block put again
    * is no longer forgotten, which is traced first (`putBlockImpl`,
    * `Storage/VolatileDB/Impl.hs:395-410` at ouroboros-consensus 2416493b).
    */
  def put(ref: BlockRef, raw: Bytes)(using Raise[F, StorageError]): F[Unit]

  /** Add a block of the selected chain, already validated by its resume, that the log lacks, and
    * lift a refusal of it ([[invalidate]]). A block the index holds is not written again, whatever
    * the bytes of its record: as the reference's VolatileDB, which skips a block whose hash it
    * holds (`putBlockImpl`, `Storage/VolatileDB/Impl.hs` 387-399, ouroboros-consensus 82ecba329),
    * the log keeps the first record of each block. A record the open indexed has passed the
    * start-up check ([[ReceivedBlocks.Check]]): its block decodes and its header names the record's
    * point, so a held record whose bytes differ from `raw` is still a record of this block, by its
    * header's hash, and it is kept.
    */
  def restoreSelected(ref: BlockRef, raw: Bytes)(using Raise[F, StorageError]): F[Unit]

  /** The block, from the cache or read back from the log. A record that no longer passes its
    * checksum is dropped from the index (it is fetched again, as anything the log loses is) and
    * counted in [[ReceivedBlocks.Residency.unreadable]]; a failure of the file system is raised.
    * The dropped record stays on disk, so a later receipt or repair of the block writes a second
    * record of its hash. The next open settles it as the reference's would: the damaged record cuts
    * its file there, or, read whole again, it is indexed and the later record cuts its own file.
    */
  def get(hash: Bytes)(using Raise[F, StorageError]): F[Option[(BlockRef, Bytes)]]

  /** The block as [[get]] reads it, also after a validation refusal ([[invalidate]]): the original
    * the node's processed forest refers to. The reference reads a block back from the VolatileDB's
    * file without consulting the ChainDB's invalid-block set, which is kept beside it
    * (`getBlockComponentImpl`, `GetRawBlock`, `Storage/VolatileDB/Impl.hs:259-300`; `cdbInvalid`,
    * `Storage/ChainDB/Impl/Types.hs:354`, ouroboros-consensus 82ecba32).
    */
  def original(hash: Bytes)(using Raise[F, StorageError]): F[Option[(BlockRef, Bytes)]]

  /** The blocks held, as the index stands now, each with the predecessor its header names: blocks
    * held invalid included, as the reference's VolatileDB answers `getBlockInfo` from its index of
    * every block it holds, without consulting the ChainDB's invalid-block set (`getBlockInfoImpl`,
    * `Storage/VolatileDB/Impl.hs` 553-559; `cdbInvalid`, `Storage/ChainDB/Impl/Types.hs` 354,
    * ouroboros-consensus 82ecba32). A block whose header could not be read is not in it. The lookup
    * is of one state, read once, and holds no body.
    */
  def links: F[Bytes => Option[ReceivedBlocks.Linked]]

  /** The fields of the blocks held, as the index stands now, a forgotten block's not among them:
    * the reference's VolatileDB's `getBlockInfo` (`getBlockInfoImpl`,
    * `Storage/VolatileDB/Impl.hs:600-608` at ouroboros-consensus 2416493b), held invalid included.
    * A block whose header could not be read has none.
    */
  def info: F[Bytes => Option[ReceivedBlocks.Fields]]

  /** The blocks held, oldest slot first. */
  def refs: F[Vector[BlockRef]]
  def hashes: F[Set[Bytes]]

  /** Whether a block is held and not refused, answered from the state read once: the membership
    * [[hashes]] would list, without building that set.
    */
  def holds: F[Bytes => Boolean]

  /** A validation refusal suppresses this body's reuse until the next full validation on open. Like
    * the reference's in-memory invalid-block set, this is not a peer identity persisted across node
    * lifetimes.
    */
  def invalidate(hash: Bytes): F[Unit]

  /** Only call after the immutable store has made this boundary durable: [[ChainStorage]] calls it
    * on the reference's schedule ([[GcSchedule]]). Keep the cutoff slot: Byron EBBs and regular
    * blocks may share it (native VolatileDB/Impl/FileInfo.hs:94–97, ouroboros-consensus 82ecba32).
    * The log's files whose blocks are all below it are deleted, but the one being written
    * ([[VolatileStore.collect]]), and the blocks of those files leave the index with them: a block
    * below the cutoff in a file that is kept stays held, as the reference's VolatileDB removes the
    * index entries of the files it deletes and no other (`garbageCollectFile`,
    * `Storage/VolatileDB/Impl.hs` 518-543).
    */
  def collect(durableSlot: BigInt)(using Raise[F, StorageError]): F[Unit]

  /** Forget every block the index holds whose body carries a Leios certificate, but those of `keep`
    * (`forgetLeiosCertsAtStartUpExceptImpl`, `Storage/VolatileDB/Impl.hs:610-627`, and its
    * contract, `Storage/VolatileDB/API.hs:97-120`, at ouroboros-consensus 2416493b): [[get]],
    * [[original]], [[links]], [[refs]], [[hashes]] and [[holds]] answer as though the log did not
    * hold them, until [[put]] or [[restoreSelected]] adds one again, and a collection that deletes
    * a block's file drops its forgetting with it. Returns the blocks forgotten. Called once, at the
    * start, before the node's chain selection is revealed to anything; the blocks of that selection
    * and its anchor are in `keep`.
    */
  def forgetLeiosCertsAtStartUpExcept(keep: Set[Bytes]): F[Set[Bytes]]

  /** What the index holds in memory now, and what its cache has done since it was opened. */
  def residency: F[ReceivedBlocks.Residency]

object ReceivedBlocks:
  /** The start-up check of a recovered record, run on each record as the open reads it: its block
    * decodes and its header names the record's point, the typed reason when it does not, told apart
    * as a block that does not decode or one that decodes and is corrupt, named by the decoded
    * block's hash ([[VolatileStore.Refusal]]). The open cuts the record's file at the first record
    * refused, as the reference's VolatileDB cuts a file at the first block it cannot decode
    * (`BlockReadErr`) or, validating, finds corrupt (`BlockCorruptedErr`) (`parseBlockFile`,
    * `Storage/VolatileDB/Impl/Parser.hs` 70-107, and `truncateError`,
    * `Storage/VolatileDB/Impl/State.hs` 412-450, ouroboros-consensus 82ecba329).
    */
  type Check = (BlockRef, Bytes) => Either[VolatileStore.Refusal, Unit]

  /** The default bound of the body cache: 20,000,000 bytes.
    *
    * The reference keeps a received block in memory only while it waits in the queue of blocks to
    * add, of `cdbsBlocksToAddSize = 10` blocks ("the maximum number of blocks that could be kept in
    * memory at the same time", Ouroboros/Consensus/Storage/ChainDB/Impl/Args.hs:71-75 and 122 at
    * `release-ouroboros-consensus-4.2.1.0`); after that it reads the block from its VolatileDB
    * file. The default holds that many blocks of the largest size any era allows, the Byron
    * `maxBlockSize` of 2,000,000 bytes (the Shelley-based eras' body limit is smaller): 10 ×
    * 2,000,000 = 20,000,000.
    */
  val DefaultCacheBytes: Long = 10L * 2_000_000L

  /** The blocks a file of the log holds: 1,000, the reference's VolatileDB's `volMaxBlocksPerFile`
    * (`defaultArgs`, `Storage/VolatileDB/Impl.hs` 180-189, ouroboros-consensus 82ecba329, the same
    * at 808e40054).
    */
  val DefaultBlocksPerFile: Int = 1000

  /** The block a header names as its predecessor: none for the first block of a chain, as the
    * reference's `ChainHash` (`GenesisHash` or `BlockHash`) in a block's `BlockInfo` (`biPrevHash`,
    * `Storage/VolatileDB/API.hs` 152-160, ouroboros-consensus 82ecba32). A Byron chain's first
    * block names the genesis data's hash, which the reader of the topology knows.
    */
  enum Predecessor:
    case Genesis
    case Block(hash: Bytes)

  /** A held block and the predecessor its header names. */
  final case class Linked(ref: BlockRef, predecessor: Predecessor)

  /** The blocks from `from` back to `to` through the predecessors `links` names: `from`, each held
    * predecessor after a block newer than `to`, and `to` once reached; the walk stops at a block
    * the links do not hold or that names genesis. Without `to` it walks every held predecessor. At
    * the start these are the blocks the start's chain selection made immutable, which are on that
    * selection and so are not forgotten (`forgetLeiosCertsAtStartUpExcept`'s keep set,
    * `Storage/ChainDB/Impl.hs:266-274` at ouroboros-consensus 2416493b, is the selection from the
    * immutable tip the ChainDB opened at).
    */
  def ancestry(links: Bytes => Option[Linked], from: Bytes, to: Option[BlockRef]): Set[Bytes] =
    @scala.annotation.tailrec
    def walk(at: Bytes, seen: Set[Bytes]): Set[Bytes] =
      if seen(at) || to.exists(_.hash == at) then seen + at
      else
        links(at) match
          case Some(Linked(ref, Predecessor.Block(previous))) if to.forall(_.slot < ref.slot) =>
            walk(previous, seen + at)
          case Some(_) | None => seen + at
    walk(from, Set.empty)

  /** What the index keeps of a block's header: the predecessor it names, whether its body carries a
    * Leios certificate and what it announces, the reference's VolatileDB `BlockInfo` fields
    * `biPrevHash`, `biHasLeiosCert` and `biLeiosAnnouncedEb` (`Storage/VolatileDB/API.hs:189-215`
    * at ouroboros-consensus 2416493b).
    */
  final case class Fields(
      predecessor: Predecessor,
      cert: LeiosCert,
      announced: Option[AnnouncementFields]
  )

  object Fields:
    /** A block without Leios fields: of an era before Dijkstra. */
    def withoutLeios(predecessor: Predecessor): Fields = Fields(predecessor, LeiosCert.Absent, None)

  /** An index entry: the block, where its record is, and its header's fields, none when the header
    * could not be read.
    */
  private final case class Entry(
      ref: BlockRef,
      at: VolatileStore.Location,
      fields: Option[Fields]
  ):
    def certifying: Boolean = fields.exists(_.cert == LeiosCert.Carried)

  /** Every block the log holds, and those of them forgotten, which no read sees. */
  private final case class Index(entries: Map[Bytes, Entry], forgotten: Set[Bytes]):
    def visible(hash: Bytes): Option[Entry] =
      if forgotten(hash) then None else entries.get(hash)
    def shown: Iterator[Entry] =
      entries.iterator.collect { case (hash, entry) if !forgotten(hash) => entry }
    def without(hash: Bytes): Index = Index(entries - hash, forgotten - hash)

  /** @param blocks
    *   blocks in the index
    * @param cachedBlocks
    *   bodies held in memory
    * @param cachedBytes
    *   their bytes, never more than `limitBytes`
    * @param evictions
    *   bodies that left the cache for the bound
    * @param reads
    *   bodies read back from the log
    * @param unreadable
    *   records that failed their checksum when read back, and were dropped
    */
  final case class Residency(
      blocks: Int,
      cachedBlocks: Int,
      cachedBytes: Long,
      limitBytes: Long,
      evictions: Long,
      reads: Long,
      unreadable: Long
  )

  /** The cache of bodies, oldest received first in `order`. */
  private final case class Cache(
      bodies: Map[Bytes, Bytes],
      order: Queue[Bytes],
      bytes: Long,
      evictions: Long
  ):
    def without(drop: Bytes => Boolean): Cache =
      val gone = bodies.filter((hash, _) => drop(hash))
      Cache(
        bodies -- gone.keys,
        order.filterNot(gone.contains),
        bytes - gone.valuesIterator.map(_.size.toLong).sum,
        evictions
      )

    /** `raw` added as the newest body, then the oldest evicted until the cache fits `limit`. A body
      * larger than `limit` is not kept.
      */
    def added(hash: Bytes, raw: Bytes, limit: Long): Cache =
      val fresh = if bodies.contains(hash) then without(_ == hash) else this
      if raw.size.toLong > limit then fresh
      else
        @annotation.tailrec
        def fit(c: Cache): Cache =
          if c.bytes <= limit then c
          else
            c.order.dequeueOption match
              case None => c
              case Some((oldest, rest)) =>
                val size = c.bodies.get(oldest).fold(0L)(_.size.toLong)
                fit(Cache(c.bodies - oldest, rest, c.bytes - size, c.evictions + 1))
        fit(
          Cache(
            fresh.bodies.updated(hash, raw),
            fresh.order.enqueue(hash),
            fresh.bytes + raw.size,
            fresh.evictions
          )
        )

  private object Cache:
    val empty: Cache = Cache(Map.empty, Queue.empty, 0L, 0L)

  private final case class Counters(reads: Long, unreadable: Long)

  /** What opening the log found: its blocks and files, the bytes cut
    * ([[VolatileStore.OpenReport]]), and each file cut, where and why ([[VolatileStore.Cut]]).
    */
  final case class Recovery(report: VolatileStore.OpenReport, cuts: Vector[VolatileStore.Cut])

  /** [[recovering]], without what the open found. */
  def open[F[_]: Async](
      dir: Path,
      blocksPerFile: Int = DefaultBlocksPerFile,
      cacheBytes: Long = DefaultCacheBytes
  )(fieldsOf: Bytes => Option[Fields], check: Check)(using
      Raise[F, StorageError]
  ): Resource[F, ReceivedBlocks[F]] =
    recovering[F](dir, blocksPerFile, cacheBytes)(fieldsOf, check, _ => Async[F].unit)
      .map(_._1)

  /** Open the log in `dir`, and what the open found.
    *
    * @param fieldsOf
    *   The fields of a block's header the index keeps, none when the header cannot be read: applied
    *   to each body as it is logged, and to each record the open indexes.
    * @param check
    *   The start-up check of each record the open reads: the file is cut at the first one refused.
    * @param trace
    *   Told what the log reports as it works ([[VolatileStore.Trace]]): at the open, the names it
    *   does not read and each cut just before it is made; after it, each block put or restored that
    *   the log holds already.
    */
  def recovering[F[_]: Async](
      dir: Path,
      blocksPerFile: Int = DefaultBlocksPerFile,
      cacheBytes: Long = DefaultCacheBytes
  )(
      fieldsOf: Bytes => Option[Fields],
      check: Check,
      trace: VolatileStore.Trace => F[Unit]
  )(using
      Raise[F, StorageError]
  ): Resource[F, (ReceivedBlocks[F], Recovery)] =
    for
      // the open rebuilds the index and keeps no body, but the fields of each header; the cache
      // fills with the bodies received after it. The recovered chain is the index, a block once.
      opened <- VolatileStore.openIndexWith[F, Option[Fields]](dir, blocksPerFile)(
        (ref, raw) => check(ref, raw).map(_ => fieldsOf(raw)),
        trace
      )
      (log, recovered) = opened
      index <- Resource.eval(
        Ref.of[F, Index](
          Index(
            recovered.chain.map { case (ref, (at, fields)) =>
              ref.hash -> Entry(ref, at, fields)
            }.toMap,
            Set.empty
          )
        )
      )
      cache <- Resource.eval(Ref.of[F, Cache](Cache.empty))
      counters <- Resource.eval(Ref.of[F, Counters](Counters(0L, 0L)))
      lock <- Resource.eval(Mutex[F])
      invalid <- Resource.eval(Ref.of[F, Set[Bytes]](Set.empty))
    yield
      val store = new ReceivedBlocks[F]:
        private val F = Async[F]

        private def stored(ref: BlockRef, raw: Bytes)(using Raise[F, StorageError]): F[Unit] =
          log
            .append(ref, raw)
            .flatMap(at =>
              index.update(i =>
                i.copy(entries = i.entries.updated(ref.hash, Entry(ref, at, fieldsOf(raw))))
              ) *>
                cache.update(_.added(ref.hash, raw, cacheBytes))
            )

        /** The body of an indexed block not forgotten, from the cache or the log; the caller holds
          * `lock`, so the file cannot be collected under the read.
          */
        private def body(hash: Bytes)(using
            Raise[F, StorageError]
        ): F[Option[(BlockRef, Bytes)]] =
          index.get.map(_.visible(hash)).flatMap {
            case None => F.pure(None)
            case Some(Entry(ref, at, _)) =>
              cache.get.map(_.bodies.get(hash)).flatMap {
                case Some(raw) => F.pure(Some(ref -> raw))
                case None =>
                  log.read(at).flatMap {
                    case Some((found, raw)) if found == ref =>
                      counters.update(c => c.copy(reads = c.reads + 1)).as(Some(ref -> raw))
                    case _ =>
                      F.uncancelable(_ =>
                        index.update(_.without(hash)) *>
                          counters.update(c => c.copy(unreadable = c.unreadable + 1))
                      ).as(None)
                  }
              }
          }

        /** `ref` logged unless the index holds it, which is traced instead, and a forgotten block
          * no longer forgotten, traced before; the caller holds `lock` (`BlockAlreadyHere`,
          * `ReadmittedForgottenBlock`, `putBlockImpl`, `Storage/VolatileDB/Impl.hs:395-410` at
          * ouroboros-consensus 2416493b). The readmission is published once both are traced, as the
          * reference's `appendOpenState` publishes the state the put changed only when the put
          * returns (`Storage/VolatileDB/Impl/State.hs:157-197`): a trace that fails leaves the
          * block forgotten.
          */
        private def added(ref: BlockRef, raw: Bytes)(using Raise[F, StorageError]): F[Unit] =
          index.get.flatMap(known =>
            if known.entries.contains(ref.hash) then
              val forgotten = known.forgotten(ref.hash)
              trace(VolatileStore.Trace.ReadmittedForgottenBlock(ref.hash)).whenA(forgotten) *>
                trace(VolatileStore.Trace.BlockAlreadyHere(ref.hash)) *>
                index.update(i => i.copy(forgotten = i.forgotten - ref.hash)).whenA(forgotten)
            else stored(ref, raw)
          )

        def put(ref: BlockRef, raw: Bytes)(using Raise[F, StorageError]): F[Unit] =
          lock.lock.surround(F.uncancelable(_ => added(ref, raw)))

        def restoreSelected(ref: BlockRef, raw: Bytes)(using Raise[F, StorageError]): F[Unit] =
          lock.lock.surround(F.uncancelable(_ => added(ref, raw) *> invalid.update(_ - ref.hash)))

        def get(hash: Bytes)(using Raise[F, StorageError]): F[Option[(BlockRef, Bytes)]] =
          invalid.get.flatMap(refused =>
            if refused(hash) then F.pure(None) else lock.lock.surround(body(hash))
          )

        def original(hash: Bytes)(using Raise[F, StorageError]): F[Option[(BlockRef, Bytes)]] =
          lock.lock.surround(body(hash))

        def links: F[Bytes => Option[Linked]] =
          index.get.map(known =>
            hash =>
              known
                .visible(hash)
                .flatMap(entry => entry.fields.map(f => Linked(entry.ref, f.predecessor)))
          )

        def info: F[Bytes => Option[Fields]] =
          index.get.map(known => hash => known.visible(hash).flatMap(_.fields))

        def refs: F[Vector[BlockRef]] =
          (index.get, invalid.get).mapN { (known, refused) =>
            known.shown
              .map(_.ref)
              .filterNot(ref => refused(ref.hash))
              .toVector
              .sortBy(ref => (ref.slot, ref.hash.hex))
          }

        def hashes: F[Set[Bytes]] =
          (index.get, invalid.get).mapN((known, refused) =>
            known.entries.keySet -- known.forgotten -- refused
          )

        def holds: F[Bytes => Boolean] =
          (index.get, invalid.get).mapN((known, refused) =>
            hash => known.visible(hash).isDefined && !refused(hash)
          )

        def invalidate(hash: Bytes): F[Unit] = invalid.update(_ + hash)

        def collect(durableSlot: BigInt)(using Raise[F, StorageError]): F[Unit] =
          lock.lock.surround {
            F.uncancelable(_ =>
              log
                .collect(durableSlot)
                .flatMap(gone =>
                  // a forgotten block is no longer forgotten once its file is deleted
                  // (`garbageCollectFile`, `Storage/VolatileDB/Impl.hs:545-583` at
                  // ouroboros-consensus 2416493b)
                  index
                    .updateAndGet { i =>
                      val entries = i.entries.filter((_, entry) => !gone(entry.at.seq))
                      Index(entries, i.forgotten.filter(entries.contains))
                    }
                    .flatMap(remaining =>
                      cache.update(_.without(hash => !remaining.entries.contains(hash))) *>
                        invalid.update(_.filter(remaining.entries.contains))
                    )
                )
            )
          }

        def forgetLeiosCertsAtStartUpExcept(keep: Set[Bytes]): F[Set[Bytes]] =
          lock.lock.surround(index.modify { i =>
            val gone = i.entries.collect {
              case (hash, entry) if entry.certifying && !keep(hash) => hash
            }.toSet
            i.copy(forgotten = i.forgotten ++ gone) -> gone
          })

        def residency: F[Residency] =
          (index.get, cache.get, counters.get).mapN { (known, c, n) =>
            Residency(
              known.entries.size,
              c.bodies.size,
              c.bytes,
              cacheBytes,
              c.evictions,
              n.reads,
              n.unreadable
            )
          }
      (store, Recovery(recovered.report, recovered.cuts))
