// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.{Files, Flag, Flags, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ChainSync
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.StorageError
import munit.CatsEffectSuite

import StorageTestKit.*

class ImmutableStoreSuite extends CatsEffectSuite:
  private val chunkSlots = 30L // ten blocks (slot gap 3) per chunk
  private val files = Files.forAsync[IO]

  private def open(dir: Path, slots: Long = chunkSlots)(using cats.mtl.Raise[IO, StorageError]) =
    FileImmutableStore.open[IO](dir, slots)

  private def fill(store: ImmutableStore[IO], range: Range)(using
      cats.mtl.Raise[cats.effect.IO, xyz.kd5ujc.scarab.ledger.StorageError]
  ): IO[Unit] =
    range.toList.traverse_ { i =>
      val (ref, raw) = block(i)
      store.append(ref, raw)
    }

  private def truncateFile(path: Path, size: Long): IO[Unit] =
    files.open(path, Flags(Flag.Write)).use(_.truncate(size))

  private def chunkFile(dir: Path, c: Int) = dir / f"$c%05d.chunk"
  private def indexFile(dir: Path, c: Int) = dir / f"$c%05d.index"

  test("append, get, tip, byBlockNo and stream across chunks") {
    tempDir.use { dir =>
      ok {
        open(dir).use { (store, report) =>
          for
            _ <- IO(assertEquals(report.tip, None))
            _ <- fill(store, 0 until 35)
            tip <- store.tip
            _ <- IO(assertEquals(tip.map(_.blockNo), Some(BigInt(34))))
            gets <- (0 until 35).toList.traverse(i => store.get(block(i)._1.point))
            _ <- IO(assertEquals(gets.flatten, (0 until 35).map(block(_)._2).toList))
            byNo <- store.byBlockNo(17)
            _ <- IO(assertEquals(byNo.map(_.ref), Some(block(17)._1)))
            _ <- store.byBlockNo(35).map(r => assertEquals(r, None))
            all <- store.stream(ChainSync.Point.Origin).compile.toList
            _ <- IO(assertEquals(all.map(_.ref), (0 until 35).map(block(_)._1).toList))
            _ <- IO(assertEquals(all.map(_.raw), (0 until 35).map(block(_)._2).toList))
            from <- store.stream(block(12)._1.point).compile.toList
            _ <- IO(assertEquals(from.map(_.ref.blockNo.toInt), (13 until 35).toList))
            last <- store.stream(block(34)._1.point).compile.toList
            _ <- IO(assertEquals(last, Nil))
            // a point with the right slot and a wrong hash is not stored
            wrong = ChainSync.Point.Block(ChainSync.UInt64.from(BigInt(36)).toOption.get, hash(999))
            _ <- store.get(wrong).map(r => assertEquals(r, None))
          yield ()
        }
      }
    }
  }

  test("streaming after an unknown point raises Missing") {
    tempDir.use { dir =>
      attempt {
        open(dir).use { (store, _) =>
          val unknown =
            ChainSync.Point.Block(ChainSync.UInt64.from(BigInt(5)).toOption.get, hash(77))
          fill(store, 0 until 3) *> store.stream(unknown).compile.drain
        }
      }.map(r => assert(r.left.exists(_.isInstanceOf[StorageError.Missing]), r.toString))
    }
  }

  test("pointAtOrAfterSlot reads bounded index metadata across gaps and chunks") {
    tempDir.use { dir =>
      ok {
        open(dir).use { (store, _) =>
          for
            _ <- fill(store, 0 until 35)
            exact <- store.pointAtOrAfterSlot(90)
            afterGap <- store.pointAtOrAfterSlot(92)
            _ <- IO(assertEquals(exact, Some(block(30)._1)))
            _ <- IO(assertEquals(afterGap, Some(block(31)._1)))
            beyond <- store.pointAtOrAfterSlot(200)
            negative <- store.pointAtOrAfterSlot(-1)
            huge <- store.pointAtOrAfterSlot(BigInt(Long.MaxValue) + 1)
            wrappedChunk <- store.pointAtOrAfterSlot(BigInt(Int.MaxValue + 1L) * chunkSlots)
            _ <- IO(assertEquals(beyond, None))
            _ <- IO(assertEquals(negative, None))
            _ <- IO(assertEquals(huge, None))
            _ <- IO(assertEquals(wrappedChunk, None))
          yield ()
        }
      }
    }
  }

  test("reopening finds everything and keeps appending") {
    tempDir.use { dir =>
      ok {
        for
          _ <- open(dir).use((store, _) => fill(store, 0 until 25))
          report <- open(dir).use { (store, report) =>
            fill(store, 25 until 31).as(report)
          }
          _ <- IO(assertEquals(report.blocks, 25L))
          _ <- IO(assertEquals(report.tip.map(_.blockNo), Some(BigInt(24))))
          _ <- IO(assertEquals((report.truncatedEntries, report.truncatedBytes), (0, 0L)))
          all <- open(dir).use((store, _) => store.stream(ChainSync.Point.Origin).compile.toList)
          _ <- IO(assertEquals(all.map(_.ref), (0 until 31).map(block(_)._1).toList))
        yield ()
      }
    }
  }

  test("appends must extend the chain: slot order, 32-byte hashes") {
    tempDir.use { dir =>
      for
        decreasing <- attempt {
          open(dir).use((store, _) =>
            fill(store, 0 until 5) *> store.append(block(2)._1, block(2)._2)
          )
        }
        shortHash <- attempt {
          open(dir).use((store, _) =>
            store.append(BlockRef(1000, Bytes(Vector(1)), 99), Bytes.empty)
          )
        }
      yield
        assert(decreasing.left.exists(_.isInstanceOf[StorageError.OutOfOrder]), decreasing.toString)
        assert(shortHash.left.exists(_.isInstanceOf[StorageError.OutOfOrder]), shortHash.toString)
    }
  }

  test("a Byron boundary block may share its slot with the block after it") {
    tempDir.use { dir =>
      ok {
        open(dir).use { (store, _) =>
          val boundary = BlockRef(60, hash(1), 7, boundary = true)
          val first = BlockRef(60, hash(2), 8)
          for
            _ <- store.append(boundary, Bytes(Vector(1)))
            _ <- store.append(first, Bytes(Vector(2)))
            both <- store.stream(ChainSync.Point.Origin).compile.toList
            _ <- IO(assertEquals(both.map(_.ref), List(boundary, first)))
            _ <- store.get(first.point).map(r => assertEquals(r, Some(Bytes(Vector(2)))))
            _ <- store.get(boundary.point).map(r => assertEquals(r, Some(Bytes(Vector(1)))))
            atSlot <- store.pointAtOrAfterSlot(60)
            _ <- IO(assertEquals(atSlot, Some(first)))
          yield ()
        }
      }
    }
  }

  test("slot metadata reads distinguish both hashes in a Byron boundary/main pair") {
    tempDir.use { dir =>
      ok {
        open(dir).use { (store, _) =>
          val boundary = BlockRef(60, hash(1), 7, boundary = true)
          val main = BlockRef(60, hash(2), 8)
          for
            before <- store.pointsAtSlot(60)
            _ <- store.append(boundary, Bytes(Vector(1)))
            _ <- store.append(main, Bytes(Vector(2)))
            both <- store.pointsAtSlot(60)
            absent <- store.pointsAtSlot(61)
            negative <- store.pointsAtSlot(-1)
            wrappedChunk = BigInt(Int.MaxValue + 1L) * FileImmutableStore.DefaultChunkSlots
            wrappedChunkResult <- store.pointsAtSlot(wrappedChunk)
            outside <- store.pointsAtSlot(BigInt(Long.MaxValue) + 1)
            _ <- IO(assertEquals(before, Vector.empty))
            _ <- IO(assertEquals(both, Vector(boundary, main)))
            _ <- IO(assertEquals(both.map(_.hash), Vector(hash(1), hash(2))))
            _ <- IO(assert(!both.exists(_.hash == hash(3))))
            _ <- IO(assertEquals(absent, Vector.empty))
            _ <- IO(assertEquals(negative, Vector.empty))
            _ <- IO(assert(wrappedChunk.isValidLong))
            _ <- IO(assertEquals(wrappedChunkResult, Vector.empty))
            _ <- IO(assertEquals(outside, Vector.empty))
          yield ()
        }
      }
    }
  }

  test("a different chunk size is a version mismatch") {
    tempDir.use { dir =>
      for
        _ <- ok(open(dir).use((s, _) => fill(s, 0 until 3)))
        r <- attempt(open(dir, 99).use((_, _) => IO.unit))
      yield assert(r.left.exists(_.isInstanceOf[StorageError.VersionMismatch]), r.toString)
    }
  }

  // ---------------------------------------------------------------- crash recovery

  /** Write 35 blocks (chunks 0..3, the last holding blocks 30..34), then damage the newest chunk.
    */
  private def damaged(
      damage: (Path) => IO[Unit]
  )(
      check: (ImmutableStore.OpenReport, ImmutableStore[IO]) => cats.mtl.Raise[
        IO,
        StorageError
      ] ?=> IO[Unit]
  ) =
    tempDir.use { dir =>
      ok {
        for
          _ <- open(dir).use((s, _) => fill(s, 0 until 35))
          _ <- damage(dir)
          _ <- open(dir).use((store, report) => check(report, store))
        yield ()
      }
    }

  private def dataEnd(blockNo: Int): Long = (30 to blockNo).map(i => block(i)._2.size.toLong).sum

  test("crash: data shorter than the index claims drops the unwritten tail") {
    damaged(dir => truncateFile(chunkFile(dir, 3), dataEnd(32) + 5)) { (report, store) =>
      IO {
        assertEquals(report.tip.map(_.blockNo), Some(BigInt(32)))
        assertEquals(report.truncatedEntries, 2)
        assertEquals(report.truncatedBytes, 5L)
      } *> store.stream(ChainSync.Point.Origin).compile.toList.map(r => assertEquals(r.size, 33)) *>
        // and the store keeps working from the repaired tip
        fill(store, 33 until 36) *> store.tip.map(t =>
          assertEquals(t.map(_.blockNo), Some(BigInt(35)))
        )
    }
  }

  test("crash: a torn index entry is dropped") {
    damaged(dir =>
      files.size(indexFile(dir, 3)).flatMap(s => truncateFile(indexFile(dir, 3), s - 10))
    ) { (report, _) =>
      IO(assertEquals(report.tip.map(_.blockNo), Some(BigInt(33))))
    }
  }

  test("crash: garbage after the last block is truncated away") {
    damaged(dir =>
      Stream
        .emits(List.fill(50)(0x5a.toByte))
        .through(files.writeAll(chunkFile(dir, 3), Flags(Flag.Append, Flag.Write)))
        .compile
        .drain
    ) { (report, _) =>
      IO(assertEquals((report.tip.map(_.blockNo), report.truncatedBytes), (Some(BigInt(34)), 50L)))
    }
  }

  test("crash: a flipped byte fails the checksum, dropping that block and everything after") {
    damaged { dir =>
      files.open(chunkFile(dir, 3), Flags(Flag.Read, Flag.Write)).use { h =>
        h.write(fs2.Chunk.singleton(0x77.toByte), dataEnd(31) + 3L).void
      }
    } { (report, _) =>
      IO(assertEquals(report.tip.map(_.blockNo), Some(BigInt(31))))
    }
  }

  test("crash: a newest chunk with no valid block disappears; the previous chunk is the tail") {
    damaged(dir => truncateFile(chunkFile(dir, 3), 0)) { (report, store) =>
      IO(assertEquals(report.tip.map(_.blockNo), Some(BigInt(29)))) *>
        IO(assertEquals(report.chunks, 3)) *> fill(store, 30 until 33)
    }
  }

  test("crash: a data file whose index was never created is discarded") {
    damaged { dir =>
      files.delete(indexFile(dir, 3)) *>
        Stream.emit("x").through(files.writeUtf8(dir / "00004.chunk")).compile.drain
    } { (report, store) =>
      IO(assertEquals(report.tip.map(_.blockNo), Some(BigInt(29)))) *> fill(store, 30 until 32)
    }
  }

  test("crash at any byte of the newest chunk leaves a consistent prefix") {
    val total = dataEnd(34)
    (0L until total by 37L).toList.traverse_ { cut =>
      damaged(dir => truncateFile(chunkFile(dir, 3), cut)) { (report, store) =>
        val expected = (30 to 34).takeWhile(i => dataEnd(i) <= cut).lastOption.getOrElse(29)
        for
          _ <- IO(assertEquals(report.tip.map(_.blockNo.toInt), Some(expected), s"cut at $cut"))
          all <- store.stream(ChainSync.Point.Origin).compile.toList
          _ <- IO(assertEquals(all.map(_.ref), (0 to expected).map(block(_)._1).toList))
        yield ()
      }
    }
  }

  // ---------------------------------------------------------------- completeness at open

  /** A check that fails the blocks numbered in `missing` (a block's first byte is its number),
    * recording each block checked with its predecessor's number.
    */
  private def failing(missing: Set[Int], seen: cats.effect.Ref[IO, Vector[(Int, Int)]]) =
    new ImmutableStore.Completeness[IO]:
      def apply(parent: Bytes, block: Bytes): IO[Boolean] =
        val (p, b) = (parent.toArray.head.toInt, block.toArray.head.toInt)
        seen.update(_ :+ (p -> b)).as(!missing.contains(b))

  /** Write 35 blocks (chunks 0..3), then open with `validation` built from a check that fails the
    * blocks in `missing`.
    */
  private def checked(
      missing: Set[Int],
      validation: ImmutableStore.Completeness[IO] => ImmutableStore.Validation[IO]
  )(
      check: (
          ImmutableStore.OpenReport,
          ImmutableStore[IO],
          Vector[(Int, Int)],
          Path
      ) => cats.mtl.Raise[IO, StorageError] ?=> IO[Unit]
  ) =
    tempDir.use { dir =>
      ok {
        for
          _ <- open(dir).use((s, _) => fill(s, 0 until 35))
          seen <- cats.effect.Ref.of[IO, Vector[(Int, Int)]](Vector.empty)
          _ <- FileImmutableStore
            .open[IO](dir, chunkSlots, validation(failing(missing, seen)))
            .use((store, report) => seen.get.flatMap(check(report, store, _, dir)))
        yield ()
      }
    }

  private val newest = ImmutableStore.Validation.NewestComplete[IO](_)
  private val every = ImmutableStore.Validation.Every[IO](_)

  test("the newest chunk's check cuts before its first incomplete block, and the cut stays") {
    checked(Set(32), newest) { (report, store, seen, dir) =>
      for
        _ <- IO {
          assertEquals(report.tip.map(_.blockNo), Some(BigInt(31)))
          assertEquals(report.incomplete, Some(block(32)._1))
          assertEquals(report.truncatedEntries, 3)
          // the chunk's first block is checked against the last of the chunk before
          assertEquals(seen, Vector(29 -> 30, 30 -> 31, 31 -> 32))
        }
        all <- store.stream(ChainSync.Point.Origin).compile.toList
        _ <- IO(assertEquals(all.map(_.ref), (0 to 31).map(block(_)._1).toList))
        again <- open(dir).use((_, r) => IO.pure(r.tip))
        _ <- IO(assertEquals(again.map(_.blockNo), Some(BigInt(31))))
      yield ()
    }
  }

  test("the newest chunk's check leaves the older chunks as they are") {
    checked(Set(5, 25), newest) { (report, _, seen, _) =>
      IO {
        assertEquals(report.tip.map(_.blockNo), Some(BigInt(34)))
        assertEquals(report.incomplete, None)
        assertEquals(seen.map(_._2), (30 to 34).toVector)
      }
    }
  }

  test("a newest chunk the check empties goes, and the chunk before is checked in its place") {
    checked(Set(30, 25), newest) { (report, _, seen, dir) =>
      for
        _ <- IO {
          assertEquals(report.tip.map(_.blockNo), Some(BigInt(24)))
          assertEquals(report.incomplete, Some(block(25)._1))
          assertEquals(report.chunks, 3)
          assertEquals(seen, Vector(29 -> 30, 19 -> 20) ++ (20 to 24).map(i => i -> (i + 1)))
        }
        gone <- files.exists(indexFile(dir, 3))
        _ <- IO(assert(!gone))
      yield ()
    }
  }

  test("the check of every chunk cuts in an older chunk and removes the newer chunks") {
    checked(Set(15, 32), every) { (report, store, seen, dir) =>
      for
        _ <- IO {
          assertEquals(report.tip.map(_.blockNo), Some(BigInt(14)))
          assertEquals(report.incomplete, Some(block(15)._1))
          assertEquals(report.chunks, 2)
          // the blocks cut from the chunk and those of the chunks removed after it
          assertEquals(report.truncatedEntries, 20)
          // the first block has no predecessor and is not checked
          assertEquals(seen, (0 until 15).toVector.map(i => i -> (i + 1)))
        }
        left <- (2 to 3).toList.traverse(c => files.exists(indexFile(dir, c)))
        _ <- IO(assertEquals(left, List(false, false)))
        _ <- fill(store, 15 until 18)
      yield ()
    }
  }

  test("the check of every chunk trims part of an entry at the end of an older chunk's index") {
    tempDir.use { dir =>
      ok {
        for
          _ <- open(dir).use((s, _) => fill(s, 0 until 35))
          index = indexFile(dir, 1).toNioPath
          before <- IO.blocking(java.nio.file.Files.size(index))
          _ <- IO.blocking(
            java.nio.file.Files
              .write(index, Array[Byte](7), java.nio.file.StandardOpenOption.APPEND)
          )
          seen <- cats.effect.Ref.of[IO, Vector[(Int, Int)]](Vector.empty)
          report <- FileImmutableStore
            .open[IO](dir, chunkSlots, every(failing(Set.empty, seen)))
            .use((_, report) => IO.pure(report))
          after <- IO.blocking(java.nio.file.Files.size(index))
        yield
          // every block stays, and the index is as it was
          assertEquals(report.tip.map(_.blockNo), Some(BigInt(34)))
          assertEquals((report.chunks, report.incomplete, report.truncatedEntries), (4, None, 1))
          assertEquals(after, before)
      }
    }
  }

  test("the check of every chunk removes a newest chunk left empty by a crash as it was made") {
    tempDir.use { dir =>
      ok {
        for
          _ <- open(dir).use((s, _) => fill(s, 0 until 35))
          _ <- IO.blocking(java.nio.file.Files.createFile(indexFile(dir, 4).toNioPath))
          seen <- cats.effect.Ref.of[IO, Vector[(Int, Int)]](Vector.empty)
          report <- FileImmutableStore
            .open[IO](dir, chunkSlots, every(failing(Set.empty, seen)))
            .use((_, report) => IO.pure(report))
          left <- files.exists(indexFile(dir, 4))
        yield
          assertEquals(report.tip.map(_.blockNo), Some(BigInt(34)))
          assertEquals((report.chunks, report.incomplete), (4, None))
          assert(!left)
      }
    }
  }

  test("the check of every chunk removes a chunk whose first block fails") {
    checked(Set(10), every) { (report, _, _, _) =>
      IO {
        assertEquals(report.tip.map(_.blockNo), Some(BigInt(9)))
        assertEquals(report.incomplete, Some(block(10)._1))
        assertEquals(report.chunks, 1)
      }
    }
  }

  test("the check of every chunk keeps a chain whose blocks all pass") {
    checked(Set.empty, every) { (report, _, seen, _) =>
      IO {
        assertEquals(report.tip.map(_.blockNo), Some(BigInt(34)))
        assertEquals(report.incomplete, None)
        assertEquals(seen.map(_._2), (1 to 34).toVector)
      }
    }
  }
