// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import java.nio.file.Files as JFiles
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.consensus.state.MirrorState
import xyz.kd5ujc.scarab.ledger.{CheckpointProblem, StorageError, UtxoKeyLayout}

import StorageTestKit.*

/** The binding of a snapshot to its UTxO checkpoint: what [[UtxoBacking.checkpoint]] records, what
  * [[UtxoBacking.admit]] accepts, and what [[UtxoBacking.retain]] deletes.
  */
class StateBackingSuite extends CatsEffectSuite:
  private val (anchor, _) = block(7)
  private val (other, _) = block(8)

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
          for
            _ <- backing.checkpoint(anchor)
            _ <- backing.checkpoint(other)
            _ <- IO.blocking(JFiles.createDirectories((root / "operator-copy").toNioPath))
            _ <- backing.retain(Set(StateBacking.stem(anchor)))
          yield
            assert(JFiles.isDirectory((root / StateBacking.stem(anchor)).toNioPath))
            assert(!JFiles.exists((root / StateBacking.stem(other)).toNioPath))
            assert(JFiles.isDirectory((root / "operator-copy").toNioPath))
        }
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
