// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.Functor
import scala.util.Using
import cats.effect.{Async, Resource}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Chunk
import fs2.io.file.{Files, Path}
import java.io.{BufferedOutputStream, FileOutputStream}
import java.nio.channels.FileChannel
import java.nio.file.{Files as JFiles, LinkOption, StandardCopyOption, StandardOpenOption}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{EraLedgerState, StateMirror}
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.ledger.state.{Gap, ShelleyBasedEra, SlotNo}
import xyz.kd5ujc.scarab.models.runtime.DecodeError
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.haskell.state.{
  MetaError,
  ReferenceLayout,
  SnapshotCrc,
  SnapshotMeta,
  SnapshotTableStream,
  SnapshotTables
}

/** Offline Mem-backend export. The V5 Haskell section is already the reference state file:
  * consensus 82ecba3 Storage/LedgerDB/Snapshots.hs:395-408,457-463. Only the tables are converted,
  * at the interchange boundary. A suffixed directory is retained by the reference's policy
  * (Snapshots.hs:296-297,432-437).
  *
  * The `state` file is the Haskell section unchanged, in the layout of the reference build the
  * snapshot recorded ([[SnapshotV10]]; a V9 file, not yet migrated, holds 11.1 bytes), and the
  * report names that build. Nothing is converted between builds: a snapshot recorded under a build
  * of another layout than the requested one ([[Config.layout]], `--reference-build`) is refused.
  */
object LedgerSnapshotExport:
  /** @param layout
    *   The codec of the reference build the output is for.
    */
  final case class Config(
      db: Path,
      out: Path,
      slot: Option[SlotNo] = None,
      layout: ReferenceLayout = ReferenceLayout.Release11_1
  )

  /** @param build
    *   The reference build whose layout the exported `state` is in: the one the snapshot recorded.
    */
  final case class Report(
      anchor: BlockRef,
      era: Era,
      outputs: Long,
      directory: Path,
      build: ReferenceBuild
  )

  enum Error:
    case Storage(cause: StorageError)

    /** The recorded state bytes do not decode in the layout of `build`. */
    case State(build: ReferenceBuild, cause: DecodeError)
    case Tables(cause: SnapshotTables.Error)
    case Metadata(cause: MetaError)
    case MissingSnapshot(slot: Option[SlotNo])
    case MissingSource(path: Path)
    case Origin, Byron
    case Gaps(found: Set[Gap])
    case AnchorMismatch(expected: BlockRef, actual: Option[BlockRef])
    case EraMismatch(ledger: Era, header: Era)
    case NameMismatch(expected: String, actual: String)
    case StampOutOfRange(blockNo: BigInt)
    case Unsettled(stamp: Long, flushed: Long, pending: Int)
    case CheckpointStamp(expected: Long, actual: Long)
    case NonemptyStateTables
    case Collision(path: Path)
    case OutputWithinSource(path: Path)
    case EvaluationDatabase(path: Path)

    def message: String = this match
      case Storage(cause) => cause.message
      case State(build, cause) =>
        s"the snapshot's ledger state does not decode in the layout of the reference build ${build.describe}: ${cause.render}"
      case Tables(cause)               => cause.toString
      case Metadata(cause)             => cause.message
      case MissingSnapshot(Some(slot)) => "no stored snapshot at slot " + slot.toBigInt.toString
      case MissingSnapshot(None)       => "no stored snapshot"
      case EvaluationDatabase(path) =>
        s"database $path was used with evaluation-only --plutus-vm scalus and cannot be exported"
      case other => other.toString

  def run[F[_]: Async](config: Config)(using
      errors: Handle[F, Error],
      dbLocks: DatabaseOwnership.Locks[F]
  ): F[Report] =
    run(config, Async[F].unit)

  /** As [[run]], notifying `written` after table bytes reach the staging stream, while its files
    * and database ownership are still held. A test can hold the writer and cancel it there.
    */
  private[storage] def run[F[_]: Async](config: Config, written: F[Unit])(using
      errors: Handle[F, Error],
      dbLocks: DatabaseOwnership.Locks[F]
  ): F[Report] =
    val F = Async[F]
    val files = Files.forAsync[F]
    given Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E <: StorageError, A](error: E): F[A] = errors.raise(Error.Storage(error))
    given Raise[F, SnapshotTables.Error] = new Raise[F, SnapshotTables.Error]:
      def functor: Functor[F] = F
      def raise[E <: SnapshotTables.Error, A](error: E): F[A] = errors.raise(Error.Tables(error))
    def lift[A](result: Either[Error, A]): F[A] = result.fold(_.raise[F, A], F.pure)
    def guard[A](what: String)(body: => A): F[A] = AtomicFile.guard[F, A](what)(body)
    def fresh(path: Path, named: Path): F[Unit] =
      guard(named.toString)(JFiles.exists(path.toNioPath, LinkOption.NOFOLLOW_LINKS))
        .flatMap(exists => F.whenA(exists)(Error.Collision(named).raise[F, Unit]))

    /** Refuse an output in the source, or in a directory that one of its stores links to. `out` is
      * `config.out` resolved, before anything is made.
      */
    def separate(owned: Path, out: Path): F[Unit] =
      guard(config.out.toString)(
        (owned +: DatabasePlace.paths(owned))
          .flatMap(store => DatabaseOwnership.followed(store.toNioPath).toOption)
          .exists(out.toNioPath.startsWith)
      )
        .flatMap(inside => F.whenA(inside)(Error.OutputWithinSource(config.out).raise[F, Unit]))

    def select(owned: Path): F[Path] =
      val snapshots = owned / "snapshots"
      val prefix = config.slot.map { slot =>
        val number = slot.toBigInt
        s"snapshot-${FileNumber.padded(number, 20)}-"
      }
      guard(snapshots.toString)(JFiles.isDirectory(snapshots.toNioPath)).flatMap {
        case false => Error.MissingSnapshot(config.slot).raise[F, Path]
        case true =>
          files
            .list(snapshots)
            .filter(path =>
              FileLedgerSnapshots.isSnapshot(path.fileName.toString) &&
                prefix.forall(path.fileName.toString.startsWith)
            )
            .map(_.fileName.toString)
            .compile
            .toVector
            .flatMap(names =>
              lift(names.maxOption.toRight(Error.MissingSnapshot(config.slot))).map(snapshots / _)
            )
      }

    def writeTables[E <: xyz.kd5ujc.scarab.ledger.state.EraTag: ShelleyBasedEra](
        target: Path,
        count: Long,
        store: UtxoCheckpoint[F]
    ): F[SnapshotTables.Summary] =
      Resource
        .make(guard(target.toString) {
          val raw = new FileOutputStream(target.toNioPath.toFile)
          (raw, new BufferedOutputStream(raw, 1024 * 1024))
        }) { (_, out) => guard(target.toString)(out.close()) }
        .use { (raw, out) =>
          SnapshotTableStream
            .writeOutputs[F, E](count, store.entries, config.layout.layout)(bytes =>
              guard(target.toString)(
                out.write(bytes.unsafeArray, bytes.unsafeOffset, bytes.size)
              ) *>
                written
            )
            .flatTap(_ =>
              guard(target.toString) {
                out.flush()
                raw.getChannel.force(true)
                out.close()
              }
            )
        }

    /** The recorded build and the sections of a V10 file, or of a V9 file (which holds 11.1 bytes
      * only) of a database this build has not opened yet; refused unless the requested layout reads
      * the recorded build's.
      */
    def recorded(
        content: Array[Byte]
    ): Either[StorageError, (ReferenceBuild, CheckpointBinding, SnapshotSidecar, Bytes)] =
      if content.startsWith(SnapshotV9.Magic) then
        SnapshotV9.sections(content).flatMap { (binding, sidecar, haskell) =>
          val build = ReferenceBuild.Release11_1
          Either.cond(
            config.layout.reads(build),
            (build, binding, FrozenSidecar.live(sidecar), haskell),
            StorageError.ReferenceBuildMismatch("snapshot", build, config.layout.build)
          )
        }
      else SnapshotV10.sections(content, config.layout)

    def writeSnapshot(owned: Path, out: Path, snapshot: Path, stage: Path): F[Report] =
      for
        fileBytes <- files.readAll(snapshot).compile.to(Chunk).map(_.toArray)
        content <- lift(FileLedgerSnapshots.verified(fileBytes).leftMap(Error.Storage(_)))
        sections <- lift(recorded(content).leftMap(Error.Storage(_)))
        (build, binding, sidecar, raw) = sections
        _ <- lift(Either.cond(sidecar.gaps.isEmpty, (), Error.Gaps(sidecar.gaps)))
        utxo <- sidecar.chain match
          case SnapshotSidecar.Chain.InByron(_, _) =>
            Error.Byron.raise[F, xyz.kd5ujc.scarab.ledger.Utxo]
          case SnapshotSidecar.Chain.InShelley(utxo, _, _, _) => F.pure(utxo)
        anchor <- lift(sidecar.anchor.toRight(Error.Origin))
        _ <- lift(
          Either.cond(
            snapshot.fileName.toString == FileLedgerSnapshots.nameOf(anchor),
            (),
            Error.NameMismatch(FileLedgerSnapshots.nameOf(anchor), snapshot.fileName.toString)
          )
        )
        haskell <- lift(config.layout.decode(raw).leftMap(Error.State(build, _)))
        ext <- lift(haskell.ext.toRight(Error.Byron))
        _ <- lift(
          Either.cond(
            StateMirror.anchorOf(haskell.header.tip).contains(anchor),
            (),
            Error.AnchorMismatch(anchor, StateMirror.anchorOf(haskell.header.tip))
          )
        )
        _ <- lift(
          Either.cond(
            ext.ledgerState.era == ext.headerState.chainDep.era,
            (),
            Error.EraMismatch(ext.ledgerState.era, ext.headerState.chainDep.era)
          )
        )
        _ <- lift(
          Either.cond(
            anchor.blockNo.isValidLong && anchor.blockNo >= 0,
            (),
            Error.StampOutOfRange(anchor.blockNo)
          )
        )
        _ <- lift(
          Either.cond(
            utxo.stamp == anchor.blockNo.toLong && utxo.flushed == utxo.stamp && utxo.diff.isEmpty,
            (),
            Error.Unsettled(utxo.stamp, utxo.flushed, utxo.diff.size)
          )
        )
        checkpointDir = owned / "utxo" / "checkpoints" / StateBacking.stem(anchor)
        admitted <- AtomicFile.guard[F, Either[StorageError, Unit]](checkpointDir.toString)(
          CheckpointDigest.admit(checkpointDir.toNioPath, binding)
        )
        _ <- lift(admitted.leftMap(Error.Storage(_)))
        name = anchor.slot.toString + "_scarab"
        directory = out / name
        // the path as given: fs2's `/` would take out a `..` without following the link before it
        named = Path.fromNioPath(config.out.toNioPath.resolve(name))
        _ <- fresh(directory, named)
        logs = stage / "rocks-logs"
        _ <- files.createDirectories(logs)
        summary <- ext.ledgerState.state match
          case EraLedgerState.ByronCurrent(_) => Error.Byron.raise[F, SnapshotTables.Summary]
          case state: EraLedgerState.InShelleyEra[e] =>
            given ShelleyBasedEra[e] = state.era
            for
              _ <- lift(
                Either.cond(
                  state.state.nes.es.ls.utxo.utxo.utxo.isEmpty,
                  (),
                  Error.NonemptyStateTables
                )
              )
              result <- RocksUtxoCheckpoint
                .resource[F](checkpointDir, logs)
                .use { store =>
                  for
                    stamp <- store.flushed
                    _ <- lift(
                      Either.cond(
                        stamp == utxo.flushed,
                        (),
                        Error.CheckpointStamp(utxo.flushed, stamp)
                      )
                    )
                    written <- writeTables[e](stage / "tables", utxo.count, store)
                  yield written
                }
            yield result
        _ <- guard(logs.toString)(RocksUtxoStore.deleteTree(logs.toNioPath))
        _ <- AtomicFile.replaceAll[F](stage / "state", Seq(raw.toArray))
        meta = SnapshotMeta.fromCrcs(SnapshotCrc.of(raw), summary.crc)
        text <- lift(SnapshotMeta.encode(meta).leftMap(Error.Metadata(_)))
        _ <- AtomicFile.replaceAll[F](
          stage / "meta",
          Seq(text.getBytes("UTF-8"))
        )
        _ <- publish(stage, out, directory, DirectorySync.native[F])
      yield Report(anchor, haskell.era, summary.entries, named, build)

    def stage(out: Path) = Resource.make(
      guard(config.out.toString) {
        Path.fromNioPath(JFiles.createTempDirectory(out.toNioPath, ".scarab-export-"))
      }
    )(dir => guard(dir.toString)(RocksUtxoStore.deleteTree(dir.toNioPath)))
    def present(db: Path): F[Unit] =
      guard(config.db.toString)(JFiles.isDirectory(db.toNioPath))
        .flatMap(F.unlessA(_)(Error.MissingSource(config.db).raise[F, Unit]))
    // `config.db` is looked at before the lease, which makes its file beside the directory. All
    // that is read is read where the lease is: `config.db` may name another directory by then.
    present(config.db) *> DatabaseOwnership.resourceResolved[F](config.db).use { owned =>
      (present(owned) *> PlutusVmDatabase.isScalusMarked[F](owned.toNioPath).flatMap { marked =>
        F.whenA(marked)(Error.EvaluationDatabase(config.db).raise[F, Unit])
      } *> (for
        // resolved once, as the file system does, and all is written there
        out <- DatabaseOwnership.resolve[F](config.out)
        _ <- separate(owned, out)
        snapshot <- select(owned)
        _ <- files.createDirectories(out)
        report <- stage(out).use(writeSnapshot(owned, out, snapshot, _))
      yield report)).handleErrorWith {
        case error: java.io.IOException =>
          errors.raise(Error.Storage(StorageError.Io(config.db.toString, error)))
        case error => F.raiseError(error)
      }
    }

  /** Caller-scoped persistence capability. Native I/O failures stay in the typed error channel,
    * including when the caller uses a transformer rather than IO.
    */
  private[storage] trait DirectorySync[F[_]]:
    def apply(path: Path): F[Unit]

  private[storage] object DirectorySync:
    def native[F[_]: Async](using Raise[F, StorageError]): DirectorySync[F] =
      new DirectorySync[F]:
        def apply(path: Path): F[Unit] = AtomicFile.guard[F, Unit](path.toString) {
          Using.resource(FileChannel.open(path.toNioPath, StandardOpenOption.READ))(_.force(true))
        }

  /** All resources and diagnostic cleanup finish before this transition. The owned stage itself is
    * renamed, so a successful Resource finalizer has no leftover directory to remove.
    */
  private[storage] def publish[F[_]: Async](
      stage: Path,
      out: Path,
      directory: Path,
      sync: DirectorySync[F]
  )(using errors: Handle[F, Error]): F[Unit] =
    val F = Async[F]
    given Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E <: StorageError, A](error: E): F[A] = errors.raise(Error.Storage(error))
    def guard[A](what: String)(body: => A): F[A] = AtomicFile.guard[F, A](what)(body)
    val fresh =
      guard(directory.toString)(JFiles.exists(directory.toNioPath, LinkOption.NOFOLLOW_LINKS))
        .flatMap(exists => F.whenA(exists)(Error.Collision(directory).raise[F, Unit]))
    F.uncancelable { _ =>
      fresh *> sync(stage) *>
        guard(directory.toString) {
          JFiles.move(stage.toNioPath, directory.toNioPath, StandardCopyOption.ATOMIC_MOVE)
          ()
        } *> errors.handleWith(sync(out))(error =>
          errors.handleWith(
            guard(directory.toString)(RocksUtxoStore.deleteTree(directory.toNioPath))
          )(_ => F.unit) *> errors.raise[Error, Unit](error)
        )
    }
