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
  LinkOption,
  NoSuchFileException,
  OpenOption,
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
  KesStageMismatch,
  KeyJsonProblem
}
import xyz.kd5ujc.scarab.ledger.json.JsonKind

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
  /** The key file holds the key at its period, its directory is forced, and no file is found at the
    * stage's name; put there now, or found there ([[Unchanged]]).
    */
  case Written(by: WriteProtocol)
  case Unchanged

  /** The key file holds another KES key: it is not this key's file any more. A file of another type
    * there is a failure ([[Failed]]).
    */
  case Superseded

  /** The key file is not there (an operator moved it away): no file was made at `file` (#918). */
  case Absent(file: String)
  case Failed(error: ForgeError)

  /** [[Failed]], once a rename without the atomic exchange, for `reason`, had put a key there. */
  case FailedAfterRename(error: ForgeError, reason: NoExchange)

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
  case DirectoryForcedAfterErase

/** The KES key file of a pool and how an evolved key replaces its predecessor on it (H2a, #116).
  * The cardano-cli envelope and serialized key bytes are unchanged.
  *
  * A replacement is written to the stage, `<file>.next`, forced, decoded and checked, then its
  * directory entry is forced. On Linux it then takes the key file's place in one atomic exchange
  * (`renameat2` with `RENAME_EXCHANGE`), which fails when the key file is not there, so a key file
  * an operator moved away is never made again (#918, ADR 0015 amendment of 2026-11-13); the
  * predecessor, now at the stage's name, is overwritten, forced and removed, and the directory is
  * forced after it. Where there is no such exchange, the predecessor is overwritten and forced
  * before an atomic rename.
  *
  * Two rules hold for the write-back ([[persist]]) and the recovery at a start and a reload
  * ([[recover]]) alike (ADR 0015, the amendments of 2026-12-28):
  *
  *   - '''What is erased.''' The bytes at one of the two names, only once a whole copy of the same
  *     key at the same or a later period is forced to disk at the other and read back from there;
  *     or the node's own stage while the key file, judged whole, has not been touched. Once the
  *     erasure of the key file has begun, the stage stays, whatever is found next. Forced to disk
  *     are bytes this call wrote before the force: a copy that was there before is written over
  *     itself first ([[Forcing.Rewritten]]). Another key, of whatever type, is never erased, and a
  *     symbolic link at either name is refused ([[there]]). One exception: a damaged stage, whoever
  *     left it, is erased beside a key file that holds the key wanted whole, forced to disk and
  *     read back, though nothing says which key the stage held. One limit: the force is of the file
  *     at the name when it is opened, and the readback tells files apart by key and period only, so
  *     that one with the same key at the same period, put over the key file in between, is taken
  *     for the one forced (#2022).
  *   - '''What success is.''' For a write-back, the key file holds the key at its period, its
  *     directory is forced after the last change to it, and nothing is at the stage's name.
  *     Anything else is a failure, and the whole write-back is made again later. For a recovery, a
  *     stage of another key may stay, and the force of a key file that needed no repair may fail.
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
    def forceKeyFile(channel: FileChannel): Unit = force(channel, true)
    def forceDirectoryBeforeErase(channel: FileChannel): Unit = force(channel, true)
    def forceDirectoryAfterRename(channel: FileChannel): Unit = force(channel, true)
    def forceDirectoryAfterErase(channel: FileChannel): Unit = force(channel, true)

    /** What is at the name `file` itself, a link not followed: `NoSuchFileException` when nothing
      * is, and any other exception when that cannot be told ([[there]]).
      */
    def lookUp(file: Path): BasicFileAttributes =
      Files.readAttributes(file, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)

    /** Whether the two names lead to one file: `NoSuchFileException` when either is not there. */
    def sameFile(next: Path, file: Path): Boolean = Files.isSameFile(next, file)

    /** The bytes of the stage, read into a buffer of `s` (see [[KeyText.file]]). */
    def readStage(s: Scratch, file: Path): s.Buffer = KeyText.file(file)(s)

    /** The bytes of a key file whose content is refused, as [[readStage]] reads the stage's. */
    def readDamaged(s: Scratch, file: Path): s.Buffer = KeyText.file(file)(s)

    /** The bytes of the file of `channel`, to be written over themselves ([[rewrite]]), in native
      * memory zeroed when `use` ends ([[KeyText.lent]]).
      */
    def reread[A](channel: FileChannel)(use: ByteBuffer => A): A = KeyText.lent(channel)(use)

    /** [[write]] of the bytes the file holds there already. */
    def rewrite(channel: FileChannel, bytes: ByteBuffer, position: Long): Int =
      channel.write(bytes, position)

    /** The envelope of `key`, in native memory zeroed when `use` ends ([[KeyFiles.kesEnvelope]]).
      */
    def envelope[A](key: Sum6KesSigning.SigningKey)(use: ByteBuffer => A): A =
      KeyFiles.kesEnvelope(key)(use)
    def rename(next: Path, file: Path): Unit =
      Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    def exchange(next: Path, file: Path): Exchange = AtomicExchange(next, file)
    def remove(next: Path): Unit =
      val _ = Files.deleteIfExists(next)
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
    * meanwhile is not overwritten by the key it replaces. A path that does not lead to a file, also
    * through a link whose target is missing, is the missing file's refusal: a link's own name is
    * never what is written back to.
    */
  def resolved(file: Path): Either[ForgeError, Path] = io(file)(file.toRealPath())

  /** The read of a KES key file, a seam for the suites. */
  private[forge] type Parsed = Path => Either[ForgeError, Sum6KesSigning.SigningKey]

  private def parse(file: Path): Either[ForgeError, Sum6KesSigning.SigningKey] =
    KeyFiles.kesSigningKey(file)

  private final case class KeyStatus(period: Int, verificationKey: Bytes)

  private def statusOf(key: Sum6KesSigning.SigningKey): KeyStatus =
    KeyStatus(key.period, key.verificationKey)

  /** What the key file or its stage was read to hold. */
  private enum Content:
    case Key(key: KeyStatus)

    /** Content that is refused as a key file's ([[refusesContent]]): torn, erased or damaged. It
      * cannot say which key it was.
      */
    case Damaged(refusal: ForgeError)

    /** An envelope of another type than a KES key's, or an array as a file of voting keys is: a VRF
      * key or another file of the pool, put there from outside.
      */
    case Foreign(refusal: ForgeError)

    def isKey: Boolean = this match
      case Key(_)                  => true
      case Damaged(_) | Foreign(_) => false

    /** Whether it is another key than the KES key `own`, at any period. */
    def isOther(own: Bytes): Boolean = this match
      case Key(key)   => key.verificationKey != own
      case Foreign(_) => true
      case Damaged(_) => false

    /** Whether `found` is still it: the same KES key, at no later period, or content still refused.
      * Anything else was put there from outside since.
      */
    def is(found: Content): Boolean = (this, found) match
      case (Key(was), Key(now)) =>
        now.verificationKey == was.verificationKey && now.period <= was.period
      case (Damaged(_), Damaged(_))                                             => true
      case (Key(_) | Damaged(_) | Foreign(_), Key(_) | Damaged(_) | Foreign(_)) => false

  // A key read only to be looked at is forgotten (its material zeroed) however the look ends.
  private given Releasable[Sum6KesSigning.SigningKey] = _.forget()

  /** Whether `file` is there: absent only when its lookup says so. A lookup that fails in another
    * way says nothing of the file, and is the failure of its read, where `Files.exists` would
    * answer false. A symbolic link is refused, wherever it leads: the path of the key file was
    * [[resolved]] and the node makes only regular files, so one at either name was put there from
    * outside, and through it a key somewhere else would be read, or erased. So is what is no file,
    * a pipe, a socket or a device: the opening of a pipe that nobody writes to does not return, and
    * the write-back holds the key's lock.
    */
  private def there(file: Path, ops: FileOps): Either[ForgeError, Boolean] =
    io(file)(Either.catchOnly[NoSuchFileException](ops.lookUp(file)).toOption).flatMap {
      case Some(found) if found.isSymbolicLink =>
        Left(
          ForgeError.KesFileFailure(
            file.toString,
            KesFileOperation.LookUp,
            KesFileFailureCause.SymbolicLink
          )
        )
      case Some(found) if found.isOther =>
        Left(
          ForgeError.KeyFile(
            file.toString,
            ForgeKeyProblem.Io(new IOException("not a regular file"))
          )
        )
      case found => Right(found.isDefined)
    }

  /** What `file` holds: none if it is not there, also one that went between the check and the read
    * (#918). A file that could not be looked up or read, or whose reader met a defect, is not
    * judged: its error is the answer, and nothing is done with it.
    */
  private def looked(
      file: Path,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Option[Content]] =
    there(file, ops).flatMap(
      if _ then
        parsed(file).fold(
          error =>
            refused(error) match
              case Some(content)                            => Right(Some(content))
              case None if there(file, ops) == Right(false) => Right(None)
              case None                                     => Left(error),
          key => Right(Some(Content.Key(Using.resource(key)(statusOf))))
        )
      else Right(None)
    )

  /** [[looked]] at the stage of `file`. A stage's name that is a second name of the key file itself
    * (a hard link made from outside) leads to no other key: an exchange would change nothing, and
    * an erasure of the stage would erase the key file. The second name is then removed and nothing
    * is erased. The two are compared through links, so a link is refused before ([[there]]).
    */
  private def lookedAtStage(
      file: Path,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Option[Content]] =
    val next = nextOf(file)
    there(next, ops)
      // one of the two is not there: they are not one file, and the reader of each says the rest
      .flatMap(_ =>
        io(next)(
          Either.catchOnly[NoSuchFileException](ops.sameFile(next, file)).getOrElse(false)
        )
      )
      .flatMap(if _ then removed(next, ops).as(None) else looked(next, ops, parsed))

  /** What a KES key file holds whose read refuses its content with `error`; any other error says
    * nothing of the content. Every case is named, so that a new one is placed here before it
    * compiles; those a KES key file's read does not give are not a refusal of its content.
    */
  private def refused(error: ForgeError): Option[Content] = error match
    case ForgeError.KeyFile(_, problem) =>
      problem match
        case ForgeKeyProblem.EnvelopeType(_, _) |
            ForgeKeyProblem.Json(KeyJsonProblem.NotAnEnvelope(JsonKind.Array)) =>
          Some(Content.Foreign(error))
        case ForgeKeyProblem.Json(_) | ForgeKeyProblem.Field(_, _) | ForgeKeyProblem.Hex(_) |
            ForgeKeyProblem.Cbor(_) | ForgeKeyProblem.ExpectedByteString(_) |
            ForgeKeyProblem.CertificateEnvelope(_) | ForgeKeyProblem.CertificateFields(_) |
            ForgeKeyProblem.FixedBytes(_, _) | ForgeKeyProblem.UnsignedInteger(_) |
            ForgeKeyProblem.NotUtf8(_) =>
          Some(Content.Damaged(error))
        case ForgeKeyProblem.Io(_) | ForgeKeyProblem.Vrf(_) | ForgeKeyProblem.Bls(_) |
            ForgeKeyProblem.OtherPermissions(_) | ForgeKeyProblem.InstanceLocked(_) =>
          None
    case ForgeError.KesKey(_, failure) =>
      failure match
        case Sum6KesSigning.Failure.MissingSeed | Sum6KesSigning.Failure.InvalidSeedLength(_) |
            Sum6KesSigning.Failure.MissingKey | Sum6KesSigning.Failure.InvalidKeyLength(_) |
            Sum6KesSigning.Failure.PeriodOutOfRange(_) |
            Sum6KesSigning.Failure.SeedStateMismatch(_, _, _) |
            Sum6KesSigning.Failure.VerificationKeyMismatch(_) |
            Sum6KesSigning.Failure.RightSeedMismatch(_) =>
          Some(Content.Damaged(error))
        case Sum6KesSigning.Failure.Forgotten | Sum6KesSigning.Failure.Sha512Unavailable(_) =>
          None
    case ForgeError.KesFileFailure(_, _, _) | ForgeError.KeyFilesDefect(_) |
        ForgeError.KesKeyNotCertified(_, _) | ForgeError.CertificateFailure(_) |
        ForgeError.CertificateSignatureRejected | ForgeError.KeyPeriodOutOfRange(_, _, _) |
        ForgeError.KesUpdateInterrupted | ForgeError.KesEvolution(_) | ForgeError.VrfInput(_) |
        ForgeError.VrfProof(_) | ForgeError.LeaderThreshold(_) | ForgeError.NotLeader(_) |
        ForgeError.LedgerViewUnavailable(_, _) | ForgeError.UnsupportedProtocol(_) |
        ForgeError.Assembly(_) | ForgeError.Certify(_) | ForgeError.EndorserBlockUnadmitted |
        ForgeError.HeaderUnjudged(_) =>
      None

  /** Every byte of `bytes` written at `start` and on by `write`, a write of [[FileOps]]. */
  private def writeAll(
      channel: FileChannel,
      bytes: ByteBuffer,
      start: Long,
      file: Path,
      operation: KesFileOperation,
      write: (FileChannel, ByteBuffer, Long) => Int
  ): Either[ForgeError, Long] =
    @tailrec def loop(position: Long): Either[ForgeError, Long] =
      if !bytes.hasRemaining then Right(position)
      else
        at(file, operation)(write(channel, bytes, position)) match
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
    at(file, KesFileOperation.ScrubWrite)(
      FileChannel.open(file, Open.WRITE, LinkOption.NOFOLLOW_LINKS)
    ).flatMap { channel =>
      val scrubbed = at(file, KesFileOperation.ScrubWrite)(channel.size()).flatMap { length =>
        val zeros = new Array[Byte](ZeroChunkSize)
        @tailrec def chunks(offset: Long): Either[ForgeError, Unit] =
          if offset >= length then Right(())
          else
            val bytes = ByteBuffer.wrap(zeros)
            val chunk = math.min(zeros.length.toLong, length - offset).toInt
            bytes.limit(chunk)
            writeAll(channel, bytes, offset, file, KesFileOperation.ScrubWrite, ops.write) match
              case Left(error) => Left(error)
              case Right(_)    => chunks(offset + chunk.toLong)
        val written = chunks(0L).flatMap(_ =>
          at(file, KesFileOperation.ScrubWrite)(
            ops.checkpoint(KesFileBoundary.PredecessorScrubCompleted)
          )
        )
        written.flatMap(_ =>
          at(file, KesFileOperation.ScrubSync) {
            ops.forcePredecessorFile(channel)
            ops.checkpoint(KesFileBoundary.PredecessorFileForced)
          }
        )
      }
      closeAfter(file, KesFileOperation.ScrubSync, channel, scrubbed)
    }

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

  /** How a file is forced to disk. After a force that failed the system can keep the bytes in
    * memory as if they were written: they read back whole, and the next force succeeds, also one
    * made by another process, though they never reached the disk. Nothing in the file says so.
    */
  private enum Forcing:
    /** As it is: this call wrote the bytes, and forced them without a failure; or nothing is erased
      * because of this force.
      */
    case AsItIs

    /** The bytes were there before, and what became of their force is not known: they are written
      * over themselves first, so that the force has them to write.
      */
    case Rewritten

  /** The file `path` forced to disk by `force`. It is [[Forcing.Rewritten]] through the one channel
    * its bytes are read from and forced through: the same bytes at the same place. The end of the
    * process, a short write or a refused one leaves them as they were. A loss of power before the
    * force returns relies on the disk not to damage a sector it is writing over (ADR 0015), so a
    * copy this call forced is not written again.
    */
  private def forced(path: Path, operation: KesFileOperation, forcing: Forcing, ops: FileOps)(
      force: FileChannel => Unit
  ): Either[ForgeError, Unit] =
    val access: Vector[OpenOption] = forcing match
      case Forcing.AsItIs    => Vector(Open.READ)
      case Forcing.Rewritten => Vector(Open.READ, Open.WRITE)
    at(path, operation)(FileChannel.open(path, (access :+ LinkOption.NOFOLLOW_LINKS)*))
      .flatMap { channel =>
        val written = forcing match
          case Forcing.AsItIs => Right(())
          case Forcing.Rewritten =>
            at(path, KesFileOperation.Rewrite)(
              ops.reread(channel)(
                writeAll(channel, _, 0L, path, KesFileOperation.Rewrite, ops.rewrite)
              )
            ).flatten.void
        closeAfter(
          path,
          operation,
          channel,
          written.flatMap(_ => at(path, operation)(force(channel)))
        )
      }

  private def forceStage(file: Path, forcing: Forcing, ops: FileOps): Either[ForgeError, Unit] =
    forced(nextOf(file), KesFileOperation.StageSync, forcing, ops) { channel =>
      ops.forceStageFile(channel)
      ops.checkpoint(KesFileBoundary.StagedFileForced)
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
            java.util.Set.of[OpenOption](Open.CREATE_NEW, Open.WRITE),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
          )
        )
        .getOrElse(FileChannel.open(next, Open.CREATE_NEW, Open.WRITE))
    }.flatMap { channel =>
      val written = writeAll(channel, envelope, 0L, file, KesFileOperation.StageWrite, ops.write)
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
    def failed(cause: KesFileFailureCause) =
      ForgeError.KesFileFailure(file.toString, KesFileOperation.StageReadback, cause)
    def mismatch(actual: Sum6KesSigning.SigningKey): Option[KesStageMismatch] =
      if actual.period != expected.period then
        Some(KesStageMismatch.Period(expected.period, actual.period))
      else if actual.verificationKey != expected.verificationKey then
        Some(KesStageMismatch.VerificationKey(expected.verificationKey, actual.verificationKey))
      else Option.unless(actual.sameMaterial(expected))(KesStageMismatch.SerializedKeyBytes)
    KeyFiles
      .kesSigningKeyRead(next.toString, ops.readStage(_, next))
      .leftMap(e => failed(KesFileFailureCause.FileSystem(e)))
      .flatMap(_.leftMap(e => failed(KesFileFailureCause.StageReadback(e))))
      .flatMap(found =>
        Using
          .resource(found)(mismatch)
          .map(m => failed(KesFileFailureCause.StagedKeyMismatch(m)))
          .toLeft(())
      )
      .flatMap(_ =>
        at(file, KesFileOperation.StageReadback)(
          ops.checkpoint(KesFileBoundary.StagedReadbackValidated)
        )
      )

  /** Test seam for staging a key without deleting an existing, possibly sole-valid `.next`. */
  private[forge] def stage(file: Path, key: Sum6KesSigning.SigningKey): Either[ForgeError, Unit] =
    stage(file, key, Nio)

  private[forge] def stageWith(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps
  ): Either[ForgeError, Unit] = stage(file, key, ops)

  private[forge] def scrub(file: Path): Either[ForgeError, Unit] = overwrite(file, Nio)

  private def replacing(file: Path, cause: KesFileFailureCause): ForgeError =
    ForgeError.KesFileFailure(file.toString, KesFileOperation.Rename, cause)

  private def missing(file: Path): ForgeError =
    ForgeError.KeyFile(
      file.toString,
      ForgeKeyProblem.Io(new NoSuchFileException(file.toString))
    )

  /** The stage forced to disk, and its directory entry after it. */
  private def stageDurable(file: Path, forcing: Forcing, ops: FileOps): Either[ForgeError, Unit] =
    forceStage(file, forcing, ops).flatMap(_ =>
      syncDirectory(
        file,
        KesFileOperation.DirectorySyncBeforeErase,
        KesFileBoundary.DirectoryForcedBeforeErase,
        ops.forceDirectoryBeforeErase,
        ops
      )
    )

  /** The key file forced to disk, and its directory entry after it: a replacement whose force
    * failed, and a file put there from outside, are known to be on disk at its name.
    */
  private def keyDurable(file: Path, forcing: Forcing, ops: FileOps): Either[ForgeError, Unit] =
    val operation = KesFileOperation.DirectorySyncAfterRename
    forced(file, operation, forcing, ops)(ops.forceKeyFile).flatMap(_ =>
      syncDirectory(
        file,
        operation,
        KesFileBoundary.DirectoryForcedAfterRename,
        ops.forceDirectoryAfterRename,
        ops
      )
    )

  /** The stage, judged to hold `judged`, erased and removed, once the key file is on disk and holds
    * `held` or the same key further on. That is enough for a stage that was damaged before too: the
    * exception of [[KesFiles]], since no key can be told from what it holds. An erasure that fails
    * is the failure, and the file is left where it is, for a later attempt: its name removed,
    * nothing could find the key's bytes again.
    */
  private def eraseStage(
      file: Path,
      held: KeyStatus,
      forcing: Forcing,
      judged: Content,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Unit] =
    keyDurable(file, forcing, ops).flatMap(_ => looked(file, ops, parsed)).flatMap {
      case Some(Content.Key(main)) if main == held =>
        lookedAtStage(file, ops, parsed).flatMap {
          case Some(found) if judged.is(found) => erased(nextOf(file), ops, parsed)
          case Some(found)                     => Left(notStaged(file, held, Some(found)))
          case None                            => Right(())
        }
      // put there after the force: it is on disk only once it is written and forced itself
      case Some(Content.Key(main))
          if main.verificationKey == held.verificationKey && main.period > held.period =>
        eraseStage(file, main, Forcing.Rewritten, judged, ops, parsed)
      case Some(_) => Left(replacing(file, KesFileFailureCause.KeyFileReplaced))
      case None    => Left(missing(file))
    }

  /** The name `next` removed, and its directory forced after it: until then a loss of power can
    * bring the name back.
    */
  private def removed(next: Path, ops: FileOps): Either[ForgeError, Unit] =
    at(next, KesFileOperation.Cleanup)(ops.remove(next)).flatMap(_ =>
      syncDirectory(
        next,
        KesFileOperation.Cleanup,
        KesFileBoundary.DirectoryForcedAfterErase,
        ops.forceDirectoryAfterErase,
        ops
      )
    )

  /** `next` erased, and removed unless it is a key again: one put at its name meanwhile. */
  private def erased(next: Path, ops: FileOps, parsed: Parsed): Either[ForgeError, Unit] =
    overwrite(next, ops).flatMap(_ => looked(next, ops, parsed)).flatMap {
      case Some(Content.Key(_) | Content.Foreign(_)) =>
        Left(
          ForgeError.KesFileFailure(
            next.toString,
            KesFileOperation.Cleanup,
            KesFileFailureCause.OtherKeyStaged
          )
        )
      case Some(Content.Damaged(_)) | None => removed(next, ops)
    }

  /** Why the stage of `file`, found to hold `found`, is not the one of `own`. */
  private def notStaged(file: Path, own: KeyStatus, found: Option[Content]): ForgeError =
    found match
      case None =>
        replacing(
          file,
          KesFileFailureCause.FileSystem(new NoSuchFileException(nextOf(file).toString))
        )
      case Some(Content.Damaged(refusal)) => refusal
      case Some(Content.Foreign(_))       => replacing(file, KesFileFailureCause.OtherKeyStaged)
      case Some(Content.Key(key)) if key.verificationKey != own.verificationKey =>
        replacing(file, KesFileFailureCause.OtherKeyStaged)
      case Some(Content.Key(key)) =>
        replacing(
          file,
          KesFileFailureCause.StagedKeyMismatch(KesStageMismatch.Period(own.period, key.period))
        )

  private def staging(
      file: Path,
      own: KeyStatus,
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Unit] =
    looked(nextOf(file), ops, parsed).flatMap(found =>
      if found.contains(Content.Key(own)) then Right(()) else Left(notStaged(file, own, found))
    )

  /** Why a replacement of the key file stopped. */
  private enum Stop:
    /** The key file is not the one judged any more: it is `found`, or not there. Neither file was
      * touched.
      */
    case Overtaken(found: Option[Content])

    /** `renamed`: a rename without the atomic exchange, for that reason, was made before. */
    case Failed(error: ForgeError, renamed: Option[NoExchange])

    def after(by: Option[WriteProtocol]): Stop = (this, by) match
      case (Failed(error, None), Some(WriteProtocol.Renamed(reason))) => Failed(error, Some(reason))
      case _                                                          => this

  extension [A](result: Either[ForgeError, A])
    private def orStop: Either[Stop, A] = result.leftMap(Stop.Failed(_, None))

  /** The stage, which holds `own`, put in the key file's place once it is durable, forced as
    * `forcing` says, and read back.
    *
    * The key file is judged again right before it is replaced: only `judged` is. What an exchange
    * moved to the stage's name is judged before it is erased too, since the exchange takes whatever
    * is there, and moved back if it is not the predecessor ([[undone]]). Without the exchange the
    * file is judged right before its erasure, and again before the rename; from the erasure on the
    * stage is the only whole key and stays, whatever is found. What is put there between such a
    * check and the step after it is lost: no call makes the two one.
    */
  private def install(
      file: Path,
      judged: Content,
      own: KeyStatus,
      forcing: Forcing,
      ops: FileOps,
      parsed: Parsed
  ): Either[Stop, WriteProtocol] =
    val next = nextOf(file)
    def ifJudged(step: => Either[Stop, WriteProtocol]): Either[Stop, WriteProtocol] =
      looked(file, ops, parsed).orStop.flatMap(found =>
        if found.exists(judged.is) then step else Left(Stop.Overtaken(found))
      )
    def exchanged: Either[ForgeError, Unit] =
      at(file, KesFileOperation.Rename)(ops.checkpoint(KesFileBoundary.AtomicExchangeCompleted))
        .flatMap(_ =>
          looked(next, ops, parsed) match
            case Right(Some(displaced)) if !judged.is(displaced) =>
              undone(file, own, None, ops, parsed)
            // the stage, now the key file, was written and forced before the exchange
            case Right(_)    => eraseStage(file, own, Forcing.AsItIs, judged, ops, parsed)
            case Left(error) => undone(file, own, Some(error), ops, parsed)
        )
    def scrubbed(reason: NoExchange): Either[Stop, WriteProtocol] =
      staging(file, own, ops, parsed)
        .flatMap(_ => overwrite(file, ops))
        .flatMap(_ => looked(file, ops, parsed))
        .flatMap {
          case Some(Content.Damaged(_)) => staging(file, own, ops, parsed)
          case Some(Content.Key(_) | Content.Foreign(_)) =>
            Left(replacing(file, KesFileFailureCause.KeyFileReplaced))
          case None => Left(missing(file))
        }
        .flatMap(_ => at(file, KesFileOperation.Rename)(ops.rename(next, file)))
        .orStop
        .flatMap(_ =>
          at(file, KesFileOperation.Rename)(ops.checkpoint(KesFileBoundary.AtomicRenameCompleted))
            .flatMap(_ => keyDurable(file, Forcing.AsItIs, ops))
            .bimap(Stop.Failed(_, Some(reason)), _ => WriteProtocol.Renamed(reason))
        )
    stageDurable(file, forcing, ops)
      .flatMap(_ => staging(file, own, ops, parsed))
      .orStop
      .flatMap(_ =>
        ifJudged(ops.exchange(next, file) match
          case Exchange.Swapped => exchanged.orStop.as(WriteProtocol.Exchanged)
          // `ENOENT` names either path: the key file, or a stage that went missing meanwhile
          case Exchange.Absent              => ifJudged(Left(notStaged(file, own, None)).orStop)
          case Exchange.Unsupported(reason) => ifJudged(scrubbed(reason))
          case Exchange.Failed(errno) =>
            Left(replacing(file, KesFileFailureCause.Exchange(errno))).orStop
          case Exchange.Defect(cause) =>
            Left(replacing(file, KesFileFailureCause.FileSystem(cause))).orStop)
      )

  /** The end of an exchange that moved something else than the predecessor to the stage's name, or
    * a file whose read failed with `unread`: it is moved back by a second exchange, if the key file
    * still holds the stage's key `own`. Nothing is erased, and it is a failure either way.
    */
  private def undone(
      file: Path,
      own: KeyStatus,
      unread: Option[ForgeError],
      ops: FileOps,
      parsed: Parsed
  ): Either[ForgeError, Unit] =
    val next = nextOf(file)
    def holdsOwn(path: Path) = looked(path, ops, parsed) == Right(Some(Content.Key(own)))
    if holdsOwn(file) && ops.exchange(next, file) == Exchange.Swapped && holdsOwn(next) then
      // forced as it is: nothing is erased for it, and what cannot be read is not written
      keyDurable(file, Forcing.AsItIs, ops).flatMap(_ =>
        Left(unread.fold(replacing(file, KesFileFailureCause.KeyFileReplaced)) {
          // it is at the key file's name again
          case ForgeError.KeyFile(_, problem) => ForgeError.KeyFile(file.toString, problem)
          case ForgeError.KesFileFailure(_, operation, cause) =>
            ForgeError.KesFileFailure(file.toString, operation, cause)
          case other => other
        })
      )
    else Left(unread.getOrElse(replacing(file, KesFileFailureCause.ReplacedKeyDisplaced)))

  /** Who asks for the key file and its stage to be put in order: what a stage must be to be used,
    * and when one is in the way.
    */
  private enum Wanted:
    /** A start or a reload, whose operational certificate names the KES key `key`. */
    case Certified(key: Bytes)

    /** The write-back of the key in memory. */
    case InMemory(key: KeyStatus)

    def verificationKey: Bytes = this match
      case Certified(key) => key
      case InMemory(key)  => key.verificationKey

    /** Whether `key` is further on than the key wanted, so that the files are not for this node to
      * change: the key in memory is behind them.
      */
    def behind(key: KeyStatus): Boolean = this match
      case Certified(_)  => false
      case InMemory(own) => key.period > own.period

    /** Whether a stage of the key may take the place of the damaged `file`, which cannot say which
      * key it held or at which period. The key in memory replaces the stage at once if it is
      * further on. For a certificate only beside a file this node was erasing ([[erasing]]): that
      * erasure begins once the stage is durable, so the stage is the erased key's successor. Any
      * other damage says nothing of the stage: after an exchange it is the predecessor that lies
      * there.
      */
    def replaces(file: Path, ops: FileOps): Either[ForgeError, Boolean] = this match
      case Certified(_) => erasing(file, ops)
      case InMemory(_)  => Right(true)

    /** Beside `main`, a whole stage of another key, which is never erased: it is in the way of a
      * write-back that needs the stage's name. One that does not goes on, so that the key file is
      * forced, and fails at its end ([[written]]), or at that force; a start or a reload goes on.
      */
    def besideOther(file: Path, main: Content): Either[ForgeError, Unit] = (this, main) match
      case (InMemory(own), _) if main != Content.Key(own) =>
        Left(replacing(file, KesFileFailureCause.OtherKeyStaged))
      case (_, Content.Damaged(refusal))            => Left(refusal)
      case (_, Content.Key(_) | Content.Foreign(_)) => Right(())

  /** What is known of the key file on the disk once it is in order with its stage. */
  private enum OnDisk:
    /** As it was found: what became of the force of its bytes is not known. */
    case Uncertain

    /** Written over itself, forced and read back by this call, for the erasure of the stage beside
      * it. It may be the only whole copy since, so it is not written again.
      */
    case Ensured

    /** The stage, forced by this call, put in its place. */
    case Placed(by: WriteProtocol)

    /** How this call put a stage in the key file's place, if it did. */
    def placed: Option[WriteProtocol] = this match
      case Placed(by)          => Some(by)
      case Uncertain | Ensured => None

    /** How the key file is forced from here on. */
    def forcing: Forcing = this match
      case Uncertain           => Forcing.Rewritten
      case Ensured | Placed(_) => Forcing.AsItIs

  /** The key file, judged to hold `main` (the key wanted, or damage), put in order with its stage:
    * what it holds then, the newest whole key of the two, with no stage of that key left; and what
    * is known of it on the disk. A damaged stage beside a whole key file is erased. A damaged key
    * file with nothing to replace it stays, and so do two damaged files, with the key file's
    * refusal: nothing shows that either is not worth keeping.
    */
  private def inOrder(
      file: Path,
      main: Content,
      wanted: Wanted,
      ops: FileOps,
      parsed: Parsed
  ): Either[Stop, (Content, OnDisk)] =
    def erase(held: KeyStatus, stage: Content) =
      eraseStage(file, held, Forcing.Rewritten, stage, ops, parsed).orStop
        .as(main -> OnDisk.Ensured)
    def use(staged: KeyStatus) =
      install(file, main, staged, Forcing.Rewritten, ops, parsed)
        .map(by => Content.Key(staged) -> OnDisk.Placed(by))
    lookedAtStage(file, ops, parsed).orStop.flatMap {
      case None => Right(main -> OnDisk.Uncertain)
      case Some(stage) if stage.isOther(wanted.verificationKey) =>
        wanted.besideOther(file, main).orStop.as(main -> OnDisk.Uncertain)
      case Some(Content.Key(staged)) if wanted.behind(staged) =>
        Left(replacing(file, KesFileFailureCause.LaterKeyOnFile)).orStop
      case Some(stage) =>
        (main, stage) match
          case (Content.Key(held), Content.Key(staged)) if staged.period > held.period =>
            use(staged)
          case (Content.Key(held), _) => erase(held, stage)
          case (Content.Damaged(refusal), Content.Key(staged)) =>
            wanted
              .replaces(file, ops)
              .orStop
              .flatMap(if _ then use(staged) else Left(refusal).orStop)
          case (Content.Damaged(refusal), Content.Damaged(_) | Content.Foreign(_)) =>
            Left(refusal).orStop
          case (Content.Foreign(refusal), _) => Left(refusal).orStop
    }

  /** Write `key` as the content of `file`, replacing the key it holds when that is the same KES key
    * at an earlier period (or is damaged). A file that is not there is not made
    * ([[Persisted.Absent]], #918); a file or a stage that cannot be read, holds the key at a later
    * period, or is a stage of another key in the way is a failure that changes nothing.
    */
  def persist(file: Path, key: Sum6KesSigning.SigningKey): Persisted =
    persistWith(file, key, Nio)

  private[forge] def persistWith(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps,
      parsed: Parsed = parse
  ): Persisted =
    written(file, key, ops, parsed)
      .recoverWith { case Stop.Overtaken(found) => overtaken(file, found) }
      .fold(
        {
          case Stop.Failed(error, Some(reason)) => Persisted.FailedAfterRename(error, reason)
          case Stop.Failed(error, None)         => Persisted.Failed(error)
          case Stop.Overtaken(_)                => Persisted.Absent(file.toString)
        },
        identity
      )

  private def overtaken(file: Path, found: Option[Content]): Either[Stop, Persisted] =
    found.fold(Right(Persisted.Absent(file.toString)))(_ =>
      Left(replacing(file, KesFileFailureCause.KeyFileReplaced)).orStop
    )

  private def written(
      file: Path,
      key: Sum6KesSigning.SigningKey,
      ops: FileOps,
      parsed: Parsed
  ): Either[Stop, Persisted] =
    val own = statusOf(key)
    // a new stage put in place of `main`; erased where the key file has gone or holds another key by
    // then, but only if `main` was whole: beside damage the stage may be the only whole key. Nor
    // where this write-back put a stage in place before, `earlier`: that one was not read back at
    // the key file's name, so the new stage may be the only whole copy
    def staged(main: Content, earlier: Option[WriteProtocol]): Either[Stop, WriteProtocol] =
      stage(file, key, ops).orStop
        .flatMap(_ => install(file, main, own, Forcing.AsItIs, ops, parsed))
        .leftFlatMap {
          case stop @ Stop.Overtaken(found)
              if main.isKey && earlier.isEmpty && found.forall(_.isOther(own.verificationKey)) =>
            staging(file, own, ops, parsed)
              .flatMap(_ => erased(nextOf(file), ops, parsed))
              .orStop
              .flatMap(_ => Left(stop))
          case stop => Left(stop)
        }
    // success is what the files hold at the end, not what was done to them
    def concluded(by: Option[WriteProtocol]): Either[Stop, Persisted] =
      looked(file, ops, parsed)
        .product(lookedAtStage(file, ops, parsed))
        .orStop
        .flatMap {
          case (None, _)                           => overtaken(file, None)
          case (Some(Content.Foreign(refusal)), _) => Left(refusal).orStop
          case (Some(main), _) if main.isOther(own.verificationKey) =>
            Right(Persisted.Superseded)
          case (Some(main), _) if main != Content.Key(own) => overtaken(file, Some(main))
          case (_, Some(stage)) if stage.isOther(own.verificationKey) =>
            Left(replacing(file, KesFileFailureCause.OtherKeyStaged)).orStop
          case (_, Some(Content.Key(_) | Content.Foreign(_))) =>
            Left(replacing(file, KesFileFailureCause.StageStillPresent)).orStop
          case (_, Some(Content.Damaged(refusal))) => Left(refusal).orStop
          case (_, None) => Right(by.fold(Persisted.Unchanged)(Persisted.Written(_)))
        }
        .leftMap(_.after(by))
    looked(file, ops, parsed).orStop.flatMap {
      case None => overtaken(file, None)
      // not a new pair: no start could load it, so it is a failure, made again like any other
      case Some(Content.Foreign(refusal)) => Left(refusal).orStop
      case Some(main) if main.isOther(own.verificationKey) =>
        Right(Persisted.Superseded)
      case Some(Content.Key(main)) if main.period > own.period =>
        Left(replacing(file, KesFileFailureCause.LaterKeyOnFile)).orStop
      case Some(main) =>
        inOrder(file, main, Wanted.InMemory(own), ops, parsed).flatMap { (now, onDisk) =>
          val by = onDisk.placed
          val put =
            // success says that the key is on disk, also one found in place
            if now == Content.Key(own) then keyDurable(file, onDisk.forcing, ops).orStop.as(by)
            else staged(now, by).map(Some(_))
          put
            .flatMap(concluded)
            .recoverWith { case Stop.Overtaken(found) => overtaken(file, found) }
            .leftMap(_.after(by))
        }
    }

  /** Whether `file`, whose content is refused, is a key file whose erasure had begun: it holds a
    * zero byte. The erasure writes zeros over the whole file, so whichever part of it reached the
    * disk left some, and no envelope holds one.
    */
  private def erasing(file: Path, ops: FileOps): Either[ForgeError, Boolean] =
    io(file)(
      Scratch.within { s =>
        val bytes = ops.readDamaged(s, file)
        s.array(bytes).contains(0.toByte)
      }
    )

  /** The key of `file`, whose operational certificate names the KES key `certified`, after any
    * replacement that a crash interrupted is put right.
    */
  def recover(file: Path, certified: Bytes): Either[ForgeError, Sum6KesSigning.SigningKey] =
    recoverWith(file, Nio, certified)

  /** [[recover]] through `ops`, each key file read by `parsed`, a seam for the suites. A key file
    * whose key the certificate does not name is refused before its stage is looked at: which of the
    * files is the operator's to keep is not the node's to say. A key file that is not there is not
    * made from a stage (#918). The key is read once the files are in order, and is the one the
    * certificate names, at no earlier period than the files were found to hold it at, or is not the
    * answer: an earlier key seen at the final read is refused. Another program that changes both
    * files between the looks can still have an earlier period taken (ADR 0015's accepted limit).
    * Otherwise the two files are put in order as [[inOrder]] says.
    *
    * The key file and its directory are forced before the key is read, also where nothing had to be
    * put in order: a rename may have been made whose force failed, or never came. Where that force
    * fails the key is still taken, and nothing says so. Nothing is erased after it, and what a loss
    * of power could bring back after the node's own rename, the stage beside the erased
    * predecessor, a start recovers. A key put there from outside has no such stage: it is as
    * durable as whoever put it there made it.
    */
  private[forge] def recoverWith(
      file: Path,
      ops: FileOps,
      certified: Bytes,
      parsed: Parsed = parse
  ): Either[ForgeError, Sum6KesSigning.SigningKey] =
    def named(key: Bytes): Either[ForgeError, Unit] =
      Either.cond(key == certified, (), ForgeError.KesKeyNotCertified(certified, key))
    def read(held: KeyStatus): Either[ForgeError, Sum6KesSigning.SigningKey] =
      def notBefore(period: Int): Either[ForgeError, Unit] =
        Either.cond(
          period >= held.period,
          (),
          replacing(file, KesFileFailureCause.KeyFileReplaced)
        )
      parsed(file).flatMap(key =>
        KeyFiles.erasedUnless(
          key,
          named(key.verificationKey).flatMap(_ => notBefore(key.period)).as(key)
        )(_ => true)
      )
    looked(file, ops, parsed).flatMap {
      case None => Left(missing(file))
      case Some(main) =>
        val checked = main match
          case Content.Key(key)         => named(key.verificationKey)
          case Content.Foreign(refusal) => Left(refusal)
          case Content.Damaged(_)       => Right(())
        checked
          .flatMap(_ =>
            inOrder(file, main, Wanted.Certified(certified), ops, parsed).leftMap {
              case Stop.Failed(error, _)   => error
              case Stop.Overtaken(None)    => missing(file)
              case Stop.Overtaken(Some(_)) => replacing(file, KesFileFailureCause.KeyFileReplaced)
            }
          )
          .flatMap {
            case (Content.Key(held), _) =>
              val _ = keyDurable(file, Forcing.AsItIs, ops)
              read(held)
            case (Content.Damaged(refusal), _) => Left(refusal)
            case (Content.Foreign(refusal), _) => Left(refusal)
          }
    }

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
                        recoverWith(real, ops, opCert.hotVkey).fold(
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
