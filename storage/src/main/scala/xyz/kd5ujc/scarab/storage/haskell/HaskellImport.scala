// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell

import cats.Functor
import cats.effect.{Async, Clock, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block, ChainError, NetworkIdentity, StorageError}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{
  AdmittedDatabase,
  AtomicFile,
  DatabaseOwnership,
  DatabasePlace,
  FileImmutableStore
}
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError, LeiosStoreLocks, RocksLeiosStore}
import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
import scala.concurrent.duration.FiniteDuration

/** Why a Haskell ImmutableDB was not imported. */
enum HaskellImportError:
  /** The source database cannot be read or fails its own validation. */
  case Source(error: HaskellImmutableError)

  /** Our store cannot take the blocks. */
  case Target(error: StorageError)

  case MagicFileMissing(path: String)
  case MagicFileMalformed(path: String, text: String)

  /** The database was written for another network (`protocolMagicId`). */
  case MagicMismatch(found: Long, expected: Long)

  /** A block that does not decode. */
  case Undecodable(slot: Long, cause: ChainError)

  /** A block of an era that the selected reference build's network has no blocks of: a Dijkstra
    * block under a release build ([[HaskellImport.storesDijkstra]]). It decodes, but it is not
    * stored.
    */
  case EraNotYet(slot: Long, part: DijkstraNotYet)

  /** The block's own header hash differs from the hash the index lists. */
  case HeaderHashDisagrees(slot: Long, indexed: String, computed: String)

  case SlotDisagrees(indexed: Long, block: BigInt)

  /** A block that does not name its predecessor, breaks the block numbering, or is of an earlier
    * slot than it may be.
    */
  case BrokenLink(slot: Long, expected: String, found: String)
  case BlockNumberJump(slot: Long, expected: BigInt, found: BigInt)
  case SlotTooEarly(slot: Long, minimum: BigInt)

  /** The first block does not follow the configured genesis: another network or genesis. */
  case ForeignGenesis(found: String, expected: String)

  /** The store holds a chain that the source does not contain. */
  case TargetNotInSource(slot: BigInt, hash: String)

  /** The Leios database (`leios.vol.db`, `leios.imm.db`) was not imported. */
  case Leios(error: LeiosReferenceDb.Error)

  def message: String = this match
    case Source(e)                => e.message
    case Target(e)                => e.message
    case MagicFileMissing(p)      => s"$p does not exist: not a Haskell node database"
    case MagicFileMalformed(p, t) => s"$p does not hold a protocol magic: '$t'"
    case MagicMismatch(f, e) =>
      s"the Haskell database was written for protocol magic $f, this node is configured for $e"
    case Undecodable(s, r) => s"block at slot $s does not decode: ${r.message}"
    case EraNotYet(s, p)   => s"block at slot $s: ${p.message}"
    case HeaderHashDisagrees(s, i, c) =>
      s"block at slot $s: the index lists hash $i, the block's header hashes to $c"
    case SlotDisagrees(i, b) => s"the index places a block at slot $i, its header says $b"
    case BrokenLink(s, e, f) =>
      s"block at slot $s names $f as its predecessor, expected $e"
    case BlockNumberJump(s, e, f) => s"block at slot $s has number $f, expected $e"
    case SlotTooEarly(s, m) => s"block at slot $s follows a block that allows none before slot $m"
    case ForeignGenesis(f, e) =>
      s"the first block names $f as its predecessor, the configured genesis requires $e: another network or genesis"
    case TargetNotInSource(s, h) =>
      s"the target database ends at slot $s (${h.take(16)}), which the Haskell database does not contain"
    case Leios(e) => s"the Leios database: ${e.message}"

object HaskellImport:
  /** @param haskellDb
    *   The Haskell node's database directory (holding `immutable/` and `protocolMagicId`).
    * @param db
    *   Our database directory (`--db`).
    * @param stopSlot
    *   Stop after the last block at or before this slot.
    * @param batch
    *   Blocks between two forced syncs and two progress reports.
    * @param build
    *   The reference build that wrote the source (`--reference-build`): whether its Dijkstra blocks
    *   are stored ([[storesDijkstra]]).
    */
  final case class Config(
      haskellDb: Path,
      db: Path,
      identity: NetworkIdentity,
      byronEpochSlots: BigInt,
      chunkSlots: ChunkSlots,
      stopSlot: Option[Long] = None,
      batch: Int = 10000,
      build: ReferenceBuild = ReferenceBuild.Default
  )

  /** Whether the import stores the Dijkstra blocks of a source that `build` wrote, or refuses them
    * ([[HaskellImportError.EraNotYet]] with [[DijkstraNotYet.Rules]]). The Leios testnet's build
    * runs a chain that is in Dijkstra from its first block, and 12.0 runs every era; their blocks
    * are stored as they are: storing a block applies no rule. The network of 11.1 or 11.2 has no
    * Dijkstra block.
    */
  def storesDijkstra(build: ReferenceBuild): Boolean = build match
    case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => true
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => false

  final case class Progress(appended: Long, skipped: Long, chunks: Int, slot: Long)

  /** @param stoppedAtSlot
    *   The source went on past `stopSlot`.
    * @param truncation
    *   What was ignored at the end of the source's most recent chunk, if anything.
    * @param leios
    *   What was read of the source's Leios database, if it has one.
    */
  final case class Report(
      appended: Long,
      skipped: Long,
      chunks: Int,
      tip: Option[BlockRef],
      stoppedAtSlot: Boolean,
      truncation: Option[(ChunkNo, Truncation)],
      elapsed: FiniteDuration,
      leios: Option[LeiosReferenceDb.Counts] = None
  )

  private enum Phase:
    /** The target already holds blocks: wait for its tip in the source. */
    case Skipping(tip: BlockRef)
    case Linking(previous: Option[BlockRef])

  private final case class State(
      phase: Phase,
      appended: Long,
      skipped: Long,
      identityKnown: Boolean
  )

  /** Import the source's blocks, and its Leios database if it has one, into the target. The Leios
    * store is opened with `leiosLocks`, the instance the process makes once and gives every open of
    * a Leios store ([[LeiosStoreLocks]]).
    */
  def run[F[_]: Async](
      config: Config,
      leiosLocks: LeiosStoreLocks[F],
      progress: Progress => F[Unit]
  )(using
      outer: Raise[F, HaskellImportError],
      dbLocks: DatabaseOwnership.Locks[F]
  ): F[Report] =
    val F = Async[F]
    given Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E2 <: StorageError, A](e: E2): F[A] = outer.raise(HaskellImportError.Target(e))
    given Raise[F, HaskellImmutableError] = new Raise[F, HaskellImmutableError]:
      def functor: Functor[F] = F
      def raise[E2 <: HaskellImmutableError, A](e: E2): F[A] =
        outer.raise(HaskellImportError.Source(e))

    def fail[A](e: HaskellImportError): F[A] = e.raise[F, A]
    val files = Files.forAsync[F]
    val expectedPrevious = config.identity.byronGenesis

    def show(h: Option[Bytes]): String = h.fold("no predecessor")(_.hex)

    val readMagic: F[Long] =
      val file = config.haskellDb / "protocolMagicId"
      files.exists(file).flatMap {
        case false => fail(HaskellImportError.MagicFileMissing(file.toString))
        case true =>
          files.readUtf8(file).compile.string.map(_.trim).flatMap { text =>
            text.toLongOption.fold(
              fail[Long](HaskellImportError.MagicFileMalformed(file.toString, text.take(40)))
            )(F.pure)
          }
      }

    def decode(b: HaskellBlock): F[(Block, BlockRef)] =
      Block.decode(b.bytes, config.byronEpochSlots, config.build) match
        case Left(e) => fail(HaskellImportError.Undecodable(b.slot, e))
        case Right(block) if block.era == Era.Dijkstra && !storesDijkstra(config.build) =>
          fail(HaskellImportError.EraNotYet(b.slot, DijkstraNotYet.Rules))
        // a Dijkstra block's header is checked as every other's (`LeiosHeader.dijkstraView`)
        case Right(block) =>
          val h = block.header
          for
            _ <- F.unlessA(h.hash == b.hash)(
              fail[Unit](HaskellImportError.HeaderHashDisagrees(b.slot, b.hash.hex, h.hash.hex))
            )
            _ <- F.unlessA(h.slot == BigInt(b.slot))(
              fail[Unit](HaskellImportError.SlotDisagrees(b.slot, h.slot))
            )
          yield (block, BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary))

    /** The source's Leios database read into a store staged beside `leios/` of the target, if it
      * has one ([[RocksLeiosStore.staging]]): it replaces the target's store only once the blocks
      * are imported, so a source the target's chain is not in leaves the target's endorser blocks
      * as they were.
      */
    given Raise[F, LeiosStoreError] = new Raise[F, LeiosStoreError]:
      def functor: Functor[F] = F
      def raise[E2 <: LeiosStoreError, A](e: E2): F[A] =
        outer.raise(HaskellImportError.Leios(LeiosReferenceDb.Error.Store(e)))

    /** The mark that the target's chain was checked against its Leios store removed, on disk,
      * before the first block is appended ([[LeiosStore.ChainMark]]), with Leios files in the
      * source or without: the blocks appended are checked against the store only at the next open,
      * which checks them all once the mark is gone. A store that replaces it carries no mark.
      */
    def unmarked(db: AdmittedDatabase): F[Unit] =
      targetStore(db)(_.markChain(LeiosStore.ChainMark.Unchecked))

    /** The target's store opened, if it has one, and nothing written. A build that keeps the store
      * refuses a target where an import cut short left it aside, as the node's open does.
      */
    def admittedStore(db: AdmittedDatabase): F[Unit] = targetStore(db)(_ => F.unit)

    def targetStore(db: AdmittedDatabase)(use: RocksLeiosStore[F] => F[Unit]): F[Unit] =
      val target = DatabasePlace.Leios.in(db.dir)
      val opened = RocksLeiosStore.resource[F](target, leiosLocks).use(use)
      config.build match
        // these builds keep no such store: a link to none is left as it is
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
          AtomicFile
            .guard[F, Boolean](target.toString)(RocksLeiosStore.linksToNone(target.toNioPath))
            .ifM(F.unit, files.exists(target).ifM(opened, F.unit))
        case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
          files.exists(target).ifM(opened, RocksLeiosStore.admissible[F](target))

    given Raise[F, LeiosReferenceDb.Error] = new Raise[F, LeiosReferenceDb.Error]:
      def functor: Functor[F] = F
      def raise[E2 <: LeiosReferenceDb.Error, A](e: E2): F[A] =
        outer.raise(HaskellImportError.Leios(e))

    def importLeios(
        db: AdmittedDatabase,
        source: Option[LeiosReferenceDb.Source]
    ): Resource[F, Option[RocksLeiosStore.Staged[F, LeiosReferenceDb.Counts]]] =
      source.traverse(files =>
        // a new store, as stored, in place of the previous one once both files are read
        RocksLeiosStore
          .staging[F, LeiosReferenceDb.Counts](DatabasePlace.Leios.in(db.dir), leiosLocks)(
            LeiosReferenceDb.importInto[F](files, _, config.build)
          )
      )

    def admitted(owned: Path) =
      for
        began <- Clock[F].monotonic
        magic <- readMagic
        _ <- F.unlessA(magic == config.identity.magic)(
          fail[Unit](HaskellImportError.MagicMismatch(magic, config.identity.magic))
        )
        // a source whose Leios files are not both there, or are of another schema, is refused before
        // the target's identity is recorded
        leios <- LeiosReferenceDb.found[F](config.haskellDb)
        // a target written under another build is refused before anything is written (#1969); its
        // chunks are of the store's own size, not of the source's `config.chunkSlots`
        db <- AdmittedDatabase.admit[F](
          owned,
          AdmittedDatabase.Request(
            Some(config.identity),
            config.byronEpochSlots,
            config.build
          )
        )
      yield (began, db, leios)

    val source = for
      // the path the lease is bound to: `config.db` may name another directory by now
      owned <- DatabaseOwnership.resourceResolved[F](config.db)
      start <- Resource.eval(admitted(owned))
      (began, db, found) = start
      leios <- importLeios(db, found)
      // a target store this build cannot open is refused before the source is read, also when
      // the import has no block to append
      _ <- Resource.eval(admittedStore(db))
    yield (began, db, leios)
    source.use { (began, db, leios) =>
      val reader =
        HaskellImmutableReader[F](config.haskellDb / "immutable", config.chunkSlots, config.build)
      for
        truncation <- cats.effect.Ref.of[F, Option[(ChunkNo, Truncation)]](None)
        chunkCount <- cats.effect.Ref.of[F, Int](0)
        beyond <- cats.effect.Ref.of[F, Boolean](false)
        result <- FileImmutableStore.open[F](DatabasePlace.Immutable.in(db.dir)).use { (store, _) =>
          def step(st: State, b: HaskellBlock): F[State] =
            decode(b).flatMap { (block, ref) =>
              val h = block.header
              st.phase match
                case Phase.Skipping(tip) =>
                  if ref.hash == tip.hash then
                    F.pure(st.copy(phase = Phase.Linking(Some(tip)), skipped = st.skipped + 1))
                  else if ref.slot > tip.slot then
                    fail(HaskellImportError.TargetNotInSource(tip.slot, tip.hash.hex))
                  else F.pure(st.copy(skipped = st.skipped + 1))
                case Phase.Linking(previous) =>
                  val link: F[Unit] = previous match
                    case None =>
                      F.unlessA(h.prevHash == expectedPrevious)(
                        fail[Unit](
                          HaskellImportError
                            .ForeignGenesis(show(h.prevHash), show(expectedPrevious))
                        )
                      )
                    case Some(p) =>
                      // only a boundary block after a main block repeats its number
                      // (`expectedNextBlockNo`, ouroboros-consensus 82ecba32
                      // `Byron/Ledger/HeaderValidation.hs:43-46`, #818)
                      val number = if h.isBoundary && !p.boundary then p.blockNo else p.blockNo + 1
                      // only a Byron main block may share a boundary block's slot
                      // (`minimumNextSlotNo`, `Byron/Ledger/HeaderValidation.hs:48-52`); from Byron
                      // to Shelley the slot advances (`HardFork/Combinator/Block.hs:248-277`, both
                      // ouroboros-consensus 82ecba32)
                      val minimum = if p.boundary && h.isByronMain then p.slot else p.slot + 1
                      F.unlessA(h.prevHash.contains(p.hash))(
                        fail[Unit](
                          HaskellImportError.BrokenLink(b.slot, p.hash.hex, show(h.prevHash))
                        )
                      ) *> F.unlessA(h.blockNo == number)(
                        fail[Unit](HaskellImportError.BlockNumberJump(b.slot, number, h.blockNo))
                      ) *> F.unlessA(h.slot >= minimum)(
                        fail[Unit](HaskellImportError.SlotTooEarly(b.slot, minimum))
                      )
                  for
                    _ <- link
                    // the mark goes before the first block is appended, once nothing the source
                    // holds was refused before it
                    _ <- F.whenA(st.appended == 0)(unmarked(db))
                    _ <- store.append(ref, b.bytes)
                    n = st.appended + 1
                    _ <- F.whenA(n % config.batch == 0)(
                      store.sync *> chunkCount.get
                        .flatMap(c => progress(Progress(n, st.skipped, c, b.slot)))
                    )
                  yield st.copy(
                    phase = Phase.Linking(Some(ref)),
                    appended = n,
                    identityKnown = true
                  )
            }

          for
            tip <- store.tip
            initial = State(
              tip.fold[Phase](Phase.Linking(None))(Phase.Skipping(_)),
              0L,
              0L,
              true
            )
            source = reader
              .contents()
              .evalTap { c =>
                chunkCount.update(_ + 1) *>
                  F.whenA(c.mostRecent)(truncation.set(c.dropped.map(c.chunk -> _)))
              }
              .flatMap(c => Stream.emits(c.blocks))
              .evalTap(b => F.whenA(config.stopSlot.exists(b.slot > _))(beyond.set(true)))
              .takeWhile(b => config.stopSlot.forall(b.slot <= _))
            last <- source.evalScan(initial)(step).compile.last.map(_.getOrElse(initial))
            _ <- last.phase match
              case Phase.Skipping(t) =>
                fail[Unit](HaskellImportError.TargetNotInSource(t.slot, t.hash.hex))
              case _ => F.unit
            _ <- store.sync
            newTip <- store.tip
          yield (last, newTip)
        }
        _ <- leios.traverse_(_.publish)
        (state, newTip) = result
        finished <- Clock[F].monotonic
        dropped <- truncation.get
        chunks <- chunkCount.get
        stopped <- beyond.get
      yield Report(
        state.appended,
        state.skipped,
        chunks,
        newTip,
        stopped,
        dropped,
        finished - began,
        leios.map(_.value)
      )
    }
