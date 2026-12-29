// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.consensus.leios.VotingKey
import scala.util.Using.Releasable
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.ForgeKeyProblem
import cats.syntax.all.*
import java.io.IOException
import java.lang.foreign.{
  Arena,
  FunctionDescriptor,
  Linker,
  MemoryLayout,
  MemorySegment,
  ValueLayout
}
import java.lang.invoke.MethodHandle
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{
  Files,
  NoSuchFileException,
  Path,
  StandardCopyOption,
  StandardOpenOption as Open
}
import java.nio.file.attribute.{BasicFileAttributes, PosixFilePermissions}
import scala.annotation.tailrec
import scala.jdk.OptionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.crypto.secret.{KeyText, Scratch}
import xyz.kd5ujc.scarab.crypto.vrf.Draft03Prover
import xyz.kd5ujc.scarab.ledger.{
  ForgeError,
  KesFileFailureCause,
  KesFileOperation,
  KesStageMismatch
}

/** Why a key file was replaced by the rename rather than the atomic exchange. */
enum NoExchange:
  /** Not Linux: there is no `renameat2`. */
  case NotLinux

  /** Linux, but the C library has no `renameat2` (glibc before 2.28). */
  case NoRenameat2

  /** The kernel or the file system refused `RENAME_EXCHANGE` with this errno (`EINVAL`, `ENOSYS`,
    * `EOPNOTSUPP`).
    */
  case Refused(errno: Int)

/** How an evolved key took the key file's place. */
enum WriteProtocol:
  case Exchanged
  case Renamed(reason: NoExchange)

/** The KES key `verificationKey` in the key file `file`, its path resolved ([[KesFiles.resolved]]);
  * no file for a key that was made in memory.
  */
final case class KeyOnFile(file: Option[Path], verificationKey: Bytes)

/** What became of an evolved key handed to a [[HotKeySource]] to write back. */
enum Persisted:
  case Written(by: WriteProtocol)
  case Unchanged
  case Superseded

  /** The key file is not there (an operator moved it away): nothing was written, and no file was
    * made at `file` (#918).
    */
  case Absent(file: String)
  case Failed(error: ForgeError)

private[forge] enum KesFileBoundary:
  case StagedWriteCompleted
  case StagedFileForced
  case StagedReadbackValidated
  case DirectoryForcedBeforeErase
  case PredecessorScrubCompleted
  case PredecessorFileForced
  case AtomicRenameCompleted
  case AtomicExchangeCompleted
  case DirectoryForcedAfterRename

/** The KES key file of a pool and how an evolved key replaces its predecessor on it (H2a, #116).
  * The cardano-cli envelope and serialized key bytes are unchanged.
  *
  * A replacement is written, forced, decoded and checked, then its directory entry is forced. On
  * Linux it then takes the key file's place in one atomic exchange (`renameat2` with
  * `RENAME_EXCHANGE`), which fails when the key file is not there, so a key file an operator moved
  * away is never made again (#918, ADR 0015 amendment of 2026-11-13); the directory is forced, and
  * the predecessor, now at the stage's name, is fully overwritten, forced and removed. Where there
  * is no such exchange, the predecessor is fully overwritten and forced before an atomic rename,
  * after a check that the key file is still there, and the directory is forced after the rename.
  * Recovery (a later start) keeps the rename and its pre-erasure ordering for an existing stage. It
  * installs only the key the operational certificate names, and none of an earlier period unless
  * damage from outside looks like this node's own erasure ([[Successor]]); an erasure that fails is
  * a failure, wherever it is made.
  */
object KesFiles:
  private val ZeroChunkSize = 8192

  /** Narrow seam for deterministic short-write and durability-boundary tests. */
  private[forge] trait FileOps:
    def write(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
      channel.write(bytes, position)
    def force(channel: FileChannel, metadata: Boolean): Unit = channel.force(metadata)
    def forceStageFile(channel: FileChannel): Unit = force(channel, true)
    def forcePredecessorFile(channel: FileChannel): Unit = force(channel, true)
    def forceDirectoryBeforeErase(channel: FileChannel): Unit = force(channel, true)
    def forceDirectoryAfterRename(channel: FileChannel): Unit = force(channel, true)

    /** Look `file` up, through links: `NoSuchFileException` when it is not there, and any other
      * exception when that cannot be told ([[there]]).
      */
    def lookUp(file: Path): Unit =
      val _ = Files.readAttributes(file, classOf[BasicFileAttributes])

    /** The bytes of the stage, read into a buffer of `s` (see [[KeyText.file]]). */
    def readStage(s: Scratch, file: Path): s.Buffer = KeyText.file(file)(s)

    /** The envelope of `key`, in native memory zeroed when `use` ends ([[KeyFiles.kesEnvelope]]).
      */
    def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
      KeyFiles.kesEnvelope(key)(use)
    def rename(next: Path, file: Path): Unit =
      Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    def exchange(next: Path, file: Path): Exchange = AtomicExchange(next, file)
    def checkpoint(boundary: KesFileBoundary): Unit = ()

  private object Nio extends FileOps

  /** What an atomic exchange of the stage with the key file did. */
  private[forge] enum Exchange:
    case Swapped

    /** The key file (or the stage) is not there (`ENOENT`): nothing moved. */
    case Absent

    /** No atomic exchange here, and why. */
    case Unsupported(reason: NoExchange)

    /** Another errno. */
    case Failed(errno: Int)

    /** The native call could not be made (a binding or an access the JDK refused): a defect, never
      * a reason to fall back to the rename quietly.
      */
    case Defect(cause: Throwable)

  /** `renameat2(AT_FDCWD, next, AT_FDCWD, file, RENAME_EXCHANGE)` (Linux 3.15, glibc 2.28) through
    * the foreign-function interface, as the local socket's `unlink` is made: the JDK has no call
    * that replaces a file only if it exists. The release JAR's `Enable-Native-Access` manifest
    * attribute allows the native access; started from a classpath, `--enable-native-access` does.
    */
  private[forge] object AtomicExchange:
    private val AtFdCwd = -100
    private val RenameExchange = 2
    private val Enoent = 2
    private val Refused = Set(22, 38, 95)
    private val linker = Linker.nativeLinker()
    private val state = Linker.Option.captureStateLayout()
    private val errnoOffset = state.byteOffset(MemoryLayout.PathElement.groupElement("errno"))

    /** The handle, or why there is none: no exchange on this system, or a defect of the binding. */
    private lazy val call: Either[Exchange, MethodHandle] =
      if !System.getProperty("os.name", "").startsWith("Linux") then
        Left(Exchange.Unsupported(NoExchange.NotLinux))
      else
        linker
          .defaultLookup()
          .find("renameat2")
          .toScala
          .toRight(Exchange.Unsupported(NoExchange.NoRenameat2))
          .flatMap(symbol =>
            Either
              .catchNonFatal(
                linker.downcallHandle(
                  symbol,
                  FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS,
                    ValueLayout.JAVA_INT
                  ),
                  Linker.Option.captureCallState("errno")
                )
              )
              .leftMap(Exchange.Defect(_))
          )

    private def cString(arena: Arena, path: Path): MemorySegment =
      val bytes = path.toAbsolutePath.toString.getBytes(StandardCharsets.UTF_8)
      val name = arena.allocate(bytes.length + 1L)
      MemorySegment.copy(bytes, 0, name, ValueLayout.JAVA_BYTE, 0L, bytes.length)
      name.set(ValueLayout.JAVA_BYTE, bytes.length.toLong, 0.toByte)
      name

    def apply(next: Path, file: Path): Exchange =
      call.fold(
        identity,
        { renameat2 =>
          Either
            .catchNonFatal(Using.resource(Arena.ofConfined()) { arena =>
              val captured = arena.allocate(state)
              // signature-polymorphic: the ascribed Int is the handle's
              // `(MemorySegment, int, MemorySegment, int, MemorySegment, int)int`
              val result: Int = renameat2.invokeExact(
                captured,
                AtFdCwd,
                cString(arena, next),
                AtFdCwd,
                cString(arena, file),
                RenameExchange
              )
              if result == 0 then Exchange.Swapped
              else
                captured.get(ValueLayout.JAVA_INT, errnoOffset) match
                  case Enoent => Exchange.Absent
                  case errno if Refused.contains(errno) =>
                    Exchange.Unsupported(NoExchange.Refused(errno))
                  case errno => Exchange.Failed(errno)
            })
            .fold(Exchange.Defect(_), identity)
        }
      )

  private def nextOf(file: Path): Path =
    file.resolveSibling(file.getFileName.toString + ".next")

  private def io[A](file: Path)(body: => A): Either[ForgeError, A] =
    Either
      .catchNonFatal(body)
      .leftMap(e => ForgeError.KeyFile(file.toString, ForgeKeyProblem.Io(e)))

  private def at[A](file: Path, operation: KesFileOperation)(body: => A): Either[ForgeError, A] =
    Either
      .catchNonFatal(body)
      .leftMap(e =>
        ForgeError.KesFileFailure(
          file.toString,
          operation,
          KesFileFailureCause.FileSystem(e)
        )
      )

  /** The file a path leads to, through symbolic links (a rotation switches generations by
    * re-pointing a link): the node writes back where it read from, so a rotation that happens
    * meanwhile is not overwritten by the key it replaces.
    */
  def resolved(file: Path): Either[ForgeError, Path] =
    io(file)(
      Either
        .catchOnly[NoSuchFileException](file.toRealPath())
        .getOrElse(file.toAbsolutePath.getParent.toRealPath().resolve(file.getFileName))
    )

  /** The read of a KES key file, a seam for the suites. */
  private[forge] type Parsed = Path => Either[ForgeError, Sum6KesSigning.SigningKey]

  private def parse(file: Path): Either[ForgeError, Sum6KesSigning.SigningKey] =
    KeyFiles.kesSigningKey(file)

  private final case class KeyStatus(period: Int, verificationKey: Bytes)

  private def statusOf(key: Sum6KesSigning.SigningKey): KeyStatus =
    KeyStatus(key.period, key.verificationKey)

  /** What the key file was judged to hold before a stage takes its place: the only thing the
    * replacement may erase.
    */
  private enum Predecessor:
    case Holding(key: KeyStatus)

    /** Content that is refused, which cannot say which key it was. */
    case Damaged

    /** Whether `found` is it: the same KES key, at no later period, or content still refused.
      * Anything else was put there from outside since.
      */
    def is(found: Read[KeyStatus]): Boolean = (this, found) match
      case (Holding(key), Read.Key(now)) =>
        now.verificationKey == key.verificationKey && now.period <= key.period
      case (Damaged, Read.Refused(_))                                                     => true
      case (Holding(_), Read.Refused(_)) | (Damaged, Read.Key(_)) | (_, Read.Unjudged(_)) => false

    /** Whether a stage of the same key at `period` is not behind it. */
    def notPast(period: Int): Boolean = this match
      case Holding(key) => key.period <= period
      case Damaged      => true

  /** How the replacement of the key file by its stage ended. */
  private enum Replacement:
    case Done(by: WriteProtocol)

    /** The key file is not there (moved away): nothing was moved. */
    case Absent

    /** The key file is no longer the predecessor that was judged, or could not be judged again: it
      * is as it was found, and the stage is at its own name.
      */
    case Overtaken(why: ForgeError)

  /** The key a recovery ends with, and how the key file was replaced, if it was. */
  private final case class Recovered(key: Sum6KesSigning.SigningKey, by: Option[WriteProtocol])

  // A key read only to be looked at is forgotten (its material zeroed) however the look ends.
  private given Releasable[Sum6KesSigning.SigningKey] = _.forget()

  /** Whether `file` is there: absent only when its lookup says so. A lookup that fails in another
    * way says nothing of the file, and is the failure of its read, where `Files.exists` would
    * answer false.
    */
  private def there(file: Path, ops: FileOps): Either[ForgeError, Boolean] =
    io(file)(Either.catchOnly[NoSuchFileException](ops.lookUp(file)).isRight)

  /** How the write-back's look at the key file or its stage at `file` ended: none if it is not
    * there, also one that went between the check and the read (#918).
    */
  private def looked(file: Path, ops: FileOps, parsed: Parsed): Option[Read[KeyStatus]] =
    there(file, ops) match
      case Left(error)  => Some(Read.Unjudged(error))
      case Right(false) => None
      case Right(true) =>
        val read = parsed(file).fold(
          judged,
          key => Read.Key(Using.resource(key)(statusOf))
        )
        read match
          case Read.Unjudged(_) => Option.unless(there(file, ops) == Right(false))(read)
          case Read.Key(_) | Read.Refused(_) => Some(read)

  /** [[looked]] at the stage of `file`: none, too, if its name was a second one of the key file
    * itself ([[oneFile]]).
    */
  private def lookedAtStage(file: Path, ops: FileOps, parsed: Parsed): Option[Read[KeyStatus]] =
    oneFile(file) match
      case Left(error)  => Some(Read.Unjudged(error))
      case Right(true)  => None
      case Right(false) => looked(nextOf(file), ops, parsed)

  /** Whether the stage's name leads to the key file itself (a hard or a symbolic link made from
    * outside), and so to no other key: an exchange would change nothing, and the erasure after it,
    * or that of the stage, would erase the key file. The second name is then removed and nothing is
    * erased. Where the key file is itself a link to the stage, that name holds the key and stays.
    */
  private def oneFile(file: Path): Either[ForgeError, Boolean] =
    val next = nextOf(file)
    // one of the two is not there: they are not one file, and the reader of each says the rest
    io(next)(
      Either.catchOnly[NoSuchFileException](Files.isSameFile(next, file)).getOrElse(false)
    ).flatMap(one =>
      at(next, KesFileOperation.Cleanup)(
        if one && !Files.isSymbolicLink(file) then
          val _ = Files.deleteIfExists(next)
      ).as(one)
    )

  private def writeAll(
      channel: FileChannel,
      bytes: ByteBuffer,
      start: Long,
      file: Path,
      operation: KesFileOperation,
      ops: FileOps
  ): Either[ForgeError, Long] =
    @tailrec def loop(position: Long): Either[ForgeError, Long] =
      if !bytes.hasRemaining then Right(position)
      else
        at(file, operation)(ops.write(channel, bytes, position)) match
          case Left(error) => Left(error)
          case Right(written) if written <= 0 =>
            Left(
              ForgeError.KesFileFailure(
                file.toString,
                operation,
                KesFileFailureCause.NoWriteProgress
              )
            )
          case Right(written) => loop(position + written.toLong)
    loop(start)

  private def closeAfter[A](
      file: Path,
      operation: KesFileOperation,
      channel: FileChannel,
      result: Either[ForgeError, A]
  ): Either[ForgeError, A] =
    val closed = at(file, operation)(channel.close())
    result match
      case Left(primary) => Left(primary)
      case Right(value)  => closed.as(value)

  private def overwrite(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    at(file, KesFileOperation.ScrubWrite)(Files.size(file)).flatMap { length =>
      at(file, KesFileOperation.ScrubWrite)(FileChannel.open(file, Open.WRITE)).flatMap { channel =>
        val zeros = new Array[Byte](ZeroChunkSize)
        @tailrec def chunks(offset: Long): Either[ForgeError, Unit] =
          if offset >= length then Right(())
          else
            val bytes = ByteBuffer.wrap(zeros)
            val chunk = math.min(zeros.length.toLong, length - offset).toInt
            bytes.limit(chunk)
            writeAll(channel, bytes, offset, file, KesFileOperation.ScrubWrite, ops) match
              case Left(error) => Left(error)
              case Right(_)    => chunks(offset + chunk.toLong)
        val written = chunks(0L).flatMap(_ =>
          at(file, KesFileOperation.ScrubWrite)(
            ops.checkpoint(KesFileBoundary.PredecessorScrubCompleted)
          )
        )
        val forced = written.flatMap(_ =>
          at(file, KesFileOperation.ScrubSync) {
            ops.forcePredecessorFile(channel)
            ops.checkpoint(KesFileBoundary.PredecessorFileForced)
          }
        )
        closeAfter(file, KesFileOperation.ScrubSync, channel, forced)
      }
    }

  /** Erase and remove `file`, a stage nothing is recovered from any more. An erasure that fails is
    * the failure, and the file is left where it is, for a later attempt to erase: its name removed,
    * nothing could find the key's bytes again.
    */
  private def destroy(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    there(file, ops).flatMap(
      if _ then
        overwrite(file, ops).flatMap(_ =>
          at(file, KesFileOperation.Cleanup)(Files.deleteIfExists(file)).void
        )
      else Right(())
    )

  private def syncDirectory(
      file: Path,
      operation: KesFileOperation,
      boundary: KesFileBoundary,
      force: FileChannel => Unit,
      ops: FileOps
  ): Either[ForgeError, Unit] =
    val dir = file.toAbsolutePath.getParent
    at(file, operation)(FileChannel.open(dir, Open.READ)).flatMap { channel =>
      val forced = at(file, operation)(force(channel))
      closeAfter(file, operation, channel, forced).flatMap(_ =>
        at(file, operation)(ops.checkpoint(boundary))
      )
    }

  private def forceStage(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    val next = nextOf(file)
    at(file, KesFileOperation.StageSync)(FileChannel.open(next, Open.WRITE)).flatMap { channel =>
      val forced = at(file, KesFileOperation.StageSync) {
        ops.forceStageFile(channel)
        ops.checkpoint(KesFileBoundary.StagedFileForced)
      }
      closeAfter(file, KesFileOperation.StageSync, channel, forced)
    }

  private def stage(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps
  ): Either[ForgeError, Unit] =
    // the envelope is made first, in native memory, and the stage opened, written from it, forced
    // and closed while it is there; it is zeroed once that ends. A failure to make the envelope, or
    // of its cleanup, is the stage write's typed failure, and on every path the channel is closed
    at(file, KesFileOperation.StageWrite)(
      ops.envelope(key)(staged(file, _, ops))
    ).flatten.flatMap(_ => validateStage(file, key, ops))

  /** Write `envelope` to a new stage of `file`, forced and closed. */
  private def staged(file: Path, envelope: ByteBuffer, ops: FileOps): Either[ForgeError, Unit] =
    val next = nextOf(file)
    at(file, KesFileOperation.StageWrite) {
      // owner-only where the file system has POSIX permissions
      Either
        .catchOnly[UnsupportedOperationException](
          FileChannel.open(
            next,
            java.util.Set.of[java.nio.file.OpenOption](Open.CREATE_NEW, Open.WRITE),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
          )
        )
        .getOrElse(FileChannel.open(next, Open.CREATE_NEW, Open.WRITE))
    }.flatMap { channel =>
      val written = writeAll(channel, envelope, 0L, file, KesFileOperation.StageWrite, ops)
      val complete = written.flatMap(_ =>
        at(file, KesFileOperation.StageWrite)(
          ops.checkpoint(KesFileBoundary.StagedWriteCompleted)
        )
      )
      val forced = complete.flatMap(_ =>
        at(file, KesFileOperation.StageSync) {
          ops.forceStageFile(channel)
          ops.checkpoint(KesFileBoundary.StagedFileForced)
        }
      )
      closeAfter(file, KesFileOperation.StageSync, channel, forced)
    }

  /** The stage read back is `expected`: the same period, verification key and 608 bytes, the bytes
    * compared in constant time with no copy that outlives the comparison.
    */
  private def validateStage(
      file: Path,
      expected: Sum6KesSigning.SigningKey,
      ops: FileOps
  ): Either[ForgeError, Unit] =
    val next = nextOf(file)
    KeyFiles
      .kesSigningKeyRead(next.toString, ops.readStage(_, next))
      .leftMap(e =>
        ForgeError.KesFileFailure(
          file.toString,
          KesFileOperation.StageReadback,
          KesFileFailureCause.FileSystem(e)
        )
      )
      .flatMap(
        _.leftMap { error =>
          ForgeError.KesFileFailure(
            file.toString,
            KesFileOperation.StageReadback,
            KesFileFailureCause.StageReadback(error)
          )
        }
      )
      .flatMap { found =>
        Using.resource(found) { actual =>
          if actual.period != expected.period then
            Left(
              ForgeError.KesFileFailure(
                file.toString,
                KesFileOperation.StageReadback,
                KesFileFailureCause.StagedKeyMismatch(
                  KesStageMismatch.Period(expected.period, actual.period)
                )
              )
            )
          else if actual.verificationKey != expected.verificationKey then
            Left(
              ForgeError.KesFileFailure(
                file.toString,
                KesFileOperation.StageReadback,
                KesFileFailureCause.StagedKeyMismatch(
                  KesStageMismatch.VerificationKey(expected.verificationKey, actual.verificationKey)
                )
              )
            )
          else if !actual.sameMaterial(expected) then
            Left(
              ForgeError.KesFileFailure(
                file.toString,
                KesFileOperation.StageReadback,
                KesFileFailureCause.StagedKeyMismatch(KesStageMismatch.SerializedKeyBytes)
              )
            )
          else
            at(file, KesFileOperation.StageReadback)(
              ops.checkpoint(KesFileBoundary.StagedReadbackValidated)
            )
        }
      }

  /** Test seam for staging a key without deleting an existing, possibly sole-valid `.next`. */
  private[forge] def stage(file: Path, key: Sum6KesSigning.SigningKey): Either[ForgeError, Unit] =
    stage(file, key, Nio)

  private[forge] def stageWith(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps
  ): Either[ForgeError, Unit] = stage(file, key, ops)

  private def scrub(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    there(file, ops).flatMap(if _ then overwrite(file, ops) else Right(()))

  private[forge] def scrub(file: Path): Either[ForgeError, Unit] = scrub(file, Nio)

  private def commit(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    val next = nextOf(file)
    at(file, KesFileOperation.Rename) {
      ops.rename(next, file)
      ops.checkpoint(KesFileBoundary.AtomicRenameCompleted)
    }.flatMap(_ => forceReplaced(file, ops))

  private def stageDurable(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    forceStage(file, ops)
      .flatMap(_ =>
        syncDirectory(
          file,
          KesFileOperation.DirectorySyncBeforeErase,
          KesFileBoundary.DirectoryForcedBeforeErase,
          ops.forceDirectoryBeforeErase,
          ops
        )
      )

  private def renameFailure(file: Path, cause: KesFileFailureCause): ForgeError =
    ForgeError.KesFileFailure(file.toString, KesFileOperation.Rename, cause)

  /** The stage, which holds `own`, put in the key file's place once it is durable: by the atomic
    * exchange, after which the predecessor, now at the stage's name, is erased and removed; where
    * there is no exchange, by erasing the predecessor and renaming the stage over it.
    *
    * Only `judged` is erased. The key file is judged again right before it is replaced, and what an
    * exchange moved to the stage's name before that is erased, since the exchange takes whatever is
    * there: a key put at the name meanwhile is moved back ([[undone]]). Without the exchange the
    * file is judged right before its erasure, and again right before the rename. What is put there
    * between such a check and the step after it is lost: no call makes the two one.
    */
  private def replace(
      file: Path,
      judged: Predecessor,
      own: KeyStatus,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Replacement] =
    val next = nextOf(file)
    def holding(expected: Predecessor)(
        step: => Either[ForgeError, Replacement]
    ): Either[ForgeError, Replacement] =
      looked(file, ops, parsed) match
        case None                                => Right(Replacement.Absent)
        case Some(found) if expected.is(found)   => step
        case Some(Read.Unjudged(error))          => Right(Replacement.Overtaken(error))
        case Some(Read.Key(_) | Read.Refused(_)) => Right(Replacement.Overtaken(replaced(file)))
    def exchanged =
      forceReplaced(file, ops)
        // the predecessor is at the stage's name now
        .flatMap(_ => overwrite(next, ops))
        .flatMap(_ => at(file, KesFileOperation.Cleanup)(Files.deleteIfExists(next)).void)
        .as(Replacement.Done(WriteProtocol.Exchanged))
    stageDurable(file, ops).flatMap(_ =>
      holding(judged)(ops.exchange(next, file) match
        case Exchange.Swapped =>
          at(file, KesFileOperation.Rename)(ops.checkpoint(KesFileBoundary.AtomicExchangeCompleted))
            .flatMap(_ =>
              looked(next, ops, parsed) match
                case Some(displaced) if !judged.is(displaced) => undone(file, own, ops, parsed)
                case _                                        => exchanged
            )
        // `ENOENT` names either path: the key file, or a stage that went missing meanwhile
        case Exchange.Absent =>
          there(file, ops).flatMap(
            if _ then
              Left(
                renameFailure(
                  file,
                  KesFileFailureCause.FileSystem(new NoSuchFileException(next.toString))
                )
              )
            else Right(Replacement.Absent)
          )
        case Exchange.Unsupported(reason) =>
          holding(judged)(
            scrub(file, ops).flatMap(_ =>
              holding(Predecessor.Damaged)(
                commit(file, ops).as(Replacement.Done(WriteProtocol.Renamed(reason)))
              )
            )
          )
        case Exchange.Failed(errno) =>
          Left(renameFailure(file, KesFileFailureCause.Exchange(errno)))
        case Exchange.Defect(cause) =>
          Left(renameFailure(file, KesFileFailureCause.FileSystem(cause))))
    )

  private def replaced(file: Path): ForgeError =
    renameFailure(file, KesFileFailureCause.KeyFileReplaced)

  /** The end of an exchange that moved something else than the predecessor to the stage's name: it
    * is moved back by a second exchange, if the key file still holds the stage's key `own`, and the
    * stage is at its own name again. Otherwise nothing is erased and both files are kept, which is
    * the failure.
    */
  private def undone(
      file: Path,
      own: KeyStatus,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Replacement] =
    val next = nextOf(file)
    def holdsOwn(path: Path): Boolean = looked(path, ops, parsed).contains(Read.Key(own))
    if holdsOwn(file) && ops.exchange(next, file) == Exchange.Swapped && holdsOwn(next) then
      forceReplaced(file, ops).as(Replacement.Overtaken(replaced(file)))
    else Left(renameFailure(file, KesFileFailureCause.ReplacedKeyDisplaced))

  /** Recovery's ending of a valid stage, which holds `own`. A key file that is not there is not
    * made from the stage: the read of it by `parsed` fails, as the reference's does on a missing
    * key file, and the stage is kept. A key file there again by the time it is read was not
    * replaced either: its key is forgotten, and the failure is the missing file's. The stage is
    * kept too beside a key file that is no longer the one judged.
    */
  private def finish(
      file: Path,
      judged: Predecessor,
      own: KeyStatus,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, WriteProtocol] =
    replace(file, judged, own, ops, parsed).flatMap {
      case Replacement.Done(by)       => Right(by)
      case Replacement.Overtaken(why) => Left(why)
      case Replacement.Absent =>
        parsed(file).flatMap { appeared =>
          appeared.forget()
          Left(
            ForgeError.KeyFile(
              file.toString,
              ForgeKeyProblem.Io(new NoSuchFileException(file.toString))
            )
          )
        }
    }

  /** The write-back's ending of a stage it has just written, of the key `own`. A key file that is
    * not there is not made again, and one that is no longer the one judged is not replaced: the
    * stage, the new key, is destroyed.
    */
  private def install(
      file: Path,
      judged: Predecessor,
      own: KeyStatus,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Persisted] =
    replace(file, judged, own, ops, parsed).flatMap {
      case Replacement.Done(by) => Right(Persisted.Written(by))
      case Replacement.Absent   => destroy(nextOf(file), ops).as(Persisted.Absent(file.toString))
      case Replacement.Overtaken(why) => destroy(nextOf(file), ops).flatMap(_ => Left(why))
    }

  private def otherKeyStaged(file: Path): ForgeError =
    renameFailure(file, KesFileFailureCause.OtherKeyStaged)

  /** The write-back of `key` ([[persist]]). A key file or a stage that is not judged
    * ([[Read.Unjudged]]) says neither which key it holds nor at which period: its failure is the
    * answer, before either file is changed. So is a lookup that does not say whether one of them is
    * there ([[there]]). A stage that holds another key is never the write-back's to erase: beside a
    * key file that cannot say which key it held it may be the only key the certificate on disk
    * names, and beside one that can, a key that was put there meanwhile ([[undone]]). That is a
    * failure too, which changes neither.
    */
  private def persistEither(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Persisted] =
    def staged(judged: Predecessor) =
      stage(file, key, ops).flatMap(_ => install(file, judged, statusOf(key), ops, parsed))
    def replacing(
        judged: Predecessor,
        afterRecovery: Boolean
    ): Either[ForgeError, Persisted] =
      lookedAtStage(file, ops, parsed) match
        case Some(Read.Unjudged(error)) => Left(error)
        // a stage that appears meanwhile is not replaced: the new one is only ever created
        case None => staged(judged)
        case Some(Read.Key(s)) if s.verificationKey != key.verificationKey =>
          Left(otherKeyStaged(file))
        case Some(Read.Key(s)) if judged.notPast(s.period) =>
          if afterRecovery then
            Left(
              ForgeError.KesFileFailure(
                file.toString,
                KesFileOperation.StageReadback,
                KesFileFailureCause.StageStillPresentAfterRecovery
              )
            )
          else
            // A valid stage may be the only surviving key. Make it the main file first, then
            // retry with the newer in-memory key; never destroy the only recoverable copy.
            recovered(file, ops, Successor.OfKeyInMemory(key.verificationKey), parsed).flatMap {
              put =>
                put.key.forget()
                main
                  .fold(identity, replacing(_, afterRecovery = true))
                  // the recovery put this very key there: how is said as of any write
                  .map {
                    case Persisted.Unchanged =>
                      put.by.fold(Persisted.Unchanged)(Persisted.Written(_))
                    case other => other
                  }
            }
        // the stage may be the predecessor an exchange left, before the directory was forced: the
        // key file is known to be on disk at its name before the stage's bytes go
        case Some(Read.Key(_)) | Some(Read.Refused(_)) =>
          forceReplaced(file, ops)
            .flatMap(_ => destroy(nextOf(file), ops))
            .flatMap(_ => staged(judged))
    // the end of the write-back where the key file says it all, or what is to be replaced
    def main: Either[Either[ForgeError, Persisted], Predecessor] =
      looked(file, ops, parsed) match
        // a key file moved away is not made again (#918)
        case None                       => Left(Right(Persisted.Absent(file.toString)))
        case Some(Read.Unjudged(error)) => Left(Left(error))
        case Some(Read.Refused(_))      => Right(Predecessor.Damaged)
        case Some(Read.Key(d)) if d.verificationKey != key.verificationKey =>
          Left(Right(Persisted.Superseded))
        case Some(Read.Key(d)) if d.period >= key.period => Left(settled(file, d, ops, parsed))
        case Some(Read.Key(d))                           => Right(Predecessor.Holding(d))
    main.fold(identity, replacing(_, afterRecovery = false))

  /** The write-back's end when the key file holds the key already, at `filed`. A prior rename or
    * exchange may have succeeded while its directory force failed, or, after an exchange, before
    * its predecessor at the stage's name was erased, or while the erasure of it was not known to be
    * on disk: both are retried. A stage of another key is left, and is a failure
    * ([[persistEither]]).
    */
  private def settled(
      file: Path,
      filed: KeyStatus,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Persisted] =
    def forcedThen(rest: => Either[ForgeError, Unit]) =
      forceReplaced(file, ops).flatMap(_ => rest).as(Persisted.Unchanged)
    lookedAtStage(file, ops, parsed) match
      case Some(Read.Unjudged(error)) => Left(error)
      case None                       => forcedThen(Right(()))
      case Some(Read.Refused(_))      => forcedThen(destroy(nextOf(file), ops))
      case Some(Read.Key(s)) if s.verificationKey != filed.verificationKey =>
        forcedThen(Left(otherKeyStaged(file)))
      case Some(Read.Key(s)) if s.period < filed.period =>
        forcedThen(destroy(nextOf(file), ops))
      case Some(Read.Key(_)) => forcedThen(Right(()))

  /** The directory forced after the key file was replaced, so that the replacement is on disk
    * before the predecessor's bytes go.
    */
  private def forceReplaced(file: Path, ops: FileOps): Either[ForgeError, Unit] =
    syncDirectory(
      file,
      KesFileOperation.DirectorySyncAfterRename,
      KesFileBoundary.DirectoryForcedAfterRename,
      ops.forceDirectoryAfterRename,
      ops
    )

  /** Write `key` as the content of `file`, replacing the key it holds when that is the same KES key
    * at an earlier period (or is damaged). A file that is not there is not made
    * ([[Persisted.Absent]], #918), and one that cannot be read is a failure that changes nothing.
    */
  def persist(file: Path, key: Sum6KesSigning.SigningKey): Persisted =
    persistWith(file, key, Nio)

  private[forge] def persistWith(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps,
      parsed: Parsed = parse
  ): Persisted =
    persistEither(file, key, ops, parsed).fold(Persisted.Failed(_), identity)

  /** What a stage must be to take the place of a key file whose content is refused, which cannot
    * say which key it held or at which period.
    */
  private[forge] enum Successor:
    /** At a start and a reload: a stage of the KES key `hotVkey` the operational certificate names,
      * and only beside a key file this node was erasing ([[erasing]]). The erasure begins once the
      * stage is durable, so such a stage is the erased key's successor. Any other damage says
      * nothing of the stage: after an exchange it is the predecessor, at an earlier period, that
      * lies at the stage's name.
      */
    case OfCertificate(hotVkey: Bytes)

    /** At the write-back: a stage of the KES key in memory. The key in memory replaces the stage at
      * once if it is further on, so the stage only keeps a whole key on disk meanwhile.
      */
    case OfKeyInMemory(verificationKey: Bytes)

    /** Why neither file may be touched beside a key file that holds the key `main`: the certificate
      * names another, so the credentials are refused whatever the stage is, and which of the files
      * is the operator's to keep is not the node's to say. The key in memory asks nothing of it.
      */
    private[KesFiles] def refuses(main: Sum6KesSigning.SigningKey): Option[ForgeError] =
      this match
        case OfKeyInMemory(_) => None
        case OfCertificate(vk) =>
          Option.when(main.verificationKey != vk)(
            ForgeError.KesKeyNotCertified(vk, main.verificationKey)
          )

    private[KesFiles] def admits(
        staged: Sum6KesSigning.SigningKey,
        damaged: Path
    ): Either[ForgeError, Boolean] = this match
      case OfKeyInMemory(vk) => Right(staged.verificationKey == vk)
      case OfCertificate(vk) =>
        if staged.verificationKey == vk then erasing(damaged) else Right(false)

  /** Whether `file`, whose content is refused, is a key file whose erasure had begun: it holds a
    * zero byte. The erasure writes zeros over the whole file, so whichever part of it reached the
    * disk left some, and no envelope holds one.
    */
  private def erasing(file: Path): Either[ForgeError, Boolean] =
    io(file)(
      Scratch.within { s =>
        val bytes = KeyText.file(file)(s)
        s.array(bytes).contains(0.toByte)
      }
    )

  /** The key of `file`, whose operational certificate names the KES key `certified`, after any
    * replacement that a crash interrupted is put right.
    */
  def recover(file: Path, certified: Bytes): Either[ForgeError, Sum6KesSigning.SigningKey] =
    recoverWith(file, Nio, Successor.OfCertificate(certified))

  /** [[recover]] through `ops`, each key file read by `parsed`, a seam for the suites. With both
    * the key file and its stage there, a key file whose key the certificate does not name is
    * refused first ([[Successor.refuses]]), and both files are left as they are. The stage replaces
    * the key when it is the key's own, at the same period or later, or when the key file's content
    * is refused and the stage is its `successor`; when it is not, a stage whose content is refused
    * too among them, both files are left as they are and the key file's refusal is the answer, so
    * that no key of an earlier period and none the certificate does not name is installed, and no
    * key that may be the only one left is destroyed. Beside a key file that is read, a stage of
    * another key, or one at an earlier period, is destroyed, and so is a stage whose content is
    * refused; the directory is forced before a predecessor is, since an exchange may have left it
    * there. A file that is not judged ([[Read.Unjudged]]: it could not be looked up or read, or its
    * reader met a defect) leaves both files as they are, and its error is the answer. Where both
    * names are one file, only the second name goes ([[oneFile]]). A key read here and not returned
    * is forgotten however the recovery ends, by an error or by an exception
    * ([[KeyFiles.erasedUnless]]).
    */
  private[forge] def recoverWith(
      file: Path,
      ops: FileOps,
      successor: Successor,
      parsed: Parsed = parse
  ): Either[ForgeError, Sum6KesSigning.SigningKey] =
    recovered(file, ops, successor, parsed).map(_.key)

  /** [[recoverWith]], and how the key file was replaced, if it was. */
  private def recovered(
      file: Path,
      ops: FileOps,
      successor: Successor,
      parsed: Parsed
  ): Either[ForgeError, Recovered] =
    val next = nextOf(file)
    def read(path: Path): Read[Sum6KesSigning.SigningKey] = parsed(path).fold(judged, Read.Key(_))
    def both: Either[ForgeError, Recovered] =
      read(file) match
        case Read.Key(main) =>
          KeyFiles.erasedUnless(
            main,
            successor
              .refuses(main)
              .toLeft(())
              .flatMap(_ => oneFile(file))
              .flatMap(
                if _ then Right(Recovered(main, None))
                else recoveredFrom(file, read(next), main, ops, parsed)
              )
          )(_.key eq main)
        case Read.Refused(refused) =>
          read(next) match
            case Read.Key(staged) =>
              KeyFiles.erasedUnless(
                staged,
                successor
                  .admits(staged, file)
                  .flatMap(
                    if _ then completed(file, Predecessor.Damaged, staged, ops, parsed)
                    else Left(refused)
                  )
              )(_.key eq staged)
            case Read.Refused(_)  => Left(refused)
            case Read.Unjudged(e) => Left(e)
        case Read.Unjudged(error) => Left(error)
    // a key file that is not there is not made from a stage (#918); the read fails as it is
    there(file, ops)
      .flatMap(if _ then there(next, ops) else Right(false))
      .flatMap(if _ then both else parsed(file).map(Recovered(_, None)))

  /** The recovery of `file`, whose key `main` was read, with its stage read as `stage`. */
  private def recoveredFrom(
      file: Path,
      stage: => Read[Sum6KesSigning.SigningKey],
      main: Sum6KesSigning.SigningKey,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Recovered] =
    stage match
      case Read.Key(staged) if same(main, staged) && main.period <= staged.period =>
        completed(file, Predecessor.Holding(statusOf(main)), staged, ops, parsed)
      case Read.Key(staged) =>
        KeyFiles.erasedUnless(
          staged,
          (if same(main, staged) then forceReplaced(file, ops) else Right(()))
            .flatMap(_ => destroy(nextOf(file), ops))
            .map(_ => Recovered(main, None))
        )(_.key eq staged)
      case Read.Refused(_)  => destroy(nextOf(file), ops).map(_ => Recovered(main, None))
      case Read.Unjudged(e) => Left(e)

  /** The stage `staged` of `file`, checked and put in place of the key file, judged to hold
    * `judged`; forgotten unless it is the answer.
    */
  private def completed(
      file: Path,
      judged: Predecessor,
      staged: Sum6KesSigning.SigningKey,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Recovered] =
    KeyFiles.erasedUnless(
      staged,
      validateStage(file, staged, ops)
        .flatMap(_ => finish(file, judged, statusOf(staged), ops, parsed))
        .map(by => Recovered(staged, Some(by)))
    )(_.key eq staged)

  /** How the read of a key file or its stage ended, for the recovery and the write-back: a stage is
    * destroyed, and a key file replaced, only when it was read, as a key or as content that is
    * refused.
    */
  private enum Read[+K]:
    case Key(key: K)

    /** The file's content is not a key file's: a torn or damaged file. */
    case Refused(error: ForgeError)

    /** The file is not judged: it could not be read, or its reader met a defect. */
    case Unjudged(error: ForgeError)

  /** Whether `error`, from the read of a KES key file, refuses the file's content. Every case is
    * named, so that a new one is placed here before it compiles; those a KES key file's read does
    * not give are not a refusal of its content.
    */
  private def judged(error: ForgeError): Read[Nothing] = error match
    case ForgeError.KeyFile(_, problem) =>
      problem match
        case ForgeKeyProblem.Json(_) | ForgeKeyProblem.Field(_, _) | ForgeKeyProblem.Hex(_) |
            ForgeKeyProblem.EnvelopeType(_, _) | ForgeKeyProblem.Cbor(_) |
            ForgeKeyProblem.ExpectedByteString(_) | ForgeKeyProblem.CertificateEnvelope(_) |
            ForgeKeyProblem.CertificateFields(_) | ForgeKeyProblem.FixedBytes(_, _) |
            ForgeKeyProblem.UnsignedInteger(_) | ForgeKeyProblem.NotUtf8(_) =>
          Read.Refused(error)
        case ForgeKeyProblem.Io(_) | ForgeKeyProblem.Vrf(_) | ForgeKeyProblem.Bls(_) |
            ForgeKeyProblem.OtherPermissions(_) | ForgeKeyProblem.InstanceLocked(_) =>
          Read.Unjudged(error)
    case ForgeError.KesKey(_, failure) =>
      failure match
        case Sum6KesSigning.Failure.MissingSeed | Sum6KesSigning.Failure.InvalidSeedLength(_) |
            Sum6KesSigning.Failure.MissingKey | Sum6KesSigning.Failure.InvalidKeyLength(_) |
            Sum6KesSigning.Failure.PeriodOutOfRange(_) |
            Sum6KesSigning.Failure.SeedStateMismatch(_, _, _) |
            Sum6KesSigning.Failure.VerificationKeyMismatch(_) |
            Sum6KesSigning.Failure.RightSeedMismatch(_) =>
          Read.Refused(error)
        case Sum6KesSigning.Failure.Forgotten | Sum6KesSigning.Failure.Sha512Unavailable(_) =>
          Read.Unjudged(error)
    case ForgeError.KesFileFailure(_, _, _) | ForgeError.KeyFilesDefect(_) |
        ForgeError.KesKeyNotCertified(_, _) | ForgeError.CertificateFailure(_) |
        ForgeError.CertificateSignatureRejected | ForgeError.KeyPeriodOutOfRange(_, _, _) |
        ForgeError.KesUpdateInterrupted | ForgeError.KesEvolution(_) | ForgeError.VrfInput(_) |
        ForgeError.VrfProof(_) | ForgeError.LeaderThreshold(_) | ForgeError.NotLeader(_) |
        ForgeError.LedgerViewUnavailable(_, _) | ForgeError.UnsupportedProtocol(_) |
        ForgeError.Assembly(_) | ForgeError.Certify(_) | ForgeError.EndorserBlockUnadmitted |
        ForgeError.HeaderUnjudged(_) =>
      Read.Unjudged(error)

  private def same(a: Sum6KesSigning.SigningKey, b: Sum6KesSigning.SigningKey): Boolean =
    a.verificationKey == b.verificationKey

  /** The key (recovered), certificate and cold key of a pool, from where the operator installed
    * them, and the file the key was read from ([[resolved]], once): the certificate first, as the
    * reference reads them (`opCertKesKeyCheck`, cardano-node 11.1.3
    * `cardano-node/src/Cardano/Node/Protocol/Shelley.hs` 214-231), since the recovery of the key
    * asks which key it names.
    */
  def readHot(kesFile: Path, opCertFile: Path): Either[ForgeError, HotCredentials] =
    readHotWith(kesFile, opCertFile, recover)

  /** [[readHot]] with the KES key read by `read`, a seam for the suites. */
  private[forge] def readHotWith(
      kesFile: Path,
      opCertFile: Path,
      read: (Path, Bytes) => Either[ForgeError, Sum6KesSigning.SigningKey]
  ): Either[ForgeError, HotCredentials] =
    for
      oc <- KeyFiles.read(opCertFile).flatMap(KeyFiles.opCert(opCertFile.toString, _))
      real <- resolved(kesFile)
      kes <- read(real, oc._1.hotVkey)
    yield HotCredentials(kes, oc._1, oc._2, Some(real))

  /** What a reload found in the credential files. */
  enum Reread:
    case Found(
        credentials: HotCredentials,
        vrf: Draft03Prover.SigningKey,
        voting: Vector[VotingKey] = Vector.empty
    )

    /** The first file, in the reference's reading order, that does not exist. */
    case Absent(file: Path)

    /** The KES key file or its stage could not be looked up, read, written or erased: no
      * credentials are taken, and `error` says which operation failed on which file, `at`: none if
      * the path could not be resolved.
      */
    case Unrecovered(error: ForgeError, at: Option[KeyOnFile])

  /** Whether `error`, from the recovery of a KES key file, is a file operation's failure. A file
    * that went after it was found is the reader's refusal, and an exception of the reader that is
    * not I/O a defect ([[HotKeys.reloadFailure]]).
    */
  private def fileOperation(error: ForgeError): Boolean = error match
    case ForgeError.KesFileFailure(_, _, _)                                => true
    case ForgeError.KeyFile(_, ForgeKeyProblem.Io(_: NoSuchFileException)) => false
    case ForgeError.KeyFile(_, ForgeKeyProblem.Io(_: IOException))         => true
    case _                                                                 => false

  /** Whether `file` exists as the reference decides it before it reads a credential file:
    * cardano-api 11.6.0.0 `fileIOExceptT` (`cardano-api/src/Cardano/Api/Error.hs` 113-122) asks
    * `doesFileExist` (directory 1.3.8.5, `System/Directory/OsPath.hs` 1268-1277), which follows
    * links and answers false for a directory and for a path whose metadata cannot be read; false is
    * `FileDoesNotExistError`.
    */
  def exists(file: Path): Boolean = Files.exists(file) && !Files.isDirectory(file)

  /** The credentials again at a reload, in the order the reference reads them on SIGHUP
    * (cardano-node 11.1.3, `cardano-node/src/Cardano/Node/Protocol/Shelley.hs` 183-205 and 214-224,
    * `readLeaderCredentialsSingleton` and `opCertKesKeyCheck`): the VRF key, then the voting keys
    * of `--shelley-bls-key` when it is given (cardano-node b004fe0c, the same file 187-192), then
    * the certificate, then the KES key, each checked to exist just before it is read. The first
    * that does not exist ends the read ([[Reread.Absent]]), as a file operation on the KES key file
    * or its stage that fails does ([[Reread.Unrecovered]]). The VRF key read is the one forging
    * takes, as the reference's new block forging does (#919).
    */
  def reread(
      vrfFile: Path,
      kesFile: Path,
      opCertFile: Path,
      blsFile: Option[Path] = None
  ): Either[ForgeError, Reread] =
    rereadWith(vrfFile, kesFile, opCertFile, blsFile, KeyFiles.loadBlsSigningKeys)

  /** [[reread]] with the voting keys read by `readVoting` and the KES key recovered through `ops`,
    * seams for the suites.
    */
  private[forge] def rereadWith(
      vrfFile: Path,
      kesFile: Path,
      opCertFile: Path,
      blsFile: Option[Path],
      readVoting: Path => Either[ForgeError, Vector[VotingKey]],
      ops: FileOps = Nio
  ): Either[ForgeError, Reread] =
    def present(file: Path)(read: => Either[ForgeError, Reread]): Either[ForgeError, Reread] =
      if exists(file) then read else Right(Reread.Absent(file))
    // the voting keys after the VRF key, as cardano-node b004fe0c reads them
    // (`Cardano/Node/Protocol/Shelley.hs:187-192`): a file that cannot be read at all is its
    // `CredentialsReadError`, which the reload takes for a removed file and so disables forging
    // (`Run.hs:741-751`); one that reads but does not parse is an error that keeps what is in force
    // (`Run.hs:713-714`)
    def voting(read: Vector[VotingKey] => Either[ForgeError, Reread]): Either[ForgeError, Reread] =
      blsFile.fold(read(Vector.empty)) { file =>
        readVoting(file) match
          case Left(ForgeError.KeyFile(_, ForgeKeyProblem.Io(_: java.io.IOException))) =>
            Right(Reread.Absent(file))
          case Left(other) => Left(other)
          case Right(keys) => KeyFiles.erasedUnless(keys, read(keys))(kept)
      }
    // a read that finds no credentials, or throws, erases the keys it read
    def kept(reread: Reread): Boolean = reread match
      case Reread.Found(_, _, _)                       => true
      case Reread.Absent(_) | Reread.Unrecovered(_, _) => false
    present(vrfFile) {
      KeyFiles.vrfSigningKey(vrfFile).flatMap { vrf =>
        KeyFiles.erasedUnless(
          vrf,
          voting { keys =>
            present(opCertFile) {
              KeyFiles.read(opCertFile).flatMap(KeyFiles.opCert(opCertFile.toString, _)).flatMap {
                (opCert, cold) =>
                  present(kesFile) {
                    def ended(at: Option[KeyOnFile])(error: ForgeError) =
                      if fileOperation(error) then Right(Reread.Unrecovered(error, at))
                      else Left(error)
                    // resolved once: the key is written back where it was read from, even if a
                    // link moves meanwhile
                    resolved(kesFile).fold(
                      ended(None),
                      real =>
                        recoverWith(real, ops, Successor.OfCertificate(opCert.hotVkey)).fold(
                          ended(Some(KeyOnFile(Some(real), opCert.hotVkey))),
                          kes =>
                            Right(
                              Reread.Found(HotCredentials(kes, opCert, cold, Some(real)), vrf, keys)
                            )
                        )
                    )
                  }
              }
            }
          }
        )(kept)
      }
    }
