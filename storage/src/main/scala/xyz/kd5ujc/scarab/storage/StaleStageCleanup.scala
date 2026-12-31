// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Ref, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.io.IOException
import java.nio.file.{
  FileAlreadyExistsException,
  Files,
  LinkOption,
  NoSuchFileException,
  NotDirectoryException,
  Path as JPath,
  SecureDirectoryStream
}
import java.nio.file.attribute.BasicFileAttributeView
import java.security.SecureRandom
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.StorageError

/** Safe lifecycle and cleanup of Scarab-owned temporary staging and checkpoint directories.
  *
  * Every staging directory created through [[leasedStage]] is born under a non-sweepable name,
  * retains an open `SecureDirectoryStream` on the stage directory so its directory inode stays
  * pinned through removal, acquires a single descriptor-relative POSIX lease
  * ([[DatabaseOwnership.leaseUnderDir]]) on `.scarab-stage-lock` without writing or opening a
  * second descriptor, and publishes `<prefix><digits>`. On release, the stage is drained once
  * through a fresh, verified descriptor of the same directory (unlinking `.scarab-stage-lock` last)
  * and removed while both the retained directory descriptor and the POSIX lease remain held.
  *
  * Sweeps open each candidate descriptor-relatively via `SecureDirectoryStream`, acquire the
  * exclusive POSIX lease directly through `DatabaseOwnership.leaseUnderDir` on that opened
  * directory descriptor (read-only on file contents, single FD), verify the lock inode key, drain
  * the opened descriptor (keeping every directory descriptor open through its verified `rmdir`),
  * and release the lease afterward.
  */
private[storage] object StaleStageCleanup:
  val StageLockFile = ".scarab-stage-lock"
  private val BirthPrefix = ".scarab-init-"
  private val MaxSymlinkHops = 40

  /** Closed set of staging-directory name shapes swept by Scarab. */
  enum StageMatch:
    case LedgerImport(dbName: String)
    case Mithril(destinationName: String)
    case SclsBase
    case SclsImport
    case SclsExport
    case SclsSort

  /** The directory of a held descriptor, opened again relative to it, is another inode. */
  final class HeldDirectoryReplaced
      extends IOException("held directory reopened as a different directory")

  private final class OpenDir(
      val stream: SecureDirectoryStream[JPath],
      val iter: java.util.Iterator[JPath],
      val parent: Option[(SecureDirectoryStream[JPath], JPath, Object)]
  )

  private final case class Candidate(
      name: String,
      dirKey: Object,
      lockKey: Object
  )

  private enum ChildOpen:
    case Opened(stream: SecureDirectoryStream[JPath], key: Object)
    case Missing
    case Refused

  private def allDigits(s: String): Boolean =
    s.nonEmpty && s.forall(c => c >= '0' && c <= '9')

  /** Parse a directory entry name read from the OS filesystem against a closed [[StageMatch]] shape
    * at the filesystem boundary (STR-2). Only numeric suffixes match, preventing collisions with
    * overlapping database names (such as `db.import-archive`) or operator-named directories (such
    * as `.db.mithril-backup`).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.StringControlFlow"))
  def matches(shape: StageMatch, name: String): Boolean = shape match
    case StageMatch.LedgerImport(dbName) =>
      val prefix = s".$dbName.import-"
      name.startsWith(prefix) && allDigits(name.substring(prefix.length))
    case StageMatch.Mithril(destinationName) =>
      val mithrilPrefix = s".$destinationName.mithril-"
      val nestedPrefix = s".$mithrilPrefix"
      if name.startsWith(mithrilPrefix) then allDigits(name.substring(mithrilPrefix.length))
      else if name.startsWith(nestedPrefix) then
        val rest = name.substring(nestedPrefix.length)
        val sep = rest.indexOf(".import-")
        sep > 0 &&
        allDigits(rest.substring(0, sep)) &&
        allDigits(rest.substring(sep + ".import-".length))
      else false
    case StageMatch.SclsBase =>
      val prefix = "scarab-scls-base-"
      name.startsWith(prefix) && allDigits(name.substring(prefix.length))
    case StageMatch.SclsImport =>
      val prefix = "scarab-scls-import-"
      name.startsWith(prefix) && allDigits(name.substring(prefix.length))
    case StageMatch.SclsExport =>
      val prefix = ".scarab-scls-"
      name.startsWith(prefix) && allDigits(name.substring(prefix.length))
    case StageMatch.SclsSort =>
      val prefix = "scarab-scls-sort-"
      name.startsWith(prefix) && allDigits(name.substring(prefix.length))

  private def requireKey(key: Object, what: String): Either[Throwable, Object] =
    Option(key).toRight(new IOException(s"filesystem does not provide inode fileKey: $what"))

  /** Open `dir` as a `SecureDirectoryStream`, refusing symbolic links and filesystems that do not
    * support descriptor-relative no-follow operations.
    */
  private def openSecureDir(dir: JPath): Either[Throwable, SecureDirectoryStream[JPath]] =
    if !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) then
      Left(new NotDirectoryException(dir.toString))
    else
      Either.catchNonFatal(Files.newDirectoryStream(dir)).flatMap {
        case secure: SecureDirectoryStream[JPath] => Right(secure)
        case other =>
          val _ = Either.catchNonFatal(other.close())
          Left(new IOException(s"filesystem does not support SecureDirectoryStream: $dir"))
      }

  private def withSecureDir[A](
      dir: JPath
  )(use: SecureDirectoryStream[JPath] => A): Either[Throwable, A] =
    openSecureDir(dir).flatMap(secure => Either.catchNonFatal(Using.resource(secure)(use)))

  /** Open `childName` under `parentStream` with `O_NOFOLLOW`, verifying a non-null open-fd
    * `fileKey` (and matching `expectedKey` when given).
    */
  private def openChildDir(
      parentStream: SecureDirectoryStream[JPath],
      childName: JPath,
      expectedKey: Option[Object]
  ): Either[Throwable, ChildOpen] =
    expectedKey.traverse_(requireKey(_, childName.toString)).flatMap { _ =>
      Either
        .catchNonFatal(
          parentStream
            .getFileAttributeView(
              childName,
              classOf[BasicFileAttributeView],
              LinkOption.NOFOLLOW_LINKS
            )
            .readAttributes()
        )
        .fold(
          {
            case _: NoSuchFileException => Right(ChildOpen.Missing)
            case err                    => Left(err)
          },
          preAttrs =>
            if !preAttrs.isDirectory then Right(ChildOpen.Refused)
            else
              requireKey(preAttrs.fileKey(), childName.toString).flatMap { preKey =>
                if expectedKey.exists(_ != preKey) then Right(ChildOpen.Refused)
                else
                  Either
                    .catchNonFatal(
                      parentStream.newDirectoryStream(childName, LinkOption.NOFOLLOW_LINKS)
                    )
                    .fold(
                      {
                        case _: NoSuchFileException   => Right(ChildOpen.Missing)
                        case _: NotDirectoryException => Right(ChildOpen.Refused)
                        case err                      => Left(err)
                      },
                      sub =>
                        Either
                          .catchNonFatal(
                            sub
                              .getFileAttributeView(classOf[BasicFileAttributeView])
                              .readAttributes()
                              .fileKey()
                          )
                          .flatMap(requireKey(_, childName.toString))
                          .fold(
                            err =>
                              val _ = Either.catchNonFatal(sub.close())
                              Left(err)
                            ,
                            actualKey =>
                              val wanted = expectedKey.getOrElse(preKey)
                              if actualKey != wanted then
                                val _ = Either.catchNonFatal(sub.close())
                                Right(ChildOpen.Refused)
                              else Right(ChildOpen.Opened(sub, actualKey))
                          )
                    )
              }
        )
    }

  /** Verify `childName` under `parentStream` still refers to the exact directory inode
    * `expectedKey` before unlinking it with `deleteDirectory` (`AT_REMOVEDIR`).
    */
  private def removeVerifiedEmptyDir(
      parentStream: SecureDirectoryStream[JPath],
      childName: JPath,
      expectedKey: Object
  ): Either[Throwable, Boolean] =
    Either
      .catchNonFatal(
        parentStream
          .getFileAttributeView(
            childName,
            classOf[BasicFileAttributeView],
            LinkOption.NOFOLLOW_LINKS
          )
          .readAttributes()
      )
      .fold(
        {
          case _: NoSuchFileException => Right(true)
          case err                    => Left(err)
        },
        attrs =>
          if !attrs.isDirectory then Right(false)
          else
            requireKey(attrs.fileKey(), childName.toString).flatMap { currentKey =>
              if currentKey != expectedKey then Right(false)
              else
                Either
                  .catchNonFatal(parentStream.deleteDirectory(childName))
                  .fold(
                    {
                      case _: NoSuchFileException => Right(true)
                      case err                    => Left(err)
                    },
                    _ => Right(true)
                  )
            }
      )

  /** Iteratively drain all entries inside `rootStream` using only descriptor-relative
    * `SecureDirectoryStream` operations, keeping each directory descriptor open through its own
    * verified `removeVerifiedEmptyDir` so its inode cannot be recycled before removal, failing
    * closed with the root marker intact on nested replacement, closing all opened streams on error,
    * and deferring any `deferRootFile` (`.scarab-stage-lock`) until all other entries in
    * `rootStream` have been deleted.
    *
    * The entries are listed through a fresh descriptor of the same directory, since `rootStream`
    * may have been opened before they were created ([[leasedStage]] opens it on the empty stage).
    *
    * `removeRoot` runs after draining `rootStream` while `rootStream` is STILL open, and
    * `rootStream` is closed immediately after. Ownership of `rootStream` is always transferred to
    * this method (it always closes `rootStream`).
    */
  private[storage] def drainAndRemoveSecureDirectory(
      rootStream: SecureDirectoryStream[JPath],
      deferRootFile: Option[String],
      removeRoot: () => Either[Throwable, Boolean]
  ): Either[Throwable, Boolean] =
    val drained =
      reopenDirectory(rootStream).flatMap(drainListing(_, deferRootFile, removeRoot))
    val closed = Either.catchNonFatal(rootStream.close())
    drained.flatMap(res => closed.as(res))

  /** Open the directory of `held` again, relative to `held` and so whatever its name is by now,
    * verified to be the same inode. Whether a listing shows the entries created after its
    * descriptor was opened is up to the file system: btrfs shows none of them (#1990).
    */
  private def reopenDirectory(
      held: SecureDirectoryStream[JPath]
  ): Either[Throwable, SecureDirectoryStream[JPath]] =
    def keyOf(stream: SecureDirectoryStream[JPath]): Either[Throwable, Object] =
      Either
        .catchNonFatal(
          stream
            .getFileAttributeView(classOf[BasicFileAttributeView])
            .readAttributes()
            .fileKey()
        )
        .flatMap(requireKey(_, "held directory"))
    keyOf(held).flatMap { heldKey =>
      Either
        .catchNonFatal(held.newDirectoryStream(JPath.of("."), LinkOption.NOFOLLOW_LINKS))
        .flatMap { fresh =>
          keyOf(fresh)
            .flatMap(key =>
              Either.cond(
                key == heldKey,
                fresh,
                new HeldDirectoryReplaced
              )
            )
            .leftMap { err =>
              val _ = Either.catchNonFatal(fresh.close())
              err
            }
        }
    }

  /** The drain of [[drainAndRemoveSecureDirectory]] over `rootStream`, a stream opened for it. */
  private def drainListing(
      rootStream: SecureDirectoryStream[JPath],
      deferRootFile: Option[String],
      removeRoot: () => Either[Throwable, Boolean]
  ): Either[Throwable, Boolean] =
    def closeAll(frames: List[OpenDir]): Unit =
      frames.foreach(frame => Either.catchNonFatal(frame.stream.close()))

    @tailrec
    def loop(stack: List[OpenDir], deferred: Option[JPath]): Either[Throwable, Boolean] =
      stack match
        case Nil => Right(true)
        case top :: rest =>
          Either.catchNonFatal(top.iter.hasNext) match
            case Left(err) =>
              closeAll(stack)
              Left(err)
            case Right(false) =>
              top.parent match
                case None =>
                  val drained = deferred.traverse_ { deferredName =>
                    Either
                      .catchNonFatal(top.stream.deleteFile(deferredName))
                      .recover { case _: NoSuchFileException => () }
                  }
                  // Keep `rootStream` open through `removeRoot()` so its inode stays pinned.
                  val removed = drained.flatMap(_ => Either.catchNonFatal(removeRoot()).flatten)
                  val closed = Either.catchNonFatal(top.stream.close())
                  removed.flatMap(res => closed.as(res))
                case Some((parentStream, name, nestedKey)) =>
                  // Keep `top.stream` open through `removeVerifiedEmptyDir` so `nestedKey` stays pinned.
                  val removed = removeVerifiedEmptyDir(parentStream, name, nestedKey).flatMap {
                    case true => Right(())
                    case false =>
                      Left(
                        new IOException(
                          s"nested directory identity changed before removal: $name"
                        )
                      )
                  }
                  val closed = Either.catchNonFatal(top.stream.close())
                  removed.flatMap(_ => closed) match
                    case Right(()) => loop(rest, deferred)
                    case Left(err) =>
                      closeAll(rest)
                      Left(err)
            case Right(true) =>
              Either.catchNonFatal(top.iter.next().getFileName) match
                case Left(err) =>
                  closeAll(stack)
                  Left(err)
                case Right(entryName)
                    if top.parent.isEmpty && deferRootFile.contains(entryName.toString) =>
                  loop(stack, Some(entryName))
                case Right(entryName) =>
                  val step: Either[Throwable, List[OpenDir]] =
                    Either
                      .catchNonFatal(
                        top.stream
                          .getFileAttributeView(
                            entryName,
                            classOf[BasicFileAttributeView],
                            LinkOption.NOFOLLOW_LINKS
                          )
                          .readAttributes()
                      )
                      .fold(
                        {
                          case _: NoSuchFileException => Right(stack)
                          case err                    => Left(err)
                        },
                        attrs =>
                          if attrs.isDirectory then
                            openChildDir(top.stream, entryName, Option(attrs.fileKey())).flatMap {
                              case ChildOpen.Missing => Right(stack)
                              case ChildOpen.Refused =>
                                Left(
                                  new IOException(
                                    s"nested directory replaced during cleanup: $entryName"
                                  )
                                )
                              case ChildOpen.Opened(sub, nestedKey) =>
                                Either.catchNonFatal(sub.iterator()) match
                                  case Right(subIter) =>
                                    Right(
                                      new OpenDir(
                                        sub,
                                        subIter,
                                        Some((top.stream, entryName, nestedKey))
                                      ) :: stack
                                    )
                                  case Left(err) =>
                                    val _ = Either.catchNonFatal(sub.close())
                                    Left(err)
                            }
                          else
                            Either
                              .catchNonFatal(top.stream.deleteFile(entryName))
                              .recover { case _: NoSuchFileException => () }
                              .as(stack)
                      )
                  step match
                    case Right(nextStack) => loop(nextStack, deferred)
                    case Left(err) =>
                      closeAll(stack)
                      Left(err)

    Either.catchNonFatal(rootStream.iterator()) match
      case Left(err) =>
        val _ = Either.catchNonFatal(rootStream.close())
        Left(err)
      case Right(iter) =>
        loop(List(new OpenDir(rootStream, iter, None)), None)

  /** List direct child directories of `parent` via `SecureDirectoryStream` (`fstatat` with
    * `NOFOLLOW_LINKS`), returning `(name, fileKey)` for each real directory.
    */
  def listChildDirectories(parent: JPath): Either[Throwable, Vector[(String, Object)]] =
    if !Files.exists(parent, LinkOption.NOFOLLOW_LINKS) then Right(Vector.empty)
    else if !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) then Right(Vector.empty)
    else
      withSecureDir(parent) { secure =>
        secure
          .iterator()
          .asScala
          .flatMap { entry =>
            Option(entry.getFileName).flatMap { name =>
              Either
                .catchNonFatal(
                  secure
                    .getFileAttributeView(
                      name,
                      classOf[BasicFileAttributeView],
                      LinkOption.NOFOLLOW_LINKS
                    )
                    .readAttributes()
                )
                .toOption
                .filter(_.isDirectory)
                .flatMap(attrs => Option(attrs.fileKey()).map(name.toString -> _))
            }
          }
          .toVector
      }

  /** Delete `childName` under `parent` using descriptor-relative `SecureDirectoryStream`
    * operations. If `childName` is missing, not a real directory (including if replaced by a
    * symbolic link), or its inode `fileKey` no longer matches `expectedKey`, nothing is unlinked
    * and `Right(false)` is returned.
    */
  def deleteChildDirectory(
      parent: JPath,
      childName: JPath,
      expectedKey: Option[Object] = None,
      deferRootFile: Option[String] = None
  ): Either[Throwable, Boolean] =
    if !Files.exists(parent, LinkOption.NOFOLLOW_LINKS) then Right(false)
    else
      withSecureDir(parent) { parentStream =>
        openChildDir(parentStream, childName, expectedKey).flatMap {
          case ChildOpen.Missing | ChildOpen.Refused => Right(false)
          case ChildOpen.Opened(childStream, dirKey) =>
            drainAndRemoveSecureDirectory(
              childStream,
              deferRootFile,
              () => removeVerifiedEmptyDir(parentStream, childName, dirKey)
            )
        }
      }.flatten

  /** Hold an exclusive descriptor-relative stage lease on `stage/.scarab-stage-lock` for the
    * resource's lifetime, retaining a single open channel and directory descriptor.
    */
  def holdStageLease[F[_]: Async](stage: JPath)(using
      locks: DatabaseOwnership.Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, Object] =
    val lockName = JPath.of(StageLockFile)
    val lockLabel = stage.resolve(StageLockFile)
    Resource
      .make(
        AtomicFile
          .guard[F, Either[Throwable, SecureDirectoryStream[JPath]]](stage.toString)(
            openSecureDir(stage)
          )
          .flatMap {
            case Right(stream) => Async[F].pure(stream)
            case Left(err) =>
              StorageError.Io(stage.toString, err).raise[F, SecureDirectoryStream[JPath]]
          }
      )(stream => Async[F].blocking(Either.catchNonFatal(stream.close())).void)
      .flatMap { stream =>
        DatabaseOwnership
          .leaseUnderDir[F](stream, lockName, lockLabel, createFile = true)
          .evalMap {
            case Right(key) => Async[F].pure(key)
            case Left(DatabaseOwnership.LeaseProblem.Contended(_)) =>
              StorageError
                .Io(lockLabel.toString, new IOException(s"stage lock contended: $lockLabel"))
                .raise[F, Object]
            case Left(DatabaseOwnership.LeaseProblem.Missing(_)) =>
              StorageError
                .Io(lockLabel.toString, new NoSuchFileException(lockLabel.toString))
                .raise[F, Object]
            case Left(DatabaseOwnership.LeaseProblem.Io(_, cause)) =>
              StorageError.Io(lockLabel.toString, cause).raise[F, Object]
          }
      }

  private def publishStageName(
      parent: JPath,
      birthDir: JPath,
      prefix: String
  ): Either[Throwable, JPath] =
    val rng = new SecureRandom()
    @tailrec
    def attempt(remaining: Int): Either[Throwable, JPath] =
      val suffix = java.lang.Long.toUnsignedString(rng.nextLong())
      val target = parent.resolve(s"$prefix$suffix")
      Either.catchOnly[FileAlreadyExistsException](Files.move(birthDir, target)) match
        case Right(moved)             => Right(moved)
        case Left(_) if remaining > 0 => attempt(remaining - 1)
        case Left(err)                => Left(err)
    attempt(32)

  /** Create a temporary stage directory under `parent` with `prefix`:
    *   1. creates it under a non-sweepable birth prefix and retains an open `SecureDirectoryStream`
    *      so its directory inode `fileKey` stays pinned through removal;
    *   2. acquires its exclusive `.scarab-stage-lock` lease directly via
    *      [[DatabaseOwnership.leaseUnderDir]] on that open directory descriptor (before any lease
    *      exists, rollback removes only an empty verified birth directory, never draining);
    *   3. publishes it under `<prefix><digits>`;
    *   4. on release, drains the directory once through a fresh, verified descriptor (unlinking
    *      `.scarab-stage-lock` last) and removes the verified empty directory while both the
    *      retained directory descriptor and the POSIX lease remain held.
    *
    * When `suppressReleaseError` evaluates to `true` (e.g. after a Mithril payload directory has
    * already been committed to the destination), residual outer-stage cleanup errors are absorbed
    * as recoverable housekeeping.
    */
  def leasedStage[F[_]: Async](
      parent: JPath,
      prefix: String,
      suppressReleaseError: Option[F[Boolean]] = None
  )(using
      locks: DatabaseOwnership.Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, Path] =
    val F = Async[F]
    val lockName = JPath.of(StageLockFile)

    def rollbackEmptyBirth(
        cleaned: Ref[F, Boolean],
        dirRef: Ref[F, JPath],
        dirKey: Object,
        stageStream: SecureDirectoryStream[JPath]
    ): F[Unit] =
      cleaned.getAndSet(true).flatMap { already =>
        F.unlessA(already) {
          dirRef.get.flatMap { dir =>
            F.blocking {
              // Before a lease exists, never drain recursively: only remove a verified empty birth dir.
              val _ = Option(dir.getFileName).map { name =>
                withSecureDir(parent)(parentStream =>
                  removeVerifiedEmptyDir(parentStream, name, dirKey)
                )
              }
              val _ = Either.catchNonFatal(stageStream.close())
            }
          }
        }
      }

    def removeLeasedOnce(
        cleaned: Ref[F, Boolean],
        dirRef: Ref[F, JPath],
        dirKey: Object,
        stageStream: SecureDirectoryStream[JPath]
    ): F[Unit] =
      cleaned.getAndSet(true).flatMap { already =>
        F.unlessA(already) {
          dirRef.get.flatMap { dir =>
            val result: F[Either[Throwable, Unit]] = F.blocking {
              drainAndRemoveSecureDirectory(
                stageStream,
                Some(StageLockFile),
                () =>
                  Option(dir.getFileName) match
                    case None => Right(true)
                    case Some(name) =>
                      withSecureDir(parent)(parentStream =>
                        removeVerifiedEmptyDir(parentStream, name, dirKey)
                      ).flatten
              ).void
            }
            result.flatMap {
              case Right(()) => F.unit
              case Left(err) =>
                suppressReleaseError.getOrElse(F.pure(false)).flatMap {
                  case true  => F.unit
                  case false => StorageError.Io(dir.toString, err).raise[F, Unit]
                }
            }
          }
        }
      }

    for
      cleaned <- Resource.eval(Ref.of[F, Boolean](false))
      created <- Resource.make(
        AtomicFile
          .guard[F, Either[Throwable, (JPath, Object, SecureDirectoryStream[JPath])]](
            parent.toString
          ) {
            val dir = Files.createTempDirectory(parent, BirthPrefix)
            openSecureDir(dir)
              .flatMap { stream =>
                Either
                  .catchNonFatal(
                    stream
                      .getFileAttributeView(classOf[BasicFileAttributeView])
                      .readAttributes()
                      .fileKey()
                  )
                  .flatMap(requireKey(_, dir.toString))
                  .fold(
                    err =>
                      // Non-recursive empty-directory cleanup only; never drains an unknown dir.
                      val _ = Either.catchNonFatal(Files.deleteIfExists(dir))
                      val _ = Either.catchNonFatal(stream.close())
                      Left(err)
                    ,
                    key => Right((dir, key, stream))
                  )
              }
              .leftMap { err =>
                val _ = Either.catchNonFatal(Files.deleteIfExists(dir))
                err
              }
          }
          .flatMap {
            case Right((dir, key, stream)) =>
              Ref.of[F, JPath](dir).map(ref => (dir, ref, key, stream))
            case Left(err) =>
              StorageError
                .Io(parent.toString, err)
                .raise[F, (JPath, Ref[F, JPath], Object, SecureDirectoryStream[JPath])]
          }
      ) { case (_, dirRef, dirKey, stageStream) =>
        rollbackEmptyBirth(cleaned, dirRef, dirKey, stageStream)
      }
      (birthDir, dirRef, dirKey, stageStream) = created
      _ <- DatabaseOwnership
        .leaseUnderDir[F](
          stageStream,
          lockName,
          birthDir.resolve(StageLockFile),
          createFile = true
        )
        .evalMap {
          case Right(_) => F.unit
          case Left(DatabaseOwnership.LeaseProblem.Contended(_)) =>
            StorageError
              .Io(
                birthDir.toString,
                new IOException(s"fresh stage lock contended: ${birthDir.resolve(StageLockFile)}")
              )
              .raise[F, Unit]
          case Left(DatabaseOwnership.LeaseProblem.Missing(_)) =>
            StorageError
              .Io(
                birthDir.toString,
                new NoSuchFileException(birthDir.resolve(StageLockFile).toString)
              )
              .raise[F, Unit]
          case Left(DatabaseOwnership.LeaseProblem.Io(_, cause)) =>
            StorageError.Io(birthDir.toString, cause).raise[F, Unit]
        }
      // Once the lease is held, install the single leased-stage teardown inside the lease scope
      // so both `stageStream` and the POSIX lease stay held throughout draining and rmdir.
      _ <- Resource.onFinalize(removeLeasedOnce(cleaned, dirRef, dirKey, stageStream))
      finalDir <- Resource.eval(
        AtomicFile
          .guard[F, Either[Throwable, JPath]](parent.toString)(
            publishStageName(parent, birthDir, prefix)
          )
          .flatMap {
            case Right(moved) => dirRef.set(moved).as(moved)
            case Left(err)    => StorageError.Io(parent.toString, err).raise[F, JPath]
          }
      )
    yield Path.fromNioPath(finalDir)

  private def overlaps(candidate: JPath, excluded: JPath): Boolean =
    val normCand = candidate.toAbsolutePath.normalize()
    val normExcl = excluded.toAbsolutePath.normalize()
    normCand.startsWith(normExcl) || normExcl.startsWith(normCand)

  /** Collect every directory path traversed while resolving `path`, including directories exited
    * via `..`, symbolic links encountered along the way, and their resolved targets, so sweeps
    * preserve every directory needed to reach an explicitly selected input or database.
    */
  def protectedPaths(path: JPath): Vector[JPath] =
    val abs = path.toAbsolutePath
    val norm = abs.normalize()
    def segmentsOf(p: JPath): List[String] =
      (0 until p.getNameCount).map(i => p.getName(i).toString).toList

    @tailrec
    def trace(
        current: JPath,
        remaining: List[String],
        depth: Int,
        missing: Boolean,
        acc: Vector[JPath]
    ): Vector[JPath] =
      remaining match
        case Nil => acc :+ current.toAbsolutePath.normalize()
        case "." :: tail =>
          trace(current, tail, depth, missing, acc)
        case ".." :: tail =>
          // Record the directory being exited so `marked-stage/../file` keeps `marked-stage`.
          val nextAcc = acc :+ current.toAbsolutePath.normalize()
          val up = Option(current.getParent).getOrElse(current)
          trace(up, tail, depth, missing, nextAcc)
        case seg :: tail =>
          val cand = current.resolve(seg)
          if missing then trace(cand, tail, depth, missing = true, acc)
          else if Files.isSymbolicLink(cand) && depth < MaxSymlinkHops then
            val nextAcc = acc :+ cand.toAbsolutePath.normalize()
            Either.catchNonFatal(Files.readSymbolicLink(cand)) match
              case Left(_) => nextAcc :+ norm
              case Right(target) =>
                val targetSegs = segmentsOf(target)
                val nextBase =
                  if target.isAbsolute then Option(target.getRoot).getOrElse(current.getRoot)
                  else current
                trace(nextBase, targetSegs ::: tail, depth + 1, missing = false, nextAcc)
          else if Files.exists(cand, LinkOption.NOFOLLOW_LINKS) then
            val real =
              Either.catchNonFatal(cand.toRealPath(LinkOption.NOFOLLOW_LINKS)).getOrElse(cand)
            trace(real, tail, depth, missing = false, acc)
          else trace(cand, tail, depth, missing = true, acc)

    val traced = Option(abs.getRoot).fold(Vector(norm))(root =>
      trace(root, segmentsOf(abs), 0, missing = false, Vector(norm))
    )
    val real = Either.catchNonFatal(abs.toRealPath()).toOption
    (traced ++ real.toVector).distinct

  /** Sweep stale Scarab-leased staging directories under `parent` matching `shape`.
    *
    * A candidate is deleted only if:
    *   1. its name strictly matches `shape` (numeric suffix);
    *   2. it does not overlap any path in `exclude`;
    *   3. it is a real directory containing a regular `.scarab-stage-lock` file with non-null inode
    *      keys;
    *   4. opening the candidate descriptor-relatively via `SecureDirectoryStream` (verified
    *      `dirKey`) and acquiring an exclusive read-only-content POSIX lease on
    *      `.scarab-stage-lock` directly through `DatabaseOwnership.leaseUnderDir` succeeds with
    *      matching `lockKey` (single FD, no truncation/writes);
    *   5. draining the opened directory descriptor (unlinking `.scarab-stage-lock` last) and
    *      removing the verified empty directory complete while both the directory descriptor and
    *      the POSIX lease remain held.
    */
  def sweepLeased[F[_]: Async](
      parent: JPath,
      shape: StageMatch,
      exclude: Vector[JPath] = Vector.empty
  )(using
      locks: DatabaseOwnership.Locks[F],
      raise: Raise[F, StorageError]
  ): F[Unit] =
    val F = Async[F]
    val lockName = JPath.of(StageLockFile)
    def scan: F[Vector[Candidate]] =
      AtomicFile
        .guard[F, Either[Throwable, Vector[Candidate]]](parent.toString) {
          if !Files.exists(parent, LinkOption.NOFOLLOW_LINKS) then Right(Vector.empty)
          else if !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS) then Right(Vector.empty)
          else
            withSecureDir(parent) { parentStream =>
              parentStream
                .iterator()
                .asScala
                .flatMap { entry =>
                  Option(entry.getFileName).flatMap { entryName =>
                    val text = entryName.toString
                    if !matches(shape, text) then None
                    else if exclude.exists(overlaps(parent.resolve(entryName), _)) then None
                    else
                      openChildDir(parentStream, entryName, None) match
                        case Right(ChildOpen.Opened(childStream, dirKey)) =>
                          Using.resource(childStream) { sub =>
                            Either
                              .catchNonFatal(
                                sub
                                  .getFileAttributeView(
                                    lockName,
                                    classOf[BasicFileAttributeView],
                                    LinkOption.NOFOLLOW_LINKS
                                  )
                                  .readAttributes()
                              )
                              .toOption
                              .filter(_.isRegularFile)
                              .flatMap(attrs => Option(attrs.fileKey()))
                              .map(lockKey => Candidate(text, dirKey, lockKey))
                          }
                        case _ => None
                  }
                }
                .toVector
            }
        }
        .flatMap {
          case Right(candidates) => F.pure(candidates)
          case Left(err) => StorageError.Io(parent.toString, err).raise[F, Vector[Candidate]]
        }

    def deleteVerified(candidate: Candidate): F[Unit] =
      val childName = JPath.of(candidate.name)
      val childPath = parent.resolve(childName)
      val lockLabel = childPath.resolve(StageLockFile)
      // Open parent + verified child descriptor once, then lease `.scarab-stage-lock` directly
      // through `childStream` (single FD, no writes) and drain + remove while lease is held.
      val openedStreams = Resource.make(
        AtomicFile
          .guard[
            F,
            Either[Throwable, Option[
              (SecureDirectoryStream[JPath], SecureDirectoryStream[JPath], Object)
            ]]
          ](childPath.toString) {
            if !Files.exists(parent, LinkOption.NOFOLLOW_LINKS) then Right(None)
            else
              openSecureDir(parent).flatMap { parentStream =>
                openChildDir(parentStream, childName, Some(candidate.dirKey)) match
                  case Right(ChildOpen.Opened(childStream, dirKey)) =>
                    Right(Some((parentStream, childStream, dirKey)))
                  case Right(ChildOpen.Missing | ChildOpen.Refused) =>
                    val _ = Either.catchNonFatal(parentStream.close())
                    Right(None)
                  case Left(err) =>
                    val _ = Either.catchNonFatal(parentStream.close())
                    Left(err)
              }
          }
          .flatMap {
            case Right(found) => F.pure(found)
            case Left(err) =>
              StorageError
                .Io(childPath.toString, err)
                .raise[F, Option[
                  (SecureDirectoryStream[JPath], SecureDirectoryStream[JPath], Object)
                ]]
          }
      ) {
        case None => F.unit
        case Some((parentStream, childStream, _)) =>
          F.blocking {
            val _ = Either.catchNonFatal(childStream.close())
            val _ = Either.catchNonFatal(parentStream.close())
          }
      }

      openedStreams.use {
        case None => F.unit
        case Some((parentStream, childStream, dirKey)) =>
          DatabaseOwnership
            .leaseUnderDir[F](childStream, lockName, lockLabel, createFile = false)
            .use {
              case Left(DatabaseOwnership.LeaseProblem.Contended(_)) => F.unit
              case Left(DatabaseOwnership.LeaseProblem.Missing(_))   => F.unit
              case Left(DatabaseOwnership.LeaseProblem.Io(p, cause)) =>
                StorageError.Io(p.toString, cause).raise[F, Unit]
              case Right(lockedKey) if lockedKey != candidate.lockKey => F.unit
              case Right(_) =>
                AtomicFile
                  .guard[F, Either[Throwable, Boolean]](childPath.toString)(
                    drainAndRemoveSecureDirectory(
                      childStream,
                      Some(StageLockFile),
                      () => removeVerifiedEmptyDir(parentStream, childName, dirKey)
                    )
                  )
                  .flatMap {
                    case Right(_)  => F.unit
                    case Left(err) => StorageError.Io(childPath.toString, err).raise[F, Unit]
                  }
            }
      }

    scan.flatMap(_.traverse_(deleteVerified))
