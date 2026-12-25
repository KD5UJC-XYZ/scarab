// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Sync}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.hashing.{HashAlgorithm, Hashing}
import fs2.io.file.{Files, Path}
import java.nio.file.Files as JFiles
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.{FileKind, FormatVersion, RecordedBuild, StorageError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** The reference build a database's ledger snapshots were written under, checked before any store
  * of the database is opened ([[ChainStorage.preflight]]): when the snapshot a start would restore
  * from, the newest intact one, holds a layout the configured build's does not read, the start is
  * refused ([[StorageError.ReferenceBuildChanged]]), and nothing in the database is deleted or
  * replayed. Older snapshots do not decide: the restore does not reach them while a newer intact
  * one is kept.
  *
  * An approved Deviation (#1969). The reference has no flag that selects a layout: a `cardano-node`
  * binary reads only its own encoding, and when a temporary snapshot does not decode it deletes it,
  * tries the next older one and, with none left, replays from genesis (ouroboros-consensus 82ecba32
  * `Storage/LedgerDB/API.hs:599-646`), as the restore's own fallback still does
  * ([[LedgerSnapshots.Fallback]]) for an opener that names no build, which only tests are (#1969).
  *
  * A snapshot is judged as its own build would read it, so that what is refused is what the restore
  * or the migration would otherwise use: one whose checksum fails, whose build is not framed in its
  * content, or whose previous version does not convert is passed over, as the restore and the
  * migration pass over it; one whose conversion stops the start is left to the migration.
  */
object SnapshotBuild:
  /** The bytes that name a V10 file's build: the magic, the length and a name of up to 255 bytes.
    */
  val HeaderBytes: Int = SnapshotV10.Magic.length + 1 + 255

  /** The bytes of a file hashed at a time when its checksum is checked. */
  private val ChunkBytes: Int = 1 << 20

  /** What a snapshot file's header says of the layout it holds. */
  private enum Framed:
    /** A V10 file, which names its build. */
    case Current(build: RecordedBuild)

    /** A file of an earlier `version`, which holds the 11.1 layout and records it once migrated
      * ([[SnapshotV10.fromV9]]).
      */
    case Previous(version: FormatVersion)

    def holds: RecordedBuild = this match
      case Current(build) => build
      case Previous(_)    => RecordedBuild.Known(ReferenceBuild.Release11_1)

  /** What a start makes of one snapshot file, read as the build it holds would read it. */
  private enum Verdict:
    /** Intact, and for an earlier version convertible: the restore would start from it. */
    case Holds(build: RecordedBuild)

    /** Corrupt: the restore or the migration deletes it, or keeps it unused, and goes on. */
    case PassedOver

    /** Its conversion stops the start, with the migration's own error. */
    case Stops

  /** The build whose layout the snapshot file whose content starts with `header` holds: the one a
    * V10 file names, and `11.1` for a file of an earlier version. None for a header that is of no
    * readable version, or a V10 header whose build is not framed: the format preflight refuses the
    * one ([[SnapshotMigration.preflight]]), and the restore the other, as before.
    */
  def recorded(header: Array[Byte]): Option[RecordedBuild] = framed(header).map(_.holds)

  private def framed(header: Array[Byte]): Option[Framed] =
    SnapshotMigration
      .versionOf("snapshot", header)
      .flatMap(version => FileKind.SnapshotFile.readable("snapshot", version).as(version))
      .toOption
      .flatMap {
        case FormatVersion.V10 =>
          SnapshotV10.recordedOf(header).toOption.map(name => Framed.Current(known(name)))
        case version @ (FormatVersion.V5 | FormatVersion.V7 | FormatVersion.V8 |
            FormatVersion.V9) =>
          Some(Framed.Previous(version))
        case FormatVersion.V1 | FormatVersion.V2 | FormatVersion.V3 | FormatVersion.V4 |
            FormatVersion.V6 =>
          None
      }

  private def known(name: String): RecordedBuild =
    ReferenceBuild.recorded(name).fold(_ => RecordedBuild.Unknown(name), RecordedBuild.Known(_))

  /** Whether `configured` 's layout reads a state recorded as `recorded`: what the V10 reader
    * admits ([[SnapshotV10.decode]]).
    */
  def reads(configured: ReferenceBuild, recorded: RecordedBuild): Boolean = recorded match
    case RecordedBuild.Known(build) => ReferenceLayout.of(configured).reads(build)
    case RecordedBuild.Unknown(_)   => false

  /** Refuse the start when the newest intact snapshot in `dir` holds the layout of another build
    * than `configured`. Reads the header of each file, and more only when a header names another
    * build: then the files are judged newest first until one is intact.
    */
  def admit[F[_]: Async](dir: Path, configured: ReferenceBuild)(using
      Raise[F, StorageError]
  ): F[Unit] =
    names(dir)
      .flatMap(_.traverse(name => header(dir / name).map(bytes => (dir / name) -> framed(bytes))))
      .flatMap(files =>
        // with no header of another build, the newest intact snapshot is of this build, or none is
        Async[F].unlessA(files.forall(_._2.forall(f => reads(configured, f.holds))))(
          decided(files, configured)
        )
      )

  /** The refusal, if the newest intact file of `files` (newest first) is of another build. */
  private def decided[F[_]: Async](files: List[(Path, Option[Framed])], configured: ReferenceBuild)(
      using Raise[F, StorageError]
  ): F[Unit] =
    Async[F].tailRecM(files) {
      case Nil                => Async[F].pure(Right(()))
      case (_, None) :: older => Async[F].pure(Left(older))
      case (file, Some(found)) :: older =>
        verdict(file, found).flatMap {
          case Verdict.PassedOver                               => Async[F].pure(Left(older))
          case Verdict.Stops                                    => Async[F].pure(Right(()))
          case Verdict.Holds(build) if reads(configured, build) => Async[F].pure(Right(()))
          case Verdict.Holds(build) =>
            held(older).flatMap(beside =>
              StorageError
                .ReferenceBuildChanged(
                  file.toString,
                  build,
                  configured,
                  beside.filterNot(_ == build)
                )
                .raise[F, Either[List[(Path, Option[Framed])], Unit]]
            )
        }
    }

  /** The builds of the intact files of `files`, each once, newest first. */
  private def held[F[_]: Async](files: List[(Path, Option[Framed])])(using
      Raise[F, StorageError]
  ): F[List[RecordedBuild]] =
    files
      .traverseFilter {
        case (file, Some(found)) =>
          verdict(file, found).map {
            case Verdict.Holds(build)               => Some(build)
            case Verdict.PassedOver | Verdict.Stops => None
          }
        case (_, None) => Async[F].pure(None)
      }
      .map(_.distinct)

  /** How the build `found` names reads `file`: a V10 file is intact when its checksum holds; an
    * earlier one when it converts, as the migration's own check converts it, in memory and whole
    * ([[SnapshotMigration]]), and it then holds the build its conversion records.
    */
  private def verdict[F[_]: Async](file: Path, found: Framed)(using
      Raise[F, StorageError]
  ): F[Verdict] = found match
    case Framed.Current(build) =>
      intact(file).map(whole => if whole then Verdict.Holds(build) else Verdict.PassedOver)
    case Framed.Previous(version) =>
      AtomicFile
        .guard[F, Array[Byte]](file.toString)(JFiles.readAllBytes(file.toNioPath))
        .map(raw =>
          FileLedgerSnapshots
            .verified(raw)
            .flatMap(SnapshotMigration.converted(version, _))
            .flatMap(SnapshotV10.recordedOf)
            .fold(
              error =>
                LedgerSnapshots.Fallback.of(error) match
                  case LedgerSnapshots.Fallback.Stop => Verdict.Stops
                  case LedgerSnapshots.Fallback.Keep | LedgerSnapshots.Fallback.Delete =>
                    Verdict.PassedOver
              ,
              name => Verdict.Holds(known(name))
            )
        )

  /** The snapshot files of `dir`, newest first; none when it does not exist. */
  private def names[F[_]: Sync](dir: Path)(using Raise[F, StorageError]): F[List[String]] =
    AtomicFile.guard[F, List[String]](dir.toString)(
      if !JFiles.isDirectory(dir.toNioPath) then Nil
      else
        Using.resource(JFiles.list(dir.toNioPath)) { listing =>
          import scala.jdk.CollectionConverters.*
          listing.iterator.asScala
            .map(_.getFileName.toString)
            .filter(FileLedgerSnapshots.isSnapshot)
            .toList
            .sorted
            .reverse
        }
    )

  /** The first [[HeaderBytes]] of the content of `file`, the bytes before its checksum: all of the
    * content when it is shorter.
    */
  private def header[F[_]: Sync](file: Path)(using Raise[F, StorageError]): F[Array[Byte]] =
    AtomicFile.guard[F, Array[Byte]](file.toString)(
      Using.resource(JFiles.newInputStream(file.toNioPath)) { in =>
        val start = in.readNBytes(HeaderBytes + FileLedgerSnapshots.DigestSize)
        // nothing after `start`: the file's last bytes are its checksum
        if in.read() == -1 then start.dropRight(FileLedgerSnapshots.DigestSize)
        else start.take(HeaderBytes)
      }
    )

  /** Whether the checksum of `file` holds, its content hashed a chunk at a time. */
  private def intact[F[_]: Async](file: Path)(using Raise[F, StorageError]): F[Boolean] =
    val files = Files.forAsync[F]
    AtomicFile.guarding(file.toString)(
      files.size(file).flatMap { size =>
        val content = size - FileLedgerSnapshots.DigestSize
        if content < 0 then Async[F].pure(false)
        else
          (
            files
              .readRange(file, ChunkBytes, 0, content)
              .through(Hashing.forSync[F].hash(HashAlgorithm.SHA256))
              .compile
              .lastOrError,
            files.readRange(file, FileLedgerSnapshots.DigestSize, content, size).compile.to(Array)
          ).mapN((hash, digest) => java.util.Arrays.equals(hash.bytes.toArray, digest))
      }
    )
