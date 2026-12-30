// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, ExitCode, IO, Ref, Resource}
import cats.effect.std.Queue
import cats.mtl.{Ask, Handle, Raise, Stateful}
import cats.syntax.all.*
import fs2.io.file.Path as FsPath
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{Anchor, BlockRef, FollowerEvents, VolatileChain}
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, MirrorState}
import xyz.kd5ujc.scarab.ledger.{Block, Header, NodeError, PeerError, StorageError, TxIn, TxOut}
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.assertions.Assertions
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.plutus.PlutusBackend
import xyz.kd5ujc.scarab.protocol.{ChainSync, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{
  AdmittedDatabase,
  RocksUtxoStore,
  SnapshotCheck,
  SnapshotFormat,
  SnapshotPolicy,
  SnapshotV10,
  StorageEvent,
  StorageEvents,
  StorageTestKit,
  UtxoBacking,
  UtxoStore
}
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** Regression tests for #1156: a torn `db/utxo/live` RocksDB directory (such as a zero-length
  * `CURRENT` or a `CURRENT` naming a missing manifest) must not prevent node start-up from opening
  * the store and restoring its snapshot, while symlinked `utxo` / `utxo/live` paths are refused and
  * nested symlinks are never followed.
  */
final class TornUtxoLiveStartupSuite extends munit.CatsEffectSuite with FailsOnUncaught:
  private given Assertions[IO] = Assertions.noop[IO]
  override def munitIOTimeout: Duration = 3.minutes

  private val fixtures = Path.of("fixtures/eras")

  private lazy val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixtures.resolve("genesis"))
      .fold(e => fail(e.message), identity)

  private lazy val raws: Vector[Bytes] =
    Files
      .readAllLines(fixtures.resolve("blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))

  private lazy val headers: Vector[Header] =
    raws.map(Block.decode(_, setup.geometry.byron.epochSlots).fold(e => fail(e.message), _.header))

  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())
  private given SnapshotFormat[IO, MirrorState] =
    SnapshotV10.format[IO](SnapshotCheck.Full, ReferenceLayout.Release11_1)

  private def optionsFor(
      db: Path,
      utxoStore: Option[String] = None,
      build: ReferenceBuild = ReferenceBuild.Default
  ): Main.Options =
    Main.Options(
      genesisDir = Some(fixtures.resolve("genesis")),
      peers = Nil,
      seconds = Some(1L),
      query = QueryListen.Off,
      db = Some(db),
      utxoStore = utxoStore,
      utxoCacheMb = 8,
      utxoWarmMb = Some(0),
      referenceBuild = build
    )

  /** `Main.utxoBacking` of the database the options name, admitted to their build. */
  private def backingOf(options: Main.Options)(using Handle[IO, NodeError]) =
    Resource
      .eval(
        options.db.traverse(db =>
          AdmittedDatabase.admit[IO](
            FsPath.fromNioPath(db),
            AdmittedDatabase
              .Request(None, setup.geometry.byron.epochSlots, options.referenceBuild)
          )
        )
      )
      .flatMap(Main.utxoBacking(options, _))

  private def storageConfig: StorageTestKit.Opening =
    StorageTestKit.Opening(
      snapshotPolicy = SnapshotPolicy.EverySlots(60),
      keepSnapshots = 4,
      chunkSlots = 100,
      byronEpochSlots = setup.geometry.byron.epochSlots,
      progressEvery = 100,
      referenceBuild = ReferenceBuild.Release11_1
    )

  private def runAllow[A](body: Handle[IO, NodeError] ?=> IO[A]): IO[Either[NodeError, A]] =
    Handle
      .allow[NodeError](body.map(Right(_)))
      .rescue(err => IO.pure(Left(err)))

  /** Populate `dir` with real Byron-through-Shelley blocks so a ledger snapshot and its RocksDB
    * UTxO checkpoint are written, then close the database cleanly and return the snapshot anchor
    * and materialized immutable UTxO set.
    */
  private def populateWithSnapshot(dir: FsPath): IO[(BlockRef, Map[TxIn, TxOut])] =
    val nio = dir.toNioPath
    val count = 500
    val noEvents: FollowerEvents[IO] = _ => IO.unit
    val bodies = headers.map(_.hash).zip(raws).toMap
    for
      log <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
      events: StorageEvents[IO] = e => log.update(_ :+ e)
      result <- runAllow {
        backingOf(optionsFor(nio)).use { case (store, _, checkpoints) =>
          val cp = checkpoints.getOrElse(fail("expected checkpoints path for rocksdb backing"))
          val backing = new UtxoBacking[IO, MirrorState](store, cp)
          val rules = MirrorRules[IO](
            setup.praos,
            setup.globals,
            setup.byronRules,
            setup.handOver,
            setup.byronHistory,
            PlutusBackend.default,
            utxoStore = Some(store)
          )
          StorageTestKit
            .opened[IO, MirrorState](
              dir,
              storageConfig,
              rules,
              setup.mirrorStart,
              events,
              backing,
              _ => IO.unit
            )(ReceivedBlockRecovery.startUp(setup.geometry.byron.epochSlots))
            .use { recovered =>
              for
                chainRef <- Ref.of[IO, VolatileChain[MirrorState]](
                  VolatileChain(
                    setup.geometry.k.toInt,
                    Anchor(recovered.anchor, recovered.state),
                    Vector.empty,
                    setup.origin
                  )
                )
                given Stateful[IO, VolatileChain[MirrorState]] = RefStateful(chainRef)
                queue <- Queue.unbounded[IO, SyncEvent]
                _ <- (0 until count).toList.traverse_(i =>
                  queue.offer(SyncEvent.RollForward(headers(i), ChainSync.Tip.Origin))
                )
                done <- Deferred[IO, Unit]
                peer = new WorkerTesting.Scripted[IO]:
                  def intersect(candidates: Vector[ChainSync.Point])(using Raise[IO, PeerError]) =
                    IO.pure(candidates.headOption)
                  def next(using Raise[IO, PeerError]) = queue.tryTake.flatMap {
                    case Some(event) => IO.pure(event)
                    case None        => done.complete(()) *> IO.never[SyncEvent]
                  }
                  def fetch(header: Header)(using Raise[IO, PeerError]) =
                    IO.pure(bodies(header.hash))
                follower <- Follower.create[IO, MirrorState](
                  rules,
                  noEvents,
                  setup.geometry,
                  persistence = Some(recovered.persistence)
                )
                _ <- WorkerTesting
                  .pool(follower)
                  .flatMap(blocks => WorkerTesting.follow(follower, blocks, peer, done.get))
                  .timeout(60.seconds)
                _ <- recovered.copied.timeout(60.seconds)
                _ <- recovered.snapshotsWritten.timeout(60.seconds)
                chain <- chainRef.get
                utxo <- UtxoStore.materialize(store, chain.anchor.state.utxo)
              yield (chain.anchor.block, utxo)
            }
        }
      }
      (anchorOpt, utxo) = result.fold(e => fail(e.message), identity)
      anchor = anchorOpt.getOrElse(fail("expected non-origin anchor after following 500 blocks"))
      _ <- IO(assert(utxo.nonEmpty, "expected non-empty UTxO set in Shelley era"))
      snaps <- IO.blocking {
        val snapDir = nio.resolve("snapshots")
        if Files.isDirectory(snapDir) then
          val s = Files.list(snapDir)
          try s.iterator.asScala.filter(_.getFileName.toString.endsWith(".bin")).toList
          finally s.close()
        else Nil
      }
      _ <- IO(assert(snaps.nonEmpty, "expected at least one snapshot on disk"))
    yield (anchor, utxo)

  /** Reopen an existing database through `Main.utxoBacking` + `ChainStorage.open` and return the
    * restored snapshot anchor, materialized UTxO set, and recorded storage events.
    */
  private def reopenViaMain(
      dir: FsPath,
      build: ReferenceBuild = ReferenceBuild.Default
  ): IO[(Option[BlockRef], Map[TxIn, TxOut], Vector[StorageEvent])] =
    val nio = dir.toNioPath
    for
      log <- Ref.of[IO, Vector[StorageEvent]](Vector.empty)
      events: StorageEvents[IO] = e => log.update(_ :+ e)
      result <- runAllow {
        backingOf(optionsFor(nio, build = build)).use { case (store, _, checkpoints) =>
          val cp = checkpoints.getOrElse(fail("expected checkpoints path for rocksdb backing"))
          val backing = new UtxoBacking[IO, MirrorState](store, cp)
          val rules = MirrorRules[IO](
            setup.praos,
            setup.globals,
            setup.byronRules,
            setup.handOver,
            setup.byronHistory,
            PlutusBackend.default,
            utxoStore = Some(store)
          )
          StorageTestKit
            .opened[IO, MirrorState](
              dir,
              storageConfig,
              rules,
              setup.mirrorStart,
              events,
              backing,
              _ => IO.unit
            )(ReceivedBlockRecovery.startUp(setup.geometry.byron.epochSlots))
            .use { recovered =>
              UtxoStore
                .materialize(store, recovered.state.utxo)
                .map(utxo => (recovered.anchor, utxo))
            }
        }
      }
      (anchor, utxo) = result.fold(e => fail(e.message), identity)
      seen <- log.get
    yield (anchor, utxo, seen)

  test(
    "torn utxo/live with zero-length CURRENT or missing manifest recovers and restores snapshot"
  ) {
    StorageTestKit.tempDir.use { dir =>
      val live = dir.toNioPath.resolve("utxo").resolve("live")
      val current = live.resolve("CURRENT")
      val tornCases: List[(String, Array[Byte])] = List(
        "zero-length CURRENT" -> Array.emptyByteArray,
        "CURRENT naming a missing manifest" ->
          "MANIFEST-999999\n".getBytes(StandardCharsets.UTF_8)
      )
      for
        (expectedAnchor, expectedUtxo) <- populateWithSnapshot(dir)
        _ <- tornCases.traverse_ { case (label, currentBytes) =>
          for
            // Leave `utxo/live` in the torn state and prove raw `RocksUtxoStore.resource` fails.
            _ <- IO.blocking(Files.write(current, currentBytes))
            rawOpen <- runAllow(
              RocksUtxoStore.resource[IO](FsPath.fromNioPath(live), 8L * 1024 * 1024).use_
            )
            _ = rawOpen match
              case Left(_: StorageError.Io) => ()
              case other =>
                fail(
                  s"$label: expected raw RocksUtxoStore.resource to fail with StorageError.Io, got $other"
                )
            // Opening through `Main.utxoBacking` clears `utxo/live` and restores the snapshot cleanly.
            (anchor, utxo, events) <- reopenViaMain(dir)
            restored = events.collect { case StorageEvent.SnapshotRestored(_, a) => a }
          yield
            assertEquals(anchor, Some(expectedAnchor), label)
            assertEquals(utxo, expectedUtxo, label)
            assertEquals(restored, Vector(Some(expectedAnchor)), label)
        }
      yield ()
    }
  }

  private def leiosConfigFile(dir: Path): IO[Path] =
    IO.blocking {
      val genesis = Path.of("fixtures", "dijkstra-devnet-w49", "genesis").toAbsolutePath
      val source = Files.readString(genesis.resolve("config.json"))
      val config = io.circe.parser
        .parse(source)
        .flatMap(_.asObject.toRight(new IllegalArgumentException("not an object")))
        .fold(e => fail(e.toString), identity)
      val rewritten = io.circe.Json
        .fromJsonObject(
          config.toList.foldLeft(config) { case (obj, (key, value)) =>
            if key.endsWith("GenesisFile") then
              value.asString.fold(obj)(file =>
                obj.add(key, io.circe.Json.fromString(genesis.resolve(file).toString))
              )
            else obj
          }
        )
        .noSpaces
      val file = dir.resolve("leios-config.json")
      Files.writeString(file, rewritten)
      file
    }

  test("Main.run follow recovers from torn utxo/live across 11.1, 11.2 and Leios builds") {
    StorageTestKit.tempDir.use { dir =>
      val root = dir.toNioPath
      for
        leiosConfig <- leiosConfigFile(root)
        builds = List(
          ("11.1", List("--genesis-dir", "fixtures/eras/genesis")),
          ("11.2", List("--genesis-dir", "fixtures/eras/genesis")),
          ("leios-rc-2026w51", List("--config", leiosConfig.toString))
        )
        _ <- builds.traverse_ { case (build, setupFlags) =>
          val db = root.resolve(s"db-$build")
          val current = db.resolve("utxo").resolve("live").resolve("CURRENT")
          val checkpoints = db.resolve("utxo").resolve("checkpoints")
          val sentinel = checkpoints.resolve("sentinel.txt")
          val args = List("follow") ++ setupFlags ++ List(
            "--db",
            db.toString,
            "--peer",
            "127.0.0.1:1",
            "--query-listen",
            "off",
            "--seconds",
            "1",
            "--reference-build",
            build
          )
          for
            initial <- Main.run(args)
            _ = assertEquals(initial, ExitCode.Success, s"$build initial start")
            _ <- IO.blocking {
              Files.createDirectories(checkpoints)
              Files.writeString(sentinel, "keep-me")
              Files.write(current, Array.emptyByteArray)
            }
            afterZero <- Main.run(args)
            _ = assertEquals(afterZero, ExitCode.Success, s"$build after zero-length CURRENT")
            keptAfterZero <- IO.blocking(Files.readString(sentinel))
            _ = assertEquals(keptAfterZero, "keep-me", s"$build sentinel after zero-length CURRENT")
            _ <- IO.blocking(Files.writeString(current, "MANIFEST-999999\n"))
            afterMissing <- Main.run(args)
            _ = assertEquals(afterMissing, ExitCode.Success, s"$build after missing manifest")
            keptAfterMissing <- IO.blocking(Files.readString(sentinel))
            _ = assertEquals(
              keptAfterMissing,
              "keep-me",
              s"$build sentinel after missing manifest"
            )
          yield ()
        }
      yield ()
    }
  }

  test("clearLiveUtxo is a no-op when db, utxo, or live is absent") {
    StorageTestKit.tempDir.use { dir =>
      val missingDb = dir.toNioPath.resolve("does-not-exist")
      val dbWithoutUtxo = dir.toNioPath.resolve("no-utxo")
      val dbWithoutLive = dir.toNioPath.resolve("no-live")
      for
        _ <- IO.blocking {
          Files.createDirectories(dbWithoutUtxo)
          Files.createDirectories(dbWithoutLive.resolve("utxo"))
        }
        r1 <- runAllow(Main.clearLiveUtxo[IO](missingDb))
        r2 <- runAllow(Main.clearLiveUtxo[IO](dbWithoutUtxo))
        r3 <- runAllow(Main.clearLiveUtxo[IO](dbWithoutLive))
      yield
        assertEquals(r1, Right(()))
        assertEquals(r2, Right(()))
        assertEquals(r3, Right(()))
    }
  }

  test("clearLiveUtxo refuses symlinked utxo or utxo/live and never touches their targets") {
    StorageTestKit.tempDir.use { dir =>
      val root = dir.toNioPath
      val outside = root.resolve("outside")
      val outsideLive = outside.resolve("live")
      val outsideFile = outsideLive.resolve("keep.txt")
      val dbSymUtxo = root.resolve("db-sym-utxo")
      val dbSymLive = root.resolve("db-sym-live")
      val dbDanglingLive = root.resolve("db-dangling-live")
      for
        _ <- IO.blocking {
          Files.createDirectories(outsideLive)
          Files.writeString(outsideFile, "untouched")
          Files.createDirectories(dbSymUtxo)
          Files.createSymbolicLink(dbSymUtxo.resolve("utxo"), outside)
          Files.createDirectories(dbSymLive.resolve("utxo"))
          Files.createSymbolicLink(dbSymLive.resolve("utxo").resolve("live"), outsideLive)
          Files.createDirectories(dbDanglingLive.resolve("utxo"))
          Files.createSymbolicLink(
            dbDanglingLive.resolve("utxo").resolve("live"),
            root.resolve("nonexistent-target")
          )
        }
        r1 <- runAllow(Main.clearLiveUtxo[IO](dbSymUtxo))
        r2 <- runAllow(Main.clearLiveUtxo[IO](dbSymLive))
        r3 <- runAllow(Main.clearLiveUtxo[IO](dbDanglingLive))
        kept <- IO.blocking(Files.readString(outsideFile))
      yield
        assert(
          r1.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected Io for symlinked utxo, got $r1"
        )
        assert(
          r2.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected Io for symlinked live, got $r2"
        )
        assert(
          r3.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected Io for dangling live, got $r3"
        )
        assertEquals(kept, "untouched")
    }
  }

  test("clearLiveUtxo refuses non-directory utxo or utxo/live") {
    StorageTestKit.tempDir.use { dir =>
      val root = dir.toNioPath
      val dbFileUtxo = root.resolve("db-file-utxo")
      val dbFileLive = root.resolve("db-file-live")
      for
        _ <- IO.blocking {
          Files.createDirectories(dbFileUtxo)
          Files.writeString(dbFileUtxo.resolve("utxo"), "not-a-dir")
          Files.createDirectories(dbFileLive.resolve("utxo"))
          Files.writeString(dbFileLive.resolve("utxo").resolve("live"), "not-a-dir")
        }
        r1 <- runAllow(Main.clearLiveUtxo[IO](dbFileUtxo))
        r2 <- runAllow(Main.clearLiveUtxo[IO](dbFileLive))
      yield
        assert(
          r1.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected Io for file utxo, got $r1"
        )
        assert(
          r2.left.exists(_.isInstanceOf[StorageError.Io]),
          s"expected Io for file live, got $r2"
        )
    }
  }

  test("clearLiveUtxo removes nested symlinks without deleting their external targets") {
    StorageTestKit.tempDir.use { dir =>
      val root = dir.toNioPath
      val outside = root.resolve("outside-dir")
      val outsideFile = outside.resolve("secret.txt")
      val db = root.resolve("db")
      val live = db.resolve("utxo").resolve("live")
      for
        _ <- IO.blocking {
          Files.createDirectories(outside)
          Files.writeString(outsideFile, "safe")
          Files.createDirectories(live.resolve("sub"))
          Files.writeString(live.resolve("sub").resolve("file.txt"), "stale")
          Files.createSymbolicLink(live.resolve("escape"), outside)
        }
        res <- runAllow(Main.clearLiveUtxo[IO](db))
        liveExists <- IO.blocking(Files.exists(live))
        outsideKept <- IO.blocking(Files.readString(outsideFile))
      yield
        assertEquals(res, Right(()))
        assert(!liveExists, "utxo/live should have been removed")
        assertEquals(outsideKept, "safe")
    }
  }

  test("utxoBacking with memory store does not touch db/utxo/live") {
    StorageTestKit.tempDir.use { dir =>
      val db = dir.toNioPath.resolve("db")
      val live = db.resolve("utxo").resolve("live")
      val marker = live.resolve("keep.txt")
      for
        _ <- IO.blocking {
          Files.createDirectories(live)
          Files.writeString(marker, "untouched")
        }
        res <- runAllow(backingOf(optionsFor(db, utxoStore = Some("memory"))).use_)
        kept <- IO.blocking(Files.readString(marker))
      yield
        assertEquals(res, Right(()))
        assertEquals(kept, "untouched")
    }
  }
