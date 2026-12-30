// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{Async, Concurrent, Ref, Resource, Sync}
import cats.effect.std.Semaphore
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.io.IOException
import java.nio.channels.{FileChannel, FileLock, OverlappingFileLockException}
import java.nio.file.{
  Files,
  LinkOption,
  NoSuchFileException,
  OpenOption,
  Path as JPath,
  SecureDirectoryStream,
  StandardOpenOption
}
import java.nio.file.attribute.{BasicFileAttributeView, BasicFileAttributes}
import scala.annotation.tailrec
import xyz.kd5ujc.scarab.ledger.StorageError

/** One offline writer or follower owns a database. The stable lock inode is beside the database, so
  * refusing an import does not add anything to its contents. It is never unlinked: another process
  * may already have opened the same inode while waiting for its owner to finish.
  */
object DatabaseOwnership:
  /** Process-wide coordination of database lease inodes, allocated once at the process entry point
    * and passed to every [[DatabaseOwnership.resource]] call (EFF-4: owned in a `Resource`, never
    * singleton state, mirroring [[LeiosStoreLocks]]).
    *
    * On Linux/POSIX, `fcntl(F_SETLK)` record locks belong to the process per inode, and closing ANY
    * file descriptor to an inode drops all `F_SETLK` locks held by the process on that inode.
    * Serializing the brief non-blocking admission and release sections on `gate` and tracking
    * active lock `fileKey` s in `active` prevents a refused probe (on the same DB or an ancestor)
    * from opening and closing a second descriptor on an already-locked inode.
    */
  final class Locks[F[_]] private (
      gate: Semaphore[F],
      active: Ref[F, Set[Object]]
  ):
    private[storage] def serialized[A](body: Set[Object] => F[(Set[Object], A)])(using
        F: Concurrent[F]
    ): F[A] =
      gate.permit.use { _ =>
        for
          current <- active.get
          (next, result) <- body(current)
          _ <- active.set(next)
        yield result
      }

  object Locks:
    /** A process's instance, holding no lease yet. */
    def make[F[_]: Concurrent]: F[Locks[F]] =
      (Semaphore[F](1), Ref.of[F, Set[Object]](Set.empty)).mapN(new Locks(_, _))

    /** [[make]] as a resource, for a process that builds its services as resources. */
    def resource[F[_]: Concurrent]: Resource[F, Locks[F]] = Resource.eval(make[F])

  /** Why no file system would follow a path. */
  private[storage] enum Unfollowed:
    /** `segment`, `.` or `..`, asked of `at`, which does not exist. */
    case Missing(at: JPath, segment: String)
    case NotADirectory(at: JPath)
    case TooManyLinks(at: JPath)

    def cause: IOException = this match
      case Missing(at, segment) =>
        new IOException(s"cannot traverse '$segment' from missing path: $at")
      case NotADirectory(at) => new IOException(s"not a directory: $at")
      case TooManyLinks(at)  => new IOException(s"too many symlinks: $at")

  /** Resolve a database path left-to-right with POSIX filesystem semantics: symlinks are expanded
    * before interpreting any following `..`, traversal of `..` or child segments through a
    * non-directory or missing component is refused, symlink loops are refused, and missing trailing
    * components are preserved so callers can create a fresh database directory.
    */
  def resolve[F[_]: Sync](db: Path)(using Raise[F, StorageError]): F[Path] =
    AtomicFile
      .guard[F, Either[Unfollowed, JPath]](db.toString)(followed(db.toNioPath))
      .flatMap(
        _.fold(
          why => StorageError.Io(db.toString, why.cause).raise[F, Path],
          resolved => Sync[F].pure(Path.fromNioPath(resolved))
        )
      )

  /** [[resolve]] of `path`, an action of the operating system that throws what the file system
    * does.
    */
  private[storage] def followed(path: JPath): Either[Unfollowed, JPath] =
    val maxSymlinkDepth = 40

    def segmentsOf(p: JPath): List[String] =
      (0 until p.getNameCount).map(i => p.getName(i).toString).toList

    @tailrec
    def step(
        current: JPath,
        remaining: List[String],
        depth: Int,
        missing: Boolean
    ): Either[Unfollowed, JPath] =
      remaining match
        case Nil => Right(current)
        case "." :: tail =>
          if missing then Left(Unfollowed.Missing(current, "."))
          else if !Files.isDirectory(current) then Left(Unfollowed.NotADirectory(current))
          else step(current, tail, depth, missing = false)
        case ".." :: tail =>
          if missing then Left(Unfollowed.Missing(current, ".."))
          else if !Files.isDirectory(current) then Left(Unfollowed.NotADirectory(current))
          else step(Option(current.getParent).getOrElse(current), tail, depth, missing = false)
        case seg :: tail =>
          if !missing && !Files.isDirectory(current) then Left(Unfollowed.NotADirectory(current))
          else if missing then step(current.resolve(seg), tail, depth, missing = true)
          else
            val cand = current.resolve(seg)
            if Files.isSymbolicLink(cand) then
              if depth >= maxSymlinkDepth then Left(Unfollowed.TooManyLinks(cand))
              else
                val target = Files.readSymbolicLink(cand)
                val targetSegs = segmentsOf(target)
                if target.isAbsolute then
                  step(
                    Option(target.getRoot).getOrElse(current.getRoot),
                    targetSegs ::: tail,
                    depth + 1,
                    missing = false
                  )
                else step(current, targetSegs ::: tail, depth + 1, missing = false)
            else if Files.exists(cand, LinkOption.NOFOLLOW_LINKS) then
              step(cand.toRealPath(LinkOption.NOFOLLOW_LINKS), tail, depth, missing = false)
            else step(cand, tail, depth, missing = true)

    val absolute = path.toAbsolutePath
    step(absolute.getRoot, segmentsOf(absolute), 0, missing = false)

  /** Outcome of a failed [[leaseFile]] acquisition, translated to a domain error by the caller
    * ([[StorageError]] for databases, [[xyz.kd5ujc.scarab.ledger.ForgeError]] for KES keys).
    */
  enum LeaseProblem:
    case Contended(lockPath: JPath)
    case Missing(lockPath: JPath)
    case Io(lockPath: JPath, cause: Throwable)

  /** Acquire an exclusive POSIX lease on `lockFile`, coordinating with ancestor sibling deletion
    * locks (`.<ancestor>.scarab-lock`) and process-local [[Locks]] so:
    *   - an active ancestor deletion guard blocks first-time lease creation atomically before the
    *     lock file is opened;
    *   - a same-JVM second probe never opens and closes a second descriptor on an already-leased
    *     inode (preventing Linux `fcntl(F_SETLK)` from dropping the live lock).
    */
  def leaseFile[F[_]: Async](
      lockFile: JPath,
      createParent: Boolean,
      createFile: Boolean = true
  )(using locks: Locks[F]): Resource[F, Either[LeaseProblem, JPath]] =
    val F = Async[F]
    @tailrec
    def ancestorLocks(cur: JPath, acc: List[JPath]): List[JPath] =
      Option(cur.getParent) match
        case None => acc.reverse
        case Some(p) =>
          val next = Option(cur.getFileName) match
            case Some(name) => p.resolve(s".$name.scarab-lock") :: acc
            case None       => acc
          ancestorLocks(p, next)

    @tailrec
    def existingRealParent(cur: JPath): Option[JPath] =
      if Files.exists(cur) then Either.catchNonFatal(cur.toRealPath()).toOption
      else
        Option(cur.getParent) match
          case None    => None
          case Some(p) => existingRealParent(p)

    def releaseHeldAncestors(held: List[(FileChannel, FileLock)]): Unit =
      held.foreach { case (ch, lk) =>
        val _ = Either.catchNonFatal(lk.release())
        val _ = Either.catchNonFatal(ch.close())
      }

    def acquireAncestors(
        paths: List[JPath],
        active: Set[Object]
    ): Either[LeaseProblem, (List[(FileChannel, FileLock)], Set[JPath], Set[Object], Set[JPath])] =
      @tailrec
      def loop(
          rem: List[JPath],
          held: List[(FileChannel, FileLock)],
          heldPaths: Set[JPath],
          heldKeys: Set[Object],
          absent: Set[JPath]
      ): Either[
        LeaseProblem,
        (List[(FileChannel, FileLock)], Set[JPath], Set[Object], Set[JPath])
      ] =
        rem match
          case Nil => Right((held, heldPaths, heldKeys, absent))
          case ancLock :: tail =>
            if !Files.exists(ancLock, LinkOption.NOFOLLOW_LINKS) then
              loop(tail, held, heldPaths, heldKeys, absent + ancLock)
            else if !Files.isRegularFile(ancLock, LinkOption.NOFOLLOW_LINKS) then
              releaseHeldAncestors(held)
              Left(
                LeaseProblem.Io(
                  ancLock,
                  new IOException(s"database lock path is not a regular file: $ancLock")
                )
              )
            else
              val keyRes = Either.catchNonFatal(
                Files
                  .readAttributes(ancLock, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
                  .fileKey()
              )
              keyRes match
                case Left(_: NoSuchFileException) =>
                  loop(tail, held, heldPaths, heldKeys, absent + ancLock)
                case Left(e) =>
                  releaseHeldAncestors(held)
                  Left(LeaseProblem.Io(ancLock, e))
                case Right(ancKey) if active.contains(ancKey) =>
                  // Already leased exclusively by this JVM; refuse without opening/closing a
                  // second FD that would drop the existing POSIX F_SETLK lock on Linux.
                  releaseHeldAncestors(held)
                  Left(LeaseProblem.Contended(lockFile))
                case Right(ancKey) if heldKeys.contains(ancKey) =>
                  // Same inode already locked via another symlink spelling; do not re-open/close.
                  loop(tail, held, heldPaths + ancLock, heldKeys, absent)
                case Right(ancKey) =>
                  val openRes: Either[LeaseProblem, Option[(FileChannel, FileLock)]] = Either
                    .catchNonFatal(
                      FileChannel.open(ancLock, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
                    )
                    .fold(
                      {
                        case _: NoSuchFileException =>
                          Right(None)
                        case e =>
                          Left(LeaseProblem.Io(ancLock, e))
                      },
                      ch =>
                        Either
                          .catchNonFatal {
                            if !Files.isRegularFile(ancLock, LinkOption.NOFOLLOW_LINKS) then
                              val _ = Either.catchNonFatal(ch.close())
                              Left(
                                LeaseProblem.Io(
                                  ancLock,
                                  new IOException(
                                    s"database lock path is not a regular file: $ancLock"
                                  )
                                )
                              )
                            else
                              Either
                                .catchOnly[OverlappingFileLockException](
                                  ch.tryLock(0L, Long.MaxValue, true)
                                )
                                .fold(_ => None, Option(_)) match
                                case Some(shared) => Right(Some((ch, shared)))
                                case None =>
                                  val _ = Either.catchNonFatal(ch.close())
                                  Left(LeaseProblem.Contended(lockFile))
                          }
                          .leftMap { e =>
                            val _ = Either.catchNonFatal(ch.close())
                            LeaseProblem.Io(ancLock, e)
                          }
                          .flatten
                    )
                  openRes match
                    case Left(err) =>
                      releaseHeldAncestors(held)
                      Left(err)
                    case Right(None) =>
                      loop(tail, held, heldPaths, heldKeys, absent + ancLock)
                    case Right(Some(pair)) =>
                      loop(tail, pair :: held, heldPaths + ancLock, heldKeys + ancKey, absent)
      loop(paths, Nil, Set.empty, Set.empty, Set.empty)

    @tailrec
    def attemptAcquire(
        rawParent: JPath,
        lockName: JPath,
        active: Set[Object],
        retriesLeft: Int
    ): Either[LeaseProblem, (JPath, FileChannel, FileLock, Object)] =
      // Hold shared locks on all existing ancestor sibling leases (both caller spelling and
      // canonical real-path spelling, deduplicated by inode fileKey) across directory creation,
      // `FileChannel.open(lock)`, and `channel.tryLock()` so teardown cannot unlink or replace
      // `lock` during admission and an unlocked persistent lock behind a symlink never triggers
      // spurious retries.
      val initialAncestors = (
        ancestorLocks(rawParent, Nil) ++
          existingRealParent(rawParent).toList.flatMap(ancestorLocks(_, Nil))
      ).distinct
      acquireAncestors(initialAncestors, active) match
        case Left(err) => Left(err)
        case Right((heldAnc, heldPaths, heldKeys, absentPaths)) =>
          enum StepResult:
            case Acquired(path: JPath, ch: FileChannel, lk: FileLock, key: Object)
            case Retry
            case Failed(err: LeaseProblem)

          val step: StepResult = Either
            .catchNonFatal {
              if createParent then Files.createDirectories(rawParent)
              val parent = rawParent.toRealPath()
              val lock = parent.resolve(lockName)
              val preCheck: Either[LeaseProblem, Option[Object]] =
                if !Files.exists(lock, LinkOption.NOFOLLOW_LINKS) then
                  if createFile then Right(None)
                  else Left(LeaseProblem.Missing(lock))
                else if !Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS) then
                  if !createFile && !Files.exists(lock, LinkOption.NOFOLLOW_LINKS) then
                    Left(LeaseProblem.Missing(lock))
                  else
                    Left(
                      LeaseProblem.Io(
                        lock,
                        new IOException(s"database lock path is not a regular file: $lock")
                      )
                    )
                else
                  Either
                    .catchNonFatal(
                      Files
                        .readAttributes(
                          lock,
                          classOf[BasicFileAttributes],
                          LinkOption.NOFOLLOW_LINKS
                        )
                        .fileKey()
                    )
                    .fold(
                      {
                        case _: NoSuchFileException if !createFile =>
                          Left(LeaseProblem.Missing(lock))
                        case e => Left(LeaseProblem.Io(lock, e))
                      },
                      preKey =>
                        if active.contains(preKey) then Left(LeaseProblem.Contended(lockFile))
                        else Right(Some(preKey))
                    )

              preCheck match
                case Left(err)        => StepResult.Failed(err)
                case Right(preKeyOpt) =>
                  // Open O_RDWR | (optional O_CREAT) | O_NOFOLLOW so symlinks fail atomically in
                  // the kernel and a racing FIFO cannot block waiting for a reader.
                  val openChannel: Either[LeaseProblem, FileChannel] = Either
                    .catchNonFatal {
                      if createFile then
                        FileChannel.open(
                          lock,
                          StandardOpenOption.CREATE,
                          StandardOpenOption.READ,
                          StandardOpenOption.WRITE,
                          LinkOption.NOFOLLOW_LINKS
                        )
                      else
                        FileChannel.open(
                          lock,
                          StandardOpenOption.READ,
                          StandardOpenOption.WRITE,
                          LinkOption.NOFOLLOW_LINKS
                        )
                    }
                    .leftMap {
                      case _: NoSuchFileException if !createFile => LeaseProblem.Missing(lock)
                      case e                                     => LeaseProblem.Io(lock, e)
                    }
                  openChannel match
                    case Left(err) => StepResult.Failed(err)
                    case Right(channel) =>
                      Either
                        .catchNonFatal {
                          if !Files.isRegularFile(lock, LinkOption.NOFOLLOW_LINKS) then
                            val _ = Either.catchNonFatal(channel.close())
                            if !createFile && !Files.exists(lock, LinkOption.NOFOLLOW_LINKS) then
                              StepResult.Failed(LeaseProblem.Missing(lock))
                            else
                              StepResult.Failed(
                                LeaseProblem.Io(
                                  lock,
                                  new IOException(
                                    s"database lock path is not a regular file: $lock"
                                  )
                                )
                              )
                          else
                            Either
                              .catchOnly[OverlappingFileLockException](channel.tryLock())
                              .fold(_ => None, Option(_)) match
                              case None =>
                                val _ = Either.catchNonFatal(channel.close())
                                StepResult.Failed(LeaseProblem.Contended(lockFile))
                              case Some(lease) =>
                                val newlyMaterialized =
                                  (absentPaths ++ ancestorLocks(parent, Nil).filterNot(heldPaths))
                                    .exists { p =>
                                      Files.exists(p, LinkOption.NOFOLLOW_LINKS) &&
                                      Either
                                        .catchNonFatal(
                                          Files
                                            .readAttributes(
                                              p,
                                              classOf[BasicFileAttributes],
                                              LinkOption.NOFOLLOW_LINKS
                                            )
                                            .fileKey()
                                        )
                                        .fold(_ => true, k => !heldKeys.contains(k))
                                    }
                                if newlyMaterialized then
                                  val _ = Either.catchNonFatal(lease.release())
                                  val _ = Either.catchNonFatal(channel.close())
                                  StepResult.Retry
                                else if !Files.exists(lock, LinkOption.NOFOLLOW_LINKS) then
                                  val _ = Either.catchNonFatal(lease.release())
                                  val _ = Either.catchNonFatal(channel.close())
                                  StepResult.Failed(
                                    if !createFile then LeaseProblem.Missing(lock)
                                    else LeaseProblem.Contended(lockFile)
                                  )
                                else
                                  val postKey = Files
                                    .readAttributes(
                                      lock,
                                      classOf[BasicFileAttributes],
                                      LinkOption.NOFOLLOW_LINKS
                                    )
                                    .fileKey()
                                  if preKeyOpt.exists(_ != postKey) || active.contains(postKey) then
                                    val _ = Either.catchNonFatal(lease.release())
                                    val _ = Either.catchNonFatal(channel.close())
                                    StepResult.Failed(LeaseProblem.Contended(lockFile))
                                  else StepResult.Acquired(lock, channel, lease, postKey)
                        }
                        .fold(
                          {
                            case _: NoSuchFileException if !createFile =>
                              val _ = Either.catchNonFatal(channel.close())
                              StepResult.Failed(LeaseProblem.Missing(lock))
                            case e =>
                              val _ = Either.catchNonFatal(channel.close())
                              StepResult.Failed(LeaseProblem.Io(lock, e))
                          },
                          identity
                        )
            }
            .fold(
              {
                case _: NoSuchFileException if !createFile =>
                  StepResult.Failed(LeaseProblem.Missing(lockFile))
                case e => StepResult.Failed(LeaseProblem.Io(lockFile, e))
              },
              identity
            )

          releaseHeldAncestors(heldAnc)
          step match
            case StepResult.Acquired(p, ch, lk, key) => Right((p, ch, lk, key))
            case StepResult.Failed(err)              => Left(err)
            case StepResult.Retry =>
              if retriesLeft > 0 then attemptAcquire(rawParent, lockName, active, retriesLeft - 1)
              else Left(LeaseProblem.Contended(lockFile))

    val absolute = lockFile.toAbsolutePath
    val acquire: F[Either[LeaseProblem, (JPath, FileChannel, FileLock, Object)]] =
      (Option(absolute.getParent), Option(absolute.getFileName)) match
        case (Some(rawParent), Some(lockName)) =>
          locks.serialized { currentActive =>
            F.blocking(attemptAcquire(rawParent, lockName, currentActive, retriesLeft = 3))
              .attempt
              .map {
                case Right(Right(got @ (_, _, _, key))) => (currentActive + key, Right(got))
                case Right(Left(err))                   => (currentActive, Left(err))
                case Left(e) => (currentActive, Left(LeaseProblem.Io(lockFile, e)))
              }
          }
        case _ =>
          F.pure(
            Left(
              LeaseProblem.Io(lockFile, new IOException(s"lock path has no parent: $absolute"))
            )
          )

    Resource
      .make(acquire) {
        case Left(_) => F.unit
        case Right((_, channel, lease, key)) =>
          locks.serialized { currentActive =>
            F.blocking {
              val _ = Either.catchNonFatal(lease.release())
              val _ = Either.catchNonFatal(channel.close())
            }.as((currentActive - key, ()))
          }
      }
      .map(_.map { case (path, _, _, _) => path })

  /** Acquire an exclusive POSIX lease on `lockName` directly inside an already-opened
    * `SecureDirectoryStream` (`openat` with `O_NOFOLLOW`), coordinating with process-local
    * [[Locks]] so a same-JVM probe never opens and closes a second descriptor on an already-leased
    * inode (which would drop Linux `fcntl(F_SETLK)` locks). Admission is strictly read-only on file
    * contents (never truncates or writes bytes).
    */
  private[storage] def leaseUnderDir[F[_]: Async](
      dirStream: SecureDirectoryStream[JPath],
      lockName: JPath,
      label: JPath,
      createFile: Boolean
  )(using locks: Locks[F]): Resource[F, Either[LeaseProblem, Object]] =
    val F = Async[F]
    val acquire: F[Either[LeaseProblem, (FileChannel, FileLock, Object)]] =
      locks.serialized { currentActive =>
        F.blocking {
          val preCheck: Either[LeaseProblem, Option[Object]] =
            Either
              .catchNonFatal(
                dirStream
                  .getFileAttributeView(
                    lockName,
                    classOf[BasicFileAttributeView],
                    LinkOption.NOFOLLOW_LINKS
                  )
                  .readAttributes()
              )
              .fold(
                {
                  case _: NoSuchFileException =>
                    if createFile then Right(None) else Left(LeaseProblem.Missing(label))
                  case e => Left(LeaseProblem.Io(label, e))
                },
                attrs =>
                  if !attrs.isRegularFile then
                    Left(
                      LeaseProblem.Io(
                        label,
                        new IOException(s"stage lock path is not a regular file: $label")
                      )
                    )
                  else
                    Option(attrs.fileKey()) match
                      case None =>
                        Left(
                          LeaseProblem.Io(
                            label,
                            new IOException(s"filesystem does not provide inode fileKey: $label")
                          )
                        )
                      case Some(preKey) if currentActive.contains(preKey) =>
                        Left(LeaseProblem.Contended(label))
                      case Some(preKey) => Right(Some(preKey))
              )

          preCheck.flatMap { preKeyOpt =>
            val opts: java.util.Set[OpenOption] =
              if createFile then
                java.util.Set.of[OpenOption](
                  StandardOpenOption.CREATE,
                  StandardOpenOption.READ,
                  StandardOpenOption.WRITE,
                  LinkOption.NOFOLLOW_LINKS
                )
              else
                java.util.Set.of[OpenOption](
                  StandardOpenOption.READ,
                  StandardOpenOption.WRITE,
                  LinkOption.NOFOLLOW_LINKS
                )
            Either
              .catchNonFatal(dirStream.newByteChannel(lockName, opts))
              .fold(
                {
                  case _: NoSuchFileException if !createFile => Left(LeaseProblem.Missing(label))
                  case e                                     => Left(LeaseProblem.Io(label, e))
                },
                {
                  case channel: FileChannel =>
                    Either
                      .catchNonFatal {
                        val postAttrs = dirStream
                          .getFileAttributeView(
                            lockName,
                            classOf[BasicFileAttributeView],
                            LinkOption.NOFOLLOW_LINKS
                          )
                          .readAttributes()
                        if !postAttrs.isRegularFile then
                          val _ = Either.catchNonFatal(channel.close())
                          Left(
                            LeaseProblem.Io(
                              label,
                              new IOException(s"stage lock path is not a regular file: $label")
                            )
                          )
                        else
                          Option(postAttrs.fileKey()) match
                            case None =>
                              val _ = Either.catchNonFatal(channel.close())
                              Left(
                                LeaseProblem.Io(
                                  label,
                                  new IOException(
                                    s"filesystem does not provide inode fileKey: $label"
                                  )
                                )
                              )
                            case Some(postKey)
                                if preKeyOpt.exists(_ != postKey) || currentActive
                                  .contains(postKey) =>
                              val _ = Either.catchNonFatal(channel.close())
                              Left(LeaseProblem.Contended(label))
                            case Some(postKey) =>
                              Either
                                .catchOnly[OverlappingFileLockException](channel.tryLock())
                                .fold(_ => None, Option(_)) match
                                case None =>
                                  val _ = Either.catchNonFatal(channel.close())
                                  Left(LeaseProblem.Contended(label))
                                case Some(lease) =>
                                  Right((channel, lease, postKey))
                      }
                      .fold(
                        {
                          case _: NoSuchFileException if !createFile =>
                            val _ = Either.catchNonFatal(channel.close())
                            Left(LeaseProblem.Missing(label))
                          case e =>
                            val _ = Either.catchNonFatal(channel.close())
                            Left(LeaseProblem.Io(label, e))
                        },
                        identity
                      )
                  case other =>
                    val _ = Either.catchNonFatal(other.close())
                    Left(
                      LeaseProblem.Io(
                        label,
                        new IOException(
                          s"SecureDirectoryStream.newByteChannel did not return a FileChannel: $label"
                        )
                      )
                    )
                }
              )
          }
        }.attempt
          .map {
            case Right(Right(got @ (_, _, key))) => (currentActive + key, Right(got))
            case Right(Left(err))                => (currentActive, Left(err))
            case Left(e)                         => (currentActive, Left(LeaseProblem.Io(label, e)))
          }
      }

    Resource
      .make(acquire) {
        case Left(_) => F.unit
        case Right((channel, lease, key)) =>
          locks.serialized { currentActive =>
            F.blocking {
              val _ = Either.catchNonFatal(lease.release())
              val _ = Either.catchNonFatal(channel.close())
            }.as((currentActive - key, ()))
          }
      }
      .map(_.map(_._3))

  /** Acquire database ownership and return the canonical database path bound to the locked sibling
    * lease file, so callers never re-resolve `db` after locking.
    */
  def resourceResolved[F[_]: Async](db: Path)(using
      locks: Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, Path] =
    Resource.eval(resolve[F](db)).flatMap { resolved =>
      val absolute = resolved.toNioPath
      (Option(absolute.getParent), Option(absolute.getFileName)) match
        case (Some(rawParent), Some(fileName)) =>
          val lockPath = rawParent.resolve(s".$fileName.scarab-lock")
          leaseFile[F](lockPath, createParent = true).evalMap {
            case Right(lockedPath) =>
              Option(lockedPath.getParent) match
                case Some(lockedParent) =>
                  Async[F].pure(Path.fromNioPath(lockedParent.resolve(fileName)))
                case None =>
                  StorageError
                    .Io(db.toString, new IOException(s"lock path has no parent: $lockedPath"))
                    .raise[F, Path]
            case Left(LeaseProblem.Contended(_)) =>
              StorageError.DatabaseInUse(db.toString).raise[F, Path]
            case Left(LeaseProblem.Missing(path)) =>
              StorageError
                .Io(db.toString, new NoSuchFileException(path.toString))
                .raise[F, Path]
            case Left(LeaseProblem.Io(path, cause)) =>
              val label = if path == lockPath then db.toString else path.toString
              StorageError.Io(label, cause).raise[F, Path]
          }
        case _ =>
          Resource.eval(
            StorageError
              .Io(db.toString, new IOException(s"database path has no parent: $absolute"))
              .raise[F, Path]
          )
    }

  def resource[F[_]: Async](db: Path)(using
      locks: Locks[F],
      raise: Raise[F, StorageError]
  ): Resource[F, Unit] =
    resourceResolved[F](db).void
