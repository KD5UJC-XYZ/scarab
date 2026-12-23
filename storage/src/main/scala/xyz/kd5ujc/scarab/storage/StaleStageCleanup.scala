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
  SecureDirectoryStream,
  StandardCopyOption
}
import java.nio.file.attribute.{BasicFileAttributeView, BasicFileAttributes}
import java.security.SecureRandom
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.StorageError

/** Safe lifecycle and cleanup of Scarab-owned temporary staging and checkpoint directories.
  *
  * Every staging directory created through [[leasedStage]] is born under a non-sweepable name,
  * acquires an exclusive POSIX lease ([[DatabaseOwnership.leaseFileWithKey]]) on its regular
  * `.scarab-stage-lock` file, and is then atomically published under its `<prefix><digits>` name,
  * so no concurrent sweeper can ever observe an unleased stage during creation. On release, the
  * stage is removed once under its captured inode `fileKey` while the lease is still held, with
  * `.scarab-stage-lock` unlinked last so an interrupted teardown leaves the stage eligible for
  * recovery on the next run.
  *
  * Traversal and deletion use descriptor-relative `SecureDirectoryStream` operations
  * (`openat`/`fstatat`/`unlinkat` with `LinkOption.NOFOLLOW_LINKS`) and non-null inode `fileKey`
  * identity checks (failing closed if `SecureDirectoryStream` or inode keys are unavailable or if a
  * directory or lock inode changes).
  */
private[storage] object StaleStageCleanup:
  val StageLockFile = ".scarab-stage-lock"

  /** Closed set of staging-directory name shapes swept by Scarab. */
  enum StageMatch:
    case LedgerImport(dbName: String)
    case Mithril(destinationName: String)
    case SclsBase
    case SclsImport
    case SclsExport
    case SclsSort

  private final class OpenDir(
      val stream: SecureDirectoryStream[JPath],
      val iter: java.util.Iterator[JPath],
      val parent: Option[(SecureDirectoryStream[JPath], JPath)]
  )

  private final case class Candidate(
      name: String,
      dirKey: Object,
      lockKey: Object
  )

  private val BirthPrefix = ".scarab-init-"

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
  private def withSecureDir[A](
      dir: JPath
  )(use: SecureDirectoryStream[JPath] => A): Either[Throwable, A] =
    if !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) then
      Left(new NotDirectoryException(dir.toString))
    else
      Either.catchNonFatal(Files.newDirectoryStream(dir)).flatMap {
        case secure: SecureDirectoryStream[JPath] =>
          Either.catchNonFatal(Using.resource(secure)(use))
        case other =>
          val _ = Either.catchNonFatal(other.close())
          Left(new IOException(s"filesystem does not support SecureDirectoryStream: $dir"))
      }

  /** Open `childName` under `parentStream` with `O_NOFOLLOW`, verifying a non-null open-fd
    * `fileKey` (and matching `expectedKey` when given). Returns `Right(None)` if absent, not a real
    * directory, or identity changed.
    */
  private def openChildDir(
      parentStream: SecureDirectoryStream[JPath],
      childName: JPath,
      expectedKey: Option[Object]
  ): Either[Throwable, Option[(SecureDirectoryStream[JPath], Object)]] =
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
            case _: NoSuchFileException => Right(None)
            case err                    => Left(err)
          },
          preAttrs =>
            if !preAttrs.isDirectory then Right(None)
            else
              requireKey(preAttrs.fileKey(), childName.toString).flatMap { preKey =>
                if expectedKey.exists(_ != preKey) then Right(None)
                else
                  Either
                    .catchNonFatal(
                      parentStream.newDirectoryStream(childName, LinkOption.NOFOLLOW_LINKS)
                    )
                    .fold(
                      {
                        case _: NoSuchFileException | _: NotDirectoryException => Right(None)
                        case err                                               => Left(err)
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
                                Right(None)
                              else Right(Some((sub, actualKey)))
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
    * `SecureDirectoryStream` operations, verifying nested directory `fileKey` s, closing every
    * opened stream on iterator or I/O failure, and deferring any `deferRootFile` (such as
    * `.scarab-stage-lock`) until all other entries in `rootStream` have been deleted.
    *
    * Ownership of `rootStream` is transferred to this method (it always closes `rootStream`).
    */
  private def drainSecureDirectory(
      rootStream: SecureDirectoryStream[JPath],
      deferRootFile: Option[String]
  ): Either[Throwable, Unit] =
    def closeAll(frames: List[OpenDir]): Unit =
      frames.foreach(frame => Either.catchNonFatal(frame.stream.close()))

    @tailrec
    def loop(stack: List[OpenDir], deferred: Option[JPath]): Either[Throwable, Unit] =
      stack match
        case Nil => Right(())
        case top :: rest =>
          Either.catchNonFatal(top.iter.hasNext) match
            case Left(err) =>
              closeAll(stack)
              Left(err)
            case Right(false) =>
              val finishRoot: Either[Throwable, Unit] =
                if top.parent.isEmpty then
                  deferred.traverse_ { deferredName =>
                    Either
                      .catchNonFatal(top.stream.deleteFile(deferredName))
                      .recover { case _: NoSuchFileException => () }
                  }
                else Right(())
              val closed = finishRoot.flatMap(_ => Either.catchNonFatal(top.stream.close()))
              val removed = closed.flatMap { _ =>
                top.parent.traverse_ { case (parentStream, name) =>
                  Either
                    .catchNonFatal(parentStream.deleteDirectory(name))
                    .recover { case _: NoSuchFileException => () }
                }
              }
              removed match
                case Right(()) => loop(rest, if top.parent.isEmpty then None else deferred)
                case Left(err) =>
                  val _ = Either.catchNonFatal(top.stream.close())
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
                            openChildDir(top.stream, entryName, Option(attrs.fileKey())).map {
                              case None => stack
                              case Some((sub, _)) =>
                                new OpenDir(sub, sub.iterator(), Some((top.stream, entryName))) ::
                                  stack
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
          case None => Right(false)
          case Some((childStream, dirKey)) =>
            drainSecureDirectory(childStream, deferRootFile).flatMap(_ =>
              removeVerifiedEmptyDir(parentStream, childName, dirKey)
            )
        }
      }.flatten

  /** Hold an exclusive stage lease on `stage/.scarab-stage-lock` for the resource's lifetime,
    * returning the locked path and its inode `fileKey`.
    */
  def holdStageLease[F[_]: Async](stage: JPath)(using
      locks: DatabaseOwnership.Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, (JPath, Object)] =
    val lockPath = stage.resolve(StageLockFile)
    DatabaseOwnership
      .leaseFileWithKey[F](lockPath, createParent = false, createFile = true)
      .evalMap {
        case Right(locked @ (_, key)) =>
          Option(key) match
            case Some(_) => Async[F].pure(locked)
            case None =>
              StorageError
                .Io(
                  lockPath.toString,
                  new IOException(s"no inode fileKey for stage lock: $lockPath")
                )
                .raise[F, (JPath, Object)]
        case Left(DatabaseOwnership.LeaseProblem.Contended(_)) =>
          StorageError
            .Io(lockPath.toString, new IOException(s"stage lock contended: $lockPath"))
            .raise[F, (JPath, Object)]
        case Left(DatabaseOwnership.LeaseProblem.Missing(_)) =>
          StorageError
            .Io(lockPath.toString, new NoSuchFileException(lockPath.toString))
            .raise[F, (JPath, Object)]
        case Left(DatabaseOwnership.LeaseProblem.Io(_, cause)) =>
          StorageError.Io(lockPath.toString, cause).raise[F, (JPath, Object)]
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
      Either.catchOnly[FileAlreadyExistsException](
        Files.move(birthDir, target, StandardCopyOption.ATOMIC_MOVE)
      ) match
        case Right(moved)             => Right(moved)
        case Left(_) if remaining > 0 => attempt(remaining - 1)
        case Left(err)                => Left(err)
    attempt(32)

  /** Create a temporary stage directory under `parent` with `prefix`:
    *   1. creates it under a non-sweepable birth prefix and captures its inode `fileKey`;
    *   2. acquires its exclusive `.scarab-stage-lock` lease;
    *   3. atomically renames it to `<prefix><digits>` so concurrent sweepers never observe an
    *      unleased stage;
    *   4. on release, removes it once under its captured `fileKey` (unlinking `.scarab-stage-lock`
    *      last) while the lease is still held.
    */
  def leasedStage[F[_]: Async](parent: JPath, prefix: String)(using
      locks: DatabaseOwnership.Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, Path] =
    val F = Async[F]
    def removeOnce(cleaned: Ref[F, Boolean], dirRef: Ref[F, JPath], dirKey: Object): F[Unit] =
      cleaned.getAndSet(true).flatMap { already =>
        F.unlessA(already) {
          dirRef.get.flatMap { dir =>
            Option(dir.getFileName).traverse_ { name =>
              AtomicFile
                .guard[F, Either[Throwable, Boolean]](dir.toString)(
                  deleteChildDirectory(parent, name, Some(dirKey), Some(StageLockFile))
                )
                .flatMap {
                  case Right(_)  => F.unit
                  case Left(err) => StorageError.Io(dir.toString, err).raise[F, Unit]
                }
            }
          }
        }
      }

    for
      cleaned <- Resource.eval(Ref.of[F, Boolean](false))
      created <- Resource.make(
        AtomicFile
          .guard[F, Either[Throwable, (JPath, Object)]](parent.toString) {
            val dir = Files.createTempDirectory(parent, BirthPrefix)
            val key = Files
              .readAttributes(dir, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
              .fileKey()
            Option(key) match
              case Some(validKey) => Right((dir, validKey))
              case None =>
                val _ = Option(dir.getFileName).map(deleteChildDirectory(parent, _))
                Left(new IOException(s"filesystem does not provide inode fileKey: $dir"))
          }
          .flatMap {
            case Right((dir, key)) => Ref.of[F, JPath](dir).map(ref => (dir, ref, key))
            case Left(err) =>
              StorageError.Io(parent.toString, err).raise[F, (JPath, Ref[F, JPath], Object)]
          }
      ) { case (_, dirRef, dirKey) =>
        removeOnce(cleaned, dirRef, dirKey)
      }
      (birthDir, dirRef, dirKey) = created
      _ <- holdStageLease[F](birthDir)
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
      _ <- Resource.onFinalize(removeOnce(cleaned, dirRef, dirKey))
    yield Path.fromNioPath(finalDir)

  private def overlaps(candidate: JPath, excluded: JPath): Boolean =
    val normCand = candidate.toAbsolutePath.normalize()
    val normExcl = excluded.toAbsolutePath.normalize()
    normCand.startsWith(normExcl) || normExcl.startsWith(normCand)

  /** Resolve `path` to its canonical real path if it exists, or its normalized absolute path. */
  def realOrNormalized(path: JPath): JPath =
    Either.catchNonFatal(path.toRealPath()).getOrElse(path.toAbsolutePath.normalize())

  /** Sweep stale Scarab-leased staging directories under `parent` matching `shape`.
    *
    * A candidate is deleted only if:
    *   1. its name strictly matches `shape` (numeric temp-directory suffix);
    *   2. it does not overlap any path in `exclude` (such as explicit import inputs or cached
    *      Mithril inputs);
    *   3. it is a real directory containing a regular `.scarab-stage-lock` file with non-null inode
    *      keys;
    *   4. acquiring an exclusive non-creating lease (`leaseFileWithKey`) on `.scarab-stage-lock`
    *      succeeds (confirming no live owner holds it across this JVM, other processes, or other
    *      containers sharing the filesystem);
    *   5. both the directory inode and the lock-file inode match the held lease key and inspected
    *      `fileKey` when opened descriptor-relatively via `SecureDirectoryStream`;
    *   6. `.scarab-stage-lock` is unlinked last so an interrupted sweep stays recoverable.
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
                      openChildDir(parentStream, entryName, None).toOption.flatten.flatMap {
                        case (childStream, dirKey) =>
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
                      }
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
      val childPath = parent.resolve(candidate.name)
      val lockPath = childPath.resolve(StageLockFile)
      DatabaseOwnership
        .leaseFileWithKey[F](lockPath, createParent = false, createFile = false)
        .use {
          case Left(DatabaseOwnership.LeaseProblem.Contended(_)) => F.unit
          case Left(DatabaseOwnership.LeaseProblem.Missing(_))   => F.unit
          case Left(DatabaseOwnership.LeaseProblem.Io(p, cause)) =>
            StorageError.Io(p.toString, cause).raise[F, Unit]
          case Right((_, lockedKey)) =>
            AtomicFile
              .guard[F, Either[Throwable, Unit]](childPath.toString) {
                requireKey(lockedKey, lockPath.toString).flatMap { verifiedLockKey =>
                  if verifiedLockKey != candidate.lockKey then Right(())
                  else
                    withSecureDir(parent) { parentStream =>
                      val childName = JPath.of(candidate.name)
                      openChildDir(parentStream, childName, Some(candidate.dirKey)).flatMap {
                        case None => Right(())
                        case Some((childStream, dirKey)) =>
                          val lockMatches = Either
                            .catchNonFatal(
                              childStream
                                .getFileAttributeView(
                                  lockName,
                                  classOf[BasicFileAttributeView],
                                  LinkOption.NOFOLLOW_LINKS
                                )
                                .readAttributes()
                            )
                            .fold(
                              {
                                case _: NoSuchFileException => Right(false)
                                case err                    => Left(err)
                              },
                              attrs =>
                                if !attrs.isRegularFile then Right(false)
                                else
                                  requireKey(attrs.fileKey(), lockPath.toString)
                                    .map(_ == verifiedLockKey)
                            )
                          lockMatches match
                            case Left(err) =>
                              val _ = Either.catchNonFatal(childStream.close())
                              Left(err)
                            case Right(false) =>
                              val _ = Either.catchNonFatal(childStream.close())
                              Right(())
                            case Right(true) =>
                              drainSecureDirectory(childStream, Some(StageLockFile)).flatMap(_ =>
                                removeVerifiedEmptyDir(parentStream, childName, dirKey).void
                              )
                      }
                    }.flatten
                }
              }
              .flatMap {
                case Right(()) => F.unit
                case Left(err) => StorageError.Io(childPath.toString, err).raise[F, Unit]
              }
        }

    scan.flatMap(_.traverse_(deleteVerified))
