// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Clock, Deferred, Ref, Resource}
import scala.util.Using
import cats.effect.std.{Mutex, Supervisor}
import cats.effect.syntax.all.*
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import fs2.io.file.Path
import java.nio.file.Files
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbPoint, Era, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.consensus.{
  AcquiredLeiosEbs,
  Anchor,
  BlockRef,
  BlockRules,
  LeiosBlockInfo,
  LeiosCert,
  LeiosCertGate,
  LeiosForestBlock,
  VolatileChain
}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockFailure,
  ChainError,
  CheckpointProblem,
  EvaluationUnavailable,
  Header,
  LeiosHeader,
  LedgerFailure,
  NetworkIdentity,
  StoredNetworkIdentity,
  FirstImmutableProblem,
  NodeError,
  StorageError,
  ValidationError,
  StorageStructureError
}
import xyz.kd5ujc.scarab.consensus.Compute
import xyz.kd5ujc.scarab.consensus.leios.AnnouncingHeader
import xyz.kd5ujc.scarab.consensus.SelectView
import scala.concurrent.duration.*

/** Observable storage milestones, for the JSON log. */
enum StorageEvent:
  case ImmutableOpened(report: ImmutableStore.OpenReport)

  /** Files of one kind were rewritten from an older format version (a database written by an older
    * build, opened for the first time by this one): see [[Migrate]].
    */
  case FormatMigrated(migrated: Migrated)
  case SnapshotSkipped(name: String, error: StorageError)

  /** A snapshot the restore did not use was deleted, with its checkpoint, as the reference deletes
    * a temporary snapshot it cannot use (`deleteSnapshotIfTemporary`, which traces
    * `DeletedSnapshot`, ouroboros-consensus 82ecba32 `Storage/LedgerDB/Snapshots.hs:320-328`).
    */
  case SnapshotDeleted(name: String)

  /** A skipped snapshot could not be deleted (`error`); the restore went on, as the reference's
    * `defaultDeleteSnapshotIfTemporary` catches the failure of its deletion
    * (`Snapshots.hs:320-330`, ouroboros-consensus 82ecba32).
    */
  case SnapshotNotDeleted(name: String, error: StorageError)

  /** A checkpoint that no snapshot lists could not be deleted at the start (`error`); the start
    * went on, as the reference's best-effort deletion of a snapshot's tables does
    * (`Snapshots.hs:319-330`, ouroboros-consensus 82ecba32).
    */
  case CheckpointNotDeleted(name: String, error: StorageError)
  case SnapshotRestored(name: String, anchor: Option[BlockRef])

  /** The restored snapshot was written before snapshots recorded their checkpoint
    * ([[CheckpointBinding.Legacy]]): its checkpoint is admitted by its directory name alone, as the
    * build that wrote it admitted it. Newer snapshots replace it as they are written.
    */
  case SnapshotUnbound(name: String, anchor: Option[BlockRef])

  /** A snapshot of the state at `at` is being written; [[SnapshotWritten]], or why it was not,
    * comes after it.
    */
  case SnapshotStarted(at: BlockRef)
  case SnapshotWritten(name: String, anchor: Option[BlockRef], bytes: Long, millis: Long)
  case SnapshotFailed(failure: SnapshotFailure)

  /** A snapshot that was not written, or an old one not brought to the current format, because the
    * format refused the state (`name` is the file; `anchor` the block of a write, none for a
    * migration). It is an optimisation skipped, not an error.
    */
  case SnapshotRefused(name: String, anchor: Option[BlockRef], refusal: SnapshotRefusal)
  case ReplayStarted(from: Option[BlockRef], tip: Option[BlockRef])
  case ReplayProgress(at: BlockRef, replayed: Long, millis: Long)
  case ReplayFinished(at: Option[BlockRef], replayed: Long, millis: Long)

  /** The identity written: at creation or an operator's adoption (`adopted`), or with the
    * configured Dijkstra genesis adopted by an identity that recorded none (`dijkstraAdopted`).
    */
  case NetworkRecorded(identity: NetworkIdentity, adopted: Boolean, dijkstraAdopted: Boolean)
  case VolatileOpened(report: VolatileStore.OpenReport)

  /** The received-block log was opened ([[ReceivedBlocks]]), as [[VolatileOpened]] reports the
    * selected-chain log.
    */
  case ReceivedOpened(report: VolatileStore.OpenReport)

  /** A file of the received-block log was cut when the log was opened, where and why, as the
    * reference's VolatileDB traces `Truncate` for each file it cuts
    * (`Storage/VolatileDB/Impl/Types.hs` 99; `truncateError`, `Storage/VolatileDB/Impl/State.hs`
    * 438-450, ouroboros-consensus 82ecba329, the same at 808e40054).
    */
  case ReceivedTruncated(cut: VolatileStore.Cut)

  /** The files of the received-block log's directory whose names the open does not read, which it
    * leaves alone, as the reference's VolatileDB traces `InvalidFileNames`
    * (`Storage/VolatileDB/Impl/Types.hs` 100; `mkOpenState`, `Storage/VolatileDB/Impl/State.hs`
    * 319-339, ouroboros-consensus 82ecba329, the same at 808e40054).
    */
  case ReceivedInvalidFileNames(names: Vector[String])

  /** A block put in the received-block log that it holds already, and is not logged again, as the
    * reference's VolatileDB traces `BlockAlreadyHere` (`Storage/VolatileDB/Impl/Types.hs` 98;
    * `putBlockImpl`, `Storage/VolatileDB/Impl.hs` 387-399, ouroboros-consensus 82ecba329).
    */
  case ReceivedBlockAlreadyHere(hash: Bytes)

  /** A block of the received-block log forgotten at the start and put again, which the log no
    * longer forgets, as the reference's VolatileDB traces `ReadmittedForgottenBlock`
    * (`Storage/VolatileDB/Impl/Types.hs:103-105`; `putBlockImpl`,
    * `Storage/VolatileDB/Impl.hs:404-409`, ouroboros-consensus 2416493b).
    */
  case ReceivedReadmittedForgottenBlock(hash: Bytes)

  /** A collection of the received-block log scheduled for `slot`, due at monotonic time `at`, as
    * the reference's ChainDB traces `ScheduledGC` (`Storage/ChainDB/Impl/Types.hs` 1049-1054 at
    * ouroboros-consensus 82ecba329, 1082-1087 at 808e40054; `scheduleGC`,
    * `Storage/ChainDB/Impl/Background.hs` 567-580).
    */
  case ScheduledGC(slot: BigInt, at: scala.concurrent.duration.FiniteDuration)

  /** A collection of the received-block log for `slot` done, as the reference's ChainDB traces
    * `PerformedGC` (`garbageCollectBlocks`, `Storage/ChainDB/Impl/Background.hs` 443-448,
    * ouroboros-consensus 82ecba329).
    */
  case PerformedGC(slot: BigInt)

  /** The immutable store's open cut the chain before `cut`, a block whose certified endorser block
    * the Leios store's immutable partition does not hold, and every block after it
    * ([[ImmutableStore.Completeness]]), as the reference's ImmutableDB traces `InvalidChunkFile`
    * with `ChunkErrIncomplete` (ouroboros-consensus d6856cd1 `Storage/ImmutableDB/Impl/
    * Validation.hs:453`, `Impl/Types.hs:112`). The blocks are fetched again.
    */
  case ImmutableIncomplete(cut: BlockRef)

  /** The volatile chain was rebuilt from the log: `resumed` blocks applied on top of the immutable
    * state, `dropped` logged blocks after the immutable tip that were not (they do not apply, or
    * there were more than `k`) and will be fetched again.
    */
  case VolatileResumed(resumed: Int, dropped: Int, millis: Long)

  /** The shutdown snapshot: `written` is false when the last snapshot already was at the immutable
    * tip (or there was nothing to snapshot).
    */
  case ShutdownSnapshot(anchor: Option[BlockRef], written: Boolean)

trait StorageEvents[F[_]]:
  def emit(event: StorageEvent): F[Unit]

/** What the follower tells the storage layer; the follower itself stays storage-agnostic. */
trait ChainPersistence[F[_], S]:
  /** A block was applied. `immutable` are the blocks that just aged past `k` (oldest first) and
    * `anchor` the chain's new immutable boundary.
    */
  def extended(ref: BlockRef, raw: Bytes, immutable: Vector[BlockRef], anchor: Anchor[S])(using
      cats.mtl.Raise[F, StorageError],
      cats.mtl.Raise[F, ChainError]
  ): F[Unit]

  /** The volatile chain now ends at `to`. */
  def rolledBack(
      to: ChainSync.Point
  )(using cats.mtl.Raise[F, StorageError], cats.mtl.Raise[F, ChainError]): F[Unit]

  /** The chain the extensions and rollbacks since the last call made is now the selected chain the
    * node's readers see: the blocks those extensions aged past `k` may be copied to the immutable
    * store from now on, as the reference's copy runner copies only once chain selection has written
    * the chain it waits on (`cdbChain`, `copyToImmutableDBRunner`,
    * `Storage/ChainDB/Impl/Background.hs` 266-284, ouroboros-consensus 82ecba329; 267-285 at
    * 808e40054).
    */
  def published: F[Unit]

object ChainPersistence:
  /** No block storage, but the backing store still follows the immutable tip. */
  def backingOnly[F[_]: cats.Monad, S](backing: StateBacking[F, S]): ChainPersistence[F, S] =
    new ChainPersistence[F, S]:
      def extended(ref: BlockRef, raw: Bytes, immutable: Vector[BlockRef], anchor: Anchor[S])(using
          cats.mtl.Raise[F, StorageError],
          cats.mtl.Raise[F, ChainError]
      ) =
        if immutable.isEmpty then cats.Monad[F].unit else backing.advance(anchor.state)
      def rolledBack(
          to: ChainSync.Point
      )(using cats.mtl.Raise[F, StorageError], cats.mtl.Raise[F, ChainError]) = cats.Monad[F].unit
      def published = cats.Monad[F].unit

  def none[F[_]: cats.Applicative, S]: ChainPersistence[F, S] = new ChainPersistence[F, S]:
    def extended(ref: BlockRef, raw: Bytes, immutable: Vector[BlockRef], anchor: Anchor[S])(using
        cats.mtl.Raise[F, StorageError],
        cats.mtl.Raise[F, ChainError]
    ) =
      cats.Applicative[F].unit
    def rolledBack(
        to: ChainSync.Point
    )(using cats.mtl.Raise[F, StorageError], cats.mtl.Raise[F, ChainError]) =
      cats.Applicative[F].unit
    def published = cats.Applicative[F].unit

/** The ChainDB: an [[ImmutableStore]], [[LedgerSnapshots]] and a [[VolatileStore]] under one
  * directory, and the network identity the database was created for ([[NetworkIdentityFile]]).
  *
  * The volatile part (the last `k` blocks) lives in memory, with a log of its updates on disk:
  * after a restart [[resume]] applies the logged blocks on top of the immutable state, so the node
  * continues at its previous tip. A graceful stop (the resource is released) writes a snapshot at
  * the immutable tip when the state is writable. The next start restores it and replays the
  * retained volatile suffix; without a usable snapshot it also replays immutable blocks.
  *
  * Layout: `<dir>/network-identity`, `<dir>/immutable/`, `<dir>/snapshots/`, `<dir>/volatile/`,
  * `<dir>/received/` ([[ReceivedBlocks]]).
  */
object ChainStorage:
  /** What is done to a restored snapshot's state, with the immutable store at hand, before the
    * stored blocks are replayed on it: a value the snapshot does not carry recovered from the
    * chain.
    */
  trait Reopen[F[_], S]:
    def apply(store: ImmutableStore[F], anchor: Option[BlockRef], state: S)(using
        Raise[F, StorageError]
    ): F[S]

  /** The events of a snapshot the restore or the migration did not use. */
  private def skippedEvents[F[_]: cats.Monad](
      events: StorageEvents[F],
      skipped: LedgerSnapshots.Skipped
  ): F[Unit] =
    events.emit(StorageEvent.SnapshotSkipped(skipped.name, skipped.error)) *>
      (skipped.unused match
        case LedgerSnapshots.Unused.Deleted =>
          events.emit(StorageEvent.SnapshotDeleted(skipped.name))
        case LedgerSnapshots.Unused.NotDeleted(error) =>
          events.emit(StorageEvent.SnapshotNotDeleted(skipped.name, error))
        case LedgerSnapshots.Unused.Kept => cats.Monad[F].unit)

  /** The store made equal to the checkpoint of `anchor`, or the refusal of a checkpoint that
    * [[LedgerSnapshots.Fallback]] skips (deleting one whose keys no layout has, keeping one of
    * another backend as the reference keeps `MetadataBackendMismatch`, ouroboros-consensus 82ecba32
    * `Storage/LedgerDB/API.hs:614-618`). A `false` return from `backing.restore` (a store that
    * could not read the checkpoint) is refused with [[CheckpointProblem.BackendMismatch]] rather
    * than ignored, so startup never restores a snapshot over an empty UTxO set. Any other failure,
    * a file system error or an absent checkpoint among them, is raised, as the reference raises it.
    */
  private def restoredInto[F[_]: Async, S](backing: StateBacking[F, S], anchor: Option[BlockRef])(
      using Raise[F, StorageError]
  ): F[Either[StorageError, Unit]] =
    Handle
      .allow[StorageError](
        backing.restore(anchor).map {
          case true => Right(())
          case false =>
            Left(
              StorageError.UtxoCheckpoint(
                anchor.fold("snapshot anchor")(StateBacking.stem),
                CheckpointProblem.BackendMismatch
              )
            )
        }
      )
      .rescue {
        case e: StorageError.UtxoCheckpoint
            if LedgerSnapshots.Fallback.of(e) != LedgerSnapshots.Fallback.Stop =>
          Async[F].pure(Left(e))
        case e => e.raise[F, Either[StorageError, Unit]]
      }

  /** Stored blocks are prepared this many at a time during replay. */
  private val ReplayBatch = 64

  /** Blocks that become immutable between two writes of the backing store (see
    * `Persistence.advanceBacking`), except at a snapshot, which always brings it to its anchor.
    */
  private val AdvanceEvery = 128

  /** The fields of a received block's header that the received log's index keeps, its body not
    * decoded; none when the header cannot be read (the open of the received log cuts a record whose
    * block does not decode, [[ReceivedBlocks.Check]]). The predecessor is the one chain selection
    * reads ([[xyz.kd5ujc.scarab.ledger.Header.predecessor]], consensus's `headerPrevHash`: genesis
    * for a Byron boundary block that names the genesis, whatever bytes it holds there, #1505). The
    * Leios fields are those of a Dijkstra header: its announcement (`headerLeiosAnnouncement` and
    * `headerElId`, [[AnnouncingHeader.of]]), and its certificate flag, which is the body's for
    * every block the log holds, as a block whose flag and body differ is refused on delivery and by
    * the open's check ([[xyz.kd5ujc.scarab.ledger.BlockTransport]], `blockMatchesHeader`), so that
    * the reference's `biHasLeiosCert`, taken from the body, is read without decoding it.
    */
  def fieldsOf(byronEpochSlots: BigInt, build: ReferenceBuild)(
      raw: Bytes
  ): Option[ReceivedBlocks.Fields] =
    Block
      .decodeHeader(raw, byronEpochSlots, build)
      .toOption
      .flatMap { header =>
        val predecessor = header.predecessor
          .fold(ReceivedBlocks.Predecessor.Genesis)(ReceivedBlocks.Predecessor.Block(_))
        header match
          case h: Header.Shelley if h.era == Era.Dijkstra =>
            build match
              case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
                Some(ReceivedBlocks.Fields.withoutLeios(predecessor))
              case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
                LeiosHeader
                  .decode(h.raw)
                  .toOption
                  .map(l =>
                    ReceivedBlocks.Fields(
                      predecessor,
                      if l.leios.blockBodyContainsLeiosCert then LeiosCert.Carried
                      else LeiosCert.Absent,
                      AnnouncingHeader.of(l).map(_.fields)
                    )
                  )
          case _: Header.Shelley | _: Header.Byron =>
            Some(ReceivedBlocks.Fields.withoutLeios(predecessor))
      }

  /** @param snapshotPolicy
    *   When a snapshot is taken (the immutable tip also gets one on a graceful stop).
    * @param byronEpochSlots
    *   10k of the Byron genesis, to place Byron blocks on the slot axis when blocks are decoded.
    * @param progressEvery
    *   Replay progress is reported every this many blocks.
    * @param identity
    *   The network the database must belong to; none: not recorded or checked (tests).
    * @param adoptLegacyNetworkIdentity
    *   Explicit operator acknowledgement for adopting incomplete or missing identity.
    * @param volatileFileBlocks
    *   Blocks per file of the selected-chain log.
    * @param volatileCollectBlocks
    *   Blocks that become immutable between two forced syncs of the immutable store, each followed
    *   by a collection of the selected-chain log's files wholly below the immutable tip. The sync
    *   is what makes collecting safe, and it is a disk flush on the apply path, so it is rare: the
    *   log keeps up to this many blocks beyond the `k` it needs.
    * @param receivedCacheBytes
    *   Bytes of received bodies kept in memory in front of the received-block log
    *   ([[ReceivedBlocks.DefaultCacheBytes]] says how the default is chosen).
    * @param receivedFileBlocks
    *   Blocks per file of the received-block log ([[ReceivedBlocks.DefaultBlocksPerFile]]).
    * @param receivedCollection
    *   When the received-block log is collected after a copy of blocks to the immutable store
    *   ([[GcSchedule]]; the default is the reference's).
    */
  final case class Config(
      snapshotPolicy: SnapshotPolicy,
      keepSnapshots: Int = SnapshotPolicy.ReferenceKeep,
      chunkSlots: Long = FileImmutableStore.DefaultChunkSlots,
      byronEpochSlots: BigInt,
      progressEvery: Int = 20000,
      identity: Option[NetworkIdentity] = None,
      adoptLegacyNetworkIdentity: Boolean = false,
      volatileFileBlocks: Int = 512,
      volatileCollectBlocks: Int = 4096,
      receivedCacheBytes: Long = ReceivedBlocks.DefaultCacheBytes,
      receivedFileBlocks: Int = ReceivedBlocks.DefaultBlocksPerFile,
      receivedCollection: GcSchedule.Params = GcSchedule.Params.Reference,
      referenceBuild: ReferenceBuild
  )

  /** The node state recovered from disk, ready to anchor a
    * [[xyz.kd5ujc.scarab.consensus.VolatileChain]].
    *
    * @param volatile
    *   The chain the volatile log describes, not yet validated (see [[resume]]).
    * @param adopt
    *   Make `blocks` (a prefix of the logged chain that was validated) the persistence's pending
    *   blocks, and cut the log back to them.
    * @param snapshotsWritten
    *   Completes once no snapshot is being written in the background.
    * @param copied
    *   Completes once every block the published chain aged past `k` is copied to the immutable
    *   store and the ledger's work after its copy is done ([[Persistence]]): the copy runner is
    *   idle.
    * @param backgroundStopped
    *   Completes when the copy runner, a collection of the received log or the Leios store's writer
    *   has failed: that one does not run after it, and the persistence refuses the next block with
    *   the failure. The node stops on it.
    */
  final case class Recovered[F[_], S](
      anchor: Option[BlockRef],
      state: S,
      persistence: ChainPersistence[F, S],
      store: ImmutableStore[F],
      volatile: Vector[(BlockRef, Bytes)],
      adopt: Vector[(BlockRef, Bytes)] => F[Unit],
      received: ReceivedBlocks[F],
      snapshotsWritten: F[Unit],
      copied: F[Unit],
      backgroundStopped: F[BackgroundStopped]
  )

  /** A volatile block rebuilt by [[resume]]. */
  final case class Resumed[S](ref: BlockRef, raw: Bytes, state: S, view: SelectView)

  /** Whether an open as `expected` would write its Dijkstra genesis into the identity `stored`,
    * which records none ([[NetworkIdentityFile.adoptDijkstra]], [[NetworkIdentityFile.migrate]]).
    * An identity of before V6 is not: it has the operator's confirmation, or no admission.
    */
  private def adoptsBinding(stored: StoredNetworkIdentity, expected: NetworkIdentity): Boolean =
    stored match
      case StoredNetworkIdentity.Complete(found, _)   => found.adopts(expected)
      case StoredNetworkIdentity.BeforeDijkstra(_, _) => expected.dijkstraGenesis.isDefined
      case StoredNetworkIdentity.Legacy(_, _)         => false

  /** Read-only identity and format checks, reusable before the backing store is acquired. Database
    * ownership must already be held by callers that open an on-disk database.
    */
  def preflight[F[_]: Async](
      dir: Path,
      identity: Option[NetworkIdentity],
      confirmLegacy: Boolean = false,
      byronEpochSlots: BigInt = BigInt(0),
      chunkSlots: Long = FileImmutableStore.DefaultChunkSlots,
      referenceBuild: ReferenceBuild
  )(using Raise[F, StorageError]): F[NetworkIdentityFile.Admission] =
    val F = Async[F]
    def populated: F[Boolean] =
      AtomicFile.guard[F, Boolean](dir.toString) {
        val root = dir.toNioPath
        if !Files.exists(root) then false
        else Using.resource(Files.walk(root))(_.skip(1).findAny().isPresent)
      }
    // a file beside the identity: what a build has written since it recorded the identity
    def holdsData: F[Boolean] =
      AtomicFile.guard[F, Boolean](dir.toString) {
        val root = dir.toNioPath
        val identityFile = (dir / NetworkIdentityFile.FileName).toNioPath
        Files.exists(root) && Using.resource(Files.walk(root))(
          _.anyMatch(file => Files.isRegularFile(file) && file != identityFile)
        )
      }
    // 12.0 records its Dijkstra genesis before it opens a store, so data beside an identity
    // without one is another build's, which the binding would lock out of its own database
    def refuseAdoption(expected: NetworkIdentity): F[Unit] = referenceBuild match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios => F.unit
      case ReferenceBuild.Release12_0 =>
        F.whenA(!confirmLegacy)(
          (NetworkIdentityFile.read[F](dir).map(_.exists(adoptsBinding(_, expected))), holdsData)
            .mapN(_ && _)
            .flatMap(
              F.whenA(_)(
                StorageError
                  .DijkstraBindingNeedsConfirmation(dir.toString, referenceBuild)
                  .raise[F, Unit]
              )
            )
        )
    def validateFirstPredecessor(expected: NetworkIdentity): F[Unit] =
      FileImmutableStore.firstBlockReadOnly[F](dir / "immutable").flatMap {
        case None => F.unit
        case Some(raw) =>
          Block.decode(raw, byronEpochSlots, referenceBuild) match
            case Left(error) =>
              StorageError.FirstImmutable(FirstImmutableProblem.BlockDecode(error)).raise[F, Unit]
            case Right(block) if block.header.prevHash == expected.byronGenesis => F.unit
            case Right(block) =>
              def show(h: Option[Bytes]) = h.fold("no predecessor (genesis)")(_.hex)
              StorageError
                .ForeignChain(show(block.header.prevHash), show(expected.byronGenesis))
                .raise[F, Unit]
      }
    for
      hasData <- populated
      admission <- identity.fold(F.pure(NetworkIdentityFile.Admission.Unchanged))(
        NetworkIdentityFile.preflight[F](dir, _, hasData, confirmLegacy)
      )
      _ <- admission match
        case NetworkIdentityFile.Admission.AdoptMissing =>
          identity.traverse_(validateFirstPredecessor)
        case _ => F.unit
      // a database written under another build is refused here, before any store is opened and
      // before the format check reads any file past its header (#1969)
      _ <- SnapshotBuild.admit[F](dir / "snapshots", referenceBuild)
      _ <- identity.traverse_(refuseAdoption)
      _ <- SnapshotMigration.preflight[F](dir / "snapshots")
      _ <- F.whenA(admission != NetworkIdentityFile.Admission.Unchanged)(
        FileImmutableStore.preflightReadOnly[F](dir / "immutable", chunkSlots)
      )
    yield admission

  /** @param prepare
    *   Called with each batch of stored blocks just before they are applied (verification that does
    *   not depend on the state can run ahead, in parallel).
    * @param compute
    *   The CPU pool the replay runs on (D8); without one, on the calling fiber's pool.
    * @param snapshotMigration
    *   Brings the snapshot files of an older format to the current one, before they are opened
    *   (once the identity of the database is checked): [[SnapshotMigration.toCurrent]].
    * @param leios
    *   The endorser-block store of the run, which the Leios build's node opens ([[LeiosStore]]):
    *   the endorser blocks that each copy to the immutable store certifies are promoted in it, and
    *   it is collected after each collection of the received log ([[LeiosBackground]]). None:
    *   neither.
    * @param beforeCopyStep
    *   Run by the copy runner before each step of a round ([[CopyStep]]), for the suites that stand
    *   in for a kill at that point. None: nothing.
    * @param receivedCheck
    *   The start-up check of each record of the received log as it is opened: its file is cut at
    *   the first one refused ([[ReceivedBlocks.Check]]).
    */
  def open[F[_]: Async, S](
      dir: Path,
      config: Config,
      rules: BlockRules[F, S],
      initial: S,
      events: StorageEvents[F],
      backing: StateBacking[F, S],
      prepare: Vector[Bytes] => F[Unit],
      compute: Option[Compute[F]] = None,
      snapshotMigration: Option[SnapshotMigration[F]] = None,
      reopen: Option[Reopen[F, S]] = None,
      leios: Option[LeiosStore[F]] = None,
      beforeCopyStep: Option[CopyStep => F[Unit]] = None
  )(receivedCheck: ReceivedBlocks.Check)(using
      SnapshotFormat[F, S],
      Raise[F, StorageError],
      Raise[F, ChainError],
      Raise[F, xyz.kd5ujc.scarab.ledger.ValidationError]
  ): Resource[F, Recovered[F, S]] =
    val F = Async[F]
    for
      // Complete read-only compatibility checks before identity admission or opening a store.
      admission <- Resource.eval(
        preflight(
          dir,
          config.identity,
          config.adoptLegacyNetworkIdentity,
          config.byronEpochSlots,
          config.chunkSlots,
          config.referenceBuild
        )
      )
      _ <- Resource.eval(config.identity.traverse_(NetworkIdentityFile.admit[F](dir, _, admission)))
      migratedIdentity <- Resource.eval(NetworkIdentityFile.migrate[F](dir, config.identity))
      _ <- Resource.eval(
        migratedIdentity.traverse_(m => events.emit(StorageEvent.FormatMigrated(m)))
      )
      adoptedDijkstra <- Resource.eval(
        config.identity.flatTraverse(NetworkIdentityFile.adoptDijkstra[F](dir, _))
      )
      _ <- Resource.eval(
        adoptedDijkstra.traverse_(identity =>
          events.emit(
            StorageEvent.NetworkRecorded(identity, adopted = false, dijkstraAdopted = true)
          )
        )
      )
      // the mark says how far the immutable store's open checks its blocks against the Leios store
      // ([[LeiosStore.ChainMark]]); with no Leios store, the newest chunk's checksums alone
      mark <- Resource.eval(leios.traverse(chainMarkOf(_)))
      opened <- FileImmutableStore.open[F](
        dir / "immutable",
        config.chunkSlots,
        (leios, mark).tupled.fold(ImmutableStore.Validation.Newest[F]()) { (eb, m) =>
          val complete = certifiesPromotedEb(eb, config.byronEpochSlots, config.referenceBuild)
          m match
            case LeiosStore.ChainMark.Checked => ImmutableStore.Validation.NewestComplete(complete)
            case LeiosStore.ChainMark.Unchecked => ImmutableStore.Validation.Every(complete)
        }
      )
      (store, report) = opened
      _ <- Resource.eval(
        report.migrated.traverse_(m => events.emit(StorageEvent.FormatMigrated(m)))
      )
      _ <- Resource.eval(events.emit(StorageEvent.ImmutableOpened(report)))
      _ <- Resource.eval(
        report.incomplete.traverse_(c => events.emit(StorageEvent.ImmutableIncomplete(c)))
      )
      _ <- Resource.eval(
        config.identity.traverse_(identity =>
          F.whenA(admission != NetworkIdentityFile.Admission.Unchanged)(
            events.emit(
              StorageEvent.NetworkRecorded(
                identity,
                dijkstraAdopted = false,
                adopted = admission match
                  case NetworkIdentityFile.Admission.AdoptLegacy(_, _) |
                      NetworkIdentityFile.Admission.AdoptMissing =>
                    true
                  case _ => false
              )
            )
          )
        )
      )
      // before anything reads the Leios store, whose reads go by the slot this sets
      _ <- Resource.eval(leios.traverse_(truncatedToTip(store, _)))
      // once the check of every block and any cut it made are on disk, the cut of the Leios store
      // with them, as the mark's own write forces every write before it
      _ <- Resource.eval(
        (leios, mark).tupled.traverse_ {
          case (eb, LeiosStore.ChainMark.Unchecked) => markedChecked(eb)
          case (_, LeiosStore.ChainMark.Checked)    => F.unit
        }
      )
      volatileOpened <- VolatileStore.open[F](dir / "volatile", config.volatileFileBlocks)
      (volatile, logged) = volatileOpened
      _ <- Resource.eval(events.emit(StorageEvent.VolatileOpened(logged.report)))
      // each cut of the received log is reported just before it is made, as the reference traces it
      receivedOpened <- ReceivedBlocks.recovering[F](
        dir / "received",
        config.receivedFileBlocks,
        config.receivedCacheBytes
      )(
        ChainStorage.fieldsOf(config.byronEpochSlots, config.referenceBuild),
        receivedCheck,
        {
          case VolatileStore.Trace.Truncated(cut) =>
            events.emit(StorageEvent.ReceivedTruncated(cut))
          case VolatileStore.Trace.InvalidFileNames(names) =>
            events.emit(StorageEvent.ReceivedInvalidFileNames(names))
          case VolatileStore.Trace.BlockAlreadyHere(hash) =>
            events.emit(StorageEvent.ReceivedBlockAlreadyHere(hash))
          case VolatileStore.Trace.ReadmittedForgottenBlock(hash) =>
            events.emit(StorageEvent.ReceivedReadmittedForgottenBlock(hash))
        }
      )
      (received, recovery) = receivedOpened
      _ <- Resource.eval(events.emit(StorageEvent.ReceivedOpened(recovery.report)))
      _ <- Resource.eval(
        config.referenceBuild match
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            tipReceived(store, received, receivedCheck)
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => F.unit
      )
      migratedSnapshots <- Resource.eval(
        snapshotMigration.fold(F.pure(SnapshotMigration.Report.empty))(_.run(dir / "snapshots"))
      )
      _ <- Resource.eval(
        migratedSnapshots.migrated.traverse_(m => events.emit(StorageEvent.FormatMigrated(m))) *>
          migratedSnapshots.refused.traverse_(r =>
            events.emit(StorageEvent.SnapshotRefused(r.name, None, r.refusal))
          ) *> migratedSnapshots.skipped.traverse_(skippedEvents(events, _))
      )
      snapshots <- Resource.eval(
        FileLedgerSnapshots.open[F, S](dir / "snapshots", config.keepSnapshots)
      )
      supervisor <- Supervisor[F](await = false)
      // a snapshot is used once its anchor is stored and its checkpoint is admitted and restored
      // into the store: a checkpoint whose keys do not decode or whose backend does not match is
      // refused there, inside the fallback
      restored <- Resource.eval(
        snapshots.restore(snapshot =>
          snapshot.anchor
            .fold(F.pure(true))(a => store.get(a.point).map(_.isDefined))
            .flatMap {
              case false =>
                F.pure(Left(StorageError.Missing("snapshot anchor in the immutable store")))
              case true =>
                backing.admit(snapshot.anchor, snapshot.checkpoint).flatMap {
                  case Left(error) => F.pure(Left(error))
                  case Right(())   => restoredInto(backing, snapshot.anchor)
                }
            }
        )
      )
      _ <- Resource.eval(restored.skipped.traverse_(skippedEvents(events, _)))
      _ <- Resource.eval(restored.snapshot.fold(backing.reset)(_ => F.unit))
      // the checkpoints that no snapshot lists go, by the trim path of a write: those of the
      // snapshots just deleted, and any a cancelled or failed earlier start left behind
      _ <- Resource.eval(
        snapshots.list
          .flatMap(names => backing.trim(names.map(_.stripSuffix(".bin")).toSet))
          .flatMap(
            _.traverse_((name, error) =>
              events.emit(StorageEvent.CheckpointNotDeleted(name, error))
            )
          )
      )
      start <- Resource.eval(
        restored.snapshot.fold(F.pure((Option.empty[BlockRef], initial)))((_, s) =>
          reopen.fold(F.pure(s.state))(_(store, s.anchor, s.state)).map(s.anchor -> _)
        )
      )
      _ <- Resource.eval(
        restored.snapshot.traverse_((name, s) =>
          events.emit(StorageEvent.SnapshotRestored(name, s.anchor)) *>
            F.whenA(s.checkpoint == CheckpointBinding.Legacy)(
              events.emit(StorageEvent.SnapshotUnbound(name, s.anchor))
            )
        )
      )
      pending <- Resource.eval(Ref.of[F, Vector[(BlockRef, Bytes)]](Vector.empty))
      lastSlot <- Resource.eval(Ref.of[F, BigInt](start._1.fold(BigInt(0))(_.slot)))
      previousSlot <- Resource.eval(Ref.of[F, BigInt](start._1.fold(BigInt(0))(_.slot)))
      lastTaken <- Resource.eval(Ref.of[F, Option[FiniteDuration]](None))
      busy <- Resource.eval(SignallingRef[F, Boolean](false))
      latest <- Resource.eval(Ref.of[F, Option[(BlockRef, S)]](None))
      written <- Resource.eval(Ref.of[F, Option[BlockRef]](start._1))
      sinceCollect <- Resource.eval(Ref.of[F, Int](0))
      snapshotLock <- Resource.eval(Mutex[F])
      advancedAt <- Resource.eval(Ref.of[F, BigInt](BigInt(-1)))
      collections <- Resource.eval(GcSchedule[F](config.receivedCollection))
      stopped <- Resource.eval(Deferred[F, BackgroundStopped])
      copier <- Resource.eval(SignallingRef[F, Copier[S]](Copier.idle[S]))
      staged <- Resource.eval(Ref.of[F, Vector[Aged[S]]](Vector.empty))
      persistence = new Persistence[F, S](
        store,
        snapshots,
        volatile,
        supervisor,
        events,
        config,
        pending,
        lastSlot,
        previousSlot,
        lastTaken,
        busy,
        latest,
        written,
        sinceCollect,
        snapshotLock,
        backing,
        advancedAt,
        collections,
        stopped,
        leios,
        staged,
        copier,
        beforeCopyStep.getOrElse((_: CopyStep) => F.unit)
      )
      // Released before the stores: a graceful stop leaves a snapshot at the immutable tip.
      _ <- Resource.onFinalize(persistence.shutdownSnapshot)
      // the received log's collections, run on their schedule until one fails: the failure is
      // raised by the next block the persistence stores, in the follower's own fiber. Whatever ends
      // the runner, a collection's failure or an exception anywhere in it, ends it with a value
      _ <- collections
        .run(
          collected(store, received, leios, events),
          BackgroundStopped.Defect(_)
        )
        .flatMap(stopped.complete(_).void)
        .background
      // the copy runner, in a fiber of its own as the reference's (`launchBgTasks`,
      // `Storage/ChainDB/Impl/Background.hs` 106-139, ouroboros-consensus 82ecba329; 107-140 at
      // 808e40054): it copies the blocks the published chain aged past `k` and does the work that
      // follows each copy ([[Persistence.copies]]). As the collections, its failure is raised by
      // the next block the persistence stores, and whatever ends it ends it with a value. It is
      // released before the shutdown snapshot is written, which then sees what it copied last
      _ <- persistence.copies.flatMap(stopped.complete(_).void).background
      // the failure of a write to the Leios store that stopped its writer, whoever submitted it and
      // whether or not anyone waits for it (`leiosdb-writer`, a linked thread, ouroboros-consensus
      // ee9649b0 `Storage/LeiosDB/Impl/SQLite.hs:326-342`)
      _ <- leios.traverse_(
        _.writerFailure
          .flatMap(e => stopped.complete(BackgroundStopped.Failed(StorageError.LeiosStore(e))).void)
          .background
          .void
      )
      end <- Resource.eval(store.tip)
      _ <- Resource.eval(events.emit(StorageEvent.ReplayStarted(start._1, end)))
      began <- Resource.eval(Clock[F].monotonic)
      replayed <- Resource.eval(
        compute.fold(identity[F[(Option[BlockRef], S)]])(c => c.within[(Option[BlockRef], S)])(
          replay(store, rules, persistence, config, events, prepare, start._1, start._2, began)
        )
      )
    yield Recovered(
      replayed._1,
      replayed._2,
      persistence,
      store,
      logged.chain,
      persistence.adopt,
      received,
      persistence.snapshotsWritten,
      persistence.copied,
      stopped.get
    )

  /** Add the block at the immutable tip to the received log if the log does not hold it, as it does
    * not after an import or the loss of its files, so that the log holds the predecessor of every
    * block chain selection could select (the invariant on `cdbVolatileDB`,
    * `Storage/ChainDB/Impl/Types.hs:304-311`, which the open establishes, `Storage/ChainDB/Impl.hs:
    * 199-205`, ouroboros-consensus d6856cd1). Without it [[LeiosCertGate]] hides a block certifying
    * what the tip announced for good: the gate reads the announcement from the log, and a block not
    * newer than the immutable tip is not received again. Only the Leios build's reference keeps the
    * invariant; that of a release build (82ecba329, 808e40054) does not, and neither does the open
    * under one. A block the log's start-up check refuses is not added, since the next open would
    * cut the log at it: the refusal is raised, as the store's own block is at fault.
    */
  private def tipReceived[F[_]: Async](
      store: ImmutableStore[F],
      received: ReceivedBlocks[F],
      check: ReceivedBlocks.Check
  )(using Raise[F, StorageError]): F[Unit] =
    (store.tip, received.holds).flatMapN((tip, held) =>
      tip
        .filterNot(t => held(t.hash))
        .traverse_(t =>
          for
            stored <- store.get(t.point)
            raw <- stored.fold(StorageError.Missing("the immutable tip's block").raise[F, Bytes])(
              _.pure[F]
            )
            _ <- check(t, raw).fold(
              {
                case VolatileStore.Refusal.Undecodable(error) => error.raise[F, Unit]
                case VolatileStore.Refusal.Corrupt(_, error)  => error.raise[F, Unit]
              },
              _ => received.put(t, raw)
            )
          yield ()
        )
    )

  /** The mark of `eb` ([[LeiosStore.chainMark]]), its error raised as the chain database's. */
  private def chainMarkOf[F[_]](eb: LeiosStore[F])(using
      Raise[F, StorageError]
  ): F[LeiosStore.ChainMark] =
    given Raise[F, LeiosStoreError] = LeiosBackground.lifted[F]
    eb.chainMark

  /** Record in `eb` that every block of the immutable chain was checked against it. */
  private def markedChecked[F[_]](eb: LeiosStore[F])(using
      Raise[F, StorageError]
  ): F[Unit] =
    given Raise[F, LeiosStoreError] = LeiosBackground.lifted[F]
    eb.markChain(LeiosStore.ChainMark.Checked)

  /** Whether `block` certifies an endorser block that the immutable partition of `eb` holds, given
    * its predecessor `parent` (`certifiesPromotedEb`, ouroboros-consensus d6856cd1
    * `Storage/ChainDB/Impl/Leios.hs:234-246`, the ImmutableDB's external check at the chain
    * database's open, `Storage/ChainDB/Impl.hs:178-184`). A block with no certificate passes; one
    * whose predecessor announces nothing fails, as it cannot be valid. The endorser block is the
    * one the predecessor announced, at the predecessor's slot ([[LeiosBackground.certifiedEb]]).
    * Both are read from the header (`leiosHeaderInfo`, `Leios.hs:73-87`), whose flag says whether
    * the body carries a certificate. A block or a predecessor that does not decode fails, so that
    * the store is cut before it, as the reference's parser ends the valid prefix of a chunk at a
    * block that does not decode (`Storage/ImmutableDB/Impl/Parser.hs:50-52`).
    */
  private[scarab] def certifiesPromotedEb[F[_]: Async](
      eb: LeiosStore[F],
      byronEpochSlots: BigInt,
      referenceBuild: ReferenceBuild
  )(using Raise[F, StorageError]): ImmutableStore.Completeness[F] =
    val F = Async[F]
    given Raise[F, LeiosStoreError] = LeiosBackground.lifted[F]
    def decoded(raw: Bytes): Option[Block] =
      Block.decode(raw, byronEpochSlots, referenceBuild).toOption
    def certified(b: Block): Boolean = b match
      case d: Block.Dijkstra                 => d.block.header.leios.blockBodyContainsLeiosCert
      case _: Block.Shelley | _: Block.Byron => false
    def announced(b: Block): Option[EbPoint] = b match
      case d: Block.Dijkstra =>
        d.block.header.leios.announcement
          .flatMap(a => Word64.from(b.header.slot).toOption.map(EbPoint(_, a.hash)))
      case _: Block.Shelley | _: Block.Byron => None
    (parent, block) =>
      decoded(block).fold(F.pure(false))(b =>
        if !certified(b) then F.pure(true)
        else decoded(parent).flatMap(announced).fold(F.pure(false))(eb.isImmutable)
      )

  /** The immutable endorser blocks of `eb` cut at the slot of the immutable tip, 0 without one
    * (`leiosDbTruncateImmutable`, `Storage/ChainDB/Impl.hs:190-192` at ouroboros-consensus
    * d6856cd1), so that they do not run ahead of the chain. A tip outside a `Word64` is no block's.
    */
  private def truncatedToTip[F[_]: Async](
      store: ImmutableStore[F],
      eb: LeiosStore[F]
  )(using Raise[F, StorageError]): F[Unit] =
    given Raise[F, LeiosStoreError] = LeiosBackground.lifted[F]
    store.tip.flatMap(tip =>
      Word64.from(tip.fold(BigInt(0))(_.slot)).toOption.traverse_(eb.truncateImmutable(_))
    )

  /** The chain promoted in `eb` to `last`, its newest immutable block, with the endorser blocks
    * `points` that the promoted blocks certify. A slot outside a `Word64` is no block's.
    */
  private def promotedTo[F[_]: Async](
      eb: LeiosStore[F],
      last: LeiosBackground.Info,
      points: Vector[EbPoint]
  )(using Raise[F, StorageError]): F[Unit] =
    given Raise[F, LeiosStoreError] = LeiosBackground.lifted[F]
    promoting(eb, last, points)

  /** [[promotedTo]], the store's error raised as it is. */
  private def promoting[F[_]: Async](
      eb: LeiosStore[F],
      last: LeiosBackground.Info,
      points: Vector[EbPoint]
  )(using Raise[F, LeiosStoreError]): F[Unit] =
    Word64.from(last.slot).toOption.traverse_(eb.promoteToImmutable(_, points))

  /** Rebuild the volatile chain from the log: apply the logged blocks after the immutable tip, in
    * order, on top of the recovered state. Blocks that do not connect or that the rules refuse end
    * the chain there (the rest is fetched again, and the log is cut back); a failure of the node's
    * own on a block (a crypto provider or an evaluator that cannot judge it, the storage, a closure
    * the endorser-block store cannot give, or any other failure of the chain model) raises instead,
    * before the chain is adopted, and the log is left as it is; a log with more than `k` blocks
    * after the immutable tip (the immutable store lost an unforced tail) resumes the first `k`. The
    * result is the volatile chain the node continues from.
    *
    * A ranking block whose certificate references an endorser block not in `acquired`, the set the
    * chain database is seeded with at its open, ends the chain there too, before its rules run: the
    * reference's initial chain selection hides it ([[LeiosCertGate]], `ignoreUnacquiredCertRBSuc`,
    * `Storage/ChainDB/Impl/ChainSel.hs:187-198` after the seed of `ChainDB/Impl.hs:236-259`, at
    * ouroboros-consensus 2416493b), and it stays in the received log, parked until the closure
    * completes. The gate reads each block's predecessor as the forest holds it: the replayed block
    * before it, or the anchor as the received log holds it. `leiosOf` reads a block's Leios fields
    * ([[LeiosBlockInfo.of]]; tests give blocks of an era without Leios the fields of one).
    */
  def resume[F[_]: Async, S](
      recovered: Recovered[F, S],
      k: Int,
      origin: Option[Bytes],
      rules: BlockRules[F, S],
      byronEpochSlots: BigInt,
      events: StorageEvents[F],
      prepare: Vector[Bytes] => F[Unit],
      acquired: AcquiredLeiosEbs,
      compute: Option[Compute[F]] = None,
      leiosOf: Block => LeiosBlockInfo = LeiosBlockInfo.of,
      referenceBuild: ReferenceBuild
  )(using handle: Handle[F, NodeError]): F[Vector[Resumed[S]]] =
    val F = Async[F]
    val anchor = recovered.anchor
    // the anchor as the forest holds it: its predecessor and Leios fields, if the received log has
    // its body
    val anchorBlock: F[Map[Bytes, LeiosForestBlock]] =
      anchor
        .flatTraverse(a => recovered.received.get(a.hash).map(_.map(_._2)))
        .map(
          _.flatMap(raw => Block.decode(raw, byronEpochSlots, referenceBuild).toOption).fold(
            Map.empty[Bytes, LeiosForestBlock]
          )(block =>
            Map(
              block.header.hash ->
                LeiosForestBlock(block.header.slot, block.header.prevHash, leiosOf(block))
            )
          )
        )
    val after = anchor.fold(recovered.volatile) { a =>
      val i = recovered.volatile.indexWhere(_._1.hash == a.hash)
      if i >= 0 then recovered.volatile.drop(i + 1)
      else recovered.volatile.dropWhile(_._1.slot <= a.slot)
    }
    val candidates = after.take(k)
    val start = VolatileChain[S](k, Anchor(anchor, recovered.state), Vector.empty, origin)
    def go(
        chain: VolatileChain[S],
        forest: Map[Bytes, LeiosForestBlock],
        todo: List[(BlockRef, Bytes)],
        done: Vector[Resumed[S]]
    ): F[Vector[Resumed[S]]] = todo match
      case Nil => F.pure(done)
      case (ref, raw) :: rest =>
        Block.decode(raw, byronEpochSlots, referenceBuild) match
          case Left(_) => F.pure(done)
          case Right(block) =>
            val header = block.header
            // The selected journal is a recovery hint. Its complete identity must agree with the
            // original header before its metadata can become the resumed public chain.
            val actual = BlockRef(header.slot, header.hash, header.blockNo, header.isBoundary)
            val grownForest =
              forest.updated(
                header.hash,
                LeiosForestBlock(header.slot, header.prevHash, leiosOf(block))
              )
            if actual != ref then F.pure(done)
            // a ranking block certifying an endorser block not acquired is parked, not replayed
            else if LeiosCertGate.unacquired(acquired, grownForest.get)(header.hash) then
              F.pure(done)
            else
              handle.attempt(rules(chain.state, header, raw)).flatMap {
                // Only a refusal by the rules ends the chain here. The stored tail was selected on
                // a verdict of an earlier run, so a failure of the node's own is no refusal: a
                // crypto provider that fails (Fatal.Unverifiable, as the exception ends the
                // reference's linked thread), an evaluator that cannot judge a script, a storage
                // error, a closure the store cannot give, a ledger state out of range, a governance
                // record that does not read into the era's or any other failure of the chain
                // model stops the start, and nothing is rolled back.
                case Left(e: ValidationError) =>
                  e.unverifiable match
                    case Some(defect) => handle.raise[NodeError, Vector[Resumed[S]]](defect)
                    case None =>
                      e.failure match
                        case BlockFailure.Tx(unavailable: LedgerFailure.Unavailable) =>
                          handle.raise[NodeError, Vector[Resumed[S]]](
                            EvaluationUnavailable(e.point, unavailable)
                          )
                        case _ => F.pure(done)
                case Left(own) => handle.raise[NodeError, Vector[Resumed[S]]](own)
                case Right(next) =>
                  chain.extend(header, next) match
                    case Left(_) => F.pure(done)
                    case Right((grown, _)) =>
                      F.cede *> go(
                        grown,
                        grownForest,
                        rest,
                        done :+ Resumed(ref, raw, next, SelectView.of(header))
                      )
              }
    for
      began <- Clock[F].monotonic
      _ <- prepare(candidates.map(_._2))
      forest <- anchorBlock
      resumed <- compute.fold(go(start, forest, candidates.toList, Vector.empty))(
        _.within(go(start, forest, candidates.toList, Vector.empty))
      )
      _ <- recovered.adopt(resumed.map(r => r.ref -> r.raw))
      dropped = after.size - resumed.size
      _ <- F.whenA(dropped > 0)(
        recovered.persistence.rolledBack(resumed.lastOption.fold(start.anchor.point)(_.ref.point))
      )
      done <- Clock[F].monotonic
      _ <- events.emit(StorageEvent.VolatileResumed(resumed.size, dropped, (done - began).toMillis))
    yield resumed

  /** Why the background runners stopped: the copy runner, a collection of the received log or the
    * Leios store's writer failed with a storage error, a block the copy runner copied could not be
    * read for the endorser-block promotion (`Undecodable`, a block an earlier verdict admitted), or
    * a runner, waiting for work or doing it, ended with an exception that is not ours. The first to
    * stop is the cause.
    */
  enum BackgroundStopped:
    case Failed(error: StorageError)
    case Undecodable(error: ChainError)
    case Defect(cause: Throwable)

  /** A step of the copy runner's round ([[Persistence]]), in the round's order: the promotion of
    * the endorser blocks the blocks to copy certify, the append of a block, the collection
    * scheduled, the ledger's work for one aged extension, the collection of the selected-chain log.
    */
  enum CopyStep:
    case Promote
    case Append(ref: BlockRef)
    case Schedule(slot: BigInt)
    case Advance(ref: BlockRef)
    case Collect

  /** The blocks one extension of the selected chain aged past `k`, oldest first, and the chain's
    * new immutable boundary with its state: what the copy runner copies and then advances the
    * ledger's stores to ([[Persistence]]).
    */
  private[storage] final case class Aged[S](
      blocks: cats.data.NonEmptyVector[BlockRef],
      anchor: Anchor[S]
  )

  /** The copy runner's work: the aged extensions of the published chain it has not taken yet
    * (`queued`), and whether it is copying the ones it took (`copying`).
    */
  private[storage] final case class Copier[S](queued: Vector[Aged[S]], copying: Boolean):
    def idle: Boolean = queued.isEmpty && !copying

  private[storage] object Copier:
    def idle[S]: Copier[S] = Copier(Vector.empty, copying = false)

  /** One scheduled collection of the received log, in an error scope of its own: the immutable
    * store is forced to disk first, so that every block below `slot` it holds is durable, then the
    * files wholly below `slot` are deleted, then the Leios store, if the run has one, is collected
    * at the same slot, as the reference collects its LeiosDB after its VolatileDB
    * (`leiosDbGarbageCollect`, `garbageCollectBlocks`, `Storage/ChainDB/Impl/Background.hs` 547-559
    * at ouroboros-consensus 2416493b). A slot outside a `Word64` is no block's, and collects
    * nothing of the Leios store. The force is an approved Deviation (the decisions register,
    * docs/decisions.md, "Genesis, storage and keys", 2026-11-20, #1247): the reference collects its
    * VolatileDB without forcing its ImmutableDB, after a delay meant to let the writes reach the
    * disk (`cdbsGcDelay`, `Storage/ChainDB/Impl/Args.hs` 80-82; `garbageCollectBlocks`,
    * `Storage/ChainDB/Impl/Background.hs` 431-448, ouroboros-consensus 82ecba329; 441-458 at
    * 808e40054).
    */
  private def collected[F[_]: Async](
      store: ImmutableStore[F],
      received: ReceivedBlocks[F],
      leios: Option[LeiosStore[F]],
      events: StorageEvents[F]
  )(slot: BigInt): F[Either[BackgroundStopped, Unit]] =
    Async[F].defer(
      Handle
        .allow[StorageError](
          (store.sync *> received.collect(slot) *>
            leios.traverse_(eb => eb.garbageCollect(using LeiosBackground.lifted[F])) *> events
              .emit(StorageEvent.PerformedGC(slot)))
            .map(_.asRight[BackgroundStopped])
        )
        .rescue(e => Async[F].pure(BackgroundStopped.Failed(e).asLeft[Unit]))
    )

  /** Re-apply the stored blocks after `from`, with no network. */
  private def replay[F[_]: Async, S](
      store: ImmutableStore[F],
      rules: BlockRules[F, S],
      persistence: Persistence[F, S],
      config: Config,
      events: StorageEvents[F],
      prepare: Vector[Bytes] => F[Unit],
      from: Option[BlockRef],
      state: S,
      began: FiniteDuration
  )(using
      chainRaise: Raise[F, ChainError],
      storageRaise: Raise[F, StorageError],
      validationRaise: Raise[F, xyz.kd5ujc.scarab.ledger.ValidationError]
  ): F[(Option[BlockRef], S)] =
    val F = Async[F]
    final case class Acc(anchor: Option[BlockRef], state: S, count: Long)
    def elapsed: F[Long] = Clock[F].monotonic.map(now => (now - began).toMillis)
    store
      .stream(from.fold[ChainSync.Point](ChainSync.Point.Origin)(_.point))
      // Warm the next batch (signature checks in parallel) while the current one is applied.
      .chunkN(ReplayBatch)
      .evalMap(chunk => prepare(chunk.toVector.map(_.raw)).as(chunk))
      .prefetchN(2)
      .flatMap(fs2.Stream.chunk)
      .evalScan(Acc(from, state, 0L)) { (acc, stored) =>
        for
          block <- Block.decode(stored.raw, config.byronEpochSlots, config.referenceBuild) match
            case Right(b) => F.pure(b)
            case Left(e)  => e.raise[F, Block]
          next <- rules(acc.state, block.header, stored.raw)
          _ <- persistence.advanced(stored.ref, next)
          // Replay is one long loop: let the other fibers (timers, the query server) run.
          _ <- F.cede
          count = acc.count + 1
          _ <- F.whenA(count % config.progressEvery == 0)(
            elapsed.flatMap(ms => events.emit(StorageEvent.ReplayProgress(stored.ref, count, ms)))
          )
        yield Acc(Some(stored.ref), next, count)
      }
      .compile
      .last
      .flatMap { last =>
        val acc = last.getOrElse(Acc(from, state, 0L))
        elapsed
          .flatMap(ms => events.emit(StorageEvent.ReplayFinished(acc.anchor, acc.count, ms)))
          .as((acc.anchor, acc.state))
      }

  /** The chain database's writes: the worker's, which log each block of the selected chain and hand
    * the blocks it ages past `k` over, and the copy runner's, which copies them to the immutable
    * store and does the work that follows each copy, in a fiber of its own.
    *
    * The reference's structure (ouroboros-consensus 82ecba329,
    * `Storage/ChainDB/Impl/Background.hs`; the same at 808e40054, one line later from 99): chain
    * selection writes a block to the VolatileDB and the selected chain to `cdbChain`, and returns;
    * `copyToImmutableDBRunner` (257-296) waits until `cdbChain` holds more than its volatile
    * suffix, copies the whole prefix then eligible to the ImmutableDB one block at a time, removing
    * each from `cdbChain` after its append (`copyToImmutableDB`, 160-209), then triggers the
    * LedgerDB's work (snapshot and collection, `triggerLedgerDbTasks`, 283 and 302-340) and
    * schedules one collection of the VolatileDB for the slot of the new ImmutableDB tip
    * (`scheduleGC`, 284 and 557-576). Here the worker's [[extended]] logs the block (the
    * VolatileDB's write) and stages what it ages; [[published]], once the follower has published
    * the chain, makes the staged blocks the copy runner's ([[copies]]), which promotes the endorser
    * blocks they certify, copies them, schedules one collection of the received log, and then
    * advances the backing store and takes a snapshot for each aged extension in order
    * ([[advanced]]), before it collects the selected-chain log. The selected chain's blocks that
    * are aged but not yet copied stay in `pending`, in front of the ones still volatile, and the
    * served chain keeps them until the immutable store holds them, as the reference's followers
    * read `cdbChain`.
    *
    * @param previousSlot
    *   The slot of the immutable tip before the block being advanced to.
    * @param lastTaken
    *   When (monotonic) the previous snapshot was requested; none yet since the start.
    * @param latest
    *   The immutable tip and the state after it, as the backing store stands.
    * @param written
    *   The anchor of the newest snapshot on disk.
    * @param sinceCollect
    *   Blocks that became immutable since the volatile log was last collected.
    * @param advancedAt
    *   Block number of the immutable tip the backing store was last brought to.
    * @param collections
    *   The received log's collections, one scheduled after each copy to the immutable store.
    * @param stopped
    *   Completed when the copy runner, the received log's collections or the Leios store's writer
    *   stopped on a failure.
    * @param leios
    *   The run's endorser-block store, in which each copy first promotes what it certifies.
    * @param staged
    *   The extensions since the chain was last published that aged blocks past `k`, oldest first.
    * @param copier
    *   The published aged extensions the copy runner has to copy, and whether it is copying.
    * @param beforeStep
    *   Run before each step of the copy runner's round (the suites' stand-in for a kill there).
    */
  private final class Persistence[F[_]: Async, S](
      store: ImmutableStore[F],
      snapshots: LedgerSnapshots[F, S],
      volatile: VolatileStore[F],
      supervisor: Supervisor[F],
      events: StorageEvents[F],
      config: Config,
      pending: Ref[F, Vector[(BlockRef, Bytes)]],
      lastSlot: Ref[F, BigInt],
      previousSlot: Ref[F, BigInt],
      lastTaken: Ref[F, Option[FiniteDuration]],
      busy: SignallingRef[F, Boolean],
      latest: Ref[F, Option[(BlockRef, S)]],
      written: Ref[F, Option[BlockRef]],
      sinceCollect: Ref[F, Int],
      snapshotLock: Mutex[F],
      backing: StateBacking[F, S],
      advancedAt: Ref[F, BigInt],
      collections: GcSchedule[F],
      stopped: Deferred[F, BackgroundStopped],
      leios: Option[LeiosStore[F]],
      staged: Ref[F, Vector[Aged[S]]],
      copier: SignallingRef[F, Copier[S]],
      beforeStep: CopyStep => F[Unit]
  ) extends ChainPersistence[F, S]:
    private val F = Async[F]

    /** A failed background runner, raised here, in the caller's fiber: the storage stops at the
      * next block, as the failure of the reference's copy runner or collection ends the thread it
      * is linked to (`launch`, `Storage/ChainDB/Impl/Background.hs` 116-121 and 140-142,
      * ouroboros-consensus 82ecba329).
      */
    private def backgroundGoing(using
        cats.mtl.Raise[F, StorageError],
        cats.mtl.Raise[F, ChainError]
    ): F[Unit] =
      stopped.tryGet.flatMap {
        case None                                         => F.unit
        case Some(BackgroundStopped.Failed(error))        => error.raise[F, Unit]
        case Some(BackgroundStopped.Undecodable(problem)) => problem.raise[F, Unit]
        case Some(BackgroundStopped.Defect(cause))        => F.raiseError(cause)
      }

    /** Log the block, keep it pending, and stage the blocks it ages past `k` for the copy runner,
      * which takes them once the chain is [[published]]. Cancellation is masked across this
      * sequence so a graceful stop cannot interrupt a block's storage transition. Storage errors
      * still propagate; this is not a multi-store transaction.
      */
    def extended(
        ref: BlockRef,
        raw: Bytes,
        immutable: Vector[BlockRef],
        anchor: Anchor[S]
    )(using cats.mtl.Raise[F, StorageError], cats.mtl.Raise[F, ChainError]): F[Unit] =
      F.uncancelable { _ =>
        backgroundGoing *> volatile.append(ref, raw) *>
          pending.update(_ :+ (ref -> raw)) *>
          cats.data.NonEmptyVector
            .fromVector(immutable)
            .traverse_(blocks => staged.update(_ :+ Aged(blocks, anchor)))
      }

    /** The staged aged extensions become the copy runner's, in order. */
    def published: F[Unit] =
      staged.getAndSet(Vector.empty).flatMap { aged =>
        F.whenA(aged.nonEmpty)(copier.update(c => c.copy(queued = c.queued ++ aged)))
      }

    /** Completes once the copy runner has nothing to copy and is not copying. */
    def copied: F[Unit] = copier.waitUntil(_.idle)

    /** The copy runner: each round takes every published aged extension queued so far and copies
      * them ([[copyAndTrigger]]), until a round fails; it ends with why, whatever ended it (FIB-2),
      * in an error scope of its own (FIB-1).
      */
    def copies: F[BackgroundStopped] =
      F.defer(
        Handle
          .allow[StorageError](
            Handle
              .allow[ChainError](round.foreverM[BackgroundStopped])
              .rescue(problem => F.pure(BackgroundStopped.Undecodable(problem)))
          )
          .rescue(error => F.pure(BackgroundStopped.Failed(error)))
      ).handleError(BackgroundStopped.Defect(_))

    /** One round of the copy runner: wait until the published chain has aged blocks it has not
      * copied (the reference waits until `cdbChain` is longer than its volatile suffix,
      * `Background.hs` 272-275), take them all, and copy them.
      */
    private def round(using
        cats.mtl.Raise[F, StorageError],
        cats.mtl.Raise[F, ChainError]
    ): F[Unit] =
      copier.waitUntil(_.queued.nonEmpty) *>
        copier
          .modify(c => (Copier(Vector.empty, copying = true), c.queued))
          .flatMap(aged =>
            cats.data.NonEmptyVector
              .fromVector(aged)
              .traverse_(copyAndTrigger)
              .guarantee(copier.update(_.copy(copying = false)))
          )

    /** Copy the blocks of `aged`, oldest first, and then do what follows a copy, in the reference's
      * order (`copyAndTrigger`, `Storage/ChainDB/Impl/Background.hs` 270-284, ouroboros-consensus
      * 82ecba329): the endorser blocks the blocks certify promoted, before any of the blocks is
      * appended (`copyToImmutableDB`, 221-268 at d6856cd1), so that every block the immutable store
      * holds has its certified endorser block promoted and a promotion that fails appends nothing;
      * the copy ([[copiedOne]], one block at a time); one collection of the received log scheduled
      * for the slot of the new immutable tip, timed from now, then the ledger's work for each aged
      * extension in order (the backing store brought to it and a snapshot when one is due,
      * [[advanced]]), as the reference triggers its LedgerDB's snapshot and collection once the
      * copy returns, and last the collection of the selected-chain log. Each step is masked, so a
      * stop lands between steps.
      */
    private def copyAndTrigger(aged: cats.data.NonEmptyVector[Aged[S]])(using
        cats.mtl.Raise[F, StorageError],
        cats.mtl.Raise[F, ChainError]
    ): F[Unit] =
      val blocks = aged.toVector.flatMap(_.blocks.toVector)
      val tip = aged.last.anchor.block
      for
        // the immutable tip before the copy, the predecessor of its first block
        previous <- leios.flatTraverse(_ => store.tip)
        _ <- leios.traverse_(eb =>
          beforeStep(CopyStep.Promote) *> F.uncancelable(_ =>
            oldest(blocks).flatMap(promoted(eb, previous, _))
          )
        )
        _ <- blocks.traverse_(ref => beforeStep(CopyStep.Append(ref)) *> copiedOne(ref))
        _ <- tip.traverse_(t =>
          beforeStep(CopyStep.Schedule(t.slot)) *> F.uncancelable(_ =>
            collections
              .schedule(t.slot)
              .flatMap(entry => events.emit(StorageEvent.ScheduledGC(entry.slot, entry.at)))
          )
        )
        _ <- aged.traverse_(a =>
          a.anchor.block.traverse_(t =>
            beforeStep(CopyStep.Advance(t)) *> F.uncancelable(_ => advanced(t, a.anchor.state))
          )
        )
        _ <- beforeStep(CopyStep.Collect) *> F.uncancelable(_ => collect(blocks.size, tip))
      yield ()

    /** The oldest pending blocks, which are `refs`. The pending blocks begin with the aged ones in
      * the order they aged, so any other is a defect of the storage's order.
      */
    private def oldest(refs: Vector[BlockRef])(using
        cats.mtl.Raise[F, StorageError]
    ): F[Vector[(BlockRef, Bytes)]] =
      pending.get.map(_.take(refs.size)).flatMap { batch =>
        if batch.map(_._1) == refs then F.pure(batch)
        else
          StorageError
            .OutOfOrder(StorageStructureError.VolatileImmutableMismatch)
            .raise[F, Vector[(BlockRef, Bytes)]]
      }

    /** Copy `ref`, the [[oldest]] pending block, to the immutable store, and then drop it from the
      * pending blocks, as the reference appends a block to its ImmutableDB and then removes it from
      * `cdbChain` (`copyToImmutableDB`, `Background.hs` 188-206, ouroboros-consensus 82ecba329).
      */
    private def copiedOne(ref: BlockRef)(using cats.mtl.Raise[F, StorageError]): F[Unit] =
      F.uncancelable(_ =>
        oldest(Vector(ref)).flatMap(
          _.traverse_(store.append(_, _)) *>
            pending.update(p => if p.headOption.exists(_._1 == ref) then p.drop(1) else p)
        )
      )

    /** Promote in `eb` the endorser blocks that the blocks of `batch`, the next to be copied,
      * certify, in one call and before any of them is appended, as the reference's copy does
      * (`copyToImmutableDB` and `certifiedEbs`, `Storage/ChainDB/Impl/Background.hs` 245-291 at
      * ouroboros-consensus d6856cd1). An endorser block the store does not hold whole fails the
      * promotion, and with it the copy. A block's predecessor is another block of the batch or
      * `previous`, the immutable tip, whose fields are read from the immutable store only when a
      * block of the batch carries a certificate ([[LeiosBackground.certifiedEb]]).
      */
    private def promoted(
        eb: LeiosStore[F],
        previous: Option[BlockRef],
        batch: Vector[(BlockRef, Bytes)]
    )(using cats.mtl.Raise[F, StorageError], cats.mtl.Raise[F, ChainError]): F[Unit] =
      def info(raw: Bytes): F[LeiosBackground.Info] =
        LeiosBackground.Info
          .of(config.byronEpochSlots, config.referenceBuild)(raw)
          .fold(_.raise[F, LeiosBackground.Info], F.pure)
      for
        copying <- batch.traverse((_, raw) => info(raw))
        certifying = copying.exists(_.leios.cert == LeiosCert.Carried)
        before <- previous
          .filter(_ => certifying)
          .flatTraverse(tip => store.get(tip.point))
          .flatMap(_.traverse(info))
        held = (before.toVector ++ copying).map(i => i.hash -> i).toMap
        _ <- copying.lastOption.traverse_(last =>
          promotedTo(eb, last, copying.flatMap(i => LeiosBackground.certifiedEb(held.get)(i.hash)))
        )
      yield ()

    /** The selected-chain log keeps blocks that are already immutable until a file is wholly below
      * the immutable tip. Collecting forces the immutable store first: the log is what protects a
      * block the immutable store has not yet made durable.
      */
    private def collect(added: Int, tip: Option[BlockRef])(using
        cats.mtl.Raise[F, StorageError]
    ): F[Unit] =
      sinceCollect.updateAndGet(_ + added).flatMap { n =>
        F.whenA(n >= config.volatileCollectBlocks) {
          tip.traverse_(t => store.sync *> volatile.gc(t.slot)) *> sinceCollect.set(0)
        }
      }

    def rolledBack(
        to: ChainSync.Point
    )(using cats.mtl.Raise[F, StorageError], cats.mtl.Raise[F, ChainError]): F[Unit] =
      F.uncancelable { _ =>
        backgroundGoing *> volatile.rollback(to) *> pending.update { p =>
          val index = p.indexWhere(_._1.point == to)
          if index >= 0 then p.take(index + 1) else Vector.empty
        }
      }

    /** The logged chain after the immutable tip (validated by the caller) becomes pending. */
    def adopt(blocks: Vector[(BlockRef, Bytes)]): F[Unit] = pending.set(blocks)

    /** The immutable tip is now `ref`, with `state` after it: bring the backing store to it and
      * snapshot when the policy says so. The backing checkpoint is taken here, before the snapshot
      * is written in the background, because the store keeps moving with the chain.
      */
    def advanced(ref: BlockRef, state: S)(using cats.mtl.Raise[F, StorageError]): F[Unit] =
      (lastSlot.get, previousSlot.getAndSet(ref.slot), lastTaken.get, Clock[F].monotonic).flatMapN {
        (last, previous, taken, now) =>
          val snapshotDue = config.snapshotPolicy.due(
            SnapshotPolicy.Facts(previous, ref.slot, last, taken.map(now - _))
          )
          F.uncancelable(_ =>
            advanceBacking(ref, state, snapshotDue) *> latest.set(Some(ref -> state))
          ) *>
            afterAdvance(ref, state, snapshotDue)
      }

    /** Bring the backing store to the immutable tip, but not for every block: writing walks the
      * diff of the state, which holds the changes of the last `k` blocks, so the store follows in
      * steps of [[ChainStorage.AdvanceEvery]] blocks (and at every snapshot, whose checkpoint must
      * be at its anchor). The diff keeps what the store lacks, so the states stay complete.
      */
    private def advanceBacking(ref: BlockRef, state: S, force: Boolean)(using
        cats.mtl.Raise[F, StorageError]
    ): F[Unit] =
      advancedAt.get.flatMap { at =>
        F.whenA(force || at.signum < 0 || ref.blockNo - at >= ChainStorage.AdvanceEvery)(
          backing.advance(state) *> advancedAt.set(ref.blockNo)
        )
      }

    private def afterAdvance(ref: BlockRef, state: S, snapshotDue: Boolean)(using
        cats.mtl.Raise[F, StorageError]
    ): F[Unit] =
      F.whenA(snapshotDue) {
        busy.getAndSet(true).flatMap {
          case true => F.unit
          case false =>
            (for
              _ <- lastSlot.set(ref.slot)
              _ <- Clock[F].monotonic.flatMap(now => lastTaken.set(Some(now)))
              // Do not overwrite an existing snapshot at this anchor (e.g. a kept snapshot from
              // another UTxO backend), as the reference skips writing when that snapshot already
              // exists on disk (ouroboros-consensus 82ecba32 `Storage/LedgerDB/V2/InMemory.hs:208-214`).
              exists <- snapshots.list.map(_.contains(FileLedgerSnapshots.nameOf(ref)))
              _ <-
                if exists then busy.set(false)
                else
                  for
                    settled <- backing.settled(state)
                    binding <- backing.checkpoint(ref)
                    _ <- supervisor.supervise(
                      SnapshotFailure
                        .capture {
                          snapshotLock.lock.surround(snapshot(ref, settled, binding))
                        }
                        .guarantee(busy.set(false))
                        .flatMap(reportSnapshot)
                    )
                  yield ()
            yield ()).onError(_ => busy.set(false))
        }
      }

    /** Write under `snapshotLock`, using the capability of this snapshot worker/finalizer. */
    private def snapshot(ref: BlockRef, state: S, binding: CheckpointBinding)(using
        Raise[F, StorageError]
    ): F[Boolean] =
      val began = Clock[F].monotonic
      for
        t0 <- began
        _ <- events.emit(StorageEvent.SnapshotStarted(ref))
        _ <- store.sync
        outcome <- snapshots.write(StateSnapshot(Some(ref), state, binding))
        done <- outcome.fold(
          refusal =>
            events
              .emit(
                StorageEvent.SnapshotRefused(FileLedgerSnapshots.nameOf(ref), Some(ref), refusal)
              )
              .as(false),
          written0 =>
            // Reported once written, before the retention that follows it can fail, as the reference's
            // `takeSnapshot` traces `TookSnapshot` before `trimSnapshots` (ouroboros-consensus 82ecba32
            // `Storage/LedgerDB/V2.hs` 400-409)
            for
              _ <- written.set(Some(ref))
              t1 <- Clock[F].monotonic
              _ <- events.emit(
                StorageEvent.SnapshotWritten(
                  written0.name,
                  written0.anchor,
                  written0.bytes,
                  (t1 - t0).toMillis
                )
              )
              names <- snapshots.list
              _ <- backing.retain(names.map(_.stripSuffix(".bin")).toSet)
            yield true
        )
      yield done

    /** Completes once no snapshot is being written in the background. */
    def snapshotsWritten: F[Unit] = busy.waitUntil(b => !b)

    private def reportSnapshot[A](result: Either[SnapshotFailure, A]): F[Unit] =
      result.fold(error => events.emit(StorageEvent.SnapshotFailed(error)), _ => F.unit)

    /** On release: wait for a snapshot in flight, then snapshot the immutable tip unless the newest
      * snapshot already is there. Storage failures and defects are reported as values; a snapshot
      * that cannot be written only costs the next start a replay.
      */
    def shutdownSnapshot: F[Unit] =
      SnapshotFailure
        .capture {
          val idle = snapshotsWritten
          val body = snapshotLock.lock.surround {
            (latest.get, written.get).flatMapN {
              case (Some((ref, state)), done) if !done.contains(ref) =>
                snapshots.list.map(_.contains(FileLedgerSnapshots.nameOf(ref))).flatMap {
                  case true => events.emit(StorageEvent.ShutdownSnapshot(Some(ref), false))
                  case false =>
                    for
                      _ <- backing.advance(state)
                      settled <- backing.settled(state)
                      binding <- backing.checkpoint(ref)
                      ok <- snapshot(ref, settled, binding)
                      _ <- events.emit(StorageEvent.ShutdownSnapshot(Some(ref), ok))
                    yield ()
                }
              case (_, done) => events.emit(StorageEvent.ShutdownSnapshot(done, false))
            }
          }
          idle.timeoutTo(2.minutes, F.unit) *> body
        }
        .flatMap(reportSnapshot)
