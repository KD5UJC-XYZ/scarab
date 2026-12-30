// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyList
import cats.effect.{Async, Sync}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.hashing.{HashAlgorithm, Hashing}
import fs2.io.file.{Files, Path}
import java.nio.file.{Files as JFiles, LinkOption, NoSuchFileException, Path as JPath}
import java.nio.file.attribute.BasicFileAttributes
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.{
  FileKind,
  FormatVersion,
  RecordedBuild,
  RecordedSnapshot,
  StorageError
}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.DatabaseOwnership.Unfollowed
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** The reference build a database's ledger snapshots were written under, checked before any store
  * of the database is opened ([[AdmittedDatabase.check]]): a snapshot file whose checksum holds and
  * whose header names a build of another layout than the configured one refuses the start
  * ([[StorageError.ReferenceBuildChanged]]), whichever file the restore would use. No start
  * therefore deletes such a snapshot, and nothing is replayed.
  *
  * An approved Deviation (#1969). The reference has no flag that selects a layout: a `cardano-node`
  * binary reads only its own encoding, and when a temporary snapshot does not decode it deletes it,
  * tries the next older one and, with none left, replays from genesis (ouroboros-consensus 82ecba32
  * `Storage/LedgerDB/API.hs:599-646`), as the restore's own fallback still does
  * ([[LedgerSnapshots.Fallback]]) for an opener that names no build, which only tests are (#1969).
  * A file whose checksum fails, or whose header names no build, is not judged: the restore and the
  * migration treat it as before.
  */
object SnapshotBuild:
  /** The bytes that name a V10 file's build: the magic, the length and a name of up to 255 bytes.
    */
  val HeaderBytes: Int = SnapshotV10.Magic.length + 1 + 255

  /** The bytes of a file hashed at a time when its checksum is checked. */
  private val ChunkBytes: Int = 1 << 20

  private val TemporarySuffix = ".tmp"

  /** Whether `name`, a directory entry name read from the file system, is the temporary file the
    * writer fills before renaming it to a snapshot's name, `<name>.tmp` ([[AtomicFile.replace]]),
    * parsed at the file system boundary (STR-2) as [[FileLedgerSnapshots.isSnapshot]] parses a
    * published one. One a crash left complete is judged as the snapshot it was to become, since the
    * open deletes every temporary file ([[FileLedgerSnapshots.open]]).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  private[storage] def temporary(name: String): Boolean =
    name.endsWith(TemporarySuffix) &&
      FileLedgerSnapshots.isSnapshot(name.stripSuffix(TemporarySuffix))

  /** The build whose layout the snapshot file whose content starts with `header` holds: the one a
    * V10 file names, and `11.1` for a file of an earlier version, which its migration records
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

  /** Refuse the start when any snapshot in `dir`, or a temporary one the writer left, holds the
    * layout of another build than `configured` and its checksum holds, naming each such file,
    * newest first. Reads the header of each file, and hashes, a chunk at a time, only a file whose
    * header names another layout.
    */
  def admit[F[_]: Async](dir: Path, configured: ReferenceBuild)(using
      Raise[F, StorageError]
  ): F[Unit] =
    names(dir)
      .flatMap(_.traverseFilter { name =>
        val file = dir / name
        header(file).flatMap(bytes =>
          recorded(bytes)
            .filterNot(reads(configured, _))
            .flatTraverse(build =>
              intact(file).map(Option.when(_)(RecordedSnapshot(file.toString, build)))
            )
        )
      })
      .flatMap(found =>
        NonEmptyList
          .fromList(found)
          .traverse_(StorageError.ReferenceBuildChanged(_, configured).raise[F, Unit])
      )

  /** The snapshot files of `dir` and the temporary ones, newest first; none when it does not exist.
    * Only regular files, and links to one, which the restore reads as the file: any other entry of
    * such a name, a link that leads to nothing among them, is never opened here, and is left to the
    * format check and the open's clean-up as before. A type that cannot be read is
    * [[StorageError.Io]], so no file leaves the check unread.
    */
  private def names[F[_]: Sync](dir: Path)(using Raise[F, StorageError]): F[List[String]] =
    AtomicFile.guard[F, List[String]](dir.toString)(
      if !JFiles.isDirectory(dir.toNioPath) then Nil
      else
        Using.resource(JFiles.list(dir.toNioPath)) { listing =>
          import scala.jdk.CollectionConverters.*
          listing.iterator.asScala
            .filter { path =>
              val name = path.getFileName.toString
              (FileLedgerSnapshots.isSnapshot(name) || temporary(name)) &&
              isFile(path)
            }
            .map(_.getFileName.toString)
            .toList
            .sorted
            .reverse
        }
    )

  /** Whether `path` is a regular file or a link that leads to one. A link that cannot be followed,
    * as one of a loop or through a file, leads to nothing; a file that is there and cannot be read
    * is an error.
    */
  private def isFile(path: JPath): Boolean =
    val entry =
      JFiles.readAttributes(path, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
    if entry.isSymbolicLink then
      DatabaseOwnership.followed(path) match
        case Left(_: Unfollowed.TooManyLinks | _: Unfollowed.NotADirectory) => false
        // what looks missing can also be out of reach, which only the read tells
        case Left(_: Unfollowed.Missing) | Right(_) =>
          Either
            .catchOnly[NoSuchFileException](
              JFiles.readAttributes(path, classOf[BasicFileAttributes])
            )
            .exists(_.isRegularFile)
    else entry.isRegularFile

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
