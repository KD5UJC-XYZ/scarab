// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import cats.effect.testkit.TestControl
import cats.effect.{Deferred, IO, Resource}
import cats.mtl.Raise
import fs2.io.file.Path
import java.nio.file.{Files as JFiles, Path as JPath, StandardCopyOption}
import java.security.MessageDigest
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{ChainSync, DijkstraNotYet, EbHash, EbPoint}
import xyz.kd5ujc.scarab.ledger.Block
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.ledger.{
  FormatVersion,
  GenesisFileHash,
  RecordedBuild,
  RecordedSnapshot,
  StorageError
}
import xyz.kd5ujc.scarab.storage.{
  FileImmutableStore,
  FileLedgerSnapshots,
  ImmutableStore,
  LeiosEb,
  LeiosStoreLocks,
  LeiosStoreSuite,
  NetworkIdentityFile,
  LeiosStoreError,
  RocksLeiosStore,
  SnapshotV10
}
import xyz.kd5ujc.scarab.storage.StorageTestKit.{ok, tempDir}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import HaskellDbKit.*

/** The Haskell ImmutableDB reader and `import-haskell-db`, over three real finished chunks of the
  * Preview database (`fixtures/haskell-immutable/preview`, see its README) and over a
  * Byron-to-Conway database built from `fixtures/eras` by the upstream encoding rules
  * (epoch-boundary blocks have no real Haskell database to test against here).
  */
class HaskellImportSuite extends FailsOnUncaught:
  override def munitIOTimeout: Duration = 3.minutes
  private val dbLocksFixture = ResourceSuiteLocalFixture(
    "db-locks",
    xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks.resource[IO]
  )
  override def munitFixtures: Seq[munit.AnyFixture[?]] = super.munitFixtures :+ dbLocksFixture
  private given dbLocks(using
      DummyImplicit
  ): xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO] =
    dbLocksFixture()

  private val previewRoot = JPath.of("fixtures/haskell-immutable/preview")
  private val previewSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(JPath.of("fixtures/preview/genesis"))
      .fold(e => fail(e.message), identity)
  private val previewChunk = ChunkSlots
    .fromSecurityParam(previewSetup.geometry.k.toLong)
    .getOrElse(fail("chunk size"))

  /** One import run, as the command runs it: with an instance of the Leios stores' permits of its
    * own.
    */
  private def importing(config: HaskellImport.Config, progress: HaskellImport.Progress => IO[Unit])(
      using Raise[IO, HaskellImportError]
  ): IO[HaskellImport.Report] =
    LeiosStoreLocks.make[IO].flatMap(HaskellImport.run[IO](config, _, progress))

  private def leiosStore(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => LeiosStoreSuite.allowing(RocksLeiosStore.resource[IO](dir, locks)))

  private def sha256(a: Array[Byte]): String =
    MessageDigest.getInstance("SHA-256").digest(a).map("%02x".format(_)).mkString

  /** slot, header hash, block number, sha256 of the block bytes, length: taken from the blocks our
    * own ImmutableStore holds for the same slots (the K1 Preview sync), which are byte for byte the
    * Haskell node's.
    */
  private final case class Golden(slot: Long, hash: String, blockNo: Long, sha: String, length: Int)
  private val golden: Vector[Golden] =
    JFiles
      .readAllLines(previewRoot.resolve("expected-blocks.tsv"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(_.split('\t').toList match
        case s :: h :: n :: d :: l :: Nil => Golden(s.toLong, h, n.toLong, d, l.toInt)
        case other                        => fail(s"bad golden line $other"))

  private def fsPath(p: JPath) = Path.fromNioPath(p)

  /** A W49 Leios database in `dir`: `eb` at slot 7 in `leios.vol.db` with every transaction written
    * (`LeiosStoreSuite.tx`), and an empty `leios.imm.db`.
    */
  private def w49Db(dir: JPath, eb: LeiosEb): Unit =
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.tx
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDbSuite.{insertMarked, open, w49Schema}
    scala.util.Using.resource(open(fsPath(dir.resolve("leios.vol.db")))) { c =>
      w49Schema(c)
      insertMarked(
        c,
        7L,
        eb,
        Array.fill(eb.size)(1.toByte),
        (0 until eb.size).flatMap(tx(_).toArray).toArray
      )
    }
    scala.util.Using.resource(open(fsPath(dir.resolve("leios.imm.db"))))(w49Schema)

  private def ebHash(eb: LeiosEb): EbHash = LeiosEb.hashOf(eb.transactions.toVector)

  /** The point [[w49Db]] holds `eb` at. */
  private def w49Point(eb: LeiosEb): EbPoint = EbPoint(Word64.fromUnsigned(7L), ebHash(eb))

  private def copyDir(from: JPath, to: JPath): Unit =
    val walk = JFiles.walk(from)
    try
      walk.iterator().asScala.foreach { p =>
        val target = to.resolve(from.relativize(p).toString)
        if JFiles.isDirectory(p) then JFiles.createDirectories(target)
        else JFiles.copy(p, target, StandardCopyOption.COPY_ATTRIBUTES)
      }
    finally walk.close()

  private def config(
      haskell: JPath,
      db: JPath,
      setup: NodeSetup,
      chunkSlots: ChunkSlots,
      stop: Option[Long] = None
  ) =
    HaskellImport.Config(
      fsPath(haskell),
      fsPath(db),
      setup.identity,
      setup.geometry.byron.epochSlots,
      chunkSlots,
      stop,
      batch = 100
    )

  private def stored(db: JPath): IO[Vector[ImmutableStore.Stored]] =
    ok {
      FileImmutableStore
        .open[IO](fsPath(db) / "immutable")
        .use((store, _) => store.stream(ChainSync.Point.Origin).compile.toVector)
    }

  /** What our store's index gives for each block the reference's index holds, and for another hash
    * at each of their slots: the reference answers a point's slot, hash and whether it is a
    * boundary block from its primary and secondary indexes alone (`getBlockComponentImpl`,
    * `ImmutableDB/Impl.hs` 447-496, ouroboros-consensus 82ecba32), and a point its index does not
    * hold is missing.
    */
  private def foundInIndex(
      db: JPath,
      blocks: Vector[HaskellBlock]
  ): IO[(Vector[Option[BlockRef]], Vector[Option[BlockRef]])] =
    def at(slot: Long, hash: Bytes) =
      new ChainSync.Point.Block(ChainSync.UInt64.saturating(BigInt(slot)), hash)
    val other = Bytes(Vector.fill(32)(0x5a.toByte))
    ok {
      FileImmutableStore
        .open[IO](fsPath(db) / "immutable")
        .use((store, _) =>
          (
            blocks.traverse(b => store.refOf(at(b.slot, b.hash))),
            blocks.traverse(b => store.refOf(at(b.slot, other)))
          ).tupled
        )
    }

  /** The reference index's answer for each block: its slot, hash and whether it is a boundary
    * block.
    */
  private def indexed(blocks: Vector[HaskellBlock]): Vector[Option[(BigInt, Bytes, Boolean)]] =
    blocks.map(b => Some((BigInt(b.slot), b.hash, b.isEbb)))

  // ---- the real Preview chunks ----

  test("the reader lists the chunks and yields exactly the blocks our own store holds") {
    val before = fingerprint(previewRoot)
    attemptRead {
      val reader =
        HaskellImmutableReader[IO](
          fsPath(previewRoot.resolve("immutable")),
          previewChunk,
          ReferenceBuild.Leios
        )
      for
        chunks <- reader.chunks
        blocks <- reader.blocks().compile.toVector
        contents <- reader.contents().compile.toVector
      yield (chunks, blocks, contents)
    }.map {
      case Left(e) => fail(e.message)
      case Right((chunks, blocks, contents)) =>
        assertEquals(chunks.map(_.value), Vector(0, 1, 2))
        assertEquals(blocks.size, golden.size)
        assert(blocks.forall(!_.isEbb), "Preview has no Byron blocks")
        blocks.zip(golden).foreach { (b, g) =>
          assertEquals(b.slot, g.slot)
          assertEquals(b.hash.hex, g.hash)
          assertEquals(b.bytes.size, g.length)
          assertEquals(sha256(b.bytes.toArray), g.sha)
        }
        assertEquals(contents.map(_.mostRecent), Vector(false, false, true))
        assertEquals(contents.flatMap(_.dropped), Vector.empty)
        assertEquals(fingerprint(previewRoot), before, "the source must not be touched")
    }
  }

  test("importing the Preview chunks reproduces our store's blocks and records the network") {
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      attempt(
        importing(
          config(previewRoot, db, previewSetup, previewChunk),
          _ => IO.unit
        )
      ).flatMap {
        case Left(e) => IO(fail(e.message))
        case Right(report) =>
          assertEquals(report.appended, golden.size.toLong)
          assertEquals(report.skipped, 0L)
          assertEquals(report.chunks, 3)
          assertEquals(report.tip.map(_.slot), Some(BigInt(golden.last.slot)))
          assertEquals(report.stoppedAtSlot, false)
          stored(db).map { blocks =>
            assertEquals(blocks.size, golden.size)
            blocks.zip(golden).foreach { (s, g) =>
              assertEquals(s.ref.slot, BigInt(g.slot))
              assertEquals(s.ref.hash.hex, g.hash)
              assertEquals(s.ref.blockNo, BigInt(g.blockNo))
              assertEquals(sha256(s.raw.toArray), g.sha)
            }
            assertEquals(
              JFiles.readString(db.resolve("network-identity")),
              previewSetup.identity.render
            )
          }
      }
    }
  }

  test(
    "each block of the Preview index is found in our store's index as the reference's gives it"
  ) {
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      for
        read <- attemptRead(
          HaskellImmutableReader[IO](
            fsPath(previewRoot.resolve("immutable")),
            previewChunk,
            ReferenceBuild.Leios
          )
            .blocks()
            .compile
            .toVector
        )
        blocks = read.fold(e => fail(e.message), identity)
        imported <- attempt(
          importing(config(previewRoot, db, previewSetup, previewChunk), _ => IO.unit)
        )
        _ = imported.fold(e => fail(e.message), identity)
        found <- foundInIndex(db, blocks)
        (refs, others) = found
      yield
        assertEquals(blocks.size, golden.size)
        assertEquals(refs.map(_.map(r => (r.slot, r.hash, r.boundary))), indexed(blocks))
        assertEquals(refs.map(_.map(_.blockNo)), golden.map(g => Some(BigInt(g.blockNo))))
        assertEquals(others.flatten, Vector.empty[BlockRef])
    }
  }

  test("the import stops at a slot, and a second run continues after the stored blocks") {
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      val stop = 5000L
      val first = golden.count(_.slot <= stop).toLong
      for
        r1 <- attempt(
          importing(
            config(previewRoot, db, previewSetup, previewChunk, Some(stop)),
            _ => IO.unit
          )
        )
        _ = assertEquals(r1.map(r => (r.appended, r.stoppedAtSlot)), Right((first, true)))
        r2 <- attempt(
          importing(config(previewRoot, db, previewSetup, previewChunk), _ => IO.unit)
        )
        _ = assertEquals(r2.map(r => (r.skipped, r.appended)), Right((first, golden.size - first)))
        r3 <- attempt(
          importing(config(previewRoot, db, previewSetup, previewChunk), _ => IO.unit)
        )
        _ = assertEquals(r3.map(r => (r.skipped, r.appended)), Right((golden.size.toLong, 0L)))
        blocks <- stored(db)
      yield assertEquals(blocks.map(_.ref.hash.hex), golden.map(_.hash))
    }
  }

  test(
    "an incomplete W49 immutable row preserves the destination and removes the failed import stage"
  ) {
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, ok as leiosOk, point, tx}
    import xyz.kd5ujc.scarab.storage.writeEbBody
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDbSuite.{open, w49Schema, insertMarked}
    tempDir.use { dir =>
      val source = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      val native = fsPath(db.resolve("leios"))
      val stage = RocksLeiosStore.importStage(native.toNioPath)
      copyDir(previewRoot, source)
      val eb = body(1)
      for
        baseline <- attempt(importing(config(source, db, previewSetup, previewChunk), _ => IO.unit))
        _ <- leiosStore(native).use(s =>
          leiosOk(
            s.writeEbBody(point(7, 1), eb, Vector.empty, SortedMap(0 -> tx(0)))
          )
        )
        _ <- IO.blocking {
          scala.util.Using.resource(open(fsPath(source.resolve("leios.vol.db"))))(w49Schema)
          scala.util.Using.resource(open(fsPath(source.resolve("leios.imm.db")))) { c =>
            w49Schema(c)
            insertMarked(c, 3L, eb, Array[Byte](0), new Array[Byte](tx(0).size))
          }
        }
        result <- attempt(importing(config(source, db, previewSetup, previewChunk), _ => IO.unit))
        kept <- leiosStore(native).use(s => leiosOk(s.lookupEbClosure(point(7, 1))))
      yield
        assert(baseline.isRight)
        result match
          case Left(HaskellImportError.Leios(LeiosReferenceDb.Error.IncompleteImmutable(p, 0))) =>
            assertEquals(p.slot.toBigInt, BigInt(3))
          case other => fail(s"expected incomplete immutable row, got $other")
        assertEquals(kept.map(_.map(_._2)), Some(Vector(tx(0))))
        assert(!JFiles.exists(stage))
        assert(!JFiles.exists(RocksLeiosStore.lockFile(stage)))
    }
  }

  test("a Leios database without W49's written markers is refused before anything is staged") {
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, ok as leiosOk, tx}
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDbSuite.{open, w47Schema}
    tempDir.use { dir =>
      val source = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      val native = db.resolve("leios")
      val stage = RocksLeiosStore.importStage(native)
      val sentinel = stage.resolve("sentinel")
      val run = attempt(importing(config(source, db, previewSetup, previewChunk), _ => IO.unit))
      copyDir(previewRoot, source)
      for
        _ <- IO.blocking(w49Db(source, body(2)))
        first <- run
        before <- IO.blocking(fingerprint(native))
        // rc-2026w47's files in place of the W49 ones
        _ <- IO.blocking {
          Vector("leios.vol.db", "leios.imm.db").foreach(f => JFiles.delete(source.resolve(f)))
          scala.util.Using.resource(open(fsPath(source.resolve("leios.vol.db"))))(
            w47Schema(_, volatile = true)
          )
          scala.util.Using.resource(open(fsPath(source.resolve("leios.imm.db"))))(
            w47Schema(_, volatile = false)
          )
        }
        refused <- run
        after <- IO.blocking(fingerprint(native))
        closure <- leiosStore(fsPath(native)).use(s =>
          leiosOk(s.lookupEbClosure(w49Point(body(2))))
        )
        left <- IO.blocking(JFiles.exists(stage) || JFiles.exists(RocksLeiosStore.lockFile(stage)))
        // staging removes what is at the stage first, so this survives only if it never began
        _ <- IO.blocking {
          JFiles.createDirectories(stage)
          JFiles.writeString(sentinel, "kept")
        }
        again <- run
        kept <- IO.blocking(JFiles.exists(sentinel))
      yield
        val unsupported = HaskellImportError.Leios(
          LeiosReferenceDb.Error.UnsupportedSchema(LeiosReferenceDb.Partition.Volatile)
        )
        assertEquals(first.map(_.leios.map(_.bodies)), Right(Some(1L)))
        assertEquals(refused.map(_ => ()), Left(unsupported))
        assertEquals(again.map(_ => ()), Left(unsupported))
        assert(before.nonEmpty)
        assertEquals(after, before)
        assert(!left, "no stage or stage lock is left")
        assert(kept, "staging never began")
        assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
    }
  }

  test("cancelling import while another process holds the publication lock preserves the store") {
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, tx}
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDbSuite.{insertMarked, open, w49Schema}
    import scala.util.Using
    tempDir.use { dir =>
      val source = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      val target = db.resolve("leios")
      val stage = RocksLeiosStore.importStage(target)
      val lock = RocksLeiosStore.lockFile(target)
      val run = attempt(importing(config(source, db, previewSetup, previewChunk), _ => IO.unit))

      // The second process takes the record lock, then arms an IN_OPEN watch on that exact file.
      // Its deadline releases the lock even if a regression prevents the importer from cancelling.
      val hold =
        """import ctypes, fcntl, os, select, sys
          |path = sys.argv[1]
          |with open(path, "rb+") as f:
          |    fcntl.lockf(f, fcntl.LOCK_EX)
          |    libc = ctypes.CDLL(None)
          |    watch = libc.inotify_init1(os.O_CLOEXEC)
          |    if watch < 0 or libc.inotify_add_watch(watch, os.fsencode(path), 0x20) < 0:
          |        sys.exit(1)
          |    print("locked", flush=True)
          |    if watch not in select.select([watch, sys.stdin], [], [], 30)[0]:
          |        sys.exit(2)
          |    os.read(watch, 4096)
          |    os.close(watch)
          |    print("opened", flush=True)
          |    if select.select([sys.stdin], [], [], 30)[0] and sys.stdin.buffer.read(1) == b"?":
          |        print("held", flush=True)
          |""".stripMargin
      val holder = Resource.make(
        IO.blocking(new ProcessBuilder("python3", "-c", hold, lock.toString).start())
      )(p =>
        IO.blocking {
          p.getOutputStream.close()
          p.destroyForcibly()
          p.waitFor()
          ()
        }
      )
      for
        _ <- IO.blocking {
          JFiles.createDirectories(source.resolve("immutable"))
          JFiles.copy(previewRoot.resolve("protocolMagicId"), source.resolve("protocolMagicId"))
          Using.resource(open(fsPath(source.resolve("leios.vol.db"))))(w49Schema)
          Using.resource(open(fsPath(source.resolve("leios.imm.db")))) { c =>
            w49Schema(c)
            insertMarked(c, 3L, body(1), Array[Byte](1), tx(0).toArray)
          }
        }
        first <- run
        _ = assertEquals(first.map(_.leios.map(_.bodies)), Right(Some(1L)))
        before <- IO.blocking(fingerprint(target))
        _ <- holder.use { p =>
          val nextSignal = IO.interruptibleMany(p.inputReader().readLine())
          for
            ready <- nextSignal
            _ = assertEquals(ready, "locked")
            joined <- run.background.use { join =>
              IO.race(nextSignal, join).map {
                case Left(signal) =>
                  assertEquals(signal, "opened")
                  assert(JFiles.isDirectory(stage))
                  assert(JFiles.isRegularFile(RocksLeiosStore.lockFile(stage)))
                  join
                case Right(done) =>
                  fail(s"import ended before it opened its publication lock: $done")
              }
            }
            outcome <- joined
            _ <- IO.blocking {
              p.getOutputStream.write('?')
              p.getOutputStream.flush()
            }
            held <- nextSignal
          yield
            assert(outcome.isCanceled)
            assertEquals(held, "held")
        }
        after <- IO.blocking(fingerprint(target))
      yield
        assert(before.nonEmpty)
        assertEquals(after, before)
        assert(!JFiles.exists(stage))
        assert(!JFiles.exists(RocksLeiosStore.lockFile(stage)))
    }
  }

  test("a Leios node's endorser-block database is read into the Leios store beside the blocks") {
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, ok as leiosOk, tx}
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      copyDir(previewRoot, haskell)
      val db = dir.toNioPath.resolve("scala-db")
      for
        _ <- IO.blocking(w49Db(haskell, body(2)))
        report <- attempt(
          importing(config(haskell, db, previewSetup, previewChunk), _ => IO.unit)
        )
        closure <- leiosStore(fsPath(db.resolve("leios"))).use(s =>
          leiosOk(s.lookupEbClosure(w49Point(body(2))))
        )
        plain <- attempt(
          importing(
            config(previewRoot, dir.toNioPath.resolve("plain"), previewSetup, previewChunk),
            _ => IO.unit
          )
        )
      yield
        assertEquals(report.map(_.leios), Right(Some(LeiosReferenceDb.Counts(1, 1, 2))))
        assertEquals(report.map(_.appended), Right(golden.size.toLong))
        assertEquals(closure.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
        assertEquals(plain.map(_.leios), Right(None))
        assert(
          !JFiles.exists(dir.toNioPath.resolve("plain").resolve("leios")),
          "no Leios database, no store"
        )
    }
  }

  test(
    "a retry from an older backup is refused before the target's endorser-block store is replaced"
  ) {
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, ok as leiosOk, tx}
    tempDir.use { dir =>
      val newer = dir.toNioPath.resolve("newer")
      val older = dir.toNioPath.resolve("older")
      val db = dir.toNioPath.resolve("scala-db")
      copyDir(previewRoot, newer)
      for
        _ <- IO.blocking(w49Db(newer, body(2)))
        first <- attempt(importing(config(newer, db, previewSetup, previewChunk), _ => IO.unit))
        // the backup: the first ten blocks of the same chain, and a Leios database of its own
        blocks <- stored(db)
        _ <- IO.blocking {
          val items = blocks.take(10).map { b =>
            val h = Block
              .decode(b.raw, previewSetup.geometry.byron.epochSlots)
              .fold(e => fail(e.message), identity)
              .header
            val position =
              if h.isBoundary then
                BlockPosition.Ebb((h.slot / previewSetup.geometry.byron.epochSlots).toLong)
              else BlockPosition.Regular(h.slot.toLong)
            val at = b.raw.toArray.indexOfSlice(h.raw.toArray)
            val (offset, size) =
              if at >= 0 && h.hash == xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(h.raw) then
                (at, h.raw.size)
              else (0, 0)
            Item(position, b.raw.toArray, h.hash, offset, size)
          }
          write(older, previewSetup.identity.magic, previewChunk, items)
        }
        _ <- IO.blocking(w49Db(older, body(1)))
        _ <- leiosStore(fsPath(db.resolve("leios"))).use(s =>
          leiosOk(s.markChain(xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark.Checked))
        )
        retry <- attempt(importing(config(older, db, previewSetup, previewChunk), _ => IO.unit))
        kept <- leiosStore(fsPath(db.resolve("leios"))).use(s =>
          (
            leiosOk(s.lookupEbClosure(w49Point(body(2)))),
            leiosOk(s.lookupEbClosure(w49Point(body(1)))),
            leiosOk(s.chainMark)
          ).tupled
        )
      yield
        assertEquals(first.map(_.appended), Right(golden.size.toLong))
        retry match
          case Left(HaskellImportError.TargetNotInSource(_, _)) => ()
          case other => fail(s"expected TargetNotInSource, got $other")
        // nothing was appended, so the chain stays checked
        assertEquals(kept._3, xyz.kd5ujc.scarab.storage.LeiosStore.ChainMark.Checked)
        // the target's endorser blocks as they were, the backup's not published
        assertEquals(kept._1.map(_.map(_._2)), Some(Vector(tx(0), tx(1))))
        assertEquals(kept._2, None)
        assert(!JFiles.exists(db.resolve("leios.import")), "no stage left")
    }
  }

  test("an endorser-block store of another version is refused before any block is stored") {
    import xyz.kd5ujc.scarab.storage.LeiosStoreError
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, rewriteFormat}
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 9))
      val run = config(haskell, db, previewSetup, previewChunk)
      copyDir(previewRoot, haskell)
      for
        // a first run stops before the chain's end, so that the second has blocks to store
        _ <- attempt(importing(run.copy(stopSlot = Some(golden(9).slot)), _ => IO.unit))
        before <- stored(db)
        _ <- IO.blocking(w49Db(haskell, body(2)))
        _ <- leiosStore(fsPath(db.resolve("leios"))).use_
        _ <- IO.blocking(rewriteFormat(fsPath(db.resolve("leios")), record))
        refused <- attempt(importing(run, _ => IO.unit))
        after <- stored(db)
      yield
        refused match
          case Left(
                HaskellImportError.Leios(
                  LeiosReferenceDb.Error.Store(LeiosStoreError.UnknownFormat(found))
                )
              ) =>
            assertEquals(found, record)
          case other => fail(s"expected the store's version to be refused, got $other")
        assert(before.nonEmpty && before.size < golden.size, before.size)
        assertEquals(after.map(_.ref), before.map(_.ref))
    }
  }

  test(
    "an endorser-block store of another version is refused by an import with no block to store"
  ) {
    import xyz.kd5ujc.scarab.storage.LeiosStoreError
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.rewriteFormat
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      val record = Bytes.wrap("SCRBLEIO".getBytes ++ Array[Byte](0, 0, 0, 9))
      val run = config(haskell, db, previewSetup, previewChunk)
      copyDir(previewRoot, haskell)
      for
        first <- attempt(importing(run, _ => IO.unit))
        _ <- leiosStore(fsPath(db.resolve("leios"))).use_
        _ <- IO.blocking(rewriteFormat(fsPath(db.resolve("leios")), record))
        refused <- attempt(importing(run, _ => IO.unit))
      yield
        assertEquals(first.map(_.appended), Right(golden.size.toLong))
        refused match
          case Left(
                HaskellImportError.Leios(
                  LeiosReferenceDb.Error.Store(LeiosStoreError.UnknownFormat(found))
                )
              ) =>
            assertEquals(found, record)
          case other => fail(s"expected the store's version to be refused, got $other")
    }
  }

  Vector(false, true).foreach { withLeios =>
    val source = if withLeios then "with a Leios database" else "without one"
    test(
      s"an import removes the mark that the chain was checked before it stores a block, $source"
    ) {
      import xyz.kd5ujc.scarab.storage.LeiosStore
      import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.{body, ok as leiosOk}
      tempDir.use { dir =>
        val haskell = dir.toNioPath.resolve("haskell")
        val db = dir.toNioPath.resolve("scala-db")
        val native = fsPath(db.resolve("leios"))
        val run = config(haskell, db, previewSetup, previewChunk)
        def mark = leiosStore(native).use(s => leiosOk(s.chainMark))
        for
          _ <- IO.blocking {
            copyDir(previewRoot, haskell)
            if withLeios then w49Db(haskell, body(2))
          }
          _ <- attempt(importing(run.copy(stopSlot = Some(golden(9).slot)), _ => IO.unit))
          _ <- leiosStore(native).use(s => leiosOk(s.markChain(LeiosStore.ChainMark.Checked)))
          // what the store holds each time the import reports the blocks it stored
          seen <- cats.effect.Ref.of[IO, Vector[LeiosStore.ChainMark]](Vector.empty)
          imported <- attempt(
            importing(run.copy(batch = 1), _ => mark.flatMap(m => seen.update(_ :+ m)))
          )
          marks <- seen.get
          after <- mark
        yield
          assertEquals(imported.map(_.leios.isDefined), Right(withLeios))
          assert(marks.nonEmpty)
          assertEquals(marks.distinct, Vector(LeiosStore.ChainMark.Unchecked))
          assertEquals(after, LeiosStore.ChainMark.Unchecked)
      }
    }
  }

  test("a database of another protocol magic is refused before anything is written") {
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      copyDir(previewRoot, haskell)
      JFiles.writeString(haskell.resolve("protocolMagicId"), "764824073")
      val db = dir.toNioPath.resolve("scala-db")
      attempt(
        importing(config(haskell, db, previewSetup, previewChunk), _ => IO.unit)
      ).map { r =>
        assertEquals(r.map(_ => ()), Left(HaskellImportError.MagicMismatch(764824073L, 2L)))
        assert(!JFiles.exists(db.resolve("immutable")), "the target must not be created")
      }
    }
  }

  test("a target whose snapshot was written under another reference build is left as it was") {
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      val content = FileLedgerSnapshots
        .verified(JFiles.readAllBytes(JPath.of("fixtures/snapshot-v10/eras/conway-730.bin")))
        .fold(e => fail(e.message), identity)
      val leios = ReferenceBuild.Leios.name.getBytes(java.nio.charset.StandardCharsets.US_ASCII)
      val written = SnapshotV10.recordedOf(content).fold(e => fail(e.message), _.length)
      val snapshot = FileLedgerSnapshots.closed(
        SnapshotV10.Magic ++ Array(leios.length.toByte) ++ leios ++
          content.drop(SnapshotV10.Magic.length + 1 + written)
      )
      val file = "snapshot-00000000000000000730-1.bin"
      def tree: Map[String, Vector[Byte]] =
        val walk = JFiles.walk(db)
        try
          walk.iterator.asScala
            .filter(JFiles.isRegularFile(_))
            .map(p => db.relativize(p).toString -> JFiles.readAllBytes(p).toVector)
            .toMap
        finally walk.close()
      JFiles.createDirectories(db.resolve("snapshots"))
      JFiles.write(db.resolve("snapshots").resolve(file), snapshot)
      JFiles.writeString(
        db.resolve(NetworkIdentityFile.FileName),
        previewSetup.identity.renderAs(FormatVersion.V6)
      )
      val before = tree
      attempt(importing(config(previewRoot, db, previewSetup, previewChunk), _ => IO.unit)).map {
        r =>
          assertEquals(
            r.map(_ => ()),
            Left(
              HaskellImportError.Target(
                StorageError.ReferenceBuildChanged(
                  cats.data.NonEmptyList.one(
                    RecordedSnapshot(
                      (fsPath(db) / "snapshots" / file).toString,
                      RecordedBuild.Known(ReferenceBuild.Leios)
                    )
                  ),
                  ReferenceBuild.Release11_1
                )
              )
            )
          )
          assertEquals(tree, before)
      }
    }
  }

  // the import records the Dijkstra genesis before the first block, so what it wrote stays 12.0's
  test("12.0 imports into a directory that holds only an unbound identity, and may go on with it") {
    val bound =
      previewSetup.identity.copy(dijkstraGenesis = Some(GenesisFileHash(Bytes(Vector.fill(32)(7)))))
    List(FormatVersion.V6, FormatVersion.V9).traverse_ { version =>
      tempDir.use { dir =>
        val db = dir.toNioPath.resolve("scala-db")
        JFiles.createDirectories(db)
        JFiles.writeString(
          db.resolve(NetworkIdentityFile.FileName),
          previewSetup.identity.copy(dijkstraGenesis = None).renderAs(version)
        )
        val request = config(previewRoot, db, previewSetup, previewChunk)
          .copy(identity = bound, build = ReferenceBuild.Release12_0)
        for
          first <- attempt(importing(request, _ => IO.unit))
          again <- attempt(importing(request, _ => IO.unit))
        yield
          assert(first.exists(_.appended > 0), first.toString)
          assert(again.isRight, again.toString)
          assertEquals(JFiles.readString(db.resolve(NetworkIdentityFile.FileName)), bound.render)
      }
    }
  }

  test("12.0 records nothing in a target whose source has no whole Leios database it can read") {
    import xyz.kd5ujc.scarab.storage.LeiosStoreSuite.body
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDbSuite.open
    val unbound = previewSetup.identity.copy(dijkstraGenesis = None)
    val bound = unbound.copy(dijkstraGenesis = Some(GenesisFileHash(Bytes(Vector.fill(32)(7)))))
    def ebs(file: JPath, columns: String): Unit =
      JFiles.delete(file)
      scala.util.Using.resource(open(fsPath(file)))(c =>
        scala.util.Using.resource(c.createStatement())(s =>
          val _ = s.executeUpdate(s"CREATE TABLE ebs ($columns)")
        )
      )
    def refused(change: JPath => Unit) = tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      val identity = db.resolve(NetworkIdentityFile.FileName)
      copyDir(previewRoot, haskell)
      w49Db(haskell, body(2))
      change(haskell.resolve("leios.imm.db"))
      JFiles.createDirectories(db)
      JFiles.writeString(identity, unbound.render)
      attempt(
        importing(
          config(haskell, db, previewSetup, previewChunk)
            .copy(identity = bound, build = ReferenceBuild.Release12_0),
          _ => IO.unit
        )
      ).map { result =>
        assertEquals(LeiosStoreSuite.listing(db), Vector(NetworkIdentityFile.FileName))
        assertEquals(JFiles.readString(identity), unbound.render)
        result
      }
    }
    for
      missing <- refused(JFiles.delete(_))
      schema <- refused(ebs(_, "slot INTEGER"))
      column <- refused(ebs(_, "txWritten BLOB"))
    yield
      missing match
        case Left(HaskellImportError.Leios(LeiosReferenceDb.Error.PartitionMissing(_))) => ()
        case other => fail(s"expected the missing partition to be refused, got $other")
      schema match
        case Left(HaskellImportError.Leios(_: LeiosReferenceDb.Error.UnsupportedSchema)) => ()
        case other => fail(s"expected the schema to be refused, got $other")
      column match
        case Left(
              HaskellImportError
                .Leios(LeiosReferenceDb.Error.Sql(LeiosReferenceDb.Partition.Immutable, _))
            ) =>
          ()
        case other => fail(s"expected the missing column to be refused, got $other")
  }

  test("11.1 and 11.2 import blocks where leios links to an empty directory, and leave the link") {
    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).traverse_ { build =>
      tempDir.use { dir =>
        val db = dir.toNioPath.resolve("scala-db")
        val disk = dir.toNioPath.resolve("disk")
        val leios = db.resolve("leios")
        for
          _ <- IO.blocking {
            JFiles.createDirectory(db)
            JFiles.createDirectory(disk)
            JFiles.writeString(
              db.resolve(NetworkIdentityFile.FileName),
              previewSetup.identity.render
            )
            JFiles.createSymbolicLink(leios, disk)
          }
          result <- attempt(
            importing(
              config(previewRoot, db, previewSetup, previewChunk).copy(build = build),
              _ => IO.unit
            )
          )
          linked <- IO.blocking(JFiles.isSymbolicLink(leios))
          made <- IO.blocking(LeiosStoreSuite.listing(disk))
        yield
          assertEquals(result.map(_.appended), Right(golden.size.toLong), build.name)
          assertEquals((linked, made), (true, Vector.empty), build.name)
      }
    }
  }

  test("no block is imported beside a store that an import cut short left aside") {
    import xyz.kd5ujc.scarab.storage.leios.LeiosReferenceDb
    val identity =
      previewSetup.identity.copy(dijkstraGenesis = Some(GenesisFileHash(Bytes(Vector.fill(32)(7)))))
    List(ReferenceBuild.Leios, ReferenceBuild.Release12_0).traverse_ { build =>
      tempDir.use { dir =>
        val db = dir.toNioPath.resolve("scala-db")
        val leios = db.resolve("leios")
        val root = RocksLeiosStore.importRoot(leios)
        for
          _ <- leiosStore(fsPath(leios)).use_
          _ <- IO.blocking {
            JFiles.writeString(db.resolve(NetworkIdentityFile.FileName), identity.render)
            JFiles.createDirectory(root)
            JFiles.move(leios, root.resolve("previous"))
          }
          before <- IO.blocking(fingerprint(db))
          result <- attempt(
            importing(
              config(previewRoot, db, previewSetup, previewChunk)
                .copy(identity = identity, build = build),
              _ => IO.unit
            )
          )
          after <- IO.blocking(fingerprint(db))
        yield
          assertEquals(
            result.void,
            Left(
              HaskellImportError.Leios(
                LeiosReferenceDb.Error.Store(LeiosStoreError.StageOccupied(fsPath(root)))
              )
            ),
            build.name
          )
          assertEquals(after, before, build.name)
      }
    }
  }

  // the node's configuration always names one under 12.0; a caller of the import need not
  test("12.0 without a Dijkstra genesis imports nothing, as it would not open the result") {
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      val request = config(previewRoot, db, previewSetup, previewChunk).copy(
        identity = previewSetup.identity.copy(dijkstraGenesis = None),
        build = ReferenceBuild.Release12_0
      )
      attempt(importing(request, _ => IO.unit)).map { result =>
        assertEquals(
          result.leftMap(_.message),
          Left(
            HaskellImportError
              .Target(StorageError.DijkstraGenesisNotConfigured(ReferenceBuild.Release12_0))
              .message
          )
        )
        assert(!JFiles.exists(db), "the target was made")
      }
    }
  }

  test("12.0 imports nothing into a database of another build's that is reached through a link") {
    val unbound = previewSetup.identity.copy(dijkstraGenesis = None)
    val bound = unbound.copy(dijkstraGenesis = Some(GenesisFileHash(Bytes(Vector.fill(32)(7)))))
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      val link = dir.toNioPath.resolve("link")
      val asked = config(previewRoot, db, previewSetup, previewChunk).copy(identity = unbound)
      def identityText = IO.blocking(JFiles.readString(db.resolve(NetworkIdentityFile.FileName)))
      for
        first <- attempt(importing(asked, _ => IO.unit))
        recorded <- identityText
        _ <- IO.blocking(JFiles.createSymbolicLink(link, db))
        through = asked
          .copy(db = fsPath(link), identity = bound, build = ReferenceBuild.Release12_0)
        refused <- attempt(importing(through, _ => IO.unit))
        kept <- identityText
      yield
        assert(first.exists(_.appended > 0), first.toString)
        assertEquals(
          refused.leftMap(_.message),
          Left(
            HaskellImportError
              .Target(
                StorageError
                  .DijkstraBindingNeedsConfirmation(db.toString, ReferenceBuild.Release12_0)
              )
              .message
          )
        )
        assertEquals(kept, recorded)
    }
  }

  /** Two directories and a link to the first of them, which the import is given. */
  private def linkedTo(dir: Path): IO[(JPath, JPath, JPath)] = IO.blocking {
    val root = dir.toNioPath
    val (owned, other) = (root.resolve("owned"), root.resolve("other"))
    JFiles.createDirectory(owned)
    JFiles.createDirectory(other)
    (owned, other, JFiles.createSymbolicLink(root.resolve("current"), owned))
  }

  // The import is held where it takes the lease, its path resolved: a tick runs it until nothing
  // else can go on. The link then names another directory.
  test("the import writes to the database it owns, whatever the link it was given names later") {
    tempDir.use { dir =>
      for
        (owned, other, link) <- linkedTo(dir)
        go <- Deferred[IO, Unit]
        held <- Deferred[IO, Unit]
        control <- TestControl.execute(
          for
            holding <- dbLocks
              .serialized(active => held.complete(()) *> go.get.as((active, ())))
              .start
            _ <- held.get
            result <- attempt(
              importing(config(previewRoot, link, previewSetup, previewChunk), _ => IO.unit)
            )
            _ <- holding.joinWithNever
          yield result
        )
        _ <- control.tick
        waiting <- control.results
        _ <- IO.blocking {
          JFiles.delete(link)
          JFiles.createSymbolicLink(link, other)
        }
        _ <- go.complete(())
        _ <- control.tickAll
        results <- control.results
        written <- IO.blocking(
          (JFiles.exists(owned.resolve("immutable")), JFiles.exists(other.resolve("immutable")))
        )
      yield
        assertEquals(waiting, None)
        assert(results.exists(_.fold(false, _ => false, _.isRight)), results.toString)
        assertEquals(written, (true, false))
    }
  }

  test("blocks without an identity are refused behind a link, as they are without one") {
    tempDir.use { dir =>
      for
        (owned, _, link) <- linkedTo(dir)
        first <- attempt(
          importing(config(previewRoot, owned, previewSetup, previewChunk), _ => IO.unit)
        )
        _ <- IO.blocking(JFiles.delete(owned.resolve(NetworkIdentityFile.FileName)))
        results <- List(owned, link).traverse(db =>
          attempt(importing(config(previewRoot, db, previewSetup, previewChunk), _ => IO.unit))
        )
      yield
        assert(first.isRight, first.toString)
        results.foreach {
          case Left(HaskellImportError.Target(_: StorageError.MissingIdentityNeedsConfirmation)) =>
            ()
          case other => fail(s"not refused as a database without an identity: $other")
        }
    }
  }

  test("a database whose first block names another genesis is refused") {
    tempDir.use { dir =>
      val db = dir.toNioPath.resolve("scala-db")
      val other =
        previewSetup.identity.copy(byronGenesis = Some(Bytes.fromArray(Array.fill(32)(9.toByte))))
      val cfg = config(previewRoot, db, previewSetup, previewChunk).copy(identity = other)
      attempt(importing(cfg, _ => IO.unit)).map {
        case Left(HaskellImportError.ForeignGenesis(found, _)) =>
          assertEquals(found, "no predecessor")
        case other => fail(s"expected ForeignGenesis, got $other")
      }
    }
  }

  test("a corrupt finished chunk is a typed error; the newest chunk is cut back instead") {
    tempDir.use { dir =>
      // The newest chunk (2) lost the end of its last block and has a torn secondary entry.
      val tornNewest = dir.toNioPath.resolve("torn-newest")
      copyDir(previewRoot, tornNewest)
      val chunk2 = tornNewest.resolve("immutable/00002.chunk")
      val data2 = JFiles.readAllBytes(chunk2)
      JFiles.write(chunk2, data2.take(data2.length - 100))
      val sec2 = tornNewest.resolve("immutable/00002.secondary")
      JFiles.write(sec2, JFiles.readAllBytes(sec2) ++ Array.fill(28)(0x55.toByte))
      val dbA = dir.toNioPath.resolve("db-a")
      val before = fingerprint(tornNewest)

      // A finished chunk (1) lost its last bytes.
      val damaged = dir.toNioPath.resolve("damaged")
      copyDir(previewRoot, damaged)
      val chunk1 = damaged.resolve("immutable/00001.chunk")
      val data1 = JFiles.readAllBytes(chunk1)
      JFiles.write(chunk1, data1.take(data1.length - 100))
      val dbB = dir.toNioPath.resolve("db-b")
      for
        a <- attempt(
          importing(config(tornNewest, dbA, previewSetup, previewChunk), _ => IO.unit)
        )
        report = a.fold(e => fail(e.message), identity)
        // Every block of chunks 0 and 1, and those of chunk 2 before the cut.
        inChunks01 = golden.count(_.slot < 2 * 4320L)
        _ = assertEquals(report.appended, golden.size - 1L)
        _ = assert(report.appended > inChunks01)
        _ = assertEquals(report.truncation.map(_._1.value), Some(2))
        _ = assertEquals(report.truncation.map(_._2.entries), Some(1))
        _ = assertEquals(fingerprint(tornNewest), before, "the source must not be repaired")
        b <- attempt(
          importing(config(damaged, dbB, previewSetup, previewChunk), _ => IO.unit)
        )
      yield b match
        case Left(HaskellImportError.Source(HaskellImmutableError.Invalid(c, _))) =>
          assertEquals(c.value, 1)
        case other => fail(s"expected a typed chunk fault, got $other")
    }
  }

  test("a missing chunk in the middle is a typed error") {
    tempDir.use { dir =>
      val gap = dir.toNioPath.resolve("gap")
      copyDir(previewRoot, gap)
      List("chunk", "primary", "secondary").foreach(e =>
        JFiles.delete(gap.resolve(s"immutable/00001.$e"))
      )
      attemptRead(
        HaskellImmutableReader[IO](
          fsPath(gap.resolve("immutable")),
          previewChunk,
          ReferenceBuild.Leios
        )
          .blocks()
          .compile
          .toVector
      ).map { r =>
        assertEquals(
          r.map(_ => ()).left.map(_.message),
          Left(HaskellImmutableError.ChunkGap(ChunkNo.of(1).get, ChunkNo.of(2).get).message)
        )
      }
    }
  }

  // ---- Byron epoch-boundary blocks (built by the upstream encoding rules) ----

  private val erasSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(JPath.of("fixtures/eras/genesis"))
      .fold(e => fail(e.message), identity)
  private val erasChunk = ChunkSlots
    .fromSecurityParam(erasSetup.geometry.k.toLong)
    .getOrElse(fail("chunk size"))
  private val erasRaw: Vector[Bytes] =
    JFiles
      .readAllLines(JPath.of("fixtures/eras/blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))

  private val erasItems: Vector[Item] = erasRaw.map { raw =>
    val block = Block
      .decode(raw, erasSetup.geometry.byron.epochSlots)
      .fold(e => fail(e.message), identity)
    val h = block.header
    val position =
      if h.isBoundary then BlockPosition.Ebb((h.slot / erasSetup.geometry.byron.epochSlots).toLong)
      else BlockPosition.Regular(h.slot.toLong)
    val at = raw.toArray.indexOfSlice(h.raw.toArray)
    // Byron header hashes are over a wrapper, so only the Shelley-based header slice is recorded.
    val (offset, size) =
      if at >= 0 && h.hash == xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(h.raw) then
        (at, h.raw.size)
      else (0, 0)
    Item(position, raw.toArray, h.hash, offset, size)
  }

  test("a Byron-to-Conway database: the epoch-boundary block is read, flagged and imported") {
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      write(haskell, erasSetup.identity.magic, erasChunk, erasItems)
      val db = dir.toNioPath.resolve("scala-db")
      for
        read <- attemptRead(
          HaskellImmutableReader[IO](
            fsPath(haskell.resolve("immutable")),
            erasChunk,
            ReferenceBuild.Leios
          )
            .blocks()
            .compile
            .toVector
        )
        blocks = read.fold(e => fail(e.message), identity)
        _ = assertEquals(blocks.map(_.bytes), erasRaw)
        _ = assert(blocks.head.isEbb, "epoch 0 starts with its boundary block")
        _ = assertEquals(blocks.head.position, BlockPosition.Ebb(0L))
        _ = assertEquals(
          blocks.count(_.isEbb),
          erasItems.count(_.position.isInstanceOf[BlockPosition.Ebb])
        )
        r <- attempt(importing(config(haskell, db, erasSetup, erasChunk), _ => IO.unit))
        report = r.fold(e => fail(e.message), identity)
        _ = assertEquals(report.appended, erasRaw.size.toLong)
        out <- stored(db)
        found <- foundInIndex(db, blocks)
        (refs, others) = found
      yield
        assertEquals(out.map(_.raw), erasRaw)
        assert(out.head.ref.boundary)
        assertEquals(out.count(_.ref.boundary), blocks.count(_.isEbb))
        // a boundary block and the main block of its slot are each found as the reference's
        // index tells them apart
        assertEquals(refs.map(_.map(r => (r.slot, r.hash, r.boundary))), indexed(blocks))
        assertEquals(others.flatten, Vector.empty[BlockRef])
    }
  }

  /** The first Shelley block of `fixtures/eras`, its header numbered 1 at `slot` after `prev`. Its
    * signature no longer holds, which the import does not check.
    */
  private def shelleyAfter(prev: Bytes, slot: Long): Item =
    import xyz.kd5ujc.scarab.codec.{Cbor, Node, Value}
    import xyz.kd5ujc.scarab.protocol.Era
    def encoded(v: Value): Bytes = Cbor.encode(v).fold(e => fail(e.message), identity)
    def items(node: Node): Vector[Node] = node.value match
      case Value.Arr(xs) => xs.toVector
      case other         => fail(s"expected an array, got $other")
    // every array here has fewer than 24 items
    def array(parts: Vector[Bytes]): Bytes =
      parts.foldLeft(Bytes.wrap(Array((0x80 + parts.size).toByte)))(_ ++ _)
    val raw = erasRaw
      .find(Block.decode(_, erasSetup.geometry.byron.epochSlots).exists(_.era == Era.Shelley))
      .getOrElse(fail("no Shelley block"))
    val envelope = items(
      Cbor.decode(raw, Cbor.Limits.Unbounded).fold(e => fail(e.message), identity)
    )
    val block = items(envelope(1))
    val header = items(block(0))
    val body = Vector(Value.UInt(1), Value.UInt(slot), Value.ByteString(prev)).map(encoded) ++
      items(header(0)).drop(3).map(_.original)
    val changed = array(array(body) +: header.drop(1).map(_.original))
    val bytes =
      array(Vector(envelope(0).original, array(changed +: block.drop(1).map(_.original)))).toArray
    Item(
      BlockPosition.Regular(slot),
      bytes,
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(changed),
      bytes.indexOfSlice(changed.toArray),
      changed.size
    )

  test("a Shelley block in the slot of the boundary block before it is refused") {
    // the slot advances from Byron to Shelley (`HardFork/Combinator/Block.hs:248-277`,
    // ouroboros-consensus 82ecba32); the Byron block of that slot in the database above is imported
    val boundary = erasItems.head
    assertEquals(boundary.position, BlockPosition.Ebb(0L))
    def imported(slot: Long): IO[(Either[HaskellImportError, Long], Int)] = tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      val db = dir.toNioPath.resolve("scala-db")
      write(
        haskell,
        erasSetup.identity.magic,
        erasChunk,
        Vector(boundary, shelleyAfter(boundary.hash, slot))
      )
      for
        result <- attempt(importing(config(haskell, db, erasSetup, erasChunk), _ => IO.unit))
        held <- stored(db)
      yield (result.map(_.appended), held.size)
    }
    for
      shared <- imported(0)
      later <- imported(1)
    yield
      assertEquals(shared, (Left(HaskellImportError.SlotTooEarly(0, 1)), 1))
      assertEquals(later, (Right(2L), 2))
  }

  test("a Dijkstra block is refused before it is stored under a release build") {
    import xyz.kd5ujc.scarab.codec.{Cbor, Value}
    import xyz.kd5ujc.scarab.crypto.Blake2b
    import xyz.kd5ujc.scarab.ledger.{DecoderVersion, Header}
    import xyz.kd5ujc.scarab.protocol.Era

    def encoded(v: Value): Bytes =
      Cbor.encode(v).fold(e => fail(e.message), identity)
    val conwayHex = JFiles
      .readAllLines(JPath.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val root = Cbor.decode(conwayRaw, Cbor.Limits.Unbounded).fold(e => fail(e.message), identity)
    val conwayHeader = root.value match
      case Value.Arr(xs) =>
        xs(1).value match
          case Value.Arr(ps) => ps(0)
          case other         => fail(s"expected block array, got $other")
      case other => fail(s"expected envelope array, got $other")
    val headerParts = conwayHeader.value match
      case Value.Arr(ps) => ps
      case other         => fail(s"expected header array, got $other")
    val bodyNodes = headerParts(0).value match
      case Value.Arr(ns) => ns
      case other         => fail(s"expected header body array, got $other")

    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).traverse_ { build =>
      val bodyBytes =
        if build == ReferenceBuild.Release11_1 then Bytes.fromHex("84f680f6f6").toOption.get
        else Bytes.fromHex("8380f6f6").toOption.get
      val slotNode = encoded(Value.UInt(10))
      val sizeNode = encoded(Value.UInt(bodyBytes.size))
      val hashNode = encoded(Value.ByteString(Blake2b.hash256.hash(bodyBytes)))
      val hBytes = Bytes.wrap(Array(0x82.toByte, 0x8a.toByte)) ++
        (Vector(bodyNodes(0).original, slotNode) ++ bodyNodes.slice(2, 6).map(_.original) ++
          Vector(sizeNode, hashNode) ++ bodyNodes.drop(8).map(_.original))
          .foldLeft(Bytes.empty)(_ ++ _) ++
        headerParts(1).original
      val h = Header
        .fromRaw(Era.Dijkstra, hBytes, DecoderVersion.of(Era.Dijkstra), build)
        .fold(e => fail(e.message), identity)
      val raw = Bytes.wrap(Array(0x82.toByte, 0x08.toByte, 0x82.toByte)) ++ hBytes ++ bodyBytes
      val item = Item(
        BlockPosition.Regular(h.slot.toLong),
        raw.toArray,
        h.hash,
        raw.toArray.indexOfSlice(h.raw.toArray),
        h.raw.size
      )
      tempDir.use { dir =>
        val haskell = dir.toNioPath.resolve("haskell")
        write(haskell, erasSetup.identity.magic, erasChunk, Vector(item))
        val db = dir.toNioPath.resolve("scala-db")
        attempt(
          importing(config(haskell, db, erasSetup, erasChunk).copy(build = build), _ => IO.unit)
        ).flatMap { r =>
          assertEquals(
            r.map(_ => ()),
            Left(HaskellImportError.EraNotYet(h.slot.toLong, DijkstraNotYet.Rules)),
            build.name
          )
          stored(db).map(blocks => assertEquals(blocks, Vector.empty))
        }
      }
    }
  }

  private val dijkstraSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Leios)(JPath.of("fixtures/dijkstra-devnet-w49/genesis"))
      .fold(e => fail(e.message), identity)
  private val dijkstraChunk = ChunkSlots
    .fromSecurityParam(dijkstraSetup.geometry.k.toLong)
    .getOrElse(fail("chunk size"))

  /** The devnet chain of `fixtures/dijkstra-devnet-w49` (rc-2026w49, whose Dijkstra headers' hashes
    * the Leios build computes): Conway blocks, then Dijkstra blocks.
    */
  private val dijkstraRaw: Vector[Bytes] =
    JFiles
      .readAllLines(JPath.of("fixtures/dijkstra-devnet-w49/blocks.tsv"))
      .asScala
      .toVector
      .drop(1)
      .map(_.split('\t')(4))
      .map(hex => Bytes.fromHex(hex).fold(e => fail(e.message), identity))

  test(
    "under leios-rc-2026w51 a chain into Dijkstra is stored whole, its Dijkstra blocks checked and kept as they are"
  ) {
    val items = dijkstraRaw.map { raw =>
      val h = Block
        .decode(raw, dijkstraSetup.geometry.byron.epochSlots)
        .fold(e => fail(e.message), identity)
        .header
      Item(
        BlockPosition.Regular(h.slot.toLong),
        raw.toArray,
        h.hash,
        raw.toArray.indexOfSlice(h.raw.toArray),
        h.raw.size
      )
    }
    val dijkstra = dijkstraRaw.count(raw =>
      Block
        .decode(raw, dijkstraSetup.geometry.byron.epochSlots)
        .exists(_.isInstanceOf[Block.Dijkstra])
    )
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      write(haskell, dijkstraSetup.identity.magic, dijkstraChunk, items)
      val db = dir.toNioPath.resolve("scala-db")
      val leios = config(haskell, db, dijkstraSetup, dijkstraChunk)
        .copy(build = ReferenceBuild.Leios)
      for
        r <- attempt(importing(leios, _ => IO.unit))
        report = r.fold(e => fail(e.message), identity)
        out <- stored(db)
      yield
        assert(dijkstra > 1, "the devnet chain enters Dijkstra")
        assertEquals(report.appended, dijkstraRaw.size.toLong)
        assertEquals(out.map(_.raw), dijkstraRaw)
    }
  }

  test("only the Leios testnet's build and 12.0 store Dijkstra blocks") {
    assertEquals(
      ReferenceBuild.values.toVector.filter(HaskellImport.storesDijkstra),
      Vector(ReferenceBuild.Leios, ReferenceBuild.Release12_0)
    )
  }

  test("a block missing from the source breaks the chain link, typed") {
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      write(haskell, erasSetup.identity.magic, erasChunk, erasItems.patch(10, Nil, 1))
      val db = dir.toNioPath.resolve("scala-db")
      attempt(importing(config(haskell, db, erasSetup, erasChunk), _ => IO.unit)).map {
        case Left(HaskellImportError.BrokenLink(_, _, _))      => ()
        case Left(HaskellImportError.BlockNumberJump(_, _, _)) => ()
        case other => fail(s"expected a broken link, got $other")
      }
    }
  }

  // a Praos header below version 12 is `RecD` under every build, rc-2026w50's Leios build among them
  // (`Cardano/Protocol/Praos/BlockHeader.hs:207-248`, cardano-ledger df9c5805): indefinite, it is refused alike
  test("importing an indefinite Conway header is refused under every build") {
    import xyz.kd5ujc.scarab.codec.{Cbor, Value}
    import xyz.kd5ujc.scarab.ledger.{ChainError, DecodeField, LedgerDecodeError}
    val conwayHex = JFiles
      .readAllLines(JPath.of("fixtures/preview/conway.hex"))
      .asScala
      .find(_.nonEmpty)
      .getOrElse(fail("missing conway fixture"))
    val conwayRaw = Bytes.fromHex(conwayHex).fold(e => fail(e.message), identity)
    val root = Cbor.decode(conwayRaw, Cbor.Limits.Unbounded).fold(e => fail(e.message), identity)
    val headerNode = root.value match
      case Value.Arr(xs) =>
        xs(1).value match
          case Value.Arr(ps) => ps(0)
          case other         => fail(s"expected block array, got $other")
      case other => fail(s"expected envelope array, got $other")
    val headerParts = headerNode.value match
      case Value.Arr(ps) => ps
      case other         => fail(s"expected header array, got $other")
    val bodyNodes = headerParts(0).value match
      case Value.Arr(ns) => ns
      case other         => fail(s"expected header body array, got $other")
    val indefStart = Bytes.wrap(Array(0x9f.toByte))
    val indefBreak = Bytes.wrap(Array(0xff.toByte))
    val slot10 = Cbor.encode(Value.UInt(10)).fold(e => fail(e.message), identity)
    val indefHeader = indefStart ++ indefStart ++
      (Vector(bodyNodes(0).original, slot10) ++ bodyNodes.drop(2).map(_.original))
        .foldLeft(Bytes.empty)(_ ++ _) ++ indefBreak ++
      headerParts(1).original ++ indefBreak
    val slice = conwayRaw.toArray
    val headerBytes = headerNode.original.toArray
    val headerStart = slice.indexOfSlice(headerBytes)
    assert(headerStart >= 0)
    val conwayIndef = Bytes.wrap(slice.take(headerStart)) ++ indefHeader ++
      Bytes.wrap(slice.drop(headerStart + headerBytes.length))
    // no build decodes the block, so its header's identity is taken from the bytes: the slot
    // written above, the hash of the header as written and the original's predecessor
    val original = Block
      .decode(conwayRaw, previewSetup.geometry.byron.epochSlots)
      .fold(e => fail(e.message), identity)
      .header
    val item = Item(
      BlockPosition.Regular(10L),
      conwayIndef.toArray,
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(indefHeader),
      conwayIndef.toArray.indexOfSlice(indefHeader.toArray),
      indefHeader.size
    )
    tempDir.use { dir =>
      val haskell = dir.toNioPath.resolve("haskell")
      write(haskell, previewSetup.identity.magic, previewChunk, Vector(item))
      val base = config(haskell, dir.toNioPath.resolve("db-leios"), previewSetup, previewChunk)
        .copy(identity =
          previewSetup.identity.copy(
            byronGenesis = original.prevHash,
            dijkstraGenesis = Some(GenesisFileHash(Bytes(Vector.fill(32)(7))))
          )
        )
      ReferenceBuild.values.toVector.traverse_ { build =>
        attempt(
          importing(
            base.copy(db = fsPath(dir.toNioPath.resolve(s"db-$build")), build = build),
            _ => IO.unit
          )
        ).map(r =>
          assertEquals(
            r,
            Left(
              HaskellImportError.Undecodable(
                10L,
                ChainError.Decode(
                  DecodeField.Header,
                  LedgerDecodeError.IndefiniteLength(DecodeField.Header)
                )
              )
            ),
            s"$build"
          )
        )
      }
    }
  }
