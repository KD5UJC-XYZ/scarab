// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Ref, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.{
  FileAlreadyExistsException,
  Files,
  LinkOption,
  NoSuchFileException,
  NotDirectoryException,
  Path as JPath,
  SecureDirectoryStream,
  StandardOpenOption
}
import java.nio.file.attribute.BasicFileAttributeView
import java.security.SecureRandom
import java.util.{Arrays, Set as JSet}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.StorageError

/** Safe lifecycle and cleanup of Scarab-owned temporary staging and checkpoint directories.
  *
  * Every staging directory created through [[leasedStage]] is born under a non-sweepable name,
  * retains an open `SecureDirectoryStream` on the stage directory so its directory inode cannot be
  * recycled while alive, acquires an exclusive POSIX lease ([[DatabaseOwnership.leaseFileWithKey]])
  * stamped with a random 128-bit token on `.scarab-stage-lock`, and is then published under its
  * `<prefix><digits>` name with no-replace `Files.move`. On release, the stage is drained once
  * through its retained `SecureDirectoryStream` after verifying `.scarab-stage-lock` carries the
  * held lease's token and inode key, unlinking `.scarab-stage-lock` last so an interrupted teardown
  * stays recoverable.
  *
  * Sweeps verify a freshly stamped 128-bit token through `SecureDirectoryStream.newByteChannel`
  * (`openat(dirfd, ".scarab-stage-lock", O_RDONLY | O_NOFOLLOW)`) so the locked `FileChannel` and
  * the opened stage directory are provably bound to the same inode, failing closed if
  * `SecureDirectoryStream` or inode keys are unavailable or if any directory or lock inode changes.
  */
private[storage] object StaleStageCleanup:
  val StageLockFile = ".scarab-stage-lock"
  private val TokenBytes = 16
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

  private def randomToken(): Array[Byte] =
    val bytes = new Array[Byte](TokenBytes)
    new SecureRandom().nextBytes(bytes)
    bytes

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
    * `fileKey` (and matching `expectedKey` when given). Distinguishes absence
    * ([[ChildOpen.Missing]]) from non-directory or identity mismatch ([[ChildOpen.Refused]]).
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

  /** Verify `childStream/.scarab-stage-lock` is a regular file matching `expectedLockKey` and
    * carrying `expectedToken`, opened descriptor-relatively via
    * `SecureDirectoryStream.newByteChannel` (`openat` with `O_NOFOLLOW`).
    */
  private def verifyStageMarker(
      childStream: SecureDirectoryStream[JPath],
      expectedLockKey: Object,
      expectedToken: Array[Byte],
      label: String
  ): Either[Throwable, Boolean] =
    val lockName = JPath.of(StageLockFile)
    Either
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
            requireKey(attrs.fileKey(), label).flatMap { key =>
              if key != expectedLockKey then Right(false)
              else
                val readOptions =
                  JSet.of[java.nio.file.OpenOption](
                    StandardOpenOption.READ,
                    LinkOption.NOFOLLOW_LINKS
                  )
                Either
                  .catchNonFatal(
                    Using.resource(childStream.newByteChannel(lockName, readOptions)) { ch =>
                      val buf = ByteBuffer.allocate(expectedToken.length + 1)
                      @tailrec
                      def readAll(): Unit =
                        if buf.hasRemaining && ch.read(buf) >= 0 then readAll()
                      readAll()
                      buf.flip()
                      if buf.remaining() != expectedToken.length then false
                      else
                        val actual = new Array[Byte](expectedToken.length)
                        buf.get(actual)
                        Arrays.equals(actual, expectedToken)
                    }
                  )
                  .recover { case _: NoSuchFileException => false }
            }
      )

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
    * `SecureDirectoryStream` operations, verifying nested directory `fileKey` s before descending
    * and before nested `deleteDirectory`, aborting with the root marker intact if a nested child's
    * identity changes, closing every opened stream on iterator or I/O failure, and deferring any
    * `deferRootFile` (such as `.scarab-stage-lock`) until all other entries in `rootStream` have
    * been deleted.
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
                top.parent.traverse_ { case (parentStream, name, nestedKey) =>
                  removeVerifiedEmptyDir(parentStream, name, nestedKey).flatMap {
                    case true => Right(())
                    case false =>
                      Left(
                        new IOException(
                          s"nested directory identity changed before removal: $name"
                        )
                      )
                  }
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
            drainSecureDirectory(childStream, deferRootFile).flatMap(_ =>
              removeVerifiedEmptyDir(parentStream, childName, dirKey)
            )
        }
      }.flatten

  /** Hold an exclusive stage lease on `stage/.scarab-stage-lock` for the resource's lifetime,
    * stamping a fresh 128-bit verification token through the locked channel and returning the
    * locked path, its inode `fileKey`, and the token.
    */
  def holdStageLease[F[_]: Async](stage: JPath)(using
      locks: DatabaseOwnership.Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, (JPath, Object, Array[Byte])] =
    val lockPath = stage.resolve(StageLockFile)
    val token = randomToken()
    DatabaseOwnership
      .leaseFileWithKey[F](
        lockPath,
        createParent = false,
        createFile = true,
        stampToken = Some(token)
      )
      .evalMap {
        case Right((locked, key)) =>
          Option(key) match
            case Some(validKey) => Async[F].pure((locked, validKey, token))
            case None =>
              StorageError
                .Io(
                  lockPath.toString,
                  new IOException(s"no inode fileKey for stage lock: $lockPath")
                )
                .raise[F, (JPath, Object, Array[Byte])]
        case Left(DatabaseOwnership.LeaseProblem.Contended(_)) =>
          StorageError
            .Io(lockPath.toString, new IOException(s"stage lock contended: $lockPath"))
            .raise[F, (JPath, Object, Array[Byte])]
        case Left(DatabaseOwnership.LeaseProblem.Missing(_)) =>
          StorageError
            .Io(lockPath.toString, new NoSuchFileException(lockPath.toString))
            .raise[F, (JPath, Object, Array[Byte])]
        case Left(DatabaseOwnership.LeaseProblem.Io(_, cause)) =>
          StorageError.Io(lockPath.toString, cause).raise[F, (JPath, Object, Array[Byte])]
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
      // No REPLACE_EXISTING and no ATOMIC_MOVE: Java's Files.move contract guarantees
      // FileAlreadyExistsException rather than replacing an existing empty directory.
      Either.catchOnly[FileAlreadyExistsException](Files.move(birthDir, target)) match
        case Right(moved)             => Right(moved)
        case Left(_) if remaining > 0 => attempt(remaining - 1)
        case Left(err)                => Left(err)
    attempt(32)

  /** Create a temporary stage directory under `parent` with `prefix`:
    *   1. creates it under a non-sweepable birth prefix and retains an open `SecureDirectoryStream`
    *      on it so its directory inode `fileKey` cannot be recycled while alive;
    *   2. acquires its exclusive `.scarab-stage-lock` lease stamped with a 128-bit token;
    *   3. publishes it under `<prefix><digits>` with no-replace `Files.move`;
    *   4. on release, verifies `.scarab-stage-lock` against the held token and key, drains the
    *      retained directory descriptor (unlinking `.scarab-stage-lock` last), and removes the
    *      verified empty directory once while the lease is still held.
    *
    * When `suppressReleaseError` evaluates to `true` (e.g. after a Mithril payload directory has
    * already been published to the destination), residual outer-stage cleanup errors are absorbed
    * as recoverable housekeeping so a committed publication is never reported as failed.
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
    def removeOnce(
        cleaned: Ref[F, Boolean],
        dirRef: Ref[F, JPath],
        dirKey: Object,
        stageStream: SecureDirectoryStream[JPath],
        leaseProof: Option[(Object, Array[Byte])]
    ): F[Unit] =
      cleaned.getAndSet(true).flatMap { already =>
        F.unlessA(already) {
          val doRemove = dirRef.get.flatMap { dir =>
            val result: F[Either[Throwable, Unit]] = F.blocking {
              val checked = leaseProof match
                case None => Right(true)
                case Some((lockKey, token)) =>
                  verifyStageMarker(stageStream, lockKey, token, dir.toString)
              checked match
                case Left(err) =>
                  val _ = Either.catchNonFatal(stageStream.close())
                  Left(err)
                case Right(false) =>
                  val _ = Either.catchNonFatal(stageStream.close())
                  Right(())
                case Right(true) =>
                  drainSecureDirectory(stageStream, Some(StageLockFile)).flatMap { _ =>
                    Option(dir.getFileName).traverse_ { name =>
                      withSecureDir(parent)(parentStream =>
                        removeVerifiedEmptyDir(parentStream, name, dirKey).void
                      ).flatten
                    }
                  }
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
          doRemove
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
            val opened = openSecureDir(dir).flatMap { stream =>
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
                    val _ = Either.catchNonFatal(stream.close())
                    val _ = Option(dir.getFileName).map(deleteChildDirectory(parent, _))
                    Left(err)
                  ,
                  key => Right((dir, key, stream))
                )
            }
            opened match
              case Left(err) =>
                val _ = Option(dir.getFileName).map(deleteChildDirectory(parent, _))
                Left(err)
              case right => right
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
        removeOnce(cleaned, dirRef, dirKey, stageStream, None)
      }
      (birthDir, dirRef, dirKey, stageStream) = created
      lease <- holdStageLease[F](birthDir)
      (_, lockKey, token) = lease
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
      _ <- Resource.onFinalize(
        removeOnce(cleaned, dirRef, dirKey, stageStream, Some((lockKey, token)))
      )
    yield Path.fromNioPath(finalDir)

  private def overlaps(candidate: JPath, excluded: JPath): Boolean =
    val normCand = candidate.toAbsolutePath.normalize()
    val normExcl = excluded.toAbsolutePath.normalize()
    normCand.startsWith(normExcl) || normExcl.startsWith(normCand)

  /** Collect every normalized path traversed while resolving `path` (including symlink entries
    * themselves as well as their resolved targets), so sweeps protect every directory needed to
    * reach an explicitly selected input as well as the input's canonical location.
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
          val up = Option(current.getParent).getOrElse(current)
          trace(up, tail, depth, missing, acc)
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
    *   4. acquiring an exclusive non-creating lease (`leaseFileWithKey`) stamped with a fresh
    *      128-bit token on `.scarab-stage-lock` succeeds;
    *   5. reopening the candidate descriptor-relatively via `SecureDirectoryStream` verifies its
    *      directory `fileKey` and verifies `.scarab-stage-lock` carries the freshly stamped 128-bit
    *      token and lock `fileKey` (proving the held `FileLock` covers this exact inode);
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
      val childPath = parent.resolve(candidate.name)
      val lockPath = childPath.resolve(StageLockFile)
      val token = randomToken()
      DatabaseOwnership
        .leaseFileWithKey[F](
          lockPath,
          createParent = false,
          createFile = false,
          stampToken = Some(token)
        )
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
                        case ChildOpen.Missing | ChildOpen.Refused => Right(())
                        case ChildOpen.Opened(childStream, dirKey) =>
                          verifyStageMarker(
                            childStream,
                            verifiedLockKey,
                            token,
                            lockPath.toString
                          ) match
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
