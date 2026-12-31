// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files as JFiles, LinkOption, Path as JPath, StandardOpenOption}
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.CRC32
import scala.annotation.tailrec
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters.*
import scala.util.Using
import cats.Functor
import cats.effect.{Async, Clock, Ref, Resource}
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.Path
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockTransport,
  BlockTransportError,
  ChainError,
  FileKind,
  NetworkIdentity,
  StorageError,
  StoredNetworkIdentity
}
import xyz.kd5ujc.scarab.protocol.{ChainSync, DijkstraNotYet, Era, ReferenceBuild}

/** Why a source or target path could not be resolved with POSIX traversal semantics. */
enum PathProblem:
  case NotDirectory(at: String)
  case MissingParentTraversal(at: String)
  case TooManySymlinks(at: String)
  case SymlinkedImmutable(at: String)
  case HardLinkedImmutable(at: String)
  case MountedImmutable(at: String)
  case UnsharedDatabaseLease(db: String, lock: String)

  def message: String = this match
    case NotDirectory(at)           => s"$at is not a directory"
    case MissingParentTraversal(at) => s"cannot traverse '..' through non-existent path $at"
    case TooManySymlinks(at)        => s"too many levels of symbolic links at $at"
    case SymlinkedImmutable(at) =>
      s"$at is a symbolic link redirecting writable immutable storage outside the target database lease"
    case HardLinkedImmutable(at) =>
      s"$at has multiple hard links and may alias writable immutable storage outside the target database lease"
    case MountedImmutable(at) =>
      s"$at is a nested mount point redirecting writable immutable storage outside the target database lease"
    case UnsharedDatabaseLease(db, lock) =>
      s"$db and its sibling lease $lock are on different mounts without a paired host lock mount; mount the parent directory together or bind-mount the sibling lease"

/** Which source metadata file failed its bounded read check. */
enum SourceMetadataKind:
  case NetworkIdentity
  case Format

  def label: String = this match
    case NetworkIdentity => "network-identity"
    case Format          => "immutable/format"

/** Why a source metadata file failed its bounded read check. */
enum MetadataProblem:
  case NotRegularFile(kind: SourceMetadataKind)
  case TooLarge(kind: SourceMetadataKind, limitBytes: Int)

  def message: String = this match
    case NotRegularFile(k) => s"${k.label} is not a regular file"
    case TooLarge(k, max)  => s"${k.label} exceeds maximum $max bytes"

/** Typed cause for a corrupt source chunk index or chunk data file. */
enum ChunkCorruption:
  case IndexNotRegularFile
  case EntryNotRegularFile
  case MissingDataFile
  case OrphanDataFile
  case InvalidIndexLength(length: Long)
  case IndexTooManyEntries(entries: Long, maximum: Long)
  case TruncatedIndexHeader
  case TruncatedIndexEntry(entryIndex: Long)
  case SlotOutsideChunk(entryIndex: Long, slot: BigInt, chunk: Int)
  case EntryOutOfBounds(entryIndex: Long, offset: Long, length: Int, dataSize: Long)
  case TruncatedDataRead(entryIndex: Long)
  case CrcMismatch(entryIndex: Long, expected: Int, actual: Int)

  def message: String = this match
    case IndexNotRegularFile        => "chunk index is not a regular file"
    case EntryNotRegularFile        => "immutable store entry is not a regular file"
    case MissingDataFile            => "missing chunk data file"
    case OrphanDataFile             => "chunk data file has no matching index"
    case InvalidIndexLength(length) => s"invalid index length $length"
    case IndexTooManyEntries(entries, maximum) =>
      s"index has $entries entries, exceeding maximum $maximum"
    case TruncatedIndexHeader         => "truncated index header"
    case TruncatedIndexEntry(idx)     => s"truncated index at entry $idx"
    case SlotOutsideChunk(idx, s, ch) => s"entry $idx slot $s does not belong to chunk $ch"
    case EntryOutOfBounds(idx, o, l, s) =>
      s"entry $idx out of bounds (offset=$o, length=$l, size=$s)"
    case TruncatedDataRead(idx)     => s"truncated read at entry $idx"
    case CrcMismatch(idx, exp, act) => s"CRC32 mismatch at entry $idx (expected=$exp, actual=$act)"

/** Why a Scalus-marked Scarab database's immutable blocks were not imported. */
enum ScalusDbImportError:
  /** The source or target path cannot be traversed (e.g. `..` through a file/missing directory or
    * symlink loop).
    */
  case InvalidPath(path: String, cause: PathProblem)

  /** The source and target paths (or their `immutable/` directories) overlap or alias. */
  case OverlappingDatabases(source: String, target: String)

  /** The target database is itself marked as an evaluation-only Scalus database. */
  case TargetScalusMarked(path: String)

  /** The target database contains non-immutable state (such as `snapshots/`, `utxo/`, `volatile/`,
    * or `received/`) that could defeat genesis replay under `--plutus-vm scarab`.
    */
  case TargetNotClean(path: String, unexpectedEntries: Vector[String])

  /** Path A copies only `immutable/` and cannot carry the separate Leios endorser-block store. */
  case LeiosUnsupported(build: ReferenceBuild)

  /** The source database lacks a verified `network-identity` file. */
  case SourceIdentityMissing(path: String)

  /** The source database has no `immutable/` directory. */
  case SourceMissing(path: String)

  /** Reading the source database failed. */
  case Source(error: StorageError)

  /** Writing to the target database failed. */
  case Target(error: StorageError)

  /** A chunk index or block payload in the source is malformed or fails its CRC32. */
  case CorruptChunk(path: String, cause: ChunkCorruption)

  /** A source metadata file (`network-identity` or `immutable/format`) is invalid or oversized. */
  case CorruptMetadata(path: String, cause: MetadataProblem)

  /** A block in the source does not decode. */
  case Undecodable(slot: BigInt, cause: ChainError)

  /** A Dijkstra block under a release build that does not store Dijkstra blocks. */
  case EraNotYet(slot: BigInt, part: DijkstraNotYet)

  /** The block's own header hash differs from the hash recorded in its chunk index. */
  case HeaderHashDisagrees(slot: BigInt, indexed: String, computed: String)

  /** The block's own header slot differs from the slot recorded in its chunk index. */
  case SlotDisagrees(indexed: BigInt, block: BigInt)

  /** A Shelley-based block's decoded body size or body hash disagrees with its header commitment.
    */
  case BodyCommitmentDisagrees(
      slot: BigInt,
      expectedHash: String,
      foundHash: String,
      expectedSize: BigInt,
      foundSize: BigInt
  )

  /** A Shelley-family or Byron block failed transport decoding or body payload proof verification.
    */
  case InvalidBlockBody(slot: BigInt, cause: BlockTransportError)

  /** A block does not follow the previous block's slot ordering rule (only a Byron main block may
    * share its preceding Byron boundary block's slot).
    */
  case SlotOrderViolation(
      slot: BigInt,
      previousSlot: BigInt,
      previousBoundary: Boolean,
      boundary: Boolean
  )

  /** A block does not name its predecessor, or breaks block numbering. */
  case BrokenLink(slot: BigInt, expected: String, found: String)
  case BlockNumberJump(slot: BigInt, expected: BigInt, found: BigInt)

  /** The first block does not follow the configured genesis: another network or genesis. */
  case ForeignGenesis(found: String, expected: String)

  /** The target store holds a chain that the source does not contain. */
  case TargetNotInSource(slot: BigInt, hash: String)

  /** The target store's stored prefix disagrees with the source chain (missing or extra blocks
    * before the destination tip).
    */
  case TargetPrefixMismatch(slot: BigInt, hash: String, tipSlot: BigInt, tipHash: String)

  def message: String = this match
    case InvalidPath(p, c) => s"invalid path $p: ${c.message}"
    case OverlappingDatabases(s, t) =>
      s"source ($s) and target ($t) databases or immutable stores overlap or alias"
    case TargetScalusMarked(p) =>
      s"target database $p is marked as a Scalus evaluation database; import into a clean Scarab database"
    case TargetNotClean(p, entries) =>
      s"target database $p is not clean (found ${entries.mkString(", ")}); Path A requires a clean or immutable-only target so genesis replay cannot restore an existing snapshot"
    case LeiosUnsupported(b) =>
      s"import-scalus-db does not support reference build ${b.name}: Path A copies immutable/ only and omits the separate Leios endorser-block store required to replay certifying Dijkstra blocks"
    case SourceIdentityMissing(p) =>
      s"source database $p has no verified network-identity file; refusing unauthenticated import"
    case SourceMissing(p) =>
      s"$p does not exist: not a Scarab database immutable store"
    case Source(e)             => s"source database: ${e.message}"
    case Target(e)             => s"target database: ${e.message}"
    case CorruptChunk(p, c)    => s"source chunk $p is corrupt: ${c.message}"
    case CorruptMetadata(p, c) => s"source metadata $p is corrupt: ${c.message}"
    case Undecodable(s, r)     => s"block at slot $s does not decode: ${r.message}"
    case EraNotYet(s, p)       => s"block at slot $s: ${p.message}"
    case HeaderHashDisagrees(s, i, c) =>
      s"block at slot $s: the index lists hash $i, the block's header hashes to $c"
    case SlotDisagrees(i, b) => s"the index places a block at slot $i, its header says $b"
    case BodyCommitmentDisagrees(s, eh, fh, es, fs) =>
      s"block at slot $s: body commitment mismatch (header hash=$eh size=$es, body hash=$fh size=$fs)"
    case InvalidBlockBody(s, cause) =>
      s"block at slot $s: block body transport check failed: ${cause.message}"
    case SlotOrderViolation(s, prev, prevBoundary, boundary) =>
      s"block at slot $s (boundary=$boundary) violates slot order after slot $prev (boundary=$prevBoundary)"
    case BrokenLink(s, e, f) =>
      s"block at slot $s names $f as its predecessor, expected $e"
    case BlockNumberJump(s, e, f) => s"block at slot $s has number $f, expected $e"
    case ForeignGenesis(f, e) =>
      s"the first block names $f as its predecessor, the configured genesis requires $e: another network or genesis"
    case TargetNotInSource(s, h) =>
      s"the target database ends at slot $s (${h.take(16)}), which the source database does not contain"
    case TargetPrefixMismatch(s, h, ts, th) =>
      s"the target database prefix disagrees with source at slot $s (${h.take(16)}) before tip slot $ts (${th.take(16)})"

/** Block-only import from a Scalus-marked (or unmarked) Scarab database into a clean Scarab
  * database (Path A, issue #43; evaluator isolation policy in ADR 0027).
  *
  * Mirrors [[xyz.kd5ujc.scarab.storage.haskell.HaskellImport]]: reads only the raw `immutable/`
  * chunks from `scalusDb` (never writes to `scalusDb`, never copies `snapshots/`, `utxo/`,
  * `volatile/`, or `.plutus-vm-scalus`), streams blocks one at a time through a scoped read-only
  * channel, verifies source network identity, chunk CRCs, block decoding, header hashes, slots,
  * chain links and block numbering (including block 0 at origin and header-verified `--stop-slot`),
  * and appends verified blocks into `db/immutable` so `--plutus-vm scarab` can replay them locally
  * from genesis with its own evaluator without re-downloading from peers.
  */
object ScalusDbImport:
  private val MaxBlockBytes = 2500000

  /** At most two blocks per slot (one Byron EBB plus one main block) can occupy a chunk. */
  private val MaxChunkEntries: Long = FileImmutableStore.DefaultChunkSlots * 2L
  private val MaxSourceIdentityBytes: Int = 16 * 1024
  private val MaxSourceFormatBytes: Int = 1024
  private val MaxSymlinkDepth = 40
  private val FormatChunkSlotsSuffix = " chunkSlots="

  final case class Config(
      scalusDb: Path,
      db: Path,
      identity: NetworkIdentity,
      byronEpochSlots: BigInt,
      stopSlot: Option[Long] = None,
      batch: Int = 10000,
      build: ReferenceBuild = ReferenceBuild.Default
  )

  final case class Progress(appended: Long, skipped: Long, chunks: Int, slot: BigInt)

  final case class Report(
      appended: Long,
      skipped: Long,
      chunks: Int,
      tip: Option[BlockRef],
      stoppedAtSlot: Boolean,
      elapsed: FiniteDuration
  )

  private enum Phase:
    case Skipping(tip: BlockRef, previous: Option[BlockRef])
    case Linking(previous: Option[BlockRef])
    case Stopped(pendingTip: Option[BlockRef])

  private final case class State(phase: Phase, appended: Long, skipped: Long)

  private final case class ReadBlock(ref: BlockRef, raw: Bytes)

  /** Resolve a path left-to-right with POSIX filesystem semantics: symlinks are expanded before
    * interpreting any following `..`, traversal of `..` or child segments through a non-directory
    * or missing component is refused (`ENOTDIR`/`ENOENT`), symlink depth overflow is refused
    * (`ELOOP`), and missing components are only allowed in a creatable trailing path.
    */
  private def resolveFilesystem(raw: JPath): Either[ScalusDbImportError, JPath] =
    def segmentsOf(p: JPath): List[String] =
      (0 until p.getNameCount).map(i => p.getName(i).toString).toList

    def invalid(problem: PathProblem): Either[ScalusDbImportError, JPath] =
      Left(ScalusDbImportError.InvalidPath(raw.toString, problem))

    @tailrec
    def step(
        current: JPath,
        remaining: List[String],
        depth: Int,
        missing: Boolean
    ): Either[ScalusDbImportError, JPath] =
      remaining match
        case Nil => Right(current)
        case "." :: tail =>
          if missing || !JFiles.isDirectory(current) then
            invalid(PathProblem.NotDirectory(current.toString))
          else step(current, tail, depth, missing = false)
        case ".." :: tail =>
          if missing then invalid(PathProblem.MissingParentTraversal(current.toString))
          else if !JFiles.isDirectory(current) then
            invalid(PathProblem.NotDirectory(current.toString))
          else step(Option(current.getParent).getOrElse(current), tail, depth, missing = false)
        case seg :: tail =>
          if !missing && !JFiles.isDirectory(current) then
            invalid(PathProblem.NotDirectory(current.toString))
          else if missing then step(current.resolve(seg), tail, depth, missing = true)
          else
            val cand = current.resolve(seg)
            if JFiles.isSymbolicLink(cand) then
              if depth >= MaxSymlinkDepth then invalid(PathProblem.TooManySymlinks(cand.toString))
              else
                val target = JFiles.readSymbolicLink(cand)
                val targetSegs = segmentsOf(target)
                if target.isAbsolute then
                  step(
                    Option(target.getRoot).getOrElse(current.getRoot),
                    targetSegs ::: tail,
                    depth + 1,
                    missing = false
                  )
                else step(current, targetSegs ::: tail, depth + 1, missing = false)
            else if JFiles.exists(cand, LinkOption.NOFOLLOW_LINKS) then
              step(cand.toRealPath(LinkOption.NOFOLLOW_LINKS), tail, depth, missing = false)
            else step(cand, tail, depth, missing = true)

    val abs = raw.toAbsolutePath
    step(abs.getRoot, segmentsOf(abs), 0, missing = false)

  private def resolvePath[F[_]: Async](p: Path)(using
      Raise[F, StorageError],
      Raise[F, ScalusDbImportError]
  ): F[JPath] =
    AtomicFile
      .guard[F, Either[ScalusDbImportError, JPath]](p.toString)(resolveFilesystem(p.toNioPath))
      .flatMap {
        case Left(err)   => err.raise[F, JPath]
        case Right(path) => Async[F].pure(path)
      }

  private def overlaps(a: JPath, b: JPath): Boolean =
    a.startsWith(b) || b.startsWith(a)

  private def fileKeyOf(p: JPath): Option[AnyRef] =
    if JFiles.exists(p) then
      Option(JFiles.readAttributes(p, classOf[BasicFileAttributes]).fileKey())
    else None

  /** Every existing ancestor of `p` up to the filesystem root (including `p` itself if it exists),
    * used to detect destinations nested beneath a symlinked or bind-mounted source directory.
    */
  private def existingAncestors(p: JPath): Vector[JPath] =
    @tailrec
    def loop(cur: Option[JPath], acc: Vector[JPath]): Vector[JPath] =
      cur match
        case None => acc
        case Some(path) =>
          val nextAcc = if JFiles.exists(path) then acc :+ path else acc
          loop(Option(path.getParent), nextAcc)
    loop(Some(p), Vector.empty)

  /** Collect every entry reachable under `root`, following directory symlinks safely with a
    * visited-inode set so nested subdirectories inside a symlinked source directory (such as
    * `snapshots -> /other/snaps`) are also recorded while symlink cycles terminate.
    */
  private def reachableEntriesFollowingDirs(root: JPath): Vector[JPath] =
    @tailrec
    def loop(
        queue: List[JPath],
        visitedKeys: Set[AnyRef],
        visitedPaths: Set[JPath],
        acc: Vector[JPath]
    ): Vector[JPath] =
      queue match
        case Nil => acc
        case next :: rest =>
          if !JFiles.exists(next) then loop(rest, visitedKeys, visitedPaths, acc :+ next)
          else if !JFiles.isDirectory(next) then loop(rest, visitedKeys, visitedPaths, acc :+ next)
          else
            val keyOpt = fileKeyOf(next)
            val real = next.toRealPath()
            val seen = keyOpt.exists(visitedKeys.contains) || visitedPaths.contains(real)
            if seen then loop(rest, visitedKeys, visitedPaths, acc :+ next)
            else
              val children = Using.resource(JFiles.list(next)) { stream =>
                stream.iterator().asScala.toList
              }
              loop(
                children ::: rest,
                keyOpt.fold(visitedKeys)(visitedKeys + _),
                visitedPaths + real,
                acc :+ next
              )
    if !JFiles.exists(root) then Vector.empty
    else loop(List(root), Set.empty, Set.empty, Vector.empty)

  private def existingFilesUnder(root: JPath): Vector[JPath] =
    if !JFiles.exists(root) then Vector.empty
    else if !JFiles.isDirectory(root) then Vector(root)
    else
      Using.resource(JFiles.walk(root)) { stream =>
        stream.iterator().asScala.toVector
      }

  /** Read at most `maxBytes` from one open stream so an oversized or growing file cannot exhaust
    * the heap before parsing. Returns `Right(None)` when the file does not exist.
    */
  private def readBoundedBytes(
      file: JPath,
      maxBytes: Int,
      kind: SourceMetadataKind,
      noFollow: Boolean = false
  ): Either[ScalusDbImportError, Option[Array[Byte]]] =
    val exists =
      if noFollow then JFiles.exists(file, LinkOption.NOFOLLOW_LINKS) else JFiles.exists(file)
    val regular =
      if noFollow then JFiles.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
      else JFiles.isRegularFile(file)
    if !exists then Right(None)
    else if !regular then
      Left(ScalusDbImportError.CorruptMetadata(file.toString, MetadataProblem.NotRegularFile(kind)))
    else
      val open =
        if noFollow then
          JFiles.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        else JFiles.newInputStream(file, StandardOpenOption.READ)
      Using.resource(open) { in =>
        val bytes = in.readNBytes(maxBytes + 1)
        if bytes.length > maxBytes then
          Left(
            ScalusDbImportError.CorruptMetadata(
              file.toString,
              MetadataProblem.TooLarge(kind, maxBytes)
            )
          )
        else Right(Some(bytes))
      }

  private val ProcMountInfo: JPath = JPath.of("/proc/self/mountinfo")

  private def unescapeMountPath(raw: String): String =
    val sb = new java.lang.StringBuilder(raw.length)
    @tailrec
    def loop(i: Int): Unit =
      if i < raw.length then
        if raw.charAt(i) == '\\' && i + 3 < raw.length then
          val d1 = raw.charAt(i + 1)
          val d2 = raw.charAt(i + 2)
          val d3 = raw.charAt(i + 3)
          if d1 >= '0' && d1 <= '7' && d2 >= '0' && d2 <= '7' && d3 >= '0' && d3 <= '7' then
            val code = ((d1 - '0') << 6) | ((d2 - '0') << 3) | (d3 - '0')
            sb.append(code.toChar)
            loop(i + 4)
          else
            sb.append(raw.charAt(i))
            loop(i + 1)
        else
          sb.append(raw.charAt(i))
          loop(i + 1)
    loop(0)
    sb.toString

  private final case class MountEntry(
      id: Int,
      parentId: Int,
      dev: String,
      root: String,
      point: String
  )

  private def parseMountInfo(mountInfo: String): Either[Unit, Vector[MountEntry]] =
    val lines = mountInfo.linesIterator.filter(_.trim.nonEmpty).toVector
    lines.traverse { line =>
      val fields = line.split(" ")
      if fields.length >= 5 then
        (fields(0).toIntOption, fields(1).toIntOption) match
          case (Some(id), Some(parentId)) =>
            Right(
              MountEntry(
                id = id,
                parentId = parentId,
                dev = fields(2),
                root = unescapeMountPath(fields(3)),
                point = unescapeMountPath(fields(4))
              )
            )
          case _ => Left(())
      else Left(())
    }

  private def visibleMountFor(
      path: String,
      mounts: Vector[MountEntry]
  ): Either[Unit, MountEntry] =
    val byId = mounts.map(m => m.id -> m).toMap
    if mounts.groupBy(_.id).values.exists(_.lengthIs > 1) then Left(())
    else
      // Follow stacked overmounts on `base` at its exact mount point, refusing cycles or forks.
      def topOfStack(base: MountEntry): Either[Unit, MountEntry] =
        val mp = normalizePosix(base.point)
        @tailrec
        def climb(cur: MountEntry, seen: Set[Int]): Either[Unit, MountEntry] =
          val over = mounts.filter(m =>
            m.id != cur.id && m.parentId == cur.id && normalizePosix(m.point) == mp
          )
          over match
            case Vector()                                => Right(cur)
            case Vector(next) if !seen.contains(next.id) => climb(next, seen + cur.id)
            case _                                       => Left(())
        climb(base, Set.empty)

      // Establish the visible namespace root mount at `/`, handling a self-parent root (`parentId == id`)
      // or a root whose `parentId` is outside this mount namespace (`!byId.contains(parentId)`).
      val initialRoots = mounts.filter { m =>
        normalizePosix(m.point) == "/" && (m.parentId == m.id || !byId.contains(m.parentId))
      }
      initialRoots match
        case Vector(rootBase) =>
          topOfStack(rootBase).flatMap { rootMount =>
            val norm = normalizePosix(path)
            if norm == "/" then Right(rootMount)
            else
              val parts = norm.stripPrefix("/").split("/").toVector.filter(_.nonEmpty)
              val prefixes = parts.scanLeft("")((acc, seg) => s"$acc/$seg").drop(1)
              // Walk component by component from `/` so an ancestor overmount sharing `parentId`
              // hides any deeper mount that was previously attached under the same parent.
              prefixes.foldLeft[Either[Unit, MountEntry]](Right(rootMount)) { (acc, prefix) =>
                acc.flatMap { cur =>
                  val direct = mounts.filter(m =>
                    m.id != cur.id && m.parentId == cur.id && normalizePosix(m.point) == prefix
                  )
                  direct match
                    case Vector()     => Right(cur)
                    case Vector(next) => topOfStack(next)
                    case _            => Left(())
                }
              }
          }
        case _ => Left(())

  private def normalizePosix(path: String): String =
    if path == "/" then "/" else path.stripSuffix("/")

  private def posixParent(path: String): String =
    val norm = normalizePosix(path)
    val idx = norm.lastIndexOf('/')
    if idx <= 0 then "/" else norm.substring(0, idx)

  private def posixBase(path: String): String =
    val norm = normalizePosix(path)
    if norm == "/" then ""
    else
      val idx = norm.lastIndexOf('/')
      if idx < 0 then norm else norm.substring(idx + 1)

  private def joinPosix(base: String, rel: String): String =
    if rel.isEmpty then normalizePosix(base)
    else if base == "/" then s"/$rel"
    else s"${base.stripSuffix("/")}/$rel"

  private def backingPath(normPath: String, mount: MountEntry): String =
    val mp = normalizePosix(mount.point)
    val rel =
      if normPath == mp then ""
      else if mp == "/" then normPath.stripPrefix("/")
      else normPath.stripPrefix(s"$mp/")
    joinPosix(mount.root, rel)

  /** Collect every mount visible in the VFS mount tree starting from `/` by following mount IDs and
    * parent-child visibility (excluding hidden stacked mounts and deeper mounts covered by an
    * ancestor mount sharing the same parent). Refuses malformed/duplicate mount IDs or ambiguous
    * mount stacks.
    */
  private def visibleMounts(mounts: Vector[MountEntry]): Either[Unit, Vector[MountEntry]] =
    val byId = mounts.map(m => m.id -> m).toMap
    if mounts.groupBy(_.id).values.exists(_.lengthIs > 1) then Left(())
    else
      def topOfStack(base: MountEntry): Either[Unit, MountEntry] =
        val mp = normalizePosix(base.point)
        @tailrec
        def climb(cur: MountEntry, seen: Set[Int]): Either[Unit, MountEntry] =
          val over = mounts.filter(m =>
            m.id != cur.id && m.parentId == cur.id && normalizePosix(m.point) == mp
          )
          over match
            case Vector()                                => Right(cur)
            case Vector(next) if !seen.contains(next.id) => climb(next, seen + cur.id)
            case _                                       => Left(())
        climb(base, Set.empty)

      val initialRoots = mounts.filter { m =>
        normalizePosix(m.point) == "/" && (m.parentId == m.id || !byId.contains(m.parentId))
      }
      initialRoots match
        case Vector(rootBase) =>
          topOfStack(rootBase).flatMap { rootMount =>
            @tailrec
            def bfs(
                queue: List[MountEntry],
                seen: Set[Int],
                acc: Vector[MountEntry]
            ): Either[Unit, Vector[MountEntry]] =
              queue match
                case Nil => Right(acc)
                case cur :: rest =>
                  val curMp = normalizePosix(cur.point)
                  val direct = mounts.filter(m =>
                    m.id != cur.id && m.parentId == cur.id && normalizePosix(m.point) != curMp
                  )
                  val directPoints = direct.map(m => normalizePosix(m.point)).toSet
                  val unshadowed = direct.filter { m =>
                    val mp = normalizePosix(m.point)
                    !directPoints.exists(anc => anc != mp && mp.startsWith(s"$anc/"))
                  }
                  val byPoint = unshadowed.groupBy(m => normalizePosix(m.point)).values.toVector
                  val nextTops: Either[Unit, Vector[MountEntry]] =
                    byPoint.traverse {
                      case Vector(only) => topOfStack(only)
                      case _            => Left(())
                    }
                  nextTops match
                    case Left(()) => Left(())
                    case Right(children) =>
                      if children.exists(c => seen.contains(c.id)) then Left(())
                      else
                        bfs(
                          rest ++ children.toList,
                          seen ++ children.map(_.id),
                          acc ++ children
                        )
            bfs(List(rootMount), Set(rootMount.id), Vector(rootMount))
          }
        case _ => Left(())

  /** Inspect Linux `/proc/self/mountinfo` text for any visible mount point at `immPath` or nested
    * inside it (including same-device bind mounts), ignoring hidden mounts covered by an ancestor
    * overmount while allowing a mount on `dstRoot` itself (e.g. `-v /host/db:/db`).
    */
  private[storage] def findNestedMount(immPath: JPath, mountInfo: String): Option[String] =
    val immNorm = normalizePosix(immPath.toAbsolutePath.normalize().toString)
    val immPrefix = s"$immNorm/"
    parseMountInfo(mountInfo).flatMap(visibleMounts) match
      case Left(()) => Some(immNorm)
      case Right(visible) =>
        visible
          .map(m => normalizePosix(m.point))
          .find(mp => mp == immNorm || mp.startsWith(immPrefix))

  /** Verify that `dstRoot` and its sibling `DatabaseOwnership` lease `dstLock` share the same
    * visible mount point, or (for a whole-database container bind mount) that the visible mount for
    * `dstLock` resolves to the exact expected `.<database-name>.scarab-lock` backing path on the
    * same device as `dstRoot`. Ambiguous mount stacks and malformed mountinfo lines are refused.
    */
  private[storage] def findLeaseMountMismatch(
      dstRoot: JPath,
      dstLock: JPath,
      mountInfo: String
  ): Option[String] =
    val dbNorm = normalizePosix(dstRoot.toAbsolutePath.normalize().toString)
    val lockNorm = normalizePosix(dstLock.toAbsolutePath.normalize().toString)
    parseMountInfo(mountInfo) match
      case Left(()) => Some(lockNorm)
      case Right(mounts) =>
        (visibleMountFor(dbNorm, mounts), visibleMountFor(lockNorm, mounts)) match
          case (Right(dbMount), Right(lockMount)) =>
            val dbMp = normalizePosix(dbMount.point)
            val lockMp = normalizePosix(lockMount.point)
            if dbMp == lockMp && dbMount.id == lockMount.id then None
            else
              val dbBacking = backingPath(dbNorm, dbMount)
              val dbName = posixBase(dbBacking)
              val expectedLockBacking =
                if dbName.isEmpty then ""
                else joinPosix(posixParent(dbBacking), s".$dbName.scarab-lock")
              val lockBacking = backingPath(lockNorm, lockMount)
              val pairedSiblingMount =
                dbName.nonEmpty &&
                  lockMount.dev == dbMount.dev &&
                  lockBacking == expectedLockBacking
              if pairedSiblingMount then None else Some(lockNorm)
          case _ => Some(lockNorm)

  /** Pure chain-link verification matching `NodeHeaderRules` and ouroboros-consensus `82ecba32`
    * (`Byron/Ledger/HeaderValidation.hs:38-52`, `Byron/Ledger/Block.hs:241-246`, and
    * `Ouroboros/Consensus/HeaderValidation.hs:364-384,394-414`): verifies the raw genesis hash and
    * block 0 at origin, and for subsequent blocks verifies slot ordering (only a Byron main block
    * may share its preceding Byron boundary block's slot), `Header.predecessor` linkage (so a
    * genesis-tagged boundary header cannot link to a preceding block), and block number continuity.
    */
  private[storage] def checkLink(
      previous: Option[BlockRef],
      expectedPrevious: Option[Bytes],
      slot: BigInt,
      prevHash: Option[Bytes],
      predecessor: Option[Bytes],
      blockNo: BigInt,
      boundary: Boolean,
      byronMain: Boolean
  ): Either[ScalusDbImportError, Unit] =
    def show(h: Option[Bytes]): String = h.fold("no predecessor")(_.hex)
    previous match
      case None =>
        if prevHash != expectedPrevious || predecessor.nonEmpty then
          Left(ScalusDbImportError.ForeignGenesis(show(prevHash), show(expectedPrevious)))
        else if blockNo != BigInt(0) then
          Left(ScalusDbImportError.BlockNumberJump(slot, BigInt(0), blockNo))
        else Right(())
      case Some(p) =>
        val slotOrdered = slot > p.slot || (slot == p.slot && p.boundary && byronMain)
        val expectedNumber = if boundary && !p.boundary then p.blockNo else p.blockNo + 1
        if !slotOrdered then
          Left(ScalusDbImportError.SlotOrderViolation(slot, p.slot, p.boundary, boundary))
        else if !predecessor.contains(p.hash) then
          Left(ScalusDbImportError.BrokenLink(slot, p.hash.hex, show(predecessor)))
        else if blockNo != expectedNumber then
          Left(ScalusDbImportError.BlockNumberJump(slot, expectedNumber, blockNo))
        else Right(())

  /** Validate source `immutable/` metadata (`format` via one bounded read, canonical chunk names
    * rejecting duplicates/noncanonical stems such as `1.index`, and every `.index` header magic,
    * alignment and entry-count bound) and return the exact ordered canonical chunk stems to stream.
    */
  private def preflightSourceChunks[F[_]: Async](immDir: Path)(using
      outer: Raise[F, ScalusDbImportError]
  ): F[Vector[(Int, String)]] =
    val F = Async[F]
    val nio = immDir.toNioPath
    given sourceRaise: Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E2 <: StorageError, A](e: E2): F[A] =
        outer.raise(ScalusDbImportError.Source(e))

    def canonicalChunks(
        names: Vector[String],
        suffix: String
    ): Either[ScalusDbImportError, Vector[(Int, String)]] =
      names.sorted
        .traverse { name =>
          FileNumber
            .numberOf(suffix)(name)
            .leftMap(p => ScalusDbImportError.Source(StorageError.Corrupt(immDir.toString, p)))
            .flatMap {
              case None =>
                if name.endsWith(suffix) then
                  Left(
                    ScalusDbImportError.Source(
                      StorageError.Corrupt(
                        immDir.toString,
                        FileNameProblem.NotCanonical(name, s"<00000..${Int.MaxValue}>$suffix")
                      )
                    )
                  )
                else Right(None)
              case Some(n) =>
                val stem = FileNumber.padded(n, 5)
                val expected = s"$stem$suffix"
                if n < 0 || name != expected then
                  Left(
                    ScalusDbImportError.Source(
                      StorageError.Corrupt(
                        immDir.toString,
                        FileNameProblem.NotCanonical(name, expected)
                      )
                    )
                  )
                else Right(Some((n, stem)))
            }
        }
        .map(_.flatten.sortBy(_._1))

    def checkFormatFile: Either[ScalusDbImportError, Unit] =
      val formatPath = nio.resolve("format")
      readBoundedBytes(formatPath, MaxSourceFormatBytes, SourceMetadataKind.Format).flatMap {
        case None => Right(())
        case Some(bytes) =>
          val text = new String(bytes, StandardCharsets.UTF_8).trim
          val at = text.lastIndexOf(FormatChunkSlotsSuffix)
          val (identifier, slots) = if at < 0 then (text, "") else text.splitAt(at)
          FileKind.FormatFile
            .versionOf(formatPath.toString, identifier)
            .leftMap(ScalusDbImportError.Source(_))
            .flatMap { version =>
              val expectedSuffix = s"$FormatChunkSlotsSuffix${FileImmutableStore.DefaultChunkSlots}"
              if slots == expectedSuffix then Right(())
              else
                Left(
                  ScalusDbImportError.Source(
                    StorageError.VersionMismatch(
                      formatPath.toString,
                      text,
                      s"${FileKind.FormatFile.identifier(version)}$expectedSuffix"
                    )
                  )
                )
            }
      }

    def checkIndexFile(stem: String): Either[ScalusDbImportError, Unit] =
      val indexPath = nio.resolve(s"$stem.index")
      val dataPath = nio.resolve(s"$stem.chunk")
      val header = FileImmutableStore.HeaderSize.toLong
      val width = FileImmutableStore.EntrySize.toLong
      if !JFiles.isRegularFile(indexPath) then
        Left(
          ScalusDbImportError.CorruptChunk(indexPath.toString, ChunkCorruption.IndexNotRegularFile)
        )
      else if !JFiles.isRegularFile(dataPath) then
        Left(ScalusDbImportError.CorruptChunk(dataPath.toString, ChunkCorruption.MissingDataFile))
      else
        Using.resource(FileChannel.open(indexPath, StandardOpenOption.READ)) { ch =>
          val size = ch.size()
          if size < header || (size - header) % width != 0 then
            Left(
              ScalusDbImportError
                .CorruptChunk(indexPath.toString, ChunkCorruption.InvalidIndexLength(size))
            )
          else
            val count = (size - header) / width
            if count > MaxChunkEntries then
              Left(
                ScalusDbImportError.CorruptChunk(
                  indexPath.toString,
                  ChunkCorruption.IndexTooManyEntries(count, MaxChunkEntries)
                )
              )
            else
              val hdr = ByteBuffer.allocate(FileImmutableStore.HeaderSize)
              if !readFully(ch, hdr, 0L) then
                Left(
                  ScalusDbImportError
                    .CorruptChunk(indexPath.toString, ChunkCorruption.TruncatedIndexHeader)
                )
              else
                val magic = new String(hdr.array(), StandardCharsets.ISO_8859_1)
                FileKind.IndexFile
                  .versionOf(indexPath.toString, magic)
                  .leftMap(ScalusDbImportError.Source(_))
                  .void
        }

    AtomicFile
      .guard[F, Either[ScalusDbImportError, Vector[(Int, String)]]](immDir.toString) {
        if !JFiles.isDirectory(nio) then Left(ScalusDbImportError.SourceMissing(immDir.toString))
        else
          for
            _ <- checkFormatFile
            names = Using.resource(JFiles.list(nio)) { stream =>
              stream.iterator().asScala.map(_.getFileName.toString).toVector
            }
            indexed <- canonicalChunks(names, ".index")
            chunked <- canonicalChunks(names, ".chunk")
            indexedSet = indexed.map(_._1).toSet
            _ <- chunked
              .find { case (n, _) => !indexedSet.contains(n) }
              .map { case (_, stem) =>
                ScalusDbImportError.CorruptChunk(
                  nio.resolve(s"$stem.chunk").toString,
                  ChunkCorruption.OrphanDataFile
                )
              }
              .toLeft(())
            _ <- indexed.traverse_ { case (_, stem) => checkIndexFile(stem) }
          yield indexed
      }(using F, sourceRaise)
      .flatMap(_.fold(outer.raise, F.pure))

  @tailrec
  private def readFully(channel: FileChannel, buffer: ByteBuffer, position: Long): Boolean =
    if !buffer.hasRemaining then true
    else
      val n = channel.read(buffer, position)
      n > 0 && readFully(channel, buffer, position + n)

  private def decodeIndexEntry(buf: ByteBuffer): FileImmutableStore.Entry =
    val offset = buf.getLong
    val length = buf.getInt
    val crc = buf.getInt
    val slot = buf.getLong
    val blockNo = buf.getLong
    val hash = new Array[Byte](32)
    buf.get(hash)
    val flags = buf.get()
    buf.position(buf.position() + 3)
    FileImmutableStore.Entry(
      offset,
      length,
      crc,
      BlockRef(BigInt(slot), Bytes.fromArray(hash), BigInt(blockNo), (flags & 1) != 0)
    )

  /** Stream one chunk's index records and block payloads lazily through scoped read-only
    * `FileChannel` s, enforcing the format-derived index entry bound and releasing each payload
    * after downstream consumption without buffering the index or chunk in memory.
    */
  private def streamChunk[F[_]: Async](
      immDir: Path,
      chunkNo: Int,
      stem: String,
      isNewestChunk: Boolean
  )(using
      outer: Raise[F, ScalusDbImportError]
  ): Stream[F, ReadBlock] =
    val F = Async[F]
    given Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E2 <: StorageError, A](e: E2): F[A] =
        outer.raise(ScalusDbImportError.Source(e))
    val indexPath = (immDir / s"$stem.index").toNioPath
    val dataPath = (immDir / s"$stem.chunk").toNioPath
    val header = FileImmutableStore.HeaderSize.toLong
    val width = FileImmutableStore.EntrySize.toLong
    val expectedChunk = BigInt(chunkNo)
    val chunkSlots = BigInt(FileImmutableStore.DefaultChunkSlots)

    val checkFiles: F[Unit] =
      AtomicFile
        .guard[F, Either[ScalusDbImportError, Unit]](dataPath.toString) {
          if !JFiles.isRegularFile(indexPath) then
            Left(
              ScalusDbImportError
                .CorruptChunk(indexPath.toString, ChunkCorruption.IndexNotRegularFile)
            )
          else if !JFiles.isRegularFile(dataPath) then
            Left(
              ScalusDbImportError.CorruptChunk(dataPath.toString, ChunkCorruption.MissingDataFile)
            )
          else Right(())
        }
        .flatMap(_.fold(outer.raise, F.pure))

    def openReadOnly(p: JPath): Resource[F, FileChannel] =
      Resource.make(
        AtomicFile.guard[F, FileChannel](p.toString)(FileChannel.open(p, StandardOpenOption.READ))
      )(ch => F.blocking(ch.close()).attempt.void)

    def checkIndexAndSizes(indexCh: FileChannel, dataCh: FileChannel): F[(Long, Long)] =
      AtomicFile
        .guard[F, Either[ScalusDbImportError, (Long, Long)]](indexPath.toString) {
          val indexSize = indexCh.size()
          if indexSize < header || (indexSize - header) % width != 0 then
            Left(
              ScalusDbImportError.CorruptChunk(
                indexPath.toString,
                ChunkCorruption.InvalidIndexLength(indexSize)
              )
            )
          else
            val entryCount = (indexSize - header) / width
            if entryCount > MaxChunkEntries then
              Left(
                ScalusDbImportError.CorruptChunk(
                  indexPath.toString,
                  ChunkCorruption.IndexTooManyEntries(entryCount, MaxChunkEntries)
                )
              )
            else
              val hdr = ByteBuffer.allocate(FileImmutableStore.HeaderSize)
              if !readFully(indexCh, hdr, 0L) then
                Left(
                  ScalusDbImportError
                    .CorruptChunk(indexPath.toString, ChunkCorruption.TruncatedIndexHeader)
                )
              else
                val magic = new String(hdr.array(), StandardCharsets.ISO_8859_1)
                FileKind.IndexFile
                  .versionOf(indexPath.toString, magic)
                  .leftMap(ScalusDbImportError.Source(_))
                  .as((entryCount, dataCh.size()))
        }
        .flatMap(_.fold(outer.raise, F.pure))

    def readEntryAt(
        indexCh: FileChannel,
        dataCh: FileChannel,
        dataSize: Long,
        idx: Long,
        expectedOffset: Long
    ): F[(ReadBlock, Long)] =
      AtomicFile
        .guard[F, Either[ScalusDbImportError, (ReadBlock, Long)]](dataPath.toString) {
          val entryBuf = ByteBuffer.allocate(FileImmutableStore.EntrySize)
          if !readFully(indexCh, entryBuf, header + idx * width) then
            Left(
              ScalusDbImportError.CorruptChunk(
                indexPath.toString,
                ChunkCorruption.TruncatedIndexEntry(idx)
              )
            )
          else
            entryBuf.flip()
            val entry = decodeIndexEntry(entryBuf)
            if entry.ref.slot < 0 || entry.ref.slot / chunkSlots != expectedChunk then
              Left(
                ScalusDbImportError.CorruptChunk(
                  indexPath.toString,
                  ChunkCorruption.SlotOutsideChunk(idx, entry.ref.slot, chunkNo)
                )
              )
            else if entry.offset != expectedOffset || entry.length <= 0 ||
              entry.length > MaxBlockBytes ||
              entry.offset > Long.MaxValue - entry.length.toLong || entry.end > dataSize
            then
              Left(
                ScalusDbImportError.CorruptChunk(
                  dataPath.toString,
                  ChunkCorruption.EntryOutOfBounds(idx, entry.offset, entry.length, dataSize)
                )
              )
            else
              val buffer = ByteBuffer.allocate(entry.length)
              if !readFully(dataCh, buffer, entry.offset) then
                Left(
                  ScalusDbImportError.CorruptChunk(
                    dataPath.toString,
                    ChunkCorruption.TruncatedDataRead(idx)
                  )
                )
              else
                val raw = buffer.array()
                val crc = new CRC32()
                crc.update(raw)
                val computedCrc = crc.getValue.toInt
                if computedCrc != entry.crc then
                  Left(
                    ScalusDbImportError.CorruptChunk(
                      dataPath.toString,
                      ChunkCorruption.CrcMismatch(idx, entry.crc, computedCrc)
                    )
                  )
                else Right((ReadBlock(entry.ref, Bytes.fromArray(raw)), entry.end))
        }
        .flatMap(_.fold(outer.raise, F.pure))

    Stream.eval(checkFiles) >>
      Stream.resource(openReadOnly(indexPath).product(openReadOnly(dataPath))).flatMap {
        case (indexCh, dataCh) =>
          Stream.eval(checkIndexAndSizes(indexCh, dataCh)).flatMap { case (entryCount, dataSize) =>
            Stream.unfoldEval((0L, 0L)) { case (idx, expectedOffset) =>
              if idx >= entryCount then
                if !isNewestChunk && expectedOffset != dataSize then
                  outer.raise[ScalusDbImportError, Option[(ReadBlock, (Long, Long))]](
                    ScalusDbImportError.CorruptChunk(
                      dataPath.toString,
                      ChunkCorruption.EntryOutOfBounds(idx, expectedOffset, 0, dataSize)
                    )
                  )
                else F.pure(None)
              else
                readEntryAt(indexCh, dataCh, dataSize, idx, expectedOffset)
                  .map { case (b, nextOffset) => Some((b, (idx + 1L, nextOffset))) }
            }
          }
      }

  /** Import verified raw immutable blocks from `config.scalusDb` into `config.db`. Never writes to
    * `config.scalusDb` and never copies `snapshots/`, `utxo/`, `volatile/`, or `.plutus-vm-scalus`.
    */
  def run[F[_]: Async](
      config: Config,
      progress: Progress => F[Unit]
  )(using
      outer: Raise[F, ScalusDbImportError],
      dbLocks: DatabaseOwnership.Locks[F]
  ): F[Report] =
    runWithMountInfo[F](config, ProcMountInfo, progress)

  private[storage] def runWithMountInfo[F[_]: Async](
      config: Config,
      mountInfoPath: JPath,
      progress: Progress => F[Unit]
  )(using
      outer: Raise[F, ScalusDbImportError],
      dbLocks: DatabaseOwnership.Locks[F]
  ): F[Report] =
    val F = Async[F]
    given targetRaise: Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E2 <: StorageError, A](e: E2): F[A] = outer.raise(ScalusDbImportError.Target(e))
    val sourceRaise: Raise[F, StorageError] = new Raise[F, StorageError]:
      def functor: Functor[F] = F
      def raise[E2 <: StorageError, A](e: E2): F[A] = outer.raise(ScalusDbImportError.Source(e))

    def fail[A](e: ScalusDbImportError): F[A] = e.raise[F, A]
    val expectedPrevious = config.identity.byronGenesis

    def decode(b: ReadBlock): F[(Block, BlockRef)] =
      Block.decode(b.raw, config.byronEpochSlots, config.build) match
        case Left(e) => fail(ScalusDbImportError.Undecodable(b.ref.slot, e))
        case Right(block) if block.era == Era.Dijkstra =>
          fail(ScalusDbImportError.EraNotYet(b.ref.slot, DijkstraNotYet.Rules))
        case Right(block) =>
          val h = block.header
          val bodyCheck: F[Unit] = block match
            case sb: Block.Shelley =>
              if BigInt(sb.bodySize) != sb.header.bodySize || sb.bodyHash != sb.header.bodyHash
              then
                fail[Unit](
                  ScalusDbImportError.BodyCommitmentDisagrees(
                    b.ref.slot,
                    sb.header.bodyHash.hex,
                    sb.bodyHash.hex,
                    sb.header.bodySize,
                    BigInt(sb.bodySize)
                  )
                )
              else
                BlockTransport
                  .check(sb.header, b.raw, config.build)
                  .fold(
                    cause => fail[Unit](ScalusDbImportError.InvalidBlockBody(b.ref.slot, cause)),
                    _ => F.unit
                  )
            case bb: Block.Byron =>
              BlockTransport
                .check(bb.header, b.raw, config.build)
                .fold(
                  cause => fail[Unit](ScalusDbImportError.InvalidBlockBody(b.ref.slot, cause)),
                  _ => F.unit
                )
            case _ => F.unit
          for
            _ <- F.unlessA(h.hash == b.ref.hash)(
              fail[Unit](
                ScalusDbImportError.HeaderHashDisagrees(b.ref.slot, b.ref.hash.hex, h.hash.hex)
              )
            )
            _ <- F.unlessA(h.slot == b.ref.slot)(
              fail[Unit](ScalusDbImportError.SlotDisagrees(b.ref.slot, h.slot))
            )
            _ <- bodyCheck
          yield (block, BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary))

    def verifySourceIdentityBounded(srcRoot: JPath): F[Unit] =
      val idPath = srcRoot.resolve(NetworkIdentityFile.FileName)
      AtomicFile
        .guard[F, Either[ScalusDbImportError, Unit]](idPath.toString) {
          readBoundedBytes(
            idPath,
            MaxSourceIdentityBytes,
            SourceMetadataKind.NetworkIdentity
          ).flatMap {
            case None => Left(ScalusDbImportError.SourceIdentityMissing(srcRoot.toString))
            case Some(bytes) =>
              val text = new String(bytes, StandardCharsets.UTF_8)
              NetworkIdentity
                .parse(idPath.toString, text)
                .leftMap(ScalusDbImportError.Source(_))
                .flatMap {
                  case StoredNetworkIdentity.Complete(found, _) =>
                    if found.consistentWith(config.identity) then Right(())
                    else
                      Left(
                        ScalusDbImportError.Source(
                          StorageError.NetworkMismatch(found, config.identity)
                        )
                      )
                  case StoredNetworkIdentity.BeforeDijkstra(found, _) =>
                    val bound = found.bind(config.identity.dijkstraGenesis)
                    if bound == config.identity then Right(())
                    else
                      Left(
                        ScalusDbImportError.Source(
                          StorageError.NetworkMismatch(bound, config.identity)
                        )
                      )
                  case StoredNetworkIdentity.Legacy(version, found) =>
                    if !found.matches(config.identity) then
                      Left(
                        ScalusDbImportError.Source(
                          StorageError.LegacyNetworkMismatch(found, config.identity)
                        )
                      )
                    else
                      Left(
                        ScalusDbImportError.Source(
                          StorageError.LegacyIdentityNeedsConfirmation(version)
                        )
                      )
                }
          }
        }(using F, sourceRaise)
        .flatMap(_.fold(fail[Unit], F.pure))

    def checkNoSharedEntries(
        srcRoot: JPath,
        srcImm: JPath,
        dstRoot: JPath,
        dstImm: JPath,
        dstLock: Option[JPath]
    ): F[Unit] =
      AtomicFile
        .guard[F, Either[ScalusDbImportError, Unit]](dstRoot.toString) {
          val sourcePaths = List(srcRoot, srcImm)
          val resolvedTargetsEither = for
            dstIdentity <- resolveFilesystem(dstRoot.resolve(NetworkIdentityFile.FileName))
            dstIdentityTmp <- resolveFilesystem(
              dstRoot.resolve(s"${NetworkIdentityFile.FileName}.tmp")
            )
            dstFormat <- resolveFilesystem(dstImm.resolve("format"))
            dstFormatTmp <- resolveFilesystem(dstImm.resolve("format.tmp"))
          yield List(
            dstRoot,
            dstImm,
            dstIdentity,
            dstIdentityTmp,
            dstFormat,
            dstFormatTmp
          ) ++ dstLock.toList
          resolvedTargetsEither
            .flatMap { baseTargets =>
              val dirOverlap = sourcePaths
                .flatMap(s => baseTargets.map(t => (s, t)))
                .find { case (s, t) => overlaps(s, t) }
              dirOverlap match
                case Some((s, t)) =>
                  Left(ScalusDbImportError.OverlappingDatabases(s.toString, t.toString))
                case None =>
                  val srcFiles =
                    (reachableEntriesFollowingDirs(srcRoot) ++
                      reachableEntriesFollowingDirs(srcImm)).distinct
                  val srcKeys: Set[AnyRef] = srcFiles.flatMap(fileKeyOf).toSet
                  val srcExisting = srcFiles.filter(JFiles.exists(_))
                  def matchesSourceIdentity(p: JPath): Boolean =
                    fileKeyOf(p).exists(srcKeys.contains) ||
                      (fileKeyOf(p).isEmpty && JFiles.exists(p) &&
                        srcExisting.exists(s => JFiles.isSameFile(p, s)))
                  val dstEntries =
                    (existingFilesUnder(dstRoot) ++ existingFilesUnder(
                      dstImm
                    ) ++ dstLock.toVector).distinct
                  // Check every existing ancestor of every creatable destination path by file
                  // identity only (never symmetric path-prefix overlap, since sibling databases
                  // share a parent directory) so a destination beneath a bind mount or a
                  // symlinked source directory (including existing intermediate subdirectories) is
                  // refused before acquiring the destination lock.
                  val creatableAncestors = baseTargets.flatMap(existingAncestors).distinct
                  val sharedAncestor: Option[ScalusDbImportError] =
                    creatableAncestors.collectFirst {
                      case a if matchesSourceIdentity(a) =>
                        ScalusDbImportError.OverlappingDatabases(srcRoot.toString, a.toString)
                    }
                  val sharedOrInvalid: Option[ScalusDbImportError] =
                    sharedAncestor.orElse(
                      dstEntries.iterator
                        .flatMap { d =>
                          resolveFilesystem(d) match
                            case Left(err) => Some(err)
                            case Right(resolved)
                                if sourcePaths.exists(s => overlaps(resolved, s)) =>
                              Some(
                                ScalusDbImportError.OverlappingDatabases(
                                  srcRoot.toString,
                                  resolved.toString
                                )
                              )
                            case Right(_) if matchesSourceIdentity(d) =>
                              Some(
                                ScalusDbImportError
                                  .OverlappingDatabases(srcRoot.toString, d.toString)
                              )
                            case Right(resolved)
                                if existingAncestors(resolved).exists(matchesSourceIdentity) =>
                              Some(
                                ScalusDbImportError
                                  .OverlappingDatabases(srcRoot.toString, resolved.toString)
                              )
                            case Right(_) => None
                        }
                        .nextOption()
                    )
                  sharedOrInvalid.toLeft(())
            }
        }(using F, targetRaise)
        .flatMap(_.fold(fail[Unit], F.pure))

    val resolveAndCheckPreconditions: F[(Path, Path, Vector[(Int, String)])] =
      for
        _ <- config.build match
          case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            fail[Unit](ScalusDbImportError.LeiosUnsupported(config.build))
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
            F.unit
        srcRoot <- resolvePath[F](config.scalusDb)(using F, sourceRaise, outer)
        dstRoot <- resolvePath[F](config.db)(using F, targetRaise, outer)
        resolvedSrc = Path.fromNioPath(srcRoot)
        resolvedDst = Path.fromNioPath(dstRoot)
        srcImm <- resolvePath[F](resolvedSrc / "immutable")(using F, sourceRaise, outer)
        dstImm <- resolvePath[F](resolvedDst / "immutable")(using F, targetRaise, outer)
        dstLock <- Option(dstRoot.getParent).traverse(parent =>
          resolvePath[F](
            Path.fromNioPath(parent.resolve(s".${dstRoot.getFileName}.scarab-lock"))
          )(using F, targetRaise, outer)
        )
        _ <- checkNoSharedEntries(srcRoot, srcImm, dstRoot, dstImm, dstLock)
        _ <- verifySourceIdentityBounded(srcRoot)
        chunks <- preflightSourceChunks[F](resolvedSrc / "immutable")
      yield (resolvedSrc, resolvedDst, chunks)

    def checkTargetClean(dstRoot: JPath): F[Unit] =
      val allowed: Set[String] = Set(NetworkIdentityFile.FileName, "immutable")
      val identityTmp = s"${NetworkIdentityFile.FileName}.tmp"
      F.blocking {
        val dstExists = JFiles.exists(dstRoot, LinkOption.NOFOLLOW_LINKS)
        if dstExists && !JFiles.isDirectory(dstRoot, LinkOption.NOFOLLOW_LINKS) then
          Left(
            ScalusDbImportError.InvalidPath(
              dstRoot.toString,
              PathProblem.NotDirectory(dstRoot.toString)
            )
          )
        else
          val dstParent = Option(dstRoot.getParent).getOrElse(dstRoot)
          val dstLock = dstParent.resolve(s".${dstRoot.getFileName}.scarab-lock")
          // Validate the lease mount and backing device for BOTH existing and fresh (absent) targets
          // before admitting or writing anything to the destination.
          val targetAnchor = if dstExists then dstRoot else dstParent
          val targetDev = JFiles.getAttribute(targetAnchor, "unix:dev", LinkOption.NOFOLLOW_LINKS)
          val mountInfoOpt: Option[String] =
            if JFiles.exists(mountInfoPath) then
              Some(JFiles.readString(mountInfoPath, StandardCharsets.UTF_8))
            else None
          val leaseCheck: Option[ScalusDbImportError] =
            if !JFiles.isRegularFile(dstLock, LinkOption.NOFOLLOW_LINKS) ||
              JFiles.getAttribute(dstLock, "unix:dev", LinkOption.NOFOLLOW_LINKS) != targetDev
            then
              Some(
                ScalusDbImportError.InvalidPath(
                  dstRoot.toString,
                  PathProblem.UnsharedDatabaseLease(dstRoot.toString, dstLock.toString)
                )
              )
            else
              mountInfoOpt match
                case None =>
                  // Fail closed when mount information is unavailable: same-device bind mounts
                  // cannot be ruled out without inspecting the visible mount table.
                  Some(
                    ScalusDbImportError.InvalidPath(
                      dstRoot.toString,
                      PathProblem.UnsharedDatabaseLease(dstRoot.toString, dstLock.toString)
                    )
                  )
                case Some(mi) =>
                  findLeaseMountMismatch(dstRoot, dstLock, mi).map(_ =>
                    ScalusDbImportError.InvalidPath(
                      dstRoot.toString,
                      PathProblem.UnsharedDatabaseLease(dstRoot.toString, dstLock.toString)
                    )
                  )
          leaseCheck match
            case Some(err)          => Left(err)
            case None if !dstExists => Right(Vector.empty[String])
            case None =>
              val dstDev = targetDev
              val entries =
                Using.resource(JFiles.list(dstRoot)) { stream =>
                  stream.iterator().asScala.map(_.getFileName.toString).toVector.sorted
                }
              // Recover a fresh target left with only an interrupted pre-rename
              // `network-identity.tmp` regular file (`AtomicFile.replaceStreaming`) so a retry can
              // admit the clean directory.
              val tmpPath = dstRoot.resolve(identityTmp)
              if entries == Vector(identityTmp) && JFiles.isRegularFile(
                  tmpPath,
                  LinkOption.NOFOLLOW_LINKS
                )
              then
                JFiles.deleteIfExists(tmpPath)
                Right(Vector.empty[String])
              else
                val unexpected = entries.filterNot(allowed.contains)
                if unexpected.nonEmpty then Right(unexpected)
                else
                  val dstIdentity = dstRoot.resolve(NetworkIdentityFile.FileName)
                  readBoundedBytes(
                    dstIdentity,
                    MaxSourceIdentityBytes,
                    SourceMetadataKind.NetworkIdentity,
                    noFollow = true
                  ).flatMap { _ =>
                    // Refuse a redirected writable `immutable` directory or symlinked/hard-linked/
                    // mounted entries inside it before opening `FileImmutableStore`, so writes stay
                    // strictly under `dstRoot`'s `DatabaseOwnership` lease.
                    val immPath = dstRoot.resolve("immutable")
                    if !JFiles.exists(immPath, LinkOption.NOFOLLOW_LINKS) then
                      Right(Vector.empty[String])
                    else if JFiles.isSymbolicLink(immPath) then
                      Left(
                        ScalusDbImportError.InvalidPath(
                          immPath.toString,
                          PathProblem.SymlinkedImmutable(immPath.toString)
                        )
                      )
                    else if !JFiles.isDirectory(immPath, LinkOption.NOFOLLOW_LINKS) then
                      Left(
                        ScalusDbImportError.InvalidPath(
                          immPath.toString,
                          PathProblem.NotDirectory(immPath.toString)
                        )
                      )
                    else
                      readBoundedBytes(
                        immPath.resolve("format"),
                        MaxSourceFormatBytes,
                        SourceMetadataKind.Format,
                        noFollow = true
                      ).flatMap { _ =>
                        val immDev =
                          JFiles.getAttribute(immPath, "unix:dev", LinkOption.NOFOLLOW_LINKS)
                        val mountCheck: Option[ScalusDbImportError] =
                          if immDev != dstDev then
                            Some(
                              ScalusDbImportError.InvalidPath(
                                immPath.toString,
                                PathProblem.MountedImmutable(immPath.toString)
                              )
                            )
                          else
                            mountInfoOpt.flatMap(mi =>
                              findNestedMount(immPath, mi).map(mp =>
                                ScalusDbImportError
                                  .InvalidPath(mp, PathProblem.MountedImmutable(mp))
                              )
                            )
                        mountCheck match
                          case Some(err) => Left(err)
                          case None =>
                            val maxIndexBytes =
                              FileImmutableStore.HeaderSize.toLong +
                                MaxChunkEntries * FileImmutableStore.EntrySize.toLong
                            def checkChild(p: JPath): Option[ScalusDbImportError] =
                              val name = p.getFileName.toString
                              if JFiles.isSymbolicLink(p) then
                                Some(
                                  ScalusDbImportError.InvalidPath(
                                    p.toString,
                                    PathProblem.SymlinkedImmutable(p.toString)
                                  )
                                )
                              else if JFiles.getAttribute(
                                  p,
                                  "unix:dev",
                                  LinkOption.NOFOLLOW_LINKS
                                ) != dstDev
                              then
                                Some(
                                  ScalusDbImportError.InvalidPath(
                                    p.toString,
                                    PathProblem.MountedImmutable(p.toString)
                                  )
                                )
                              else if !JFiles.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) then
                                Some(
                                  ScalusDbImportError.CorruptChunk(
                                    p.toString,
                                    ChunkCorruption.EntryNotRegularFile
                                  )
                                )
                              else if (
                                  JFiles.getAttribute(
                                    p,
                                    "unix:nlink",
                                    LinkOption.NOFOLLOW_LINKS
                                  ) match
                                    case n: java.lang.Number => n.intValue() > 1
                                    case _                   => false
                                )
                              then
                                Some(
                                  ScalusDbImportError.InvalidPath(
                                    p.toString,
                                    PathProblem.HardLinkedImmutable(p.toString)
                                  )
                                )
                              else if name.endsWith(".index") || name.endsWith(".chunk") then
                                val suffix =
                                  if name.endsWith(".index") then ".index" else ".chunk"
                                FileNumber
                                  .numberOf(suffix)(name)
                                  .leftMap(prob =>
                                    ScalusDbImportError.Target(
                                      StorageError.Corrupt(immPath.toString, prob)
                                    )
                                  )
                                  .flatMap {
                                    case None =>
                                      Left(
                                        ScalusDbImportError.Target(
                                          StorageError.Corrupt(
                                            immPath.toString,
                                            FileNameProblem.NotCanonical(
                                              name,
                                              s"<00000..${Int.MaxValue}>$suffix"
                                            )
                                          )
                                        )
                                      )
                                    case Some(n) =>
                                      val expected = s"${FileNumber.padded(n, 5)}$suffix"
                                      if n < 0 || name != expected then
                                        Left(
                                          ScalusDbImportError.Target(
                                            StorageError.Corrupt(
                                              immPath.toString,
                                              FileNameProblem.NotCanonical(name, expected)
                                            )
                                          )
                                        )
                                      else if suffix == ".index" &&
                                        JFiles.size(p) > maxIndexBytes
                                      then
                                        val entries =
                                          (JFiles.size(p) - FileImmutableStore.HeaderSize.toLong) /
                                            FileImmutableStore.EntrySize.toLong
                                        Left(
                                          ScalusDbImportError.CorruptChunk(
                                            p.toString,
                                            ChunkCorruption
                                              .IndexTooManyEntries(entries, MaxChunkEntries)
                                          )
                                        )
                                      else Right(())
                                  }
                                  .left
                                  .toOption
                              else None

                            val badChild: Option[ScalusDbImportError] =
                              Using.resource(JFiles.list(immPath)) { stream =>
                                stream.iterator().asScala.flatMap(checkChild).nextOption()
                              }
                            badChild match
                              case Some(err) => Left(err)
                              case None      => Right(Vector.empty[String])
                      }
                  }
      }.attempt
        .flatMap {
          case Left(e) =>
            fail[Unit](ScalusDbImportError.Target(StorageError.Io(dstRoot.toString, e)))
          case Right(Left(err)) =>
            fail[Unit](err)
          case Right(Right(unexpected)) if unexpected.nonEmpty =>
            fail[Unit](ScalusDbImportError.TargetNotClean(dstRoot.toString, unexpected))
          case Right(Right(_)) =>
            F.unit
        }

    def admitted(resolvedDst: Path): F[(FiniteDuration, AdmittedDatabase)] =
      for
        began <- Clock[F].monotonic
        targetMarked <- PlutusVmDatabase.isScalusMarked[F](resolvedDst.toNioPath)(using
          F,
          targetRaise
        )
        _ <- F.whenA(targetMarked)(
          fail[Unit](ScalusDbImportError.TargetScalusMarked(resolvedDst.toString))
        )
        _ <- checkTargetClean(resolvedDst.toNioPath)
        db <- AdmittedDatabase.admit[F](
          resolvedDst,
          AdmittedDatabase.Request(Some(config.identity), config.byronEpochSlots, config.build)
        )(using F, targetRaise)
      yield (began, db)

    val acquired = for
      (resolvedSrc, resolvedDst, chunks) <- Resource.eval(resolveAndCheckPreconditions)
      owned <- DatabaseOwnership.resourceResolved[F](resolvedDst)(using F, dbLocks, targetRaise)
      start <- Resource.eval(admitted(owned))
      (began, db) = start
    yield (resolvedSrc, db.dir, began, chunks)

    acquired.use { case (resolvedSrc, resolvedDst, began, chunks) =>
      val immDir = resolvedSrc / "immutable"
      for
        chunkCount <- Ref.of[F, Int](0)
        beyond <- Ref.of[F, Boolean](false)
        result <- FileImmutableStore.open[F](resolvedDst / "immutable")(using F, targetRaise).use {
          (store, openReport) =>
            val dstImmNio = (resolvedDst / "immutable").toNioPath

            def destinationChunkCounts: F[Vector[(Int, Long)]] =
              F.blocking {
                if !JFiles.isDirectory(dstImmNio) then Vector.empty[(Int, Long)]
                else
                  Using.resource(JFiles.list(dstImmNio)) { stream =>
                    stream
                      .iterator()
                      .asScala
                      .flatMap { path =>
                        val name = path.getFileName.toString
                        FileNumber.numberOf(".index")(name).toOption.flatten.map { n =>
                          val size = JFiles.size(path)
                          val count =
                            if size <= FileImmutableStore.HeaderSize then 0L
                            else
                              (size - FileImmutableStore.HeaderSize) / FileImmutableStore.EntrySize
                          (n, count)
                        }
                      }
                      .toVector
                      .sortBy(_._1)
                  }
              }.attempt
                .flatMap {
                  case Right(v) => F.pure(v)
                  case Left(e) =>
                    fail[Vector[(Int, Long)]](
                      ScalusDbImportError.Target(StorageError.Io(dstImmNio.toString, e))
                    )
                }

            def runStream(
                tip: Option[BlockRef],
                dstChunks: Vector[(Int, Long)]
            ): F[(State, Option[BlockRef])] =
              val initial = State(
                tip.fold[Phase](Phase.Linking(None))(Phase.Skipping(_, None)),
                0L,
                0L
              )
              val blocks = Stream
                .emits(chunks.zipWithIndex)
                .evalTap(_ => chunkCount.update(_ + 1))
                .flatMap { case ((chunkNo, stem), pos) =>
                  streamChunk[F](immDir, chunkNo, stem, isNewestChunk = pos == chunks.size - 1)
                }
              // Stream existing destination blocks from Origin in lockstep with their physical
              // chunk numbers (O(1) per block) and with the source, verifying replay order,
              // slot-to-chunk placement, block refs, raw bytes, and sealed-chunk CRCs before
              // appending.
              val existing = store.stream(ChainSync.Point.Origin)(using targetRaise)
              val physicalChunks = Stream.emits(dstChunks).flatMap { case (chunkNo, count) =>
                Stream.constant(chunkNo).take(count)
              }
              val existingWithChunk = existing
                .map(Some(_))
                .zipAll(physicalChunks.map(Some(_)))(None, None)
              val paired = blocks.map(Some(_)).zipAll(existingWithChunk.map(Some(_)))(None, None)

              def step(
                  st: State,
                  pair: (
                      Option[ReadBlock],
                      Option[(Option[ImmutableStore.Stored], Option[Int])]
                  )
              ): F[State] =
                pair match
                  case (None, None) => F.pure(st)
                  case (None, Some(_)) =>
                    st.phase match
                      case Phase.Skipping(t, _) =>
                        fail[State](ScalusDbImportError.TargetNotInSource(t.slot, t.hash.hex))
                      case Phase.Stopped(_) => F.pure(st)
                      case Phase.Linking(_) =>
                        tip.fold(F.pure(st))(t =>
                          fail[State](
                            ScalusDbImportError.TargetPrefixMismatch(
                              t.slot,
                              t.hash.hex,
                              t.slot,
                              t.hash.hex
                            )
                          )
                        )
                  case (Some(b), storedOpt) =>
                    // Always decode, verify header/body commitments, and validate chain continuity
                    // before applying `--stop-slot`, so a corrupt or discontinuous source cannot
                    // silently truncate the import.
                    decode(b).flatMap { (block, ref) =>
                      val h = block.header
                      val extraDestEntry: Option[F[State]] = (st.phase, storedOpt) match
                        case (Phase.Linking(_), Some(_)) =>
                          Some(
                            tip.fold(
                              fail[State](
                                ScalusDbImportError.TargetPrefixMismatch(
                                  ref.slot,
                                  ref.hash.hex,
                                  ref.slot,
                                  ref.hash.hex
                                )
                              )
                            )(t =>
                              fail[State](
                                ScalusDbImportError.TargetPrefixMismatch(
                                  ref.slot,
                                  ref.hash.hex,
                                  t.slot,
                                  t.hash.hex
                                )
                              )
                            )
                          )
                        case _ => None
                      extraDestEntry.getOrElse {
                        if config.stopSlot.exists(s => ref.slot > BigInt(s)) then
                          st.phase match
                            case Phase.Skipping(t, previous) =>
                              checkLink(
                                previous,
                                expectedPrevious,
                                b.ref.slot,
                                h.prevHash,
                                h.predecessor,
                                h.blockNo,
                                h.isBoundary,
                                h.isByronMain
                              ).fold(
                                fail[State],
                                _ => beyond.set(true).as(st.copy(phase = Phase.Stopped(Some(t))))
                              )
                            case Phase.Stopped(p) =>
                              beyond.set(true).as(st.copy(phase = Phase.Stopped(p)))
                            case Phase.Linking(previous) =>
                              checkLink(
                                previous,
                                expectedPrevious,
                                b.ref.slot,
                                h.prevHash,
                                h.predecessor,
                                h.blockNo,
                                h.isBoundary,
                                h.isByronMain
                              ).fold(
                                fail[State],
                                _ => beyond.set(true).as(st.copy(phase = Phase.Stopped(None)))
                              )
                        else
                          (st.phase, storedOpt) match
                            case (Phase.Stopped(_), _) => F.pure(st)
                            case (
                                  Phase.Skipping(t, previous),
                                  Some((Some(stored), Some(physicalChunk)))
                                ) =>
                              checkLink(
                                previous,
                                expectedPrevious,
                                b.ref.slot,
                                h.prevHash,
                                h.predecessor,
                                h.blockNo,
                                h.isBoundary,
                                h.isByronMain
                              ).fold(
                                fail[State],
                                _ =>
                                  if ref.slot > t.slot then
                                    fail(
                                      ScalusDbImportError.TargetNotInSource(t.slot, t.hash.hex)
                                    )
                                  else
                                    val expectedChunk =
                                      ref.slot / BigInt(FileImmutableStore.DefaultChunkSlots)
                                    if stored.ref == ref && stored.raw == b.raw && expectedChunk == BigInt(
                                        physicalChunk
                                      )
                                    then
                                      val nextSkipped = st.skipped + 1
                                      if ref == t && nextSkipped == openReport.blocks then
                                        F.pure(
                                          st.copy(
                                            phase = Phase.Linking(Some(ref)),
                                            skipped = nextSkipped
                                          )
                                        )
                                      else
                                        F.pure(
                                          st.copy(
                                            phase = Phase.Skipping(t, Some(ref)),
                                            skipped = nextSkipped
                                          )
                                        )
                                    else
                                      fail[State](
                                        ScalusDbImportError.TargetPrefixMismatch(
                                          ref.slot,
                                          ref.hash.hex,
                                          t.slot,
                                          t.hash.hex
                                        )
                                      )
                              )
                            case (Phase.Skipping(t, _), _) =>
                              fail[State](
                                ScalusDbImportError.TargetPrefixMismatch(
                                  ref.slot,
                                  ref.hash.hex,
                                  t.slot,
                                  t.hash.hex
                                )
                              )
                            case (Phase.Linking(_), Some(_)) =>
                              // Handled above by `extraDestEntry`.
                              F.pure(st)
                            case (Phase.Linking(previous), None) =>
                              val link: F[Unit] =
                                checkLink(
                                  previous,
                                  expectedPrevious,
                                  b.ref.slot,
                                  h.prevHash,
                                  h.predecessor,
                                  h.blockNo,
                                  h.isBoundary,
                                  h.isByronMain
                                ).fold(fail[Unit], _ => F.unit)
                              for
                                _ <- link
                                _ <- store.append(ref, b.raw)(using targetRaise)
                                n = st.appended + 1
                                _ <- F.whenA(n % config.batch == 0)(
                                  store.sync(using targetRaise) *> chunkCount.get
                                    .flatMap(c => progress(Progress(n, st.skipped, c, b.ref.slot)))
                                )
                              yield st.copy(phase = Phase.Linking(Some(ref)), appended = n)
                      }
                    }

              for
                last <- paired
                  .evalScan(initial)(step)
                  .takeThrough { st =>
                    st.phase match
                      case Phase.Stopped(_) => false
                      case _                => true
                  }
                  .compile
                  .last
                  .map(_.getOrElse(initial))
                _ <- last.phase match
                  case Phase.Skipping(t, _) =>
                    fail[Unit](ScalusDbImportError.TargetNotInSource(t.slot, t.hash.hex))
                  case Phase.Stopped(Some(t)) =>
                    fail[Unit](ScalusDbImportError.TargetNotInSource(t.slot, t.hash.hex))
                  case Phase.Linking(_) | Phase.Stopped(None) => F.unit
                _ <- store.sync(using targetRaise)
                newTip <- store.tip(using targetRaise)
              yield (last, newTip)

            for
              tip <- store.tip(using targetRaise)
              dstChunks <- destinationChunkCounts
              res <- runStream(tip, dstChunks)
            yield res
        }
        (state, newTip) = result
        finished <- Clock[F].monotonic
        readChunks <- chunkCount.get
        stopped <- beyond.get
      yield Report(
        state.appended,
        state.skipped,
        readChunks,
        newTip,
        stopped,
        finished - began
      )
    }
