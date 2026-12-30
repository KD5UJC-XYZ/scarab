// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.{Files as JFiles, Path as JPath, StandardOpenOption}
import java.security.MessageDigest
import java.util.zip.CRC32
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import cats.effect.{ExitCode, IO}
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Path
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.byron.ByronError
import xyz.kd5ujc.scarab.ledger.{
  Block,
  BlockTransportError,
  ConfigError,
  ConfigProblem,
  NodeError,
  StorageError
}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.tools.ScalusDbImportCommand
import xyz.kd5ujc.scarab.plutus.PlutusVm
import xyz.kd5ujc.scarab.protocol.{ChainSync, Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.StorageTestKit.{ok, tempDir}
import xyz.kd5ujc.scarab.storage.haskell.{ChunkSlots, HaskellImport, HaskellImportError}

/** Block-only import from a Scalus-marked Scarab database (`import-scalus-db`, Path A).
  *
  * Verifies that raw immutable blocks are imported cleanly into an unmarked Scarab database while
  * never copying `snapshots/`, `utxo/`, `volatile/`, or `.plutus-vm-scalus`, never writing to the
  * source Scalus database, and enforcing source identity, overlap/alias, origin block number,
  * header-verified `--stop-slot`, and Leios refusal guards.
  */
class ScalusDbImportSuite extends CatsEffectSuite:
  override def munitIOTimeout: Duration = 3.minutes
  private val dbLocksFixture =
    ResourceSuiteLocalFixture("db-locks", DatabaseOwnership.Locks.resource[IO])
  override def munitFixtures: Seq[munit.AnyFixture[?]] = super.munitFixtures :+ dbLocksFixture
  private given dbLocks(using DummyImplicit): DatabaseOwnership.Locks[IO] = dbLocksFixture()

  private val previewRoot = JPath.of("fixtures/haskell-immutable/preview")
  private val previewGenesis = JPath.of("fixtures/preview/genesis")
  private val previewSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(previewGenesis)
      .fold(e => fail(e.message), identity)
  private val previewChunk = ChunkSlots
    .fromSecurityParam(previewSetup.geometry.k.toLong)
    .getOrElse(fail("chunk size"))

  private def cborArray(node: Node): Vector[Node] = node.value match
    case Value.Arr(items) => items
    case other            => fail(s"expected CBOR array, got $other")

  private def blockParts(raw: Bytes): Vector[Node] =
    cborArray(cborArray(Cbor.decode(raw).fold(e => fail(e.message), identity))(1))

  private def replaceNode(raw: Bytes, item: Node, value: Bytes): Bytes =
    raw.take(item.offset) ++ value ++ raw.drop(item.offset + item.original.size)

  private def cborEncode(value: Value): Bytes =
    Cbor.encode(value).fold(e => fail(e.message), identity)

  private def sha256Hex(bytes: Array[Byte]): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(bytes)
      .map("%02x".format(_))
      .mkString

  private def treeDigest(root: JPath): Map[String, String] =
    Using.resource(JFiles.walk(root)) { stream =>
      stream
        .iterator()
        .asScala
        .filter(JFiles.isRegularFile(_))
        .map { p =>
          val rel = root.relativize(p).toString
          rel -> sha256Hex(JFiles.readAllBytes(p))
        }
        .toMap
    }

  private def seedScalusDb(dir: Path, stopSlot: Option[Long] = Some(1000L)): IO[Long] =
    for
      report <- Handle
        .allow[HaskellImportError](
          LeiosStoreLocks
            .make[IO]
            .flatMap(
              HaskellImport.run[IO](
                HaskellImport.Config(
                  Path.fromNioPath(previewRoot),
                  dir,
                  previewSetup.identity,
                  previewSetup.geometry.byron.epochSlots,
                  previewChunk,
                  stopSlot = stopSlot,
                  build = ReferenceBuild.Default
                ),
                _,
                _ => IO.unit
              )
            )
        )
        .rescue(e => IO.raiseError(new RuntimeException(e.message)))
      _ <- Handle
        .allow[NodeError](PlutusVmDatabase.mark[IO](dir.toNioPath, PlutusVm.Scalus))
        .rescue(e => IO.raiseError(new RuntimeException(e.message)))
      // Plant synthetic Scalus snapshot/utxo/volatile dirs that must NOT be copied to target
      _ <- IO.blocking {
        val snap = dir.toNioPath.resolve("snapshots")
        val utxo = dir.toNioPath.resolve("utxo")
        val vol = dir.toNioPath.resolve("volatile")
        JFiles.createDirectories(snap)
        JFiles.createDirectories(utxo)
        JFiles.createDirectories(vol)
        JFiles.write(
          snap.resolve("scalus-state.snap"),
          "untrusted".getBytes(StandardCharsets.UTF_8)
        )
        JFiles.write(utxo.resolve("live.dat"), "untrusted".getBytes(StandardCharsets.UTF_8))
        JFiles.write(vol.resolve("tail.dat"), "untrusted".getBytes(StandardCharsets.UTF_8))
      }
    yield report.appended

  private def runImport(
      config: ScalusDbImport.Config
  ): IO[Either[ScalusDbImportError, ScalusDbImport.Report]] =
    Handle
      .allow[ScalusDbImportError](ScalusDbImport.run[IO](config, _ => IO.unit).map(Right(_)))
      .rescue(e => IO.pure(Left(e)))

  test(
    "imports verified immutable blocks into an unmarked Scarab DB without copying snapshots or marker"
  ) {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        seeded <- seedScalusDb(scalusDb)
        _ = assert(seeded > 0, "expected seeded preview blocks")
        beforeTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        report = first.fold(e => fail(e.message), identity)
        _ = assertEquals(report.appended, seeded)
        _ = assertEquals(report.skipped, 0L)
        _ = assert(!report.stoppedAtSlot)
        // Source tree is untouched byte-for-byte
        afterTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        _ = assertEquals(afterTree, beforeTree)
        // Target is NOT Scalus-marked and has no snapshots/utxo/volatile copied from source
        marked <- ok(PlutusVmDatabase.isScalusMarked[IO](targetDb.toNioPath))
        _ = assert(!marked, "target DB must not be Scalus-marked")
        _ = assert(!JFiles.exists(targetDb.toNioPath.resolve("snapshots")))
        _ = assert(!JFiles.exists(targetDb.toNioPath.resolve("utxo")))
        _ = assert(!JFiles.exists(targetDb.toNioPath.resolve("volatile")))
        // Scarab admits the imported target DB
        admitted <- Handle
          .allow[NodeError](
            PlutusVmDatabase.admit[IO](targetDb.toNioPath, PlutusVm.Scarab).as(true)
          )
          .rescue(_ => IO.pure(false))
        _ = assert(admitted)
        // Re-running import is idempotent and skips already-imported blocks
        second <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        report2 = second.fold(e => fail(e.message), identity)
        _ = assertEquals(report2.appended, 0L)
        _ = assertEquals(report2.skipped, seeded)
        // Verify imported blocks match source in exact order, reference, and raw-byte digest
        importedBlocks <- ok(
          FileImmutableStore.open[IO](targetDb / "immutable").use { (store, _) =>
            store
              .stream(ChainSync.Point.Origin)
              .map(s => (s.ref, sha256Hex(s.raw.toArray)))
              .compile
              .toVector
          }
        )
        sourceBlocks <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            store
              .stream(ChainSync.Point.Origin)
              .map(s => (s.ref, sha256Hex(s.raw.toArray)))
              .compile
              .toVector
          }
        )
        _ = assertEquals(importedBlocks.size.toLong, seeded)
        _ = assertEquals(importedBlocks, sourceBlocks)
      yield ()
    }
  }

  test("refuses missing source network-identity before admitting target") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking(JFiles.delete(scalusDb.toNioPath.resolve("network-identity")))
        result <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(result match {
          case Left(_: ScalusDbImportError.SourceIdentityMissing) => true
          case _                                                  => false
        })
        _ = assert(!JFiles.exists(targetDb.toNioPath.resolve("network-identity")))
      yield ()
    }
  }

  test("refuses same, nested, and immutable-aliased paths without modifying the source tree") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val nestedTarget = scalusDb / "nested-target"
      val aliasedTarget = root / "db-aliased"
      val archiveAliasedTarget = root / "db-archive-aliased"
      val markedTarget = root / "db-marked-target"
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking(JFiles.createDirectories(scalusDb.toNioPath.resolve("archive")))
        beforeTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        same <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            scalusDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(same match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        nested <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            nestedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(nested match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        _ = assert(!JFiles.exists(nestedTarget.toNioPath))
        _ <- IO.blocking {
          JFiles.createDirectories(aliasedTarget.toNioPath)
          JFiles.createSymbolicLink(
            aliasedTarget.toNioPath.resolve("immutable"),
            scalusDb.toNioPath.resolve("immutable")
          )
        }
        aliased <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            aliasedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(aliased match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        // Cross-directory alias: existing identity-matched destination whose `immutable/` points
        // into a subdirectory inside `scalusDb` (e.g. `scalusDb/archive`).
        _ <- IO.blocking(JFiles.createDirectories(archiveAliasedTarget.toNioPath))
        _ <- ok(NetworkIdentityFile.write[IO](archiveAliasedTarget, previewSetup.identity))
        _ <- IO.blocking {
          JFiles.createSymbolicLink(
            archiveAliasedTarget.toNioPath.resolve("immutable"),
            scalusDb.toNioPath.resolve("archive")
          )
        }
        archiveAliased <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            archiveAliasedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(archiveAliased match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        afterTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        _ = assertEquals(afterTree, beforeTree)
        _ = assertEquals(
          Using.resource(JFiles.list(scalusDb.toNioPath.resolve("archive")))(_.count()),
          0L
        )
        _ <- Handle
          .allow[NodeError](PlutusVmDatabase.mark[IO](markedTarget.toNioPath, PlutusVm.Scalus))
          .rescue(e => IO.raiseError(new RuntimeException(e.message)))
        marked <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            markedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(marked match {
          case Left(_: ScalusDbImportError.TargetScalusMarked) => true
          case _                                               => false
        })
      yield ()
    }
  }

  test("refuses Leios build because Path A does not import the separate Leios endorser store") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        result <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            build = ReferenceBuild.Leios
          )
        )
        _ = assert(result match {
          case Left(ScalusDbImportError.LeiosUnsupported(ReferenceBuild.Leios)) => true
          case _                                                                => false
        })
      yield ()
    }
  }

  test("verifies index slot against header even at or beyond --stop-slot") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        // Corrupt the 6th entry's indexed slot to 9999 (above stopSlot = 500, still inside chunk 0)
        // so an unchecked pre-decode cutoff would silently truncate instead of reporting
        // SlotDisagrees.
        _ <- IO.blocking {
          val indexPath = scalusDb.toNioPath.resolve("immutable/00000.index")
          val bytes = JFiles.readAllBytes(indexPath)
          val entryOffset = FileImmutableStore.HeaderSize + 5 * FileImmutableStore.EntrySize
          val slotPos = entryOffset + 16 // offset(8) + length(4) + crc(4)
          val bb = ByteBuffer.wrap(bytes, slotPos, 8)
          bb.putLong(9999L)
          JFiles.write(indexPath, bytes)
        }
        result <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(500L)
          )
        )
        _ = assert(result match {
          case Left(ScalusDbImportError.SlotDisagrees(indexed, _)) => indexed == BigInt(9999L)
          case _                                                   => false
        })
      yield ()
    }
  }

  test("refuses a first block with nonzero block number at origin") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        firstStored <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            store.stream(ChainSync.Point.Origin).take(1).compile.lastOrError
          }
        )
        // Mutate Preview block 0's header blockNo from 0 to 1 while keeping prevHash = None
        // (valid Shelley-start genesis predecessor) and valid body commitment/index CRC so the
        // origin block-number guard is isolated.
        orig = firstStored.raw
        mutated = replaceNode(
          orig,
          cborArray(cborArray(blockParts(orig)(0))(0))(0),
          cborEncode(Value.UInt(BigInt(1)))
        )
        decoded = Block
          .decode(mutated, previewSetup.geometry.byron.epochSlots, ReferenceBuild.Default)
          .fold(e => fail(e.message), identity)
        _ = assertEquals(decoded.header.prevHash, None)
        _ = assertEquals(decoded.header.predecessor, None)
        _ = assertEquals(decoded.header.blockNo, BigInt(1))
        _ <- IO.blocking {
          val imm = scalusDb.toNioPath.resolve("immutable")
          val chunkPath = imm.resolve("00000.chunk")
          val indexPath = imm.resolve("00000.index")
          val rawArr = mutated.toArray
          JFiles.write(chunkPath, rawArr)
          val crc = new CRC32()
          crc.update(rawArr)
          val h = decoded.header
          val entry = FileImmutableStore.Entry(
            offset = 0L,
            length = rawArr.length,
            crc = crc.getValue.toInt,
            ref = BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary)
          )
          val header = java.util.Arrays.copyOf(
            JFiles.readAllBytes(indexPath),
            FileImmutableStore.HeaderSize
          )
          JFiles.write(indexPath, header ++ FileImmutableStore.encode(entry))
        }
        result <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(result match {
          case Left(ScalusDbImportError.BlockNumberJump(_, expected, found)) =>
            expected == BigInt(0) && found == BigInt(1)
          case _ => false
        })
      yield ()
    }
  }

  test("refuses --stop-slot before an unmatched or forked destination tip with TargetNotInSource") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-fork"
      for
        _ <- seedScalusDb(scalusDb)
        // Seed target with a common prefix up to slot 600 (past --stop-slot 500), then append a
        // divergent fork block at slot 800 that is not in the source. Importing with
        // --stop-slot 500 matches the prefix up to slot 500 and stops before slot 800, so it must
        // fail with TargetNotInSource rather than reporting success.
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(600L)
          )
        )
        tipBefore = first.fold(e => fail(e.message), _.tip).getOrElse(fail("expected target tip"))
        forkHash = Bytes.fromArray(Array.fill[Byte](32)(0x5a.toByte))
        forkRef = BlockRef(BigInt(800L), forkHash, tipBefore.blockNo + 1, boundary = false)
        _ <- ok(
          FileImmutableStore.open[IO](targetDb / "immutable").use { (store, _) =>
            store.append(forkRef, Bytes.fromArray(Array[Byte](0x01, 0x02, 0x03))) *> store.sync
          }
        )
        resumed <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(500L)
          )
        )
        _ = assert(resumed match {
          case Left(ScalusDbImportError.TargetNotInSource(slot, hash)) =>
            slot == BigInt(800L) && hash == forkHash.hex
          case _ => false
        })
      yield ()
    }
  }

  test("refuses an oversized record-aligned source index with CorruptChunk") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking {
          val indexPath = scalusDb.toNioPath.resolve("immutable/00000.index")
          val oversized =
            FileImmutableStore.HeaderSize.toLong +
              (FileImmutableStore.DefaultChunkSlots * 2L + 1L) * FileImmutableStore.EntrySize.toLong
          Using.resource(FileChannel.open(indexPath, StandardOpenOption.WRITE)) { ch =>
            val one = ByteBuffer.wrap(Array[Byte](0))
            val _ = ch.write(one, oversized - 1L)
          }
        }
        result <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(result match {
          case Left(
                ScalusDbImportError.CorruptChunk(
                  _,
                  ChunkCorruption.IndexTooManyEntries(entries, max)
                )
              ) =>
            entries == FileImmutableStore.DefaultChunkSlots * 2L + 1L &&
            max == FileImmutableStore.DefaultChunkSlots * 2L
          case _ => false
        })
      yield ()
    }
  }

  test("refuses hard-linked or symlinked shared chunk without truncating source on recovery") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val hardLinkedTarget = root / "db-hardlink"
      val symLinkedTarget = root / "db-symlink"
      for
        _ <- seedScalusDb(scalusDb)
        beforeTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        srcIndex = scalusDb.toNioPath.resolve("immutable/00000.index")
        srcChunk = scalusDb.toNioPath.resolve("immutable/00000.chunk")
        srcFormat = scalusDb.toNioPath.resolve("immutable/format")
        // Shorter 1-entry index would cause FileImmutableStore.open recovery to truncate 00000.chunk
        // if the overlap guard failed to reject shared inodes before opening the writable store.
        shortIndex <- IO.blocking {
          val all = JFiles.readAllBytes(srcIndex)
          java.util.Arrays.copyOf(all, FileImmutableStore.HeaderSize + FileImmutableStore.EntrySize)
        }
        _ <- IO.blocking {
          val imm = hardLinkedTarget.toNioPath.resolve("immutable")
          JFiles.createDirectories(imm)
          JFiles.copy(srcFormat, imm.resolve("format"))
          JFiles.write(imm.resolve("00000.index"), shortIndex)
          JFiles.createLink(imm.resolve("00000.chunk"), srcChunk)
        }
        _ <- ok(NetworkIdentityFile.write[IO](hardLinkedTarget, previewSetup.identity))
        hardRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            hardLinkedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(hardRes match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        _ <- IO.blocking {
          val imm = symLinkedTarget.toNioPath.resolve("immutable")
          JFiles.createDirectories(imm)
          JFiles.copy(srcFormat, imm.resolve("format"))
          JFiles.write(imm.resolve("00000.index"), shortIndex)
          JFiles.createSymbolicLink(imm.resolve("00000.chunk"), srcChunk)
        }
        _ <- ok(NetworkIdentityFile.write[IO](symLinkedTarget, previewSetup.identity))
        symRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            symLinkedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(symRes match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        afterTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        _ = assertEquals(afterTree, beforeTree)
      yield ()
    }
  }

  test("resolves destination with filesystem semantics when --db contains .. after a symlink") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val realBase = root.toNioPath.resolve("real-base")
      val realSub = realBase.resolve("sub")
      val realMarked = realBase.resolve("target-db")
      val altBase = root.toNioPath.resolve("alt-base")
      val link = altBase.resolve("link")
      val dottedTarget = Path.fromNioPath(link.resolve("../target-db"))
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking {
          JFiles.createDirectories(realSub)
          JFiles.createDirectories(realMarked)
          JFiles.createDirectories(altBase)
          JFiles.createSymbolicLink(link, realSub)
        }
        _ <- Handle
          .allow[NodeError](PlutusVmDatabase.mark[IO](realMarked, PlutusVm.Scalus))
          .rescue(e => IO.raiseError(new RuntimeException(e.message)))
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            dottedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(res match {
          case Left(_: ScalusDbImportError.TargetScalusMarked) => true
          case _                                               => false
        })
        _ = assert(!JFiles.exists(altBase.resolve("target-db")))
        _ = assert(!JFiles.exists(realMarked.resolve("immutable")))
      yield ()
    }
  }

  test("refuses a Shelley block whose decoded body disagrees with its header body commitment") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        firstStored <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            store.stream(ChainSync.Point.Origin).take(1).compile.lastOrError
          }
        )
        // Preview blocks start in Alonzo/Babbage; replacing the trailing empty definite CBOR array
        // (0x80 for invalid_txs) with an empty indefinite array (0x9f 0xff) preserves CBOR
        // decodability and the header bytes/hash/slot while changing bodySize and bodyHash.
        origBytes = firstStored.raw.toArray
        _ = assertEquals(origBytes.last, 0x80.toByte)
        mutated = origBytes.dropRight(1) ++ Array(0x9f.toByte, 0xff.toByte)
        _ <- IO.blocking {
          val imm = scalusDb.toNioPath.resolve("immutable")
          val chunkPath = imm.resolve("00000.chunk")
          val indexPath = imm.resolve("00000.index")
          JFiles.write(chunkPath, mutated)
          val crc = new CRC32()
          crc.update(mutated)
          val entry = FileImmutableStore.Entry(
            offset = 0L,
            length = mutated.length,
            crc = crc.getValue.toInt,
            ref = firstStored.ref
          )
          val header = java.util.Arrays.copyOf(
            JFiles.readAllBytes(indexPath),
            FileImmutableStore.HeaderSize
          )
          JFiles.write(indexPath, header ++ FileImmutableStore.encode(entry))
        }
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(res match {
          case Left(_: ScalusDbImportError.BodyCommitmentDisagrees) => true
          case _                                                    => false
        })
      yield ()
    }
  }

  test("refuses oversized source network-identity and immutable/format metadata files") {
    tempDir.use { root =>
      val scalusDbId = root / "db-scalus-big-id"
      val scalusDbFmt = root / "db-scalus-big-fmt"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDbId)
        _ <- IO.blocking {
          val idPath = scalusDbId.toNioPath.resolve(NetworkIdentityFile.FileName)
          Using.resource(FileChannel.open(idPath, StandardOpenOption.WRITE)) { ch =>
            val _ = ch.write(ByteBuffer.wrap(Array[Byte]('\n')), 20000L)
          }
        }
        idRes <- runImport(
          ScalusDbImport.Config(
            scalusDbId,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(idRes match {
          case Left(
                ScalusDbImportError.CorruptMetadata(
                  _,
                  MetadataProblem.TooLarge(SourceMetadataKind.NetworkIdentity, _)
                )
              ) =>
            true
          case _ => false
        })
        _ <- seedScalusDb(scalusDbFmt)
        _ <- IO.blocking {
          val fmtPath = scalusDbFmt.toNioPath.resolve("immutable/format")
          Using.resource(FileChannel.open(fmtPath, StandardOpenOption.WRITE)) { ch =>
            val _ = ch.write(ByteBuffer.wrap(Array[Byte]('\n')), 2048L)
          }
        }
        fmtRes <- runImport(
          ScalusDbImport.Config(
            scalusDbFmt,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(fmtRes match {
          case Left(
                ScalusDbImportError.CorruptMetadata(
                  _,
                  MetadataProblem.TooLarge(SourceMetadataKind.Format, _)
                )
              ) =>
            true
          case _ => false
        })
      yield ()
    }
  }

  test(
    "checkLink enforces Byron EBB slot-order and predecessor rules matching ouroboros-consensus"
  ) {
    val h0 = Bytes.fromArray(Array.fill[Byte](32)(0x01))
    val ebb0 = BlockRef(BigInt(0), h0, BigInt(0), boundary = true)
    val main5 = BlockRef(BigInt(5), h0, BigInt(1), boundary = false)
    // Main block sharing preceding EBB's slot is allowed
    assertEquals(
      ScalusDbImport
        .checkLink(
          Some(ebb0),
          None,
          BigInt(0),
          Some(h0),
          Some(h0),
          BigInt(1),
          boundary = false,
          byronMain = true
        ),
      Right(())
    )
    // The first block of Shelley must advance past the slot of an EBB
    assertEquals(
      ScalusDbImport.checkLink(
        Some(ebb0),
        None,
        BigInt(0),
        Some(h0),
        Some(h0),
        BigInt(1),
        boundary = false,
        byronMain = false
      ),
      Left(ScalusDbImportError.SlotOrderViolation(BigInt(0), BigInt(0), true, false))
    )
    // Two consecutive Byron EBBs at the same slot must be refused
    assert(
      ScalusDbImport.checkLink(
        Some(ebb0),
        None,
        BigInt(0),
        Some(h0),
        Some(h0),
        BigInt(1),
        boundary = true,
        byronMain = false
      ) match {
        case Left(ScalusDbImportError.SlotOrderViolation(slot, prev, true, true)) =>
          slot == BigInt(0) && prev == BigInt(0)
        case _ => false
      }
    )
    // Two main blocks at the same slot must be refused
    assert(
      ScalusDbImport.checkLink(
        Some(main5),
        None,
        BigInt(5),
        Some(h0),
        Some(h0),
        BigInt(2),
        boundary = false,
        byronMain = true
      ) match {
        case Left(ScalusDbImportError.SlotOrderViolation(slot, prev, false, false)) =>
          slot == BigInt(5) && prev == BigInt(5)
        case _ => false
      }
    )
    // Decreasing slot must be refused
    assert(
      ScalusDbImport.checkLink(
        Some(main5),
        None,
        BigInt(4),
        Some(h0),
        Some(h0),
        BigInt(2),
        boundary = false,
        byronMain = true
      ) match {
        case Left(ScalusDbImportError.SlotOrderViolation(slot, prev, false, false)) =>
          slot == BigInt(4) && prev == BigInt(5)
        case _ => false
      }
    )
    // Main -> EBB at a strictly greater slot repeats block number
    assertEquals(
      ScalusDbImport
        .checkLink(
          Some(main5),
          None,
          BigInt(6),
          Some(h0),
          Some(h0),
          BigInt(1),
          boundary = true,
          byronMain = false
        ),
      Right(())
    )
    // Genesis-tagged boundary header (raw prevHash matches h0, but Header.predecessor is None)
    // must be refused after an existing block
    assert(
      ScalusDbImport.checkLink(
        Some(main5),
        None,
        BigInt(6),
        Some(h0),
        None,
        BigInt(1),
        boundary = true,
        byronMain = false
      ) match {
        case Left(ScalusDbImportError.BrokenLink(slot, expected, found)) =>
          slot == BigInt(6) && expected == h0.hex && found == "no predecessor"
        case _ => false
      }
    )
    // Untagged non-zero-epoch Byron boundary header at origin (raw prevHash matches byronGenesis
    // and blockNo == 0, but Header.predecessor is non-empty because namesGenesis is false) must be
    // refused with ForeignGenesis (matching ByronRules.InitialBoundaryRequired).
    assert(
      ScalusDbImport.checkLink(
        None,
        Some(h0),
        BigInt(21600),
        Some(h0),
        Some(h0),
        BigInt(0),
        boundary = true,
        byronMain = false
      ) match {
        case Left(_: ScalusDbImportError.ForeignGenesis) => true
        case _                                           => false
      }
    )
    // Valid Byron epoch-0 boundary header at origin (raw prevHash == byronGenesis, predecessor ==
    // None because namesGenesis is true, blockNo == 0) is accepted.
    assertEquals(
      ScalusDbImport
        .checkLink(
          None,
          Some(h0),
          BigInt(0),
          Some(h0),
          None,
          BigInt(0),
          boundary = true,
          byronMain = false
        ),
      Right(())
    )
  }

  test(
    "verifies Byron EBB and main blocks and refuses a Byron main block with invalid body proof"
  ) {
    val preprodGenesis = JPath.of("fixtures/preprod/genesis")
    val preprodBlocks = JPath.of("fixtures/preprod/blocks.hex")
    val preprodSetup =
      NodeSetup
        .fromDirectory(ReferenceBuild.Default)(preprodGenesis)
        .fold(e => fail(e.message), identity)
    val epochSlots = preprodSetup.geometry.byron.epochSlots
    val firstTwo = Using
      .resource(JFiles.lines(preprodBlocks))(_.limit(2).iterator().asScala.toVector)
      .map(line => Bytes.fromHex(line.trim).fold(e => fail(e.message), identity))
      .map { raw =>
        val block = Block
          .decode(raw, epochSlots, ReferenceBuild.Default)
          .fold(e => fail(e.message), identity)
        (block, raw)
      }
    assertEquals(firstTwo.size, 2)
    val (_, rawEbb) = firstTwo(0)
    val (mainBlock, rawMain) = firstTwo(1)
    mainBlock match
      case b: Block.Byron if !b.header.boundary => ()
      case other                                => fail(s"expected Byron main block, got $other")

    // Mutate the header's delegation proof hash while leaving the Byron body bytes verbatim so
    // ByronTransport decoding succeeds and ByronBodyProof rejects the mismatched delegation proof.
    val delegationProof = cborArray(cborArray(blockParts(rawMain)(0))(2))(2)
    val flippedHash = delegationProof.value match
      case Value.ByteString(v) => Bytes(v.value.map(b => (b ^ 1).toByte))
      case other               => fail(s"expected delegation proof bytes, got $other")
    val mutatedMain =
      replaceNode(rawMain, delegationProof, cborEncode(Value.ByteString(flippedHash)))
    val decodedMutated = Block
      .decode(mutatedMain, epochSlots, ReferenceBuild.Default)
      .fold(e => fail(e.message), identity)
    assertEquals(blockParts(mutatedMain)(1).original, blockParts(rawMain)(1).original)

    tempDir.use { root =>
      val goodSrc = root / "preprod-good"
      val goodDst = root / "preprod-dst"
      val badSrc = root / "preprod-bad"
      val badDst = root / "preprod-bad-dst"
      for
        _ <- ok(NetworkIdentityFile.write[IO](goodSrc, preprodSetup.identity))
        _ <- ok(
          FileImmutableStore.open[IO](goodSrc / "immutable").use { (store, _) =>
            firstTwo.traverse_ { case (blk, raw) =>
              val h = blk.header
              store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), raw)
            } *> store.sync
          }
        )
        okRes <- runImport(
          ScalusDbImport.Config(goodSrc, goodDst, preprodSetup.identity, epochSlots)
        )
        okReport = okRes.fold(e => fail(e.message), identity)
        _ = assertEquals(okReport.appended, 2L)
        _ <- ok(NetworkIdentityFile.write[IO](badSrc, preprodSetup.identity))
        _ <- ok(
          FileImmutableStore.open[IO](badSrc / "immutable").use { (store, _) =>
            val h0 = firstTwo(0)._1.header
            val h1 = decodedMutated.header
            store.append(BlockRef(h0.slot, h0.hash, h0.blockNo, h0.isBoundary), rawEbb) *>
              store.append(BlockRef(h1.slot, h1.hash, h1.blockNo, h1.isBoundary), mutatedMain) *>
              store.sync
          }
        )
        badRes <- runImport(
          ScalusDbImport.Config(badSrc, badDst, preprodSetup.identity, epochSlots)
        )
        _ = assert(badRes match {
          case Left(
                ScalusDbImportError.InvalidBlockBody(
                  _,
                  BlockTransportError.ByronBodyProof(
                    ByronError.ProofMismatch(ByronError.Proof.Delegation)
                  )
                )
              ) =>
            true
          case _ => false
        })
      yield ()
    }
  }

  test("refuses a Shelley-family block whose body commitment matches but contains a malformed tx") {
    val erasEpochSlots = BigInt(50)
    val (_, rawBabbage) = JFiles
      .readString(JPath.of("fixtures/eras/blocks.hex"))
      .linesIterator
      .filter(_.nonEmpty)
      .map(line => Bytes.fromHex(line).fold(e => fail(e.message), identity))
      .map(raw => Block.decode(raw, erasEpochSlots).fold(e => fail(e.message), b => b -> raw))
      .find { case (blk, raw) => blk.era == Era.Babbage && cborArray(blockParts(raw)(1)).nonEmpty }
      .getOrElse(fail("missing nonempty Babbage block in fixtures/eras/blocks.hex"))
    val changedBody =
      replaceNode(rawBabbage, cborArray(blockParts(rawBabbage)(1)).head, cborEncode(Value.UInt(0)))
    val decodedBody =
      Block.decode(changedBody, erasEpochSlots).fold(e => fail(e.message), identity) match
        case sb: Block.Shelley => sb
        case other             => fail(s"expected Shelley-family block, got $other")
    // Update both header bodySize (index 6) and bodyHash (index 7) so BodyCommitmentDisagrees
    // passes and BlockTransport.check catches the malformed transaction body.
    val withHash = replaceNode(
      changedBody,
      cborArray(cborArray(blockParts(changedBody)(0))(0))(7),
      cborEncode(Value.ByteString(decodedBody.bodyHash))
    )
    val withSizeAndHash = replaceNode(
      withHash,
      cborArray(cborArray(blockParts(withHash)(0))(0))(6),
      cborEncode(Value.UInt(BigInt(decodedBody.bodySize)))
    )
    val decoded =
      Block.decode(withSizeAndHash, erasEpochSlots).fold(e => fail(e.message), identity) match
        case sb: Block.Shelley => sb
        case other             => fail(s"expected Shelley-family block, got $other")
    assertEquals(BigInt(decoded.bodySize), decoded.header.bodySize)
    assertEquals(decoded.bodyHash, decoded.header.bodyHash)

    tempDir.use { root =>
      val badSrc = root / "db-babbage-bad-tx"
      val targetDb = root / "db-scarab"
      val h = decoded.header
      val id = previewSetup.identity.copy(byronGenesis = h.prevHash)
      for
        _ <- ok(NetworkIdentityFile.write[IO](badSrc, id))
        _ <- ok(
          FileImmutableStore.open[IO](badSrc / "immutable").use { (store, _) =>
            store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), withSizeAndHash) *>
              store.sync
          }
        )
        res <- runImport(ScalusDbImport.Config(badSrc, targetDb, id, erasEpochSlots))
        _ = assert(res match {
          case Left(
                ScalusDbImportError.InvalidBlockBody(_, _: BlockTransportError.TransactionDecode)
              ) =>
            true
          case _ => false
        })
      yield ()
    }
  }

  test(
    "refuses dangling destination temporary symlink pointing into source without writing source"
  ) {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-dangling-tmp"
      val rogueTarget = scalusDb.toNioPath.resolve("created-via-format-tmp")
      for
        _ <- seedScalusDb(scalusDb)
        beforeTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        _ <- IO.blocking {
          val imm = targetDb.toNioPath.resolve("immutable")
          JFiles.createDirectories(imm)
          JFiles.createSymbolicLink(imm.resolve("format.tmp"), rogueTarget)
        }
        _ <- ok(NetworkIdentityFile.write[IO](targetDb, previewSetup.identity))
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(res match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        _ = assert(!JFiles.exists(rogueTarget))
        afterTree <- IO.blocking(treeDigest(scalusDb.toNioPath))
        _ = assertEquals(afterTree, beforeTree)
      yield ()
    }
  }

  test("refuses indexed slot whose chunk quotient disagrees with its containing chunk number") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking {
          val imm = scalusDb.toNioPath.resolve("immutable")
          JFiles.move(imm.resolve("00000.index"), imm.resolve("00001.index"))
          JFiles.move(imm.resolve("00000.chunk"), imm.resolve("00001.chunk"))
        }
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(res match {
          case Left(
                ScalusDbImportError.CorruptChunk(_, ChunkCorruption.SlotOutsideChunk(0L, _, 1))
              ) =>
            true
          case _ => false
        })
      yield ()
    }
  }

  test(
    "resumed import validates source chain linkage from origin while skipping to destination tip"
  ) {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(500L)
          )
        )
        _ = first.fold(e => fail(e.message), identity)
        // Drop entry index 3 (strictly before targetDb's tip at <= 500) from the source chunk
        // while keeping offsets contiguous, so resuming catches the broken link from origin.
        _ <- IO.blocking {
          val imm = scalusDb.toNioPath.resolve("immutable")
          val indexPath = imm.resolve("00000.index")
          val chunkPath = imm.resolve("00000.chunk")
          val origEntries = FileImmutableStore.entries(JFiles.readAllBytes(indexPath))
          val origData = JFiles.readAllBytes(chunkPath)
          val kept = origEntries.patch(3, Nil, 1)
          val outData = new java.io.ByteArrayOutputStream()
          val outIdx = new java.io.ByteArrayOutputStream()
          outIdx.write(FileImmutableStore.IndexMagic)
          kept.foreach { e =>
            val off = outData.size().toLong
            outData.write(origData, e.offset.toInt, e.length)
            outIdx.write(FileImmutableStore.encode(e.copy(offset = off)))
          }
          JFiles.write(chunkPath, outData.toByteArray)
          JFiles.write(indexPath, outIdx.toByteArray)
        }
        resumed <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(resumed match {
          case Left(_: ScalusDbImportError.BrokenLink) => true
          case _                                       => false
        })
      yield ()
    }
  }

  test("refuses writing beneath an existing intermediate subdirectory of a symlinked source dir") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val linkedSnaps = root.toNioPath.resolve("external-snapshots")
      val existingSub = linkedSnaps.resolve("sub")
      val nestedTarget = Path.fromNioPath(existingSub.resolve("new-target"))
      for
        _ <- seedScalusDb(scalusDb)
        // Replace `scalusDb/snapshots` with a symlink to `external-snapshots` containing an
        // existing intermediate directory `sub`. Targeting `external-snapshots/sub/new-target`
        // must be refused before creating any lock or directory inside `external-snapshots/sub`.
        _ <- IO.blocking {
          val snaps = scalusDb.toNioPath.resolve("snapshots")
          JFiles.delete(snaps.resolve("scalus-state.snap"))
          JFiles.delete(snaps)
          JFiles.createDirectories(existingSub)
          JFiles.createSymbolicLink(snaps, linkedSnaps)
        }
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            nestedTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(res match {
          case Left(_: ScalusDbImportError.OverlappingDatabases) => true
          case _                                                 => false
        })
        _ = assertEquals(Using.resource(JFiles.list(existingSub))(_.count()), 0L)
      yield ()
    }
  }

  test("resumed import refuses destination missing earlier prefix blocks even when tip matches") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-incomplete-prefix"
      for
        _ <- seedScalusDb(scalusDb)
        // Read blocks 0 and 1 from source, then store ONLY block 1 in targetDb so targetDb holds
        // a valid tip hash from source while missing block 0 (simulating a missing earlier chunk).
        firstTwo <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            store.stream(ChainSync.Point.Origin).take(2).compile.toVector
          }
        )
        _ = assertEquals(firstTwo.size, 2)
        block0 = firstTwo(0)
        block1 = firstTwo(1)
        _ <- ok(NetworkIdentityFile.write[IO](targetDb, previewSetup.identity))
        _ <- ok(
          FileImmutableStore.open[IO](targetDb / "immutable").use { (store, _) =>
            store.append(block1.ref, block1.raw) *> store.sync
          }
        )
        resumed <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(resumed match {
          case Left(
                ScalusDbImportError.TargetPrefixMismatch(slot, hash, tipSlot, tipHash)
              ) =>
            slot == block0.ref.slot && hash == block0.ref.hash.hex &&
            tipSlot == block1.ref.slot && tipHash == block1.ref.hash.hex
          case _ => false
        })
      yield ()
    }
  }

  test("resumed import fails when an older sealed destination chunk file is missing on disk") {
    val preprodGenesis = JPath.of("fixtures/preprod/genesis")
    val preprodBlocks = JPath.of("fixtures/preprod/blocks.hex")
    val preprodSetup =
      NodeSetup
        .fromDirectory(ReferenceBuild.Default)(preprodGenesis)
        .fold(e => fail(e.message), identity)
    val epochSlots = preprodSetup.geometry.byron.epochSlots
    val decoded = Using
      .resource(JFiles.lines(preprodBlocks))(_.iterator().asScala.toVector)
      .filter(_.trim.nonEmpty)
      .map(line => Bytes.fromHex(line.trim).fold(e => fail(e.message), identity))
      .map { raw =>
        val blk = Block
          .decode(raw, epochSlots, ReferenceBuild.Default)
          .fold(e => fail(e.message), identity)
        (blk, raw)
      }
    // The 70-block preprod Byron-to-Shelley prefix spans chunks 00000..00004.
    assert(decoded.size >= 60, s"expected at least 60 preprod blocks, found ${decoded.size}")
    val stopAt = decoded(55)._1.header.slot.toLong

    tempDir.use { root =>
      val scalusDb = root / "preprod-scalus"
      val targetDb = root / "preprod-target"
      for
        _ <- ok(NetworkIdentityFile.write[IO](scalusDb, preprodSetup.identity))
        _ <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            decoded.traverse_ { case (blk, raw) =>
              val h = blk.header
              store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), raw)
            } *> store.sync
          }
        )
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            preprodSetup.identity,
            epochSlots,
            stopSlot = Some(stopAt)
          )
        )
        firstReport = first.fold(e => fail(e.message), identity)
        _ = assert(
          firstReport.chunks >= 2,
          s"expected multi-chunk destination, got ${firstReport.chunks}"
        )
        // Delete sealed chunk 00000.chunk while leaving 00000.index and the newest chunk intact.
        // An index-only resume check would pass; verifying stored bytes catches the missing chunk.
        sealedChunk = targetDb.toNioPath.resolve("immutable/00000.chunk")
        _ = assert(JFiles.exists(sealedChunk), "expected sealed 00000.chunk")
        _ <- IO.blocking(JFiles.delete(sealedChunk))
        resumed <- runImport(
          ScalusDbImport.Config(scalusDb, targetDb, preprodSetup.identity, epochSlots)
        )
        _ = assert(resumed match {
          case Left(ScalusDbImportError.Target(_: StorageError.Io)) => true
          case _                                                    => false
        })
      yield ()
    }
  }

  test("resumed import refuses destination with swapped index entries in an older sealed chunk") {
    val preprodGenesis = JPath.of("fixtures/preprod/genesis")
    val preprodBlocks = JPath.of("fixtures/preprod/blocks.hex")
    val preprodSetup =
      NodeSetup
        .fromDirectory(ReferenceBuild.Default)(preprodGenesis)
        .fold(e => fail(e.message), identity)
    val epochSlots = preprodSetup.geometry.byron.epochSlots
    val decoded: Vector[(Block, Bytes)] = Using
      .resource(JFiles.lines(preprodBlocks))(_.iterator().asScala.toVector)
      .filter(_.trim.nonEmpty)
      .map(line => Bytes.fromHex(line.trim).fold(e => fail(e.message), identity))
      .map { raw =>
        val blk = Block
          .decode(raw, epochSlots, ReferenceBuild.Default)
          .fold(e => fail(e.message), identity)
        (blk, raw)
      }
    val stopAt = decoded(55)._1.header.slot.toLong

    tempDir.use { root =>
      val scalusDb = root / "preprod-scalus-order"
      val targetDb = root / "preprod-target-order"
      for
        _ <- ok(NetworkIdentityFile.write[IO](scalusDb, preprodSetup.identity))
        _ <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            decoded.traverse_ { case (blk, raw) =>
              val h = blk.header
              store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), raw)
            } *> store.sync
          }
        )
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            preprodSetup.identity,
            epochSlots,
            stopSlot = Some(stopAt)
          )
        )
        firstReport = first.fold(e => fail(e.message), identity)
        _ = assert(
          firstReport.chunks >= 2,
          s"expected multi-chunk destination, got ${firstReport.chunks}"
        )
        // Swap entries 0 and 1 in sealed chunk 00000.index. Every point, payload, CRC, count, and
        // tip remains intact, so point lookups alone would succeed, but streaming from Origin now
        // replays the two blocks out of order.
        _ <- IO.blocking {
          val indexPath = targetDb.toNioPath.resolve("immutable/00000.index")
          val bytes = JFiles.readAllBytes(indexPath)
          val h = FileImmutableStore.HeaderSize
          val w = FileImmutableStore.EntrySize
          assert(bytes.length >= h + 2 * w, s"expected >= 2 entries in 00000.index")
          val swapped = bytes.clone()
          System.arraycopy(bytes, h + w, swapped, h, w)
          System.arraycopy(bytes, h, swapped, h + w, w)
          JFiles.write(indexPath, swapped)
        }
        resumed <- runImport(
          ScalusDbImport.Config(scalusDb, targetDb, preprodSetup.identity, epochSlots)
        )
        _ = assert(resumed match {
          case Left(_: ScalusDbImportError.TargetPrefixMismatch) => true
          case _                                                 => false
        })
      yield ()
    }
  }

  test("resumed import refuses destination block stored under the wrong physical chunk") {
    val preprodGenesis = JPath.of("fixtures/preprod/genesis")
    val preprodBlocks = JPath.of("fixtures/preprod/blocks.hex")
    val preprodSetup =
      NodeSetup
        .fromDirectory(ReferenceBuild.Default)(preprodGenesis)
        .fold(e => fail(e.message), identity)
    val epochSlots = preprodSetup.geometry.byron.epochSlots
    val decoded: Vector[(Block, Bytes)] = Using
      .resource(JFiles.lines(preprodBlocks))(_.iterator().asScala.toVector)
      .filter(_.trim.nonEmpty)
      .map(line => Bytes.fromHex(line.trim).fold(e => fail(e.message), identity))
      .map { raw =>
        val blk = Block
          .decode(raw, epochSlots, ReferenceBuild.Default)
          .fold(e => fail(e.message), identity)
        (blk, raw)
      }
    val stopAt = decoded(55)._1.header.slot.toLong

    tempDir.use { root =>
      val scalusDb = root / "preprod-scalus-misplaced"
      val targetDb = root / "preprod-target-misplaced"
      for
        _ <- ok(NetworkIdentityFile.write[IO](scalusDb, preprodSetup.identity))
        _ <- ok(
          FileImmutableStore.open[IO](scalusDb / "immutable").use { (store, _) =>
            decoded.traverse_ { case (blk, raw) =>
              val h = blk.header
              store.append(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary), raw)
            } *> store.sync
          }
        )
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            preprodSetup.identity,
            epochSlots,
            stopSlot = Some(stopAt)
          )
        )
        firstReport = first.fold(e => fail(e.message), identity)
        _ = assert(
          firstReport.chunks >= 2,
          s"expected multi-chunk destination, got ${firstReport.chunks}"
        )
        // Move entry 0 of chunk 00001 (index entry + payload bytes) to the end of chunk 00000.
        // Replay order, refs, raw bytes, CRCs, total count, and tip are ALL unchanged, yet
        // `store.get(point)` looks in chunk 00001 and misses the moved block.
        movedRef <- IO.blocking {
          val imm = targetDb.toNioPath.resolve("immutable")
          val idx0Path = imm.resolve("00000.index")
          val chk0Path = imm.resolve("00000.chunk")
          val idx1Path = imm.resolve("00001.index")
          val chk1Path = imm.resolve("00001.chunk")
          val h = FileImmutableStore.HeaderSize
          val w = FileImmutableStore.EntrySize
          val idx0Bytes = JFiles.readAllBytes(idx0Path)
          val chk0Bytes = JFiles.readAllBytes(chk0Path)
          val idx1Bytes = JFiles.readAllBytes(idx1Path)
          val chk1Bytes = JFiles.readAllBytes(chk1Path)
          val entries1 = FileImmutableStore.entries(idx1Bytes)
          assert(
            entries1.size >= 2,
            s"expected >= 2 entries in 00001.index, found ${entries1.size}"
          )
          val moved = entries1.head
          val payload = java.util.Arrays.copyOfRange(
            chk1Bytes,
            moved.offset.toInt,
            moved.offset.toInt + moved.length
          )
          val relocated = moved.copy(offset = chk0Bytes.length.toLong)
          JFiles.write(chk0Path, chk0Bytes ++ payload)
          JFiles.write(idx0Path, idx0Bytes ++ FileImmutableStore.encode(relocated))
          val trimmedIdx1 = new Array[Byte](idx1Bytes.length - w)
          System.arraycopy(idx1Bytes, 0, trimmedIdx1, 0, h)
          System.arraycopy(idx1Bytes, h + w, trimmedIdx1, h, idx1Bytes.length - h - w)
          JFiles.write(idx1Path, trimmedIdx1)
          moved.ref
        }
        // Confirm the moved point is now unreachable via point lookup even though stream order is intact.
        lookup <- ok(
          FileImmutableStore.open[IO](targetDb / "immutable").use { (store, _) =>
            val pt: ChainSync.Point.Block =
              ChainSync.Point.Block(ChainSync.UInt64.saturating(movedRef.slot), movedRef.hash)
            store.get(pt)
          }
        )
        _ = assertEquals(lookup, None)
        resumed <- runImport(
          ScalusDbImport.Config(scalusDb, targetDb, preprodSetup.identity, epochSlots)
        )
        _ = assert(resumed match {
          case Left(ScalusDbImportError.TargetPrefixMismatch(slot, hash, _, _)) =>
            slot == movedRef.slot && hash == movedRef.hash.hex
          case _ => false
        })
      yield ()
    }
  }

  test(
    "refuses non-clean target containing snapshots or checkpoints while preserving existing state"
  ) {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-with-snapshot"
      for
        _ <- seedScalusDb(scalusDb)
        first <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(500L)
          )
        )
        tipBefore = first.fold(e => fail(e.message), _.tip)
        snapFile = targetDb.toNioPath.resolve("snapshots/snapshot.bin")
        utxoFile = targetDb.toNioPath.resolve("utxo/checkpoint")
        _ <- IO.blocking {
          JFiles.createDirectories(snapFile.getParent)
          JFiles.createDirectories(utxoFile.getParent)
          JFiles.write(snapFile, "existing-snapshot".getBytes(StandardCharsets.UTF_8))
          JFiles.write(utxoFile, "existing-checkpoint".getBytes(StandardCharsets.UTF_8))
        }
        resumed <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(resumed match {
          case Left(ScalusDbImportError.TargetNotClean(_, entries)) =>
            entries == Vector("snapshots", "utxo")
          case _ => false
        })
        _ <- IO.blocking {
          assertEquals(
            new String(JFiles.readAllBytes(snapFile), StandardCharsets.UTF_8),
            "existing-snapshot"
          )
          assertEquals(
            new String(JFiles.readAllBytes(utxoFile), StandardCharsets.UTF_8),
            "existing-checkpoint"
          )
        }
        tipAfter <- ok(
          FileImmutableStore.open[IO](targetDb / "immutable").use { (store, _) =>
            store.tip
          }
        )
        _ = assertEquals(tipAfter, tipBefore)
      yield ()
    }
  }

  test("recovers fresh target left with only pre-rename network-identity.tmp on retry") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-interrupted-identity"
      val symlinkTargetDb = root / "db-symlink-tmp"
      val outside = root.toNioPath.resolve("outside-file")
      for
        _ <- seedScalusDb(scalusDb)
        tmpFile = targetDb.toNioPath.resolve(s"${NetworkIdentityFile.FileName}.tmp")
        _ <- IO.blocking {
          JFiles.createDirectories(targetDb.toNioPath)
          JFiles.write(tmpFile, "partial-identity".getBytes(StandardCharsets.UTF_8))
        }
        retried <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        report = retried.fold(e => fail(e.message), identity)
        _ = assert(report.appended > 0)
        _ = assert(!JFiles.exists(tmpFile))
        _ = assert(JFiles.exists(targetDb.toNioPath.resolve(NetworkIdentityFile.FileName)))
        // A symlink named network-identity.tmp must never be deleted and is refused with TargetNotClean.
        _ <- IO.blocking {
          JFiles.createDirectories(symlinkTargetDb.toNioPath)
          JFiles.write(outside, "keep".getBytes(StandardCharsets.UTF_8))
          JFiles.createSymbolicLink(
            symlinkTargetDb.toNioPath.resolve(s"${NetworkIdentityFile.FileName}.tmp"),
            outside
          )
        }
        symRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            symlinkTargetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(symRes match {
          case Left(ScalusDbImportError.TargetNotClean(_, entries)) =>
            entries == Vector(s"${NetworkIdentityFile.FileName}.tmp")
          case _ => false
        })
        _ = assert(JFiles.exists(outside))
      yield ()
    }
  }

  test(
    "refuses target whose immutable directory or chunk is symlinked or hard-linked to another locked database"
  ) {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val dbB = root / "db-b"
      val dbA = root / "db-a"
      val dbC = root / "db-c"
      for
        _ <- seedScalusDb(scalusDb)
        // Seed dbB with a partial import and capture its immutable files before locking dbB.
        firstB <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            dbB,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(500L)
          )
        )
        tipBefore = firstB.fold(e => fail(e.message), _.tip)
        chunkPathB = dbB.toNioPath.resolve("immutable/00000.chunk")
        indexPathB = dbB.toNioPath.resolve("immutable/00000.index")
        chunkBytesBefore <- IO.blocking(JFiles.readAllBytes(chunkPathB))
        // Create dbA with a matching network identity and symlink A/immutable -> B/immutable.
        _ <- ok(NetworkIdentityFile.write[IO](dbA, previewSetup.identity))
        _ <- IO.blocking(
          JFiles.createSymbolicLink(
            dbA.toNioPath.resolve("immutable"),
            dbB.toNioPath.resolve("immutable")
          )
        )
        // Create dbC with a real immutable directory whose writable chunk/index are hard-linked to dbB.
        _ <- ok(NetworkIdentityFile.write[IO](dbC, previewSetup.identity))
        _ <- IO.blocking {
          val immC = dbC.toNioPath.resolve("immutable")
          JFiles.createDirectories(immC)
          JFiles.createLink(immC.resolve("00000.chunk"), chunkPathB)
          JFiles.createLink(immC.resolve("00000.index"), indexPathB)
        }
        // Hold dbB's DatabaseOwnership lease while attempting to import into dbA and dbC.
        (resA, resC) <- ok(
          DatabaseOwnership.resource[IO](dbB).use { _ =>
            for
              a <- runImport(
                ScalusDbImport.Config(
                  scalusDb,
                  dbA,
                  previewSetup.identity,
                  previewSetup.geometry.byron.epochSlots
                )
              )
              c <- runImport(
                ScalusDbImport.Config(
                  scalusDb,
                  dbC,
                  previewSetup.identity,
                  previewSetup.geometry.byron.epochSlots
                )
              )
            yield (a, c)
          }
        )
        _ = assert(resA match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.SymlinkedImmutable)) => true
          case _                                                                           => false
        })
        _ = assert(resC match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.HardLinkedImmutable)) =>
            true
          case _ => false
        })
        chunkBytesAfter <- IO.blocking(JFiles.readAllBytes(chunkPathB))
        _ = assert(java.util.Arrays.equals(chunkBytesBefore, chunkBytesAfter))
        tipAfter <- ok(
          FileImmutableStore.open[IO](dbB / "immutable").use { (store, _) =>
            store.tip
          }
        )
        _ = assertEquals(tipAfter, tipBefore)
      yield ()
    }
  }

  test(
    "findNestedMount detects bind mounts on immutable or its entries without blocking whole-DB mounts"
  ) {
    val mountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /tmp/db-b/immutable /tmp/db-a/immutable rw,relatime - ext4 /dev/sda1 rw
         |44 29 8:1 /tmp/db-b/immutable/00000.chunk /tmp/db-c/immutable/00000.chunk rw,relatime - ext4 /dev/sda1 rw
         |45 29 8:1 /tmp/other /tmp/my\040db/immutable rw,relatime - ext4 /dev/sda1 rw
         |46 29 8:1 /tmp/other /tmp/db-d-other/immutable rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    // Whole-DB mount at /db is allowed when immutable is /db/immutable
    assertEquals(ScalusDbImport.findNestedMount(JPath.of("/db/immutable"), mountInfo), None)
    // Same-device bind mount at /tmp/db-a/immutable is detected
    assertEquals(
      ScalusDbImport.findNestedMount(JPath.of("/tmp/db-a/immutable"), mountInfo),
      Some("/tmp/db-a/immutable")
    )
    // File bind mount inside /tmp/db-c/immutable is detected
    assertEquals(
      ScalusDbImport.findNestedMount(JPath.of("/tmp/db-c/immutable"), mountInfo),
      Some("/tmp/db-c/immutable/00000.chunk")
    )
    // Octal-escaped space in mountinfo path is decoded and detected
    assertEquals(
      ScalusDbImport.findNestedMount(JPath.of("/tmp/my db/immutable"), mountInfo),
      Some("/tmp/my db/immutable")
    )
    // Sibling prefix does not false-positive
    assertEquals(ScalusDbImport.findNestedMount(JPath.of("/tmp/db-d/immutable"), mountInfo), None)
  }

  test("findLeaseMountMismatch requires paired sibling lease for whole-DB container bind mounts") {
    val unpairedMountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val pairedMountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val pairedRenamedMountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/my-db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.my-db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val wrongLockSameHostDirMountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val wrongParentMountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /other/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val sharedParentMountInfo =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dbs /dbs rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin

    // Unpaired whole-DB mount at /db (lock lands on overlayfs /) must be refused
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        unpairedMountInfo
      ),
      Some("/.db.scarab-lock")
    )
    // Paired sibling lease mount (matching cluster.py:database_mounts) is accepted
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        pairedMountInfo
      ),
      None
    )
    // Paired sibling lease for a host directory renamed to /db (my-db -> .my-db.scarab-lock) is accepted
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        pairedRenamedMountInfo
      ),
      None
    )
    // Different lock file in the same host directory (.other.scarab-lock vs .db.scarab-lock) is refused
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        wrongLockSameHostDirMountInfo
      ),
      Some("/.db.scarab-lock")
    )
    // Lock mounted from a different host parent directory is refused
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        wrongParentMountInfo
      ),
      Some("/.db.scarab-lock")
    )
    // Parent directory mounted together (/dbs holding both db and .db.scarab-lock) is accepted
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/dbs/db"),
        JPath.of("/dbs/.db.scarab-lock"),
        sharedParentMountInfo
      ),
      None
    )

    // Stacked mounts on /.db.scarab-lock: mount 55 (wrong lock) overmounts mount 43 (good lock).
    // Must be refused regardless of mountinfo row order.
    val stackedBadTopFirst =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |55 43 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val stackedBadBottomFirst =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |55 43 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport
        .findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), stackedBadTopFirst),
      Some("/.db.scarab-lock")
    )
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        stackedBadBottomFirst
      ),
      Some("/.db.scarab-lock")
    )

    // Stacked mounts where the visible top mount (55) IS the matching lock: accepted in both row orders.
    val stackedGoodTopFirst =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |55 43 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val stackedGoodBottomFirst =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |55 43 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport
        .findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), stackedGoodTopFirst),
      None
    )
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/db"),
        JPath.of("/.db.scarab-lock"),
        stackedGoodBottomFirst
      ),
      None
    )

    // Ambiguous mount stack (two mounts at /.db.scarab-lock with no parent-child link): refused in both orders.
    val ambiguousStackA =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |55 29 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val ambiguousStackB =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |55 29 8:1 /host/dir/.other.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport
        .findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), ambiguousStackA),
      Some("/.db.scarab-lock")
    )
    assertEquals(
      ScalusDbImport
        .findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), ambiguousStackB),
      Some("/.db.scarab-lock")
    )

    // Self-parent namespace root (id == parentId == 1): descendants remain visible and unpaired lease is refused.
    val selfParentUnpaired =
      """|1 1 0:50 / / rw,relatime - overlay overlay rw
         |42 1 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val selfParentPaired =
      """|1 1 0:50 / / rw,relatime - overlay overlay rw
         |42 1 8:1 /host/dir/db /db rw,relatime - ext4 /dev/sda1 rw
         |43 1 8:1 /host/dir/.db.scarab-lock /.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport
        .findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), selfParentUnpaired),
      Some("/.db.scarab-lock")
    )
    assertEquals(
      ScalusDbImport
        .findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), selfParentPaired),
      None
    )

    // Deeper mount hidden by a later mount at an ancestor directory sharing the same parentId:
    // mount 50 at /work (parent 29) hides mount 43 at /work/.db.scarab-lock (also parent 29).
    val ancestorHidesChild =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dir/db /work/db rw,relatime - ext4 /dev/sda1 rw
         |43 29 8:1 /host/dir/.db.scarab-lock /work/.db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |50 29 0:51 /tmpfs /work rw,relatime - tmpfs tmpfs rw
         |51 50 8:1 /host/dir/db /work/db rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/work/db"),
        JPath.of("/work/.db.scarab-lock"),
        ancestorHidesChild
      ),
      Some("/work/.db.scarab-lock")
    )

    // Unresolved mount (empty mountinfo or missing root mount): must refuse rather than accept.
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(JPath.of("/db"), JPath.of("/.db.scarab-lock"), ""),
      Some("/.db.scarab-lock")
    )

    // Absent destination directory (/dbs/fresh-db) whose sibling lease is separately mounted to the wrong file:
    val absentDirWrongLease =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |42 29 8:1 /host/dbs /dbs rw,relatime - ext4 /dev/sda1 rw
         |43 42 8:1 /host/dbs/.other.scarab-lock /dbs/.fresh-db.scarab-lock rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport.findLeaseMountMismatch(
        JPath.of("/dbs/fresh-db"),
        JPath.of("/dbs/.fresh-db.scarab-lock"),
        absentDirWrongLease
      ),
      Some("/dbs/.fresh-db.scarab-lock")
    )

    // Hidden immutable mount under an ancestor overmount sharing parentId does not block a visible DB:
    val hiddenImmutableMount =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |43 29 8:1 /host/old/immutable /work/db/immutable rw,relatime - ext4 /dev/sda1 rw
         |50 29 8:1 /host/new/db /work/db rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    val visibleImmutableMount =
      """|29 1 0:50 / / rw,relatime - overlay overlay rw
         |50 29 8:1 /host/new/db /work/db rw,relatime - ext4 /dev/sda1 rw
         |51 50 8:1 /host/other/immutable /work/db/immutable rw,relatime - ext4 /dev/sda1 rw
         |""".stripMargin
    assertEquals(
      ScalusDbImport.findNestedMount(JPath.of("/work/db/immutable"), hiddenImmutableMount),
      None
    )
    assertEquals(
      ScalusDbImport.findNestedMount(JPath.of("/work/db/immutable"), visibleImmutableMount),
      Some("/work/db/immutable")
    )
  }

  test("refuses destination admission when mountinfo file is unavailable") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val freshTarget = root / "db-fresh-no-mountinfo"
      val missingMountInfo = root.toNioPath.resolve("nonexistent-mountinfo")
      for
        _ <- seedScalusDb(scalusDb)
        res <- Handle
          .allow[ScalusDbImportError](
            ScalusDbImport
              .runWithMountInfo[IO](
                ScalusDbImport.Config(
                  scalusDb,
                  freshTarget,
                  previewSetup.identity,
                  previewSetup.geometry.byron.epochSlots
                ),
                missingMountInfo,
                _ => IO.unit
              )
              .map(Right(_))
          )
          .rescue(e => IO.pure(Left(e)))
        _ = assert(res match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.UnsharedDatabaseLease)) =>
            true
          case _ => false
        })
        _ = assert(!JFiles.exists(freshTarget.toNioPath))
      yield ()
    }
  }

  test("refuses symlinked database lease and FIFO or oversized destination metadata") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val symlinkLeaseTarget = root / "db-symlink-lease"
      val fifoTarget = root / "db-fifo-identity"
      val oversizedIdentityTarget = root / "db-oversized-identity"
      val oversizedFormatTarget = root / "db-oversized-format"
      for
        _ <- seedScalusDb(scalusDb)
        // 1. Symlink at the sibling `.scarab-lock` entry must be refused atomically by O_NOFOLLOW.
        _ <- IO.blocking {
          val realLock = root.toNioPath.resolve("external.lock")
          JFiles.writeString(realLock, "")
          JFiles.createSymbolicLink(
            root.toNioPath.resolve(s".${symlinkLeaseTarget.fileName}.scarab-lock"),
            realLock
          )
        }
        symlinkRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            symlinkLeaseTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(symlinkRes match {
          case Left(ScalusDbImportError.Target(_: StorageError.Io)) => true
          case _                                                    => false
        })
        _ = assert(!JFiles.exists(symlinkLeaseTarget.toNioPath))

        // 2. FIFO at destination `network-identity` must fail immediately without blocking.
        _ <- IO.blocking {
          JFiles.createDirectories(fifoTarget.toNioPath)
          val mkfifo = new ProcessBuilder(
            "mkfifo",
            fifoTarget.toNioPath.resolve(NetworkIdentityFile.FileName).toString
          ).start()
          assertEquals(mkfifo.waitFor(), 0)
        }
        fifoRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            fifoTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(fifoRes match {
          case Left(
                ScalusDbImportError.CorruptMetadata(
                  _,
                  MetadataProblem.NotRegularFile(SourceMetadataKind.NetworkIdentity)
                )
              ) =>
            true
          case _ => false
        })

        // 3. Oversized destination `network-identity` (> 64 KiB) must be refused before readAllBytes.
        _ <- IO.blocking {
          JFiles.createDirectories(oversizedIdentityTarget.toNioPath)
          JFiles.write(
            oversizedIdentityTarget.toNioPath.resolve(NetworkIdentityFile.FileName),
            new Array[Byte](70 * 1024)
          )
        }
        bigIdRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            oversizedIdentityTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(bigIdRes match {
          case Left(
                ScalusDbImportError.CorruptMetadata(
                  _,
                  MetadataProblem.TooLarge(SourceMetadataKind.NetworkIdentity, _)
                )
              ) =>
            true
          case _ => false
        })

        // 4. Oversized destination `immutable/format` (> 1024 B) must be refused before store open.
        _ <- IO.blocking {
          JFiles.createDirectories(oversizedFormatTarget.toNioPath.resolve("immutable"))
          JFiles.write(
            oversizedFormatTarget.toNioPath.resolve("immutable/format"),
            new Array[Byte](2 * 1024)
          )
        }
        bigFmtRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            oversizedFormatTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(bigFmtRes match {
          case Left(
                ScalusDbImportError.CorruptMetadata(
                  _,
                  MetadataProblem.TooLarge(SourceMetadataKind.Format, _)
                )
              ) =>
            true
          case _ => false
        })

        // 5. FIFO at the sibling `.scarab-lock` lease path must fail within a bounded timeout without blocking.
        fifoLeaseTarget = root / "db-fifo-lease"
        _ <- IO.blocking {
          val mkfifo = new ProcessBuilder(
            "mkfifo",
            root.toNioPath.resolve(s".${fifoLeaseTarget.fileName}.scarab-lock").toString
          ).start()
          assertEquals(mkfifo.waitFor(), 0)
        }
        fifoLeaseRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            fifoLeaseTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        ).timeout(5.seconds)
        _ = assert(fifoLeaseRes match {
          case Left(ScalusDbImportError.Target(_: StorageError.Io)) => true
          case _                                                    => false
        })
        _ = assert(!JFiles.exists(fifoLeaseTarget.toNioPath))

        // 6. FIFO at destination `immutable/00000.chunk` must fail before storage preflight/recovery.
        fifoChunkTarget = root / "db-fifo-chunk"
        _ <- IO.blocking {
          JFiles.createDirectories(fifoChunkTarget.toNioPath.resolve("immutable"))
          val mkfifo = new ProcessBuilder(
            "mkfifo",
            fifoChunkTarget.toNioPath.resolve("immutable/00000.chunk").toString
          ).start()
          assertEquals(mkfifo.waitFor(), 0)
        }
        fifoChunkRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            fifoChunkTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        ).timeout(5.seconds)
        _ = assert(fifoChunkRes match {
          case Left(
                ScalusDbImportError.CorruptChunk(_, ChunkCorruption.EntryNotRegularFile)
              ) =>
            true
          case _ => false
        })

        // 7. Oversized destination `immutable/00000.index` must fail before storage preflight/recovery.
        oversizedDstIndex = root / "db-oversized-index"
        _ <- IO.blocking {
          val imm = oversizedDstIndex.toNioPath.resolve("immutable")
          JFiles.createDirectories(imm)
          val idx = imm.resolve("00000.index")
          val overLimit =
            FileImmutableStore.HeaderSize.toLong +
              (FileImmutableStore.DefaultChunkSlots * 2L + 1L) * FileImmutableStore.EntrySize.toLong
          Using.resource(
            FileChannel.open(idx, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
          ) { ch =>
            ch.write(ByteBuffer.wrap(FileImmutableStore.IndexMagic), 0L)
            ch.write(ByteBuffer.wrap(Array[Byte](0)), overLimit - 1L)
          }
        }
        bigDstIdxRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            oversizedDstIndex,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(bigDstIdxRes match {
          case Left(
                ScalusDbImportError.CorruptChunk(_, ChunkCorruption.IndexTooManyEntries(_, _))
              ) =>
            true
          case _ => false
        })

        // 8. Chunk recovery reads chunk payloads in bounded ranges rather than readAll on `.chunk`.
        wholeChunkReads <- cats.effect.Ref.of[IO, Vector[String]](Vector.empty)
        rangeChunkReads <- cats.effect.Ref.of[IO, Int](0)
        baseReads = ImmutableReads.files[IO]
        countingReads = new ImmutableReads[IO]:
          def all(path: Path): IO[Array[Byte]] =
            wholeChunkReads
              .update(xs =>
                if path.fileName.toString.endsWith(".chunk") then xs :+ path.toString else xs
              )
              .as(()) *> baseReads.all(path)
          def range(path: Path, from: Long, until: Long): IO[Array[Byte]] =
            rangeChunkReads
              .update(n => if path.fileName.toString.endsWith(".chunk") then n + 1 else n)
              .as(()) *> baseReads.range(path, from, until)
        reopenRes <- ok(
          FileImmutableStore
            .open[IO](
              scalusDb / "immutable",
              FileImmutableStore.DefaultChunkSlots,
              1024,
              countingReads,
              ImmutableStore.Validation.Newest[IO]()
            )
            .use { case (_, rep) => IO.pure(rep.blocks) }
        )
        wholeReadPaths <- wholeChunkReads.get
        rangeCount <- rangeChunkReads.get
        _ = assert(reopenRes > 0L)
        _ = assertEquals(wholeReadPaths, Vector.empty)
        _ = assert(rangeCount > 0)

        // 9. Holding the importer's lease on `sub/target-db` causes `DatabaseOwnership.resource`
        //    opened through `link/../target-db` (where `link -> sub/dir`) to fail with `DatabaseInUse`.
        subDir = root.toNioPath.resolve("sub/dir")
        _ <- IO.blocking {
          JFiles.createDirectories(subDir)
          JFiles.createSymbolicLink(root.toNioPath.resolve("link"), subDir)
        }
        canonicalTarget = Path.fromNioPath(root.toNioPath.resolve("sub/target-db"))
        aliasedTarget = Path.fromNioPath(root.toNioPath.resolve("link/../target-db"))
        aliasConflict <- ok(
          DatabaseOwnership.resource[IO](canonicalTarget).use { _ =>
            Handle
              .allow[StorageError](
                DatabaseOwnership
                  .resource[IO](aliasedTarget)
                  .use(_ => IO.pure(Right(()): Either[StorageError, Unit]))
              )
              .rescue(err => IO.pure(Left(err)))
          }
        )
        _ = assert(aliasConflict match {
          case Left(_: StorageError.DatabaseInUse) => true
          case _                                   => false
        })

        // 10. Resumed import refuses an older sealed destination chunk whose entry length exceeds
        //     `Block.MaxInputBytes` before requesting payload bytes from `reads.range`.
        sealedOversized = root / "db-sealed-oversized"
        _ <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            sealedOversized,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        ).map(res => assert(res.isRight))
        _ <- IO.blocking {
          val imm = sealedOversized.toNioPath.resolve("immutable")
          // Write a valid newer chunk 00001 so chunk 00000 is sealed (skipped by recoverNewest)
          // and then corrupt entry 0's length in sealed 00000.index to > Block.MaxInputBytes.
          val idx0 = imm.resolve("00000.index")
          val bytes = JFiles.readAllBytes(idx0)
          val buf = ByteBuffer.wrap(bytes)
          buf.position(FileImmutableStore.HeaderSize + 8)
          buf.putInt(Block.MaxInputBytes + 1)
          JFiles.write(idx0, bytes)
          // Seed a minimal valid newer chunk 00001 with one entry at slot 21600 so recovery only inspects 00001.
          val dummy = Array[Byte](1, 2, 3, 4)
          val crc = new CRC32
          crc.update(dummy)
          JFiles.write(imm.resolve("00001.chunk"), dummy)
          val entry = FileImmutableStore.Entry(
            offset = 0L,
            length = dummy.length,
            crc = crc.getValue.toInt,
            ref = BlockRef(
              BigInt(FileImmutableStore.DefaultChunkSlots),
              Bytes.fromArray(new Array[Byte](32)),
              BigInt(999),
              false
            )
          )
          JFiles.write(
            imm.resolve("00001.index"),
            FileImmutableStore.IndexMagic ++ FileImmutableStore.encode(entry)
          )
        }
        sealedRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            sealedOversized,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(sealedRes match {
          case Left(
                ScalusDbImportError.Target(
                  StorageError.Corrupt(_, ImmutableReadError.BlockChecksum(_))
                )
              ) =>
            true
          case _ => false
        })

        // 11. Newest-chunk recovery rejects an entry > Block.MaxInputBytes without allocating or
        //     requesting a range larger than Block.MaxInputBytes.
        newestOversizedDir = root / "newest-oversized"
        _ <- IO.blocking {
          val imm = newestOversizedDir.toNioPath
          JFiles.createDirectories(imm)
          val oversizedLen = Block.MaxInputBytes + 1
          val chunkPath = imm.resolve("00000.chunk")
          val ch = java.nio.channels.FileChannel.open(
            chunkPath,
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.WRITE,
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
          )
          try
            ch.position(oversizedLen.toLong - 1L)
            ch.write(ByteBuffer.wrap(Array[Byte](0)))
          finally ch.close()
          val zeroBuf = new Array[Byte](65536)
          val crc = new CRC32
          var rem = oversizedLen
          while rem > 0 do
            val n = math.min(rem, zeroBuf.length)
            crc.update(zeroBuf, 0, n)
            rem -= n
          val entry = FileImmutableStore.Entry(
            offset = 0L,
            length = oversizedLen,
            crc = crc.getValue.toInt,
            ref = BlockRef(BigInt(0), Bytes.fromArray(new Array[Byte](32)), BigInt(0), false)
          )
          JFiles.write(
            imm.resolve("00000.index"),
            FileImmutableStore.IndexMagic ++ FileImmutableStore.encode(entry)
          )
        }
        maxRangeReq <- cats.effect.Ref.of[IO, Long](0L)
        boundedReads = new ImmutableReads[IO]:
          def all(path: Path): IO[Array[Byte]] = baseReads.all(path)
          def range(path: Path, from: Long, until: Long): IO[Array[Byte]] =
            maxRangeReq.update(prev => math.max(prev, until - from)) *>
              baseReads.range(path, from, until)
        newestRep <- ok(
          FileImmutableStore
            .open[IO](
              newestOversizedDir,
              FileImmutableStore.DefaultChunkSlots,
              1024,
              boundedReads,
              ImmutableStore.Validation.Newest[IO]()
            )
            .use { case (_, rep) => IO.pure(rep) }
        )
        maxRequested <- maxRangeReq.get
        _ = assertEquals(newestRep.blocks, 0L)
        _ = assert(
          maxRequested <= Block.MaxInputBytes.toLong,
          s"recovery requested oversized range $maxRequested > ${Block.MaxInputBytes}"
        )

        // 12. Source chunk with an unreferenced gap before entry 0 (offset != expectedOffset) is refused.
        gappedSrc = root / "gapped-src"
        gappedDst = root / "gapped-dst"
        _ <- IO.blocking {
          val srcImm = scalusDb.toNioPath.resolve("immutable")
          val dstImm = gappedSrc.toNioPath.resolve("immutable")
          JFiles.createDirectories(dstImm)
          JFiles.copy(
            scalusDb.toNioPath.resolve(NetworkIdentityFile.FileName),
            gappedSrc.toNioPath.resolve(NetworkIdentityFile.FileName)
          )
          val origChunk = JFiles.readAllBytes(srcImm.resolve("00000.chunk"))
          val origIdx = JFiles.readAllBytes(srcImm.resolve("00000.index"))
          // Prepend 1 garbage byte to the chunk and shift entry 0's offset from 0 to 1.
          val shiftedChunk = Array[Byte](0x7f.toByte) ++ origChunk
          JFiles.write(dstImm.resolve("00000.chunk"), shiftedChunk)
          val idxBuf = ByteBuffer.wrap(origIdx.clone())
          idxBuf.position(FileImmutableStore.HeaderSize)
          idxBuf.putLong(1L)
          JFiles.write(dstImm.resolve("00000.index"), idxBuf.array())
        }
        gappedRes <- runImport(
          ScalusDbImport.Config(
            gappedSrc,
            gappedDst,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(gappedRes match {
          case Left(
                ScalusDbImportError.CorruptChunk(_, ChunkCorruption.EntryOutOfBounds(0L, 1L, _, _))
              ) =>
            true
          case _ => false
        })

        // 11. Out-of-range chunk numbers (`2147483648.index` / `.chunk`) must be refused before
        //     target admission rather than silently omitted from the import.
        overflowSrc = root / "db-overflow-chunk-src"
        overflowTarget = root / "db-overflow-chunk-dst"
        _ <- seedScalusDb(overflowSrc)
        _ <- IO.blocking {
          val imm = overflowSrc.toNioPath.resolve("immutable")
          JFiles.write(imm.resolve("2147483648.index"), FileImmutableStore.IndexMagic)
          JFiles.write(imm.resolve("2147483648.chunk"), Array[Byte](1, 2, 3))
        }
        overflowRes <- runImport(
          ScalusDbImport.Config(
            overflowSrc,
            overflowTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(overflowRes match {
          case Left(
                ScalusDbImportError.Source(
                  StorageError.Corrupt(_, FileNameProblem.NotCanonical(_, _))
                )
              ) =>
            true
          case _ => false
        })
        _ = assert(!JFiles.exists(overflowTarget.toNioPath))

        // 12. Parseable noncanonical target chunk names (`0.chunk` beside `00000.chunk`) must be
        //     refused before opening the mutable store on resumed import.
        nonCanonTarget = root / "db-noncanon-dst"
        _ <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            nonCanonTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        ).map(res => assert(res.isRight))
        _ <- IO.blocking {
          JFiles.write(nonCanonTarget.toNioPath.resolve("immutable/0.chunk"), Array[Byte](1, 2, 3))
        }
        nonCanonDstRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            nonCanonTarget,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(nonCanonDstRes match {
          case Left(
                ScalusDbImportError.Target(
                  StorageError.Corrupt(_, FileNameProblem.NotCanonical("0.chunk", "00000.chunk"))
                )
              ) =>
            true
          case _ => false
        })

        // 13. An exclusive POSIX lock on an enclosing ancestor's sibling lease (.<run>.scarab-lock)
        //     must cause `DatabaseOwnership.resource` on a fresh child DB to fail with DatabaseInUse
        //     without creating the enclosing run directory.
        treeRunDir = root / "tearing-down-run"
        treeChildDb = treeRunDir / "fresh-db"
        treeLeaseLock = root.toNioPath.resolve(".tearing-down-run.scarab-lock")
        treeRes <- cats.effect.Resource
          .make(IO.blocking {
            val ch = java.nio.channels.FileChannel.open(
              treeLeaseLock,
              java.nio.file.StandardOpenOption.CREATE,
              java.nio.file.StandardOpenOption.READ,
              java.nio.file.StandardOpenOption.WRITE
            )
            val lk = ch.tryLock()
            assert(lk != null)
            (ch, lk)
          }) { case (ch, lk) =>
            IO.blocking(lk.release()).guarantee(IO.blocking(ch.close()))
          }
          .use { _ =>
            StorageTestKit.attempt(DatabaseOwnership.resource[IO](treeChildDb).use(_ => IO.unit))
          }
        _ = assert(treeRes match {
          case Left(StorageError.DatabaseInUse(_)) => true
          case _                                   => false
        })
        _ = assert(!JFiles.exists(treeRunDir.toNioPath))

        // 14. Refusing a child DB probe when the SAME JVM already owns the ancestor DB must NOT
        //     release the original exclusive POSIX lock (verified from a separate OS process!).
        ownedParent = root / "owned-parent-db"
        ownedChild = ownedParent / "child-db"
        ownedParentLock = root.toNioPath.resolve(".owned-parent-db.scarab-lock")
        probeScript =
          "import fcntl, os, sys\n" +
            "fd = os.open(sys.argv[1], os.O_RDWR)\n" +
            "try:\n" +
            "    fcntl.lockf(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)\n" +
            "except BlockingIOError:\n" +
            "    sys.exit(42)\n" +
            "sys.exit(0)\n"
        parentRes <- StorageTestKit.attempt(
          DatabaseOwnership
            .resource[IO](ownedParent)
            .use { _ =>
              for
                childRes <- StorageTestKit.attempt(
                  DatabaseOwnership.resource[IO](ownedChild).use(_ => IO.unit)
                )
                _ = assert(childRes match {
                  case Left(StorageError.DatabaseInUse(_)) => true
                  case _                                   => false
                })
                // Second OS process tries non-blocking POSIX exclusive lock (`fcntl.lockf`,
                // F_SETLK) on the parent lease: must exit specifically with 42 (BlockingIOError).
                extExit <- IO.blocking {
                  new ProcessBuilder("python3", "-c", probeScript, ownedParentLock.toString)
                    .start()
                    .waitFor()
                }
                _ = assertEquals(
                  extExit,
                  42,
                  "expected distinct BlockingIOError status (42) while parent lock is held"
                )
              yield ()
            }
        )
        _ = assert(parentRes.isRight)
        // After the parent resource releases, the exact same probe must succeed with exit code 0.
        afterExit <- IO.blocking {
          new ProcessBuilder("python3", "-c", probeScript, ownedParentLock.toString)
            .start()
            .waitFor()
        }
        _ = assertEquals(afterExit, 0, "probe should acquire lock (exit 0) after release")

        // 15. `import-scalus-db` refuses trailing `/.` on a dangling destination symlink without
        //     creating its referent.
        danglingDotReferent = root.toNioPath.resolve("missing-dot-referent")
        danglingDotLink = root.toNioPath.resolve("dangling-dot-db")
        _ <- IO.blocking(JFiles.createSymbolicLink(danglingDotLink, danglingDotReferent))
        danglingDotRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            Path.fromNioPath(danglingDotLink.resolve(".")),
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(danglingDotRes match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.NotDirectory)) => true
          case _                                                                     => false
        })
        _ = assert(!JFiles.exists(danglingDotReferent))
      yield ()
    }
  }

  test("refuses discontinuous source when first block past --stop-slot skips a predecessor") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        // Find the first entry with slot > 500 and drop its immediate predecessor from 00000
        // (compacting .chunk so offsets remain contiguous) so the block right past --stop-slot has
        // valid CRC/hash/slot/body/offset but breaks chain linkage.
        _ <- IO.blocking {
          val imm = scalusDb.toNioPath.resolve("immutable")
          val indexPath = imm.resolve("00000.index")
          val chunkPath = imm.resolve("00000.chunk")
          val entries = FileImmutableStore.entries(JFiles.readAllBytes(indexPath))
          val origData = JFiles.readAllBytes(chunkPath)
          val firstPast = entries.indexWhere(_.ref.slot > BigInt(500L))
          assert(firstPast >= 2, s"expected at least 2 entries before slot 500, found $firstPast")
          val kept = entries.patch(firstPast - 1, Nil, 1)
          val outData = new java.io.ByteArrayOutputStream()
          val outIdx = new java.io.ByteArrayOutputStream()
          outIdx.write(FileImmutableStore.IndexMagic)
          kept.foreach { e =>
            val off = outData.size().toLong
            outData.write(origData, e.offset.toInt, e.length)
            outIdx.write(FileImmutableStore.encode(e.copy(offset = off)))
          }
          JFiles.write(chunkPath, outData.toByteArray)
          JFiles.write(indexPath, outIdx.toByteArray)
        }
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots,
            stopSlot = Some(500L)
          )
        )
        _ = assert(res match {
          case Left(_: ScalusDbImportError.BrokenLink) => true
          case _                                       => false
        })
      yield ()
    }
  }

  test("refuses invalid path traversals (regular-file/.., missing/.., and symlink loops)") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val existingDb = root / "real-db"
      val regFile = root.toNioPath.resolve("regular-file")
      val loopLink = root.toNioPath.resolve("loop-link")
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking {
          JFiles.createDirectories(existingDb.toNioPath)
          JFiles.write(regFile, "not a directory".getBytes(StandardCharsets.UTF_8))
          JFiles.createSymbolicLink(loopLink, loopLink)
        }
        regRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            Path.fromNioPath(regFile.resolve("../real-db")),
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(regRes match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.NotDirectory)) => true
          case _                                                                     => false
        })
        missingRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            Path.fromNioPath(root.toNioPath.resolve("no-such-dir/../real-db")),
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(missingRes match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.MissingParentTraversal)) =>
            true
          case _ => false
        })
        loopRes <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            Path.fromNioPath(loopLink),
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(loopRes match {
          case Left(ScalusDbImportError.InvalidPath(_, _: PathProblem.TooManySymlinks)) => true
          case _                                                                        => false
        })
        _ = assert(!JFiles.exists(existingDb.toNioPath.resolve("network-identity")))
      yield ()
    }
  }

  test("refuses noncanonical chunk names such as 0.index before target admission") {
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        _ <- IO.blocking {
          JFiles.write(
            scalusDb.toNioPath.resolve("immutable/0.index"),
            "BADMAGIC".getBytes(StandardCharsets.US_ASCII)
          )
        }
        res <- runImport(
          ScalusDbImport.Config(
            scalusDb,
            targetDb,
            previewSetup.identity,
            previewSetup.geometry.byron.epochSlots
          )
        )
        _ = assert(res match {
          case Left(
                ScalusDbImportError.Source(
                  StorageError.Corrupt(_, FileNameProblem.NotCanonical("0.index", "00000.index"))
                )
              ) =>
            true
          case _ => false
        })
        _ = assert(!JFiles.exists(targetDb.toNioPath.resolve("network-identity")))
      yield ()
    }
  }

  test("ScalusDbImportCommand CLI parses flags and runs end-to-end") {
    assert(ScalusDbImportCommand.parse(Nil) match {
      case Left(
            ConfigError(ConfigProblem.WithUsage(ConfigProblem.MissingFlag("--scalus-db"), _))
          ) =>
        true
      case _ => false
    })
    tempDir.use { root =>
      val scalusDb = root / "db-scalus"
      val targetDb = root / "db-scarab"
      for
        _ <- seedScalusDb(scalusDb)
        code <- ScalusDbImportCommand.run(
          List(
            "--scalus-db",
            scalusDb.toString,
            "--genesis-dir",
            previewGenesis.toString,
            "--db",
            targetDb.toString
          )
        )
        _ = assertEquals(code, ExitCode.Success)
        marked <- ok(PlutusVmDatabase.isScalusMarked[IO](targetDb.toNioPath))
        _ = assert(!marked)
      yield ()
    }
  }
