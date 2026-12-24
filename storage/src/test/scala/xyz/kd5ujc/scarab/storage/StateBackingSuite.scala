// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.syntax.all.*
import java.nio.file.{Files as JFiles, Path as JPath}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{
  CheckpointProblem,
  StorageError,
  TxIn,
  TxOut,
  UtxoKeyLayout,
  testByteStrings
}

import StorageTestKit.*

/** The binding of a snapshot to its UTxO checkpoint: what [[UtxoBacking.checkpoint]] records, what
  * [[UtxoBacking.admit]] accepts, and what [[UtxoBacking.retain]] deletes.
  */
class StateBackingSuite extends CatsEffectSuite:
  private val (anchor, _) = block(7)
  private val (other, _) = block(8)

  private def be(n: Long, size: Int): Array[Byte] =
    Array.tabulate(size)(i => ((n >>> (8 * (size - 1 - i))) & 0xff).toByte)

  private def sampleEntries(count: Int): Map[TxIn, TxOut] =
    (0 until count).map { i =>
      val in = TxIn(Bytes.wrap(be(i.toLong + 1, 32)), BigInt(i % 4))
      val addr = 0x61.toByte +: be(i.toLong, 28)
      val cbor =
        Array[Byte](0x82.toByte, 0x58.toByte, addr.length.toByte) ++ addr ++
          Array[Byte](0x1a.toByte) ++ be(1000L + i, 4)
      val out = TxOut.fromBytes(Bytes.wrap(cbor)).fold(e => fail(e.toString), identity)
      in -> out
    }.toMap

  private def flipOneByte(file: JPath): Unit =
    val bytes = JFiles.readAllBytes(file)
    assert(bytes.nonEmpty, s"empty file $file")
    val offset = bytes.length / 2
    bytes(offset) = (bytes(offset) ^ 1).toByte
    // Break any hard link to the live store before writing the damaged bytes.
    JFiles.delete(file)
    JFiles.write(file, bytes)
    ()

  private def sstFiles(dir: JPath): Vector[JPath] =
    val listing = JFiles.list(dir)
    try
      listing.iterator.asScala
        .filter(_.getFileName.toString.endsWith(".sst"))
        .toVector
        .sortBy(_.getFileName.toString)
    finally listing.close()

  private def refused(problem: CheckpointProblem): PartialFunction[StorageError, Boolean] =
    case StorageError.UtxoCheckpoint(_, found) => found == problem

  test("a checkpoint is admitted with the binding it was taken with, also after it was restored") {
    tempDir.use { dir =>
      ok {
        RocksUtxoStore.resource[IO](dir / "live").use { store =>
          val backing = new UtxoBacking[IO, MirrorState](store, dir / "checkpoints")
          for
            _ <- store.write(Vector.empty, 1L)
            binding <- backing.checkpoint(anchor)
            first <- backing.admit(Some(anchor), binding)
            // restoring opens the checkpoint read-only, which may add RocksDB's diagnostics to it
            _ <- backing.restore(Some(anchor))
            again <- backing.admit(Some(anchor), binding)
          yield
            binding match
              case CheckpointBinding.Bound(layout, digest) =>
                assertEquals(layout, UtxoKeyLayout.current)
                assertEquals(digest.size, 32)
              case other => fail(s"expected a bound checkpoint, got $other")
            assertEquals(first, Right(()))
            assertEquals(again, Right(()))
        }
      }
    }
  }

  test(
    "another directory under the same stem, an absent one and an unbacked snapshot are refused"
  ) {
    tempDir.use { dir =>
      ok {
        RocksUtxoStore.resource[IO](dir / "live").use { store =>
          val backing = new UtxoBacking[IO, MirrorState](store, dir / "checkpoints")
          for
            _ <- store.write(Vector.empty, 1L)
            binding <- backing.checkpoint(anchor)
            _ <- store.write(Vector.empty, 2L)
            _ <- backing.checkpoint(anchor)
            replaced <- backing.admit(Some(anchor), binding)
            absent <- backing.admit(Some(other), binding)
            unbacked <- backing.admit(Some(anchor), CheckpointBinding.Unbacked)
            legacy <- backing.admit(Some(anchor), CheckpointBinding.Legacy)
            legacyAbsent <- backing.admit(Some(other), CheckpointBinding.Legacy)
          yield
            assert(
              replaced.left.exists {
                case StorageError.UtxoCheckpoint(_, CheckpointProblem.DigestMismatch(_, _)) => true
                case _                                                                      => false
              },
              replaced.toString
            )
            assert(absent.left.exists(refused(CheckpointProblem.Absent)), absent.toString)
            assert(unbacked.left.exists(refused(CheckpointProblem.Unbound)), unbacked.toString)
            assertEquals(legacy, Right(()))
            assert(legacyAbsent.left.exists(refused(CheckpointProblem.Absent)))
        }
      }
    }
  }

  test("retain deletes only unlisted checkpoint directories") {
    tempDir.use { dir =>
      ok {
        RocksUtxoStore.resource[IO](dir / "live").use { store =>
          val root = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, root)
          val tmpDir = root / s"${StateBacking.stem(anchor)}.tmp"
          for
            _ <- backing.checkpoint(anchor)
            _ <- backing.checkpoint(other)
            _ <- IO.blocking {
              JFiles.createDirectories((root / "operator-copy").toNioPath)
              JFiles.createDirectories(tmpDir.toNioPath)
            }
            _ <- backing.retain(Set(StateBacking.stem(anchor)))
          yield
            assert(JFiles.isDirectory((root / StateBacking.stem(anchor)).toNioPath))
            assert(!JFiles.exists((root / StateBacking.stem(other)).toNioPath))
            assert(JFiles.isDirectory((root / "operator-copy").toNioPath))
            assert(JFiles.isDirectory(tmpDir.toNioPath))
        }
      }
    }
  }

  test("isTmpStem matches only RocksDB temporary checkpoint directory names") {
    val valid = StateBacking.stem(anchor)
    assert(StateBacking.isTmpStem(s"$valid.tmp"))
    assert(!StateBacking.isTmpStem(valid))
    assert(!StateBacking.isTmpStem(s"$valid.tmp.tmp"))
    assert(!StateBacking.isTmpStem("operator-copy.tmp"))
    assert(!StateBacking.isTmpStem(".tmp"))
    assert(!StateBacking.isTmpStem("snapshot-7-1.tmp"))
  }

  test(
    "trim removes leftover <stem>.tmp directories while preserving retained checkpoints, unrelated entries and symlink targets"
  ) {
    tempDir.use { dir =>
      ok {
        RocksUtxoStore.resource[IO](dir / "live").use { store =>
          val root = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, root)
          val retainedStem = StateBacking.stem(anchor)
          val orphanStem = StateBacking.stem(other)
          val retainedTmp = root / s"$retainedStem.tmp"
          val orphanTmp = root / s"$orphanStem.tmp"
          val unrelatedDir = root / "operator-copy"
          val unrelatedTmp = root / "operator-copy.tmp"
          val symlinkTmp = root / "snapshot-00000000000000000009-9.tmp"
          val regularFileTmp = root / "snapshot-00000000000000000010-10.tmp"
          val outsideTop = dir / "outside-top"
          val outsideNested = dir / "outside-nested"
          for
            _ <- backing.checkpoint(anchor)
            _ <- backing.checkpoint(other)
            _ <- IO.blocking {
              JFiles.createDirectories(outsideTop.toNioPath)
              JFiles.writeString((outsideTop / "keep.txt").toNioPath, "top-safe")
              JFiles.createDirectories(outsideNested.toNioPath)
              JFiles.writeString((outsideNested / "keep.txt").toNioPath, "nested-safe")
              JFiles.createDirectories(retainedTmp.toNioPath)
              JFiles.writeString((retainedTmp / "000001.sst").toNioPath, "stale")
              JFiles.createSymbolicLink(
                (retainedTmp / "escape").toNioPath,
                outsideNested.toNioPath
              )
              JFiles.createDirectories(orphanTmp.toNioPath)
              JFiles.createDirectories(unrelatedDir.toNioPath)
              JFiles.createDirectories(unrelatedTmp.toNioPath)
              JFiles.createSymbolicLink(symlinkTmp.toNioPath, outsideTop.toNioPath)
              JFiles.writeString(regularFileTmp.toNioPath, "not-a-dir")
            }
            failures <- backing.trim(Set(retainedStem))
          yield
            assertEquals(failures, Vector.empty)
            assert(JFiles.isDirectory((root / retainedStem).toNioPath))
            assert(!JFiles.exists((root / orphanStem).toNioPath))
            assert(!JFiles.exists(retainedTmp.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assert(!JFiles.exists(orphanTmp.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assert(JFiles.isDirectory(unrelatedDir.toNioPath))
            assert(JFiles.isDirectory(unrelatedTmp.toNioPath))
            assert(JFiles.isSymbolicLink(symlinkTmp.toNioPath))
            assertEquals(JFiles.readString((outsideTop / "keep.txt").toNioPath), "top-safe")
            assertEquals(JFiles.readString((outsideNested / "keep.txt").toNioPath), "nested-safe")
            assert(JFiles.isRegularFile(regularFileTmp.toNioPath))
        }
      }
    }
  }

  test(
    "StaleStageCleanup rejects overlapping database names and refuses deletion when a directory is replaced by a symlink or new directory"
  ) {
    assert(
      StaleStageCleanup.matches(StaleStageCleanup.StageMatch.LedgerImport("db"), ".db.import-12345")
    )
    assert(
      !StaleStageCleanup.matches(
        StaleStageCleanup.StageMatch.LedgerImport("db"),
        ".db.import-archive.import-12345"
      )
    )
    assert(
      !StaleStageCleanup.matches(
        StaleStageCleanup.StageMatch.LedgerImport("db"),
        ".db.import-backup"
      )
    )
    assert(
      StaleStageCleanup.matches(StaleStageCleanup.StageMatch.Mithril("db"), ".db.mithril-12345")
    )
    assert(
      StaleStageCleanup.matches(
        StaleStageCleanup.StageMatch.Mithril("db"),
        "..db.mithril-12345.import-67890"
      )
    )
    assert(
      !StaleStageCleanup.matches(StaleStageCleanup.StageMatch.Mithril("db"), ".db.mithril-backup")
    )
    assert(
      !StaleStageCleanup.matches(
        StaleStageCleanup.StageMatch.Mithril("db"),
        ".db.mithril-backup.mithril-12345"
      )
    )

    tempDir.use { dir =>
      val parent = dir.toNioPath
      val outside = parent.resolve("outside")
      val outsideFile = outside.resolve("keep.txt")
      val swappedSym = parent.resolve("stage-swapped-symlink")
      val swappedDir = parent.resolve("stage-swapped-dir")
      for
        keys <- IO.blocking {
          JFiles.createDirectories(outside)
          JFiles.writeString(outsideFile, "untouched")
          JFiles.createDirectories(swappedSym)
          JFiles.createDirectories(swappedDir)
          val listed = StaleStageCleanup.listChildDirectories(parent).fold(throw _, identity).toMap
          // Replace the first directory with a symlink pointing outside.
          JFiles.delete(swappedSym)
          JFiles.createSymbolicLink(swappedSym, outside)
          // Replace the second directory with a newly created directory (keeping the old inode
          // alive so tmpfs/ext4 cannot immediately recycle the freed inode number).
          JFiles.move(swappedDir, parent.resolve("moved-away"))
          JFiles.createDirectories(swappedDir)
          JFiles.writeString(swappedDir.resolve("fresh.txt"), "new-owner")
          (listed("stage-swapped-symlink"), listed("stage-swapped-dir"))
        }
        (symOldKey, dirOldKey) = keys
        resSym <- IO.blocking(
          StaleStageCleanup.deleteChildDirectory(parent, swappedSym.getFileName, Some(symOldKey))
        )
        resDir <- IO.blocking(
          StaleStageCleanup.deleteChildDirectory(parent, swappedDir.getFileName, Some(dirOldKey))
        )
      yield
        assertEquals(resSym, Right(false))
        assertEquals(resDir, Right(false))
        assert(JFiles.isSymbolicLink(swappedSym), "replaced symlink must not be unlinked")
        assertEquals(JFiles.readString(outsideFile), "untouched")
        assertEquals(JFiles.readString(swappedDir.resolve("fresh.txt")), "new-owner")
    }
  }

  test(
    "leasedStage finalizer preserves a replacement directory on both normal and failing exit, and interrupted draining keeps .scarab-stage-lock recoverable"
  ) {
    tempDir.use { dir =>
      val parent = dir.toNioPath
      DatabaseOwnership.Locks.resource[IO].use { locks =>
        given DatabaseOwnership.Locks[IO] = locks
        for
          // 1. Replacement during normal release and during failing exit: neither deletes replacement.
          _ <- Vector(false, true).traverse_ { shouldFail =>
            for
              captured <- IO.ref(Option.empty[java.nio.file.Path])
              outcome <- ok {
                StaleStageCleanup
                  .leasedStage[IO](parent, ".db.import-")
                  .use { stage =>
                    val stagePath = stage.toNioPath
                    val moved = parent.resolve(s"moved-$shouldFail")
                    captured.set(Some(stagePath)) *>
                      IO.blocking {
                        JFiles.move(stagePath, moved)
                        JFiles.createDirectories(stagePath)
                        JFiles.writeString(stagePath.resolve("replacement.txt"), "keep-me")
                      } *>
                      (if shouldFail then IO.raiseError(new RuntimeException("boom")) else IO.unit)
                  }
              }.attempt
              stagePath <- captured.get.map(_.getOrElse(fail("stage path not captured")))
              kept <- IO.blocking(JFiles.readString(stagePath.resolve("replacement.txt")))
            yield
              assertEquals(outcome.isLeft, shouldFail)
              assertEquals(kept, "keep-me")
          }
          // 2. Interrupted drain leaves .scarab-stage-lock intact so the next sweep recovers it.
          blockedStage = parent.resolve(".db.import-99999")
          lockedSub = blockedStage.resolve("000-locked")
          lockedPerms = java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x")
          openPerms = java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")
          _ <- IO.blocking {
            JFiles.createDirectories(lockedSub)
            JFiles.writeString(lockedSub.resolve("payload.sst"), "bulk")
            JFiles.writeString(blockedStage.resolve(StaleStageCleanup.StageLockFile), "")
            JFiles.setPosixFilePermissions(lockedSub, lockedPerms)
          }
          failedDrain <- IO.blocking(
            StaleStageCleanup.deleteChildDirectory(
              parent,
              blockedStage.getFileName,
              deferRootFile = Some(StaleStageCleanup.StageLockFile)
            )
          )
          markerSurvived <- IO.blocking(
            JFiles.isRegularFile(
              blockedStage.resolve(StaleStageCleanup.StageLockFile),
              java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
          )
          _ <- IO.blocking(JFiles.setPosixFilePermissions(lockedSub, openPerms))
          _ <- ok(
            StaleStageCleanup.sweepLeased[IO](
              parent,
              StaleStageCleanup.StageMatch.LedgerImport("db")
            )
          )
          goneAfterRecovery <- IO.blocking(
            !JFiles.exists(blockedStage, java.nio.file.LinkOption.NOFOLLOW_LINKS)
          )
        yield
          assert(
            failedDrain.isLeft,
            s"expected drain failure on unwritable child, got $failedDrain"
          )
          assert(markerSurvived, ".scarab-stage-lock must remain after interrupted drain")
          assert(goneAfterRecovery, "subsequent sweep must collect recovered stage")
      }
    }
  }

  test(
    "protectedPaths retains symlink and parent-traversal directories inside marked stages and sweep admission never truncates markers"
  ) {
    tempDir.use { dir =>
      val parent = dir.toNioPath
      DatabaseOwnership.Locks.resource[IO].use { locks =>
        given DatabaseOwnership.Locks[IO] = locks
        val outside = parent.resolve("outside-data")
        val targetFile = outside.resolve("state.scls")
        val symlinkStage = parent.resolve("scarab-scls-import-77777")
        val linkInside = symlinkStage.resolve("link-out")
        val dotdotStage = parent.resolve("scarab-scls-import-88888")
        val contendedStage = parent.resolve("scarab-scls-import-99999")
        val contendedMarker = contendedStage.resolve(StaleStageCleanup.StageLockFile)
        val staleStage = parent.resolve("scarab-scls-import-10001")
        for
          _ <- IO.blocking {
            JFiles.createDirectories(outside)
            JFiles.writeString(targetFile, "payload")
            JFiles.createDirectories(symlinkStage)
            JFiles.writeString(symlinkStage.resolve(StaleStageCleanup.StageLockFile), "")
            JFiles.createSymbolicLink(linkInside, outside)
            JFiles.createDirectories(dotdotStage)
            JFiles.writeString(dotdotStage.resolve(StaleStageCleanup.StageLockFile), "")
            JFiles.createDirectories(contendedStage)
            JFiles.writeString(contendedMarker, "preserve-bytes")
            JFiles.createDirectories(staleStage)
            JFiles.writeString(staleStage.resolve(StaleStageCleanup.StageLockFile), "")
          }
          selectedLink = linkInside.resolve("state.scls")
          selectedDotDot = dotdotStage.resolve("..").resolve("outside-data").resolve("state.scls")
          protectedSet <- IO.blocking(
            (StaleStageCleanup.protectedPaths(selectedLink) ++
              StaleStageCleanup.protectedPaths(selectedDotDot)).distinct
          )
          _ <- ok(
            StaleStageCleanup.holdStageLease[IO](contendedStage).use { _ =>
              StaleStageCleanup.sweepLeased[IO](
                parent,
                StaleStageCleanup.StageMatch.SclsImport,
                exclude = protectedSet
              )
            }
          )
          readBackLink <- IO.blocking(JFiles.readString(selectedLink))
          readBackDotDot <- IO.blocking(JFiles.readString(selectedDotDot))
          markerBytes <- IO.blocking(JFiles.readString(contendedMarker))
          staleGone <- IO.blocking(
            !JFiles.exists(staleStage, java.nio.file.LinkOption.NOFOLLOW_LINKS)
          )
        yield
          assertEquals(readBackLink, "payload")
          assertEquals(readBackDotDot, "payload")
          assertEquals(markerBytes, "preserve-bytes")
          assert(staleGone)
      }
    }
  }

  test("the digest ignores RocksDB diagnostics and covers every data file") {
    tempDir.use { dir =>
      IO.blocking {
        val d = dir.toNioPath
        JFiles.write(d.resolve("CURRENT"), "MANIFEST-000001\n".getBytes)
        JFiles.write(d.resolve("000007.sst"), Array.fill[Byte](16)(1))
        val digest = CheckpointDigest.of(d)
        JFiles.write(d.resolve("LOG"), "opened".getBytes)
        JFiles.write(d.resolve("LOG.old.1"), "opened".getBytes)
        JFiles.write(d.resolve("LOCK"), Array.emptyByteArray)
        assertEquals(CheckpointDigest.of(d), digest)
        JFiles.write(d.resolve("000007.sst"), Array.fill[Byte](17)(1))
        val longer = CheckpointDigest.of(d)
        assertNotEquals(longer, digest)
        JFiles.write(d.resolve("CURRENT"), "MANIFEST-000002\n".getBytes)
        assertNotEquals(CheckpointDigest.of(d), longer)
      }
    }
  }

  test("admitting and restoring a rocksdb checkpoint with a memory store reports BackendMismatch") {
    tempDir.use { dir =>
      val root = dir / "checkpoints"
      for
        binding <- ok(
          RocksUtxoStore.resource[IO](dir / "live").use { rocks =>
            val rocksBacking = new UtxoBacking[IO, MirrorState](rocks, root)
            rocks.write(Vector.empty, 1L) *> rocksBacking.checkpoint(anchor)
          }
        )
        memory <- MemoryUtxoStore[IO]
        memBacking = new UtxoBacking[IO, MirrorState](memory, root)
        admitted <- ok(memBacking.admit(Some(anchor), binding))
        restored <- attempt(memBacking.restore(Some(anchor)))
        // Even if the foreign RocksDB checkpoint is damaged, admission still classifies it as
        // BackendMismatch before checking the digest so it is kept rather than deleted.
        _ <- IO.blocking(
          JFiles.write(
            (root / StateBacking.stem(anchor) / "CURRENT").toNioPath,
            "CORRUPT\n".getBytes
          )
        )
        damagedAdmitted <- ok(memBacking.admit(Some(anchor), binding))
      yield
        assert(admitted.left.exists(refused(CheckpointProblem.BackendMismatch)), admitted.toString)
        assert(restored.left.exists(refused(CheckpointProblem.BackendMismatch)), restored.toString)
        assert(
          damagedAdmitted.left.exists(refused(CheckpointProblem.BackendMismatch)),
          damagedAdmitted.toString
        )
    }
  }

  test(
    "admitting and restoring a memory checkpoint with a rocksdb store reports BackendMismatch and keeps the live store open"
  ) {
    tempDir.use { dir =>
      val root = dir / "checkpoints"
      for
        memory <- MemoryUtxoStore[IO]
        memBacking = new UtxoBacking[IO, MirrorState](memory, root)
        binding <- ok(memory.write(Vector.empty, 1L) *> memBacking.checkpoint(anchor))
        outcome <- ok(
          RocksUtxoStore.resource[IO](dir / "live").use { rocks =>
            val rocksBacking = new UtxoBacking[IO, MirrorState](rocks, root)
            for
              _ <- rocks.write(Vector.empty, 5L)
              admitted <- rocksBacking.admit(Some(anchor), binding)
              restored <- attempt(rocksBacking.restore(Some(anchor)))
              // Truncating utxo.bin still yields BackendMismatch (kept), never DigestMismatch (deleted).
              _ <- IO.blocking(
                JFiles.write(
                  (root / StateBacking.stem(anchor) / "utxo.bin").toNioPath,
                  Array.emptyByteArray
                )
              )
              damagedAdmitted <- rocksBacking.admit(Some(anchor), binding)
              flushedAfter <- rocks.flushed
            yield (admitted, restored, damagedAdmitted, flushedAfter)
          }
        )
      yield
        val (admitted, restored, damagedAdmitted, flushedAfter) = outcome
        assert(admitted.left.exists(refused(CheckpointProblem.BackendMismatch)), admitted.toString)
        assert(restored.left.exists(refused(CheckpointProblem.BackendMismatch)), restored.toString)
        assert(
          damagedAdmitted.left.exists(refused(CheckpointProblem.BackendMismatch)),
          damagedAdmitted.toString
        )
        assertEquals(flushedAfter, 5L)
    }
  }

  test(
    "restoring an empty or missing directory fails with Absent for both memory and rocksdb backings and keeps rocksdb open"
  ) {
    tempDir.use { dir =>
      val root = dir / "checkpoints"
      for
        _ <- IO.blocking(JFiles.createDirectories((root / StateBacking.stem(anchor)).toNioPath))
        memory <- MemoryUtxoStore[IO]
        memBacking = new UtxoBacking[IO, MirrorState](memory, root)
        memEmpty <- attempt(memBacking.restore(Some(anchor)))
        memMissing <- attempt(memBacking.restore(Some(other)))
        rocksOutcome <- ok(
          RocksUtxoStore.resource[IO](dir / "live").use { rocks =>
            val rocksBacking = new UtxoBacking[IO, MirrorState](rocks, root)
            for
              _ <- rocks.write(Vector.empty, 7L)
              empty <- attempt(rocksBacking.restore(Some(anchor)))
              missing <- attempt(rocksBacking.restore(Some(other)))
              flushedAfter <- rocks.flushed
            yield (empty, missing, flushedAfter)
          }
        )
      yield
        val (rocksEmpty, rocksMissing, flushedAfter) = rocksOutcome
        assert(memEmpty.left.exists(refused(CheckpointProblem.Absent)), memEmpty.toString)
        assert(memMissing.left.exists(refused(CheckpointProblem.Absent)), memMissing.toString)
        assert(rocksEmpty.left.exists(refused(CheckpointProblem.Absent)), rocksEmpty.toString)
        assert(rocksMissing.left.exists(refused(CheckpointProblem.Absent)), rocksMissing.toString)
        assertEquals(flushedAfter, 7L)
    }
  }

  test("flipping one byte in a RocksDB checkpoint SST file is refused at admission (#1155)") {
    tempDir.use { dir =>
      val entries = sampleEntries(200)
      ok {
        RocksUtxoStore.resource[IO](dir / "live", 8L * 1024 * 1024).use { store =>
          val checkpoints = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, checkpoints)
          val cpDir = (checkpoints / StateBacking.stem(anchor)).toNioPath
          for
            _ <- store.write(entries.toVector.map((k, v) => k -> Some(v)), 42L)
            binding <- backing.checkpoint(anchor)
            healthy <- backing.admit(Some(anchor), binding)
            _ <- backing.restore(Some(anchor))
            restored <- store.all
            sst <- IO.blocking {
              val found = sstFiles(cpDir)
              assert(found.nonEmpty, s"expected at least one SST file in $cpDir")
              found.head
            }
            _ <- IO.blocking(flipOneByte(sst))
            // CheckpointDigest only hashes table file names and sizes, so it still passes;
            // UtxoBacking.admit runs RocksDB.verifyChecksum() and catches the flipped byte.
            digestOnly <- IO.blocking(CheckpointDigest.admit(cpDir, binding))
            damaged <- backing.admit(Some(anchor), binding)
            damagedLegacy <- backing.admit(Some(anchor), CheckpointBinding.Legacy)
          yield
            assertEquals(healthy, Right(()))
            assertEquals(restored, entries)
            assertEquals(digestOnly, Right(()))
            assert(
              damaged.left.exists {
                case StorageError.UtxoCheckpoint(_, CheckpointProblem.ChecksumFailed(_)) => true
                case _                                                                   => false
              },
              s"expected ChecksumFailed for damaged SST, got $damaged"
            )
            assert(
              damagedLegacy.left.exists {
                case StorageError.UtxoCheckpoint(_, CheckpointProblem.ChecksumFailed(_)) => true
                case _                                                                   => false
              },
              s"expected ChecksumFailed for legacy damaged SST, got $damagedLegacy"
            )
        }
      }
    }
  }

  test("an open-time RocksDB failure raises StorageError.Io rather than ChecksumFailed (#1155)") {
    tempDir.use { dir =>
      val entries = sampleEntries(50)
      attempt {
        RocksUtxoStore.resource[IO](dir / "live", 8L * 1024 * 1024).use { store =>
          val checkpoints = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, checkpoints)
          val cpDir = (checkpoints / StateBacking.stem(anchor)).toNioPath
          for
            _ <- store.write(entries.toVector.map((k, v) => k -> Some(v)), 42L)
            _ <- backing.checkpoint(anchor)
            // Removing an SST referenced by MANIFEST must fail with StorageError.Io (not
            // ChecksumFailed) so a missing/unreadable file does not delete a snapshot.
            _ <- IO.blocking {
              val found = sstFiles(cpDir)
              assert(found.nonEmpty, s"expected at least one SST file in $cpDir")
              JFiles.delete(found.head)
            }
            res <- backing.admit(Some(anchor), CheckpointBinding.Legacy)
          yield res
        }
      }.map { result =>
        assert(
          result.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected StorageError.Io on missing SST, got $result"
        )
      }
    }
  }

  test("a corrupt CURRENT file during openReadOnly raises StorageError.Io (#1155)") {
    tempDir.use { dir =>
      val entries = sampleEntries(20)
      attempt {
        RocksUtxoStore.resource[IO](dir / "live", 8L * 1024 * 1024).use { store =>
          val checkpoints = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, checkpoints)
          val cpDir = (checkpoints / StateBacking.stem(anchor)).toNioPath
          for
            _ <- store.write(entries.toVector.map((k, v) => k -> Some(v)), 42L)
            _ <- backing.checkpoint(anchor)
            _ <- IO.blocking(JFiles.write(cpDir.resolve("CURRENT"), "MANIFEST-999999\n".getBytes))
            res <- backing.admit(Some(anchor), CheckpointBinding.Legacy)
          yield res
        }
      }.map { result =>
        assert(
          result.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected StorageError.Io on open-time CURRENT failure, got $result"
        )
      }
    }
  }

  test("flipping the SST footer byte is also caught as ChecksumFailed (#1155)") {
    tempDir.use { dir =>
      val entries = sampleEntries(200)
      ok {
        RocksUtxoStore.resource[IO](dir / "live", 8L * 1024 * 1024).use { store =>
          val checkpoints = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, checkpoints)
          val cpDir = (checkpoints / StateBacking.stem(anchor)).toNioPath
          for
            _ <- store.write(entries.toVector.map((k, v) => k -> Some(v)), 42L)
            binding <- backing.checkpoint(anchor)
            _ <- IO.blocking {
              val sst = sstFiles(cpDir).head
              val bytes = JFiles.readAllBytes(sst)
              bytes(bytes.length - 1) = (bytes(bytes.length - 1) ^ 1).toByte
              JFiles.delete(sst)
              JFiles.write(sst, bytes)
            }
            damaged <- backing.admit(Some(anchor), binding)
          yield assert(
            damaged.left.exists {
              case StorageError.UtxoCheckpoint(_, CheckpointProblem.ChecksumFailed(_)) => true
              case _                                                                   => false
            },
            s"expected ChecksumFailed for damaged SST footer, got $damaged"
          )
        }
      }
    }
  }

  test("an unreadable SST file raises StorageError.Io rather than ChecksumFailed (#1155)") {
    tempDir.use { dir =>
      val entries = sampleEntries(50)
      val noRead = java.nio.file.attribute.PosixFilePermissions.fromString("---------")
      val ownerReadWrite = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
      attempt {
        RocksUtxoStore.resource[IO](dir / "live", 8L * 1024 * 1024).use { store =>
          val checkpoints = dir / "checkpoints"
          val backing = new UtxoBacking[IO, MirrorState](store, checkpoints)
          val cpDir = (checkpoints / StateBacking.stem(anchor)).toNioPath
          for
            _ <- store.write(entries.toVector.map((k, v) => k -> Some(v)), 42L)
            binding <- backing.checkpoint(anchor)
            sst <- IO.blocking {
              val found = sstFiles(cpDir)
              assert(found.nonEmpty, s"expected at least one SST file in $cpDir")
              found.head
            }
            _ <- IO.blocking(JFiles.setPosixFilePermissions(sst, noRead))
            res <- backing
              .admit(Some(anchor), binding)
              .guarantee(IO.blocking(JFiles.setPosixFilePermissions(sst, ownerReadWrite)).void)
          yield res
        }
      }.map { result =>
        assert(
          result.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected StorageError.Io on unreadable SST, got $result"
        )
      }
    }
  }

  test("a memory store checkpoint is admitted without invoking RocksDB (#1155)") {
    tempDir.use { dir =>
      val entries = sampleEntries(20)
      ok {
        for
          store <- MemoryUtxoStore[IO]
          checkpoints = dir / "checkpoints"
          backing = new UtxoBacking[IO, MirrorState](store, checkpoints)
          _ <- store.write(entries.toVector.map((k, v) => k -> Some(v)), 9L)
          binding <- backing.checkpoint(anchor)
          admitted <- backing.admit(Some(anchor), binding)
          _ <- backing.restore(Some(anchor))
          restored <- store.all
          utxoFile = (checkpoints / StateBacking.stem(anchor) / "utxo.bin").toNioPath
          _ <- IO.blocking(flipOneByte(utxoFile))
          damaged <- backing.admit(Some(anchor), binding)
        yield
          assertEquals(admitted, Right(()))
          assertEquals(restored, entries)
          assert(
            damaged.left.exists {
              case StorageError.UtxoCheckpoint(_, CheckpointProblem.DigestMismatch(_, _)) => true
              case _                                                                      => false
            },
            s"expected DigestMismatch for tampered memory checkpoint, got $damaged"
          )
      }
    }
  }
