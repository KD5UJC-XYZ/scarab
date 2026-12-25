// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.Sync
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.Files as JFiles
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.{FileKind, FormatVersion, RecordedBuild, StorageError}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** The reference build a database's ledger snapshots were written under, checked before any store
  * of the database is opened ([[ChainStorage.preflight]]): a snapshot whose layout the configured
  * build's does not read, and whose checksum holds, refuses the start
  * ([[StorageError.ReferenceBuildChanged]]), and nothing in the database is deleted or replayed.
  *
  * An approved Deviation (#1969). The reference has no flag that selects a layout: a `cardano-node`
  * binary reads only its own encoding, and when a temporary snapshot does not decode it deletes it,
  * tries the next older one and, with none left, replays from genesis (ouroboros-consensus 82ecba32
  * `Storage/LedgerDB/API.hs:599-646`), as the restore did with a snapshot of another build before.
  * A snapshot whose checksum fails is corrupt and not judged here: the restore's fallback deletes
  * it as before ([[LedgerSnapshots.Fallback]]).
  */
object SnapshotBuild:
  /** The bytes that name a V10 file's build: the magic, the length and a name of up to 255 bytes.
    */
  val HeaderBytes: Int = SnapshotV10.Magic.length + 1 + 255

  /** The build whose layout the snapshot file starting with `header` holds: the one a V10 file
    * names, and `11.1` for a file of an earlier version, which its migration records
    * ([[SnapshotV10.fromV9]]). None for a header that is of no readable version, or a V10 header
    * whose build is not framed: the format preflight refuses the one
    * ([[SnapshotMigration.preflight]]), and the restore the other, as before.
    */
  def recorded(header: Array[Byte]): Option[RecordedBuild] =
    SnapshotMigration
      .versionOf("snapshot", header)
      .flatMap(version => FileKind.SnapshotFile.readable("snapshot", version).as(version))
      .toOption
      .flatMap {
        case FormatVersion.V10 =>
          SnapshotV10
            .recordedOf(header)
            .toOption
            .map(name =>
              ReferenceBuild
                .recorded(name)
                .fold(_ => RecordedBuild.Unknown(name), RecordedBuild.Known(_))
            )
        case FormatVersion.V5 | FormatVersion.V7 | FormatVersion.V8 | FormatVersion.V9 =>
          Some(RecordedBuild.Known(ReferenceBuild.Release11_1))
        case FormatVersion.V1 | FormatVersion.V2 | FormatVersion.V3 | FormatVersion.V4 |
            FormatVersion.V6 =>
          None
      }

  /** Whether `configured` 's layout reads a state recorded as `recorded`: what the V10 reader
    * admits ([[SnapshotV10.decode]]).
    */
  def reads(configured: ReferenceBuild, recorded: RecordedBuild): Boolean = recorded match
    case RecordedBuild.Known(build) => ReferenceLayout.of(configured).reads(build)
    case RecordedBuild.Unknown(_)   => false

  /** The refusal of the start for a restore's refusal of a snapshot for its build: the error the
    * restore stops with when the preflight had no build to compare, or the files changed since.
    */
  def changed(error: StorageError, where: String): Option[StorageError] = error match
    case StorageError.ReferenceBuildMismatch(_, recorded, configured) =>
      Some(StorageError.ReferenceBuildChanged(where, RecordedBuild.Known(recorded), configured))
    case StorageError.UnknownReferenceBuild(_, recorded, configured) =>
      Some(StorageError.ReferenceBuildChanged(where, RecordedBuild.Unknown(recorded), configured))
    case _ => None

  /** Refuse the start when a snapshot in `dir` holds the layout of another build than `configured`
    * and its checksum holds, naming the newest such file. Reads the header of each file, and the
    * whole of only a file it would refuse.
    */
  def admit[F[_]: Sync](dir: Path, configured: ReferenceBuild)(using
      Raise[F, StorageError]
  ): F[Unit] =
    def refused(file: Path, found: RecordedBuild): F[Unit] =
      intact(file).flatMap(whole =>
        StorageError
          .ReferenceBuildChanged(file.toString, found, configured)
          .raise[F, Unit]
          .whenA(whole)
      )
    names(dir).flatMap(_.traverse_ { name =>
      val file = dir / name
      header(file).flatMap(bytes =>
        recorded(bytes).filterNot(reads(configured, _)).traverse_(refused(file, _))
      )
    })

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

  /** The first [[HeaderBytes]] of `file`, or all of it when it is shorter. */
  private def header[F[_]: Sync](file: Path)(using Raise[F, StorageError]): F[Array[Byte]] =
    AtomicFile.guard[F, Array[Byte]](file.toString)(
      Using.resource(JFiles.newInputStream(file.toNioPath))(_.readNBytes(HeaderBytes))
    )

  /** Whether the checksum of `file` holds. */
  private def intact[F[_]: Sync](file: Path)(using Raise[F, StorageError]): F[Boolean] =
    AtomicFile
      .guard[F, Array[Byte]](file.toString)(JFiles.readAllBytes(file.toNioPath))
      .map(FileLedgerSnapshots.verified(_).isRight)
