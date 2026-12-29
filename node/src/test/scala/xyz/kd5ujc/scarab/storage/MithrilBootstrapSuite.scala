// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import cats.data.EitherT
import cats.effect.{IO, Outcome}
import cats.mtl.{Ask, Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.{Files, Path as JPath}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.consensus.state.*
import xyz.kd5ujc.scarab.ledger.{Block, NetworkIdentity, StorageError}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.storage.haskell.{ChunkSlots, HaskellImport}
import xyz.kd5ujc.scarab.storage.haskell.state.*
import xyz.kd5ujc.scarab.storage.haskell.{BlockPosition, HaskellDbKit}
import xyz.kd5ujc.scarab.storage.mithril.{MithrilBootstrap as Bootstrap, MithrilClient as Client}

/** Stub clients exercise orchestration only; cryptographic acceptance uses the pinned real client.
  */
class MithrilBootstrapSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  private val dbLocksFixture =
    ResourceSuiteLocalFixture("db-locks", DatabaseOwnership.Locks.resource[IO])
  override def munitFixtures: Seq[munit.AnyFixture[?]] = super.munitFixtures :+ dbLocksFixture
  private given dbLocks(using DummyImplicit): DatabaseOwnership.Locks[IO] = dbLocksFixture()
  private val setup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(JPath.of("fixtures/eras/genesis"))
      .fold(e => fail(e.message), identity)
  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())
  private val id = Client.Artifact.parse("a" * 64).fold(e => fail(e.message), identity)
  private val key = Client.VerificationKey
    .parse(Files.readString(JPath.of("fixtures/mempack/ancillary/preprod.vkey")))
    .fold(e => fail(e.message), identity)
  private val endpoint =
    Client.Endpoint.parse("http://127.0.0.1:1234").fold(e => fail(e.message), identity)

  /** One bootstrap, as the command runs it: with an instance of the Leios stores' permits of its
    * own.
    */
  private def bootstrap(config: Bootstrap.Config, client: Client[IO])(using
      Handle[IO, Bootstrap.Error]
  ): IO[Bootstrap.Report] =
    LeiosStoreLocks.make[IO].flatMap(Bootstrap.run[IO](config, client, _))

  private def config(root: Path, source: Client.Source): Bootstrap.Config =
    val identity = setup.identity.copy(magic = 2L)
    Bootstrap.Config(
      root / "db",
      Client.Request(
        id,
        endpoint,
        Client.Roots(key, key),
        Client.Network.Preview,
        Client.Executable.pinned(root / "unused"),
        source
      ),
      HaskellImport.Config(
        Path("."),
        root / "db",
        identity,
        setup.geometry.byron.epochSlots,
        ChunkSlots.fromSecurityParam(10).getOrElse(fail("slots"))
      ),
      LedgerSnapshotImport.Config(
        Path("."),
        root / "db",
        identity,
        setup.geometry.byron.epochSlots,
        setup.handOver.fold(fail("Byron"))(_.protocolParams),
        LedgerSnapshotImport.Trust.Unverified
      )
    )
  private val fixtureRaws =
    Files
      .readAllLines(JPath.of("fixtures/eras/blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(line => Bytes.fromHex(line).fold(error => fail(error.message), identity))
  private val fixtureBlocks = fixtureRaws.map(raw =>
    Block.decode(raw, setup.geometry.byron.epochSlots).fold(error => fail(error.message), identity)
  )
  private lazy val fixtureStates = fixtureBlocks.indices
    .scanLeft(setup.mirrorStart) { (before, index) =>
      MirrorSteps
        .block(setup, before, fixtureBlocks(index).header, fixtureRaws(index))
        .fold(error => fail(error.reason), identity)
    }
    .tail
  private val fixtureChunkSlots = ChunkSlots.fromSecurityParam(10).getOrElse(fail("slots"))
  private val ledgerIndex = fixtureBlocks.lastIndexWhere(_.era == Era.Shelley)
  private def immutableItems: Vector[HaskellDbKit.Item] = fixtureRaws.map { raw =>
    val block = Block
      .decode(raw, setup.geometry.byron.epochSlots)
      .fold(error => fail(error.message), identity)
    val header = block.header
    val position =
      if header.isBoundary then
        BlockPosition.Ebb((header.slot / setup.geometry.byron.epochSlots).toLong)
      else BlockPosition.Regular(header.slot.toLong)
    val offset = raw.toArray.indexOfSlice(header.raw.toArray)
    val (headerOffset, headerSize) =
      if offset >= 0 && xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(header.raw) == header.hash
      then (offset, header.raw.size)
      else (0, 0)
    HaskellDbKit.Item(position, raw.toArray, header.hash, headerOffset, headerSize)
  }

  private def writeVerifiedInput(directory: Path, identity: NetworkIdentity): IO[BlockRef] =
    val state = fixtureStates(ledgerIndex)
    val anchor =
      xyz.kd5ujc.scarab.consensus.state.StateMirror
        .anchorOf(state.ext.headerState.tip)
        .getOrElse(fail("fixture state has no anchor"))
    val ledger = directory / "ledger" / anchor.slot.toString
    val encoded = HaskellLedgerFile
      .of(state.ext)
      .leftWiden[TelescopeError | StateNotWritable]
      .flatMap(HaskellLedgerFile.encode)
      .fold(error => fail(error.toString), bytes => bytes)
    val tableCrc = state.ext.ledgerState.state match
      case inEra: EraLedgerState.InShelleyEra[era] =>
        given ShelleyBasedEra[era] = inEra.era
        StorageTestKit.ok {
          for
            store <- MemoryUtxoStore[IO]
            utxo = inEra.state.nes.es.ls.utxo.utxo.utxo
            _ <- store.write(utxo.toMap.map((input, output) => input -> Some(output)), 0)
            chunks <- IO.ref(Vector.empty[Bytes])
            summary <- Handle
              .allow[SnapshotTables.Error] {
                SnapshotTableStream.writeStore[IO, era](store, StateLayout.Node11_1)(chunk =>
                  chunks.update(_ :+ chunk)
                )
              }
              .rescue(error => IO.raiseError(new AssertionError(error.toString)))
            collected <- chunks.get
            _ <- IO.blocking(
              Files.write((ledger / "tables").toNioPath, collected.flatMap(_.toArray).toArray)
            )
          yield summary.crc
        }
      case _ => IO.pure(SnapshotCrc.empty)
    for
      _ <- IO.blocking {
        Files.createDirectories((directory / "ledger").toNioPath)
        HaskellDbKit.write(
          directory.toNioPath,
          identity.magic,
          fixtureChunkSlots,
          immutableItems
        )
        Files.createDirectories(ledger.toNioPath)
        Files.write((ledger / "state").toNioPath, encoded.toArray)
      }
      crc <- tableCrc
      metadata = SnapshotMeta
        .encode(SnapshotMeta.fromCrcs(SnapshotCrc.of(encoded), crc))
        .fold(error => fail(error.toString), value => value)
      _ <- IO.blocking {
        Files.writeString((ledger / "meta").toNioPath, metadata)
        Files.writeString((directory / "ancillary_manifest.json").toNioPath, "{}")
      }
    yield anchor
  private def attempt[A](
      body: Handle[IO, Bootstrap.Error] ?=> IO[A]
  ): IO[Either[Bootstrap.Error, A]] =
    Handle
      .allow[Bootstrap.Error](body.map(_.asRight[Bootstrap.Error]))
      .rescue(e => IO.pure(Left(e)))
  private def emptyStage(root: Path): Unit =
    val paths = Files.list(root.toNioPath)
    try assert(!paths.anyMatch(_.getFileName.toString.startsWith(".db.mithril-")))
    finally paths.close()
  private def refusing(refused: IO[Unit]): Client[IO] = new Client[IO]:
    def acquire(request: Client.Request, work: Path)(using
        Raise[IO, Client.Error]
    ): IO[Client.Verified] =
      refused *> Client.Error.RefusedVerification.raise[IO, Client.Verified]

  test("a cached bootstrap with owned work files imports and publishes its fresh stores") {
    StorageTestKit.tempDir.use { root =>
      val cache = root / "cache"
      val requested = config(root, Client.Source.Cached(cache))
      val client = new Client[IO]:
        def acquire(request: Client.Request, work: Path)(using
            Raise[IO, Client.Error]
        ): IO[Client.Verified] =
          val directory = work / "verified"
          for
            _ <- IO(assert(request.source.isInstanceOf[Client.Source.Cached]))
            _ <- writeVerifiedInput(directory, requested.immutable.identity)
          yield Client.Verified(directory, id, request.network, id, Bytes.empty)
      for
        _ <- IO.blocking {
          Files.createDirectory(cache.toNioPath)
          Files.writeString((cache / "untouched").toNioPath, "source cache")
        }
        result <- attempt(bootstrap(requested, client))
        report = result.fold(error => fail(error.message), identity)
        identity <- IO.blocking(
          Files.readString((root / "db" / NetworkIdentityFile.FileName).toNioPath)
        )
        cached <- IO.blocking(Files.readString((cache / "untouched").toNioPath))
        immutable <- IO.blocking(Files.isDirectory((root / "db" / "immutable").toNioPath))
        snapshot <- IO.blocking(Files.isDirectory((root / "db" / "snapshots").toNioPath))
        evidence <- IO.blocking(
          Files.isRegularFile((root / "db" / "mithril-bootstrap.json").toNioPath)
        )
      yield
        assertEquals(identity, requested.immutable.identity.render)
        assertEquals(cached, "source cache")
        assert(immutable)
        assert(snapshot)
        assert(evidence)
        assert(report.immutable.appended > 0L)
        assertEquals(report.ledger.anchor.slot, fixtureBlocks(ledgerIndex).header.slot)
    }
  }

  test("existing destinations are unchanged and refused before invoking the verifier") {
    StorageTestKit.tempDir.use { root =>
      for
        invoked <- IO.ref(false)
        _ <- IO.blocking {
          Files.createDirectory((root / "db").toNioPath);
          Files.writeString((root / "db/old").toNioPath, "original")
        }
        result <- attempt(
          bootstrap(config(root, Client.Source.Download), refusing(invoked.set(true)))
        )
        touched <- invoked.get
      yield
        assertEquals(result, Left(Bootstrap.Error.DestinationExists((root / "db").toString)))
        assert(!touched)
        assertEquals(Files.readString((root / "db/old").toNioPath), "original")
        emptyStage(root)
    }
  }

  test("cached input is isolated, verifier refusal removes staging and releases ownership") {
    StorageTestKit.tempDir.use { root =>
      val original = root / "original"
      for
        _ <- IO.blocking {
          Files.createDirectory(original.toNioPath);
          Files.writeString((original / "bytes").toNioPath, "original")
        }
        client = new Client[IO]:
          def acquire(request: Client.Request, work: Path)(using
              Raise[IO, Client.Error]
          ): IO[Client.Verified] = request.source match
            case Client.Source.Cached(copied) =>
              IO.blocking {
                assert(copied != original);
                Files.writeString((copied / "bytes").toNioPath, "changed"); ()
              } *>
                Client.Error.RefusedVerification.raise[IO, Client.Verified]
            case _ => IO.raiseError(new AssertionError("expected owned cache"))
        result <- attempt(bootstrap(config(root, Client.Source.Cached(original)), client))
        _ <- StorageTestKit.ok(DatabaseOwnership.resource[IO](root / "db").use(_ => IO.unit))
      yield
        assertEquals(result, Left(Bootstrap.Error.Client(Client.Error.RefusedVerification)))
        assertEquals(Files.readString((original / "bytes").toNioPath), "original")
        assert(!Files.exists((root / "db").toNioPath))
        emptyStage(root)
    }
  }

  test("symlinks and recursive source destinations are refused before verification") {
    StorageTestKit.tempDir.use { root =>
      val source = root / "source"
      for
        invoked <- IO.ref(false)
        _ <- IO.blocking {
          Files.createDirectory(source.toNioPath);
          Files.createSymbolicLink((source / "link").toNioPath, root.toNioPath); ()
        }
        symlink <- attempt(
          bootstrap(config(root, Client.Source.Cached(source)), refusing(invoked.set(true)))
        )
        overlap <- attempt(
          bootstrap(config(root, Client.Source.Cached(root)), refusing(invoked.set(true)))
        )
        touched <- invoked.get
      yield
        assert(symlink.left.exists(_.isInstanceOf[Bootstrap.Error.UnsafeSource]))
        assert(overlap.left.exists(_.isInstanceOf[Bootstrap.Error.UnsafeSource]))
        assert(!touched)
        emptyStage(root)
    }
  }

  test("overlap refusal leaves a read-only cache unchanged, including aliases and absent parents") {
    StorageTestKit.tempDir.use { root =>
      val source = root / "source"
      val alias = root / "alias"
      def inventory: IO[Vector[(String, Boolean, String, Vector[Byte])]] = IO.blocking {
        val paths = Files.walk(source.toNioPath)
        try
          paths.iterator().asScala.toVector.sortBy(_.toString).map { path =>
            val directory = Files.isDirectory(path)
            (
              source.toNioPath.relativize(path).toString,
              directory,
              java.nio.file.attribute.PosixFilePermissions
                .toString(Files.getPosixFilePermissions(path)),
              if directory then Vector.empty else Files.readAllBytes(path).toVector
            )
          }
        finally paths.close()
      }
      val restore = IO.blocking {
        Files.setPosixFilePermissions(
          source.toNioPath,
          java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
        )
        ()
      }
      (for
        invoked <- IO.ref(false)
        _ <- IO.blocking {
          Files.createDirectory(source.toNioPath)
          Files.writeString((source / "bytes").toNioPath, "original")
          Files.createSymbolicLink(alias.toNioPath, source.toNioPath)
          Files.setPosixFilePermissions(
            source.toNioPath,
            java.nio.file.attribute.PosixFilePermissions.fromString("r-x------")
          )
          ()
        }
        before <- inventory
        _ <- Vector(source / "db", alias / "missing/db").traverse_ { destination =>
          val requested = config(root, Client.Source.Cached(source)).copy(destination = destination)
          for
            result <- attempt(bootstrap(requested, refusing(invoked.set(true))))
            after <- inventory
          yield
            assertEquals(result, Left(Bootstrap.Error.UnsafeSource(source.toString)))
            assertEquals(after, before)
        }
        touched <- invoked.get
      yield assert(!touched)).guarantee(restore)
    }
  }

  test("supported request and configuration networks must agree before acquiring ownership") {
    StorageTestKit.tempDir.use { root =>
      val base = config(root, Client.Source.Download)
      val requested = base.copy(request = base.request.copy(network = Client.Network.Preprod))
      for
        invoked <- IO.ref(false)
        result <- attempt(bootstrap(requested, refusing(invoked.set(true))))
        touched <- invoked.get
        contents <- IO.blocking {
          val paths = Files.list(root.toNioPath)
          try paths.count()
          finally paths.close()
        }
      yield
        assertEquals(result, Left(Bootstrap.Error.NetworkMismatch(1L, 2L)))
        assert(!touched)
        assertEquals(contents, 0L)
    }
  }

  test("dangling destination symlink reached via link/.. is refused before verification") {
    StorageTestKit.tempDir.use { root =>
      val subDir = root.toNioPath.resolve("sub/dir")
      val link = root.toNioPath.resolve("link")
      val referent = root.toNioPath.resolve("nonexistent-referent")
      val dangling = root.toNioPath.resolve("sub/dangling-db")
      val aliased = Path.fromNioPath(link.resolve("../dangling-db"))
      for
        _ <- IO.blocking {
          Files.createDirectories(subDir)
          Files.createSymbolicLink(link, subDir)
          Files.createSymbolicLink(dangling, referent)
        }
        invoked <- IO.ref(false)
        requested = config(root, Client.Source.Download).copy(destination = aliased)
        result <- attempt(bootstrap(requested, refusing(invoked.set(true))))
        touched <- invoked.get
        // A trailing `/.` on a dangling symlink (`dangling-db/.`) must also be refused before
        // verification rather than expanding to the missing referent.
        dotInvoked <- IO.ref(false)
        dotRequested = config(root, Client.Source.Download)
          .copy(destination = Path.fromNioPath(dangling.resolve(".")))
        dotResult <- attempt(bootstrap(dotRequested, refusing(dotInvoked.set(true))))
        dotTouched <- dotInvoked.get
      yield
        assertEquals(result, Left(Bootstrap.Error.DestinationExists(dangling.toString)))
        assert(!touched)
        assert(dotResult match {
          case Left(Bootstrap.Error.Storage(StorageError.Io(_, _))) => true
          case _                                                    => false
        })
        assert(!dotTouched)
        assert(!Files.exists(referent))
    }
  }

  test("cancellation removes the owned stage and releases the database lease") {
    StorageTestKit.tempDir.use { root =>
      for
        started <- IO.deferred[Unit]
        client = new Client[IO]:
          def acquire(request: Client.Request, work: Path)(using
              Raise[IO, Client.Error]
          ): IO[Client.Verified] =
            started.complete(()).void *> IO.never
        fiber <- attempt(bootstrap(config(root, Client.Source.Download), client)).start
        _ <- started.get.timeout(5.seconds)
        _ <- fiber.cancel
        result <- fiber.join
        _ <- StorageTestKit.ok(DatabaseOwnership.resource[IO](root / "db").use(_ => IO.unit))
      yield
        assert(result.isInstanceOf[Outcome.Canceled[?, ?, ?]])
        assert(!Files.exists((root / "db").toNioPath))
        emptyStage(root)
    }
  }

  test("published diagnostic provenance declares version one without certifying ancillary files") {
    StorageTestKit.tempDir.use { root =>
      type F[A] = EitherT[IO, Bootstrap.Error, A]
      val stage = root / "stage"
      val destination = root / "published"
      val verified = Client.Verified(stage, id, Client.Network.Preview, id, Bytes.empty)
      val ledger = LedgerSnapshotImport.Report(
        BlockRef(1, Bytes.empty, 1),
        Era.Conway,
        1L,
        1,
        LedgerSnapshotImport.Evidence.Unverified,
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Release11_1
      )
      val evidence = Bootstrap.provenance(config(root, Client.Source.Download), verified, ledger)
      val sync = new Bootstrap.DirectorySync[F]:
        def apply(path: Path): F[Unit] = EitherT.rightT(())
      for
        _ <- IO.blocking {
          Files.createDirectory(stage.toNioPath)
          Files.writeString((stage / "mithril-bootstrap.json").toNioPath, evidence.noSpaces)
          ()
        }
        result <- Bootstrap.publish[F](stage, destination, sync).value
        published <- IO.blocking {
          io.circe.parser
            .parse(Files.readString((destination / "mithril-bootstrap.json").toNioPath))
            .fold(e => fail(e.message), identity)
        }
      yield
        assertEquals(result, Right(()))
        assertEquals(published.hcursor.get[Int]("version"), Right(1))
        assertEquals(published.hcursor.get[String]("artifact"), Right(id.text))
        assertEquals(published.hcursor.get[Boolean]("ancillaryFilesMithrilCertified"), Right(false))
        assert(!Files.exists(stage.toNioPath))
    }
  }

  test("a typed late directory-sync failure rolls publication back under EitherT") {
    StorageTestKit.tempDir.use { root =>
      type F[A] = EitherT[IO, Bootstrap.Error, A]
      val stage = root / "stage"
      val destination = root / "published"
      val primary = Bootstrap.Error.Storage(
        StorageError.Io("parent", new java.io.IOException("injected sync failure"))
      )
      val sync = new Bootstrap.DirectorySync[F]:
        def apply(path: Path): F[Unit] =
          if path == stage then EitherT.rightT(()) else EitherT.leftT(primary)
      for
        _ <- IO.blocking {
          Files.createDirectory(stage.toNioPath);
          Files.writeString((stage / "state").toNioPath, "owned"); ()
        }
        result <- Bootstrap.publish[F](stage, destination, sync).value
      yield
        assertEquals(result, Left(primary))
        assert(!Files.exists(destination.toNioPath))
        assert(!Files.exists(stage.toNioPath))
    }
  }

  test("a real denied rollback preserves the primary typed persistence error") {
    StorageTestKit.tempDir.use { root =>
      type F[A] = EitherT[IO, Bootstrap.Error, A]
      val stage = root / "stage"
      val destination = root / "published"
      val primary = Bootstrap.Error.Storage(
        StorageError.Io("parent", new java.io.IOException("injected sync failure"))
      )
      val sync = new Bootstrap.DirectorySync[F]:
        def apply(path: Path): F[Unit] =
          if path == stage then EitherT.rightT(())
          else
            EitherT.liftF[IO, Bootstrap.Error, Unit](IO.blocking {
              Files.setPosixFilePermissions(
                destination.toNioPath,
                java.nio.file.attribute.PosixFilePermissions.fromString("r-x------")
              )
              ()
            }) *> EitherT.leftT(primary)
      for
        _ <- IO.blocking {
          Files.createDirectory(stage.toNioPath);
          Files.writeString((stage / "state").toNioPath, "owned"); ()
        }
        result <- Bootstrap
          .publish[F](stage, destination, sync)
          .value
          .guarantee(IO.blocking {
            Files.setPosixFilePermissions(
              destination.toNioPath,
              java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
            )
            ()
          })
      yield
        assertEquals(result, Left(primary))
        assertEquals(Files.readString((destination / "state").toNioPath), "owned")
    }
  }

  test("a real unreadable cached input fails in the typed channel and removes staging") {
    StorageTestKit.tempDir.use { root =>
      val source = root / "source"
      for
        _ <- IO.blocking {
          Files.createDirectory(source.toNioPath)
          Files.writeString((source / "unreadable").toNioPath, "original")
          Files.setPosixFilePermissions(
            (source / "unreadable").toNioPath,
            java.nio.file.attribute.PosixFilePermissions.fromString("---------")
          )
          ()
        }
        result <- attempt(
          bootstrap(config(root, Client.Source.Cached(source)), refusing(IO.unit))
        )
      yield
        assert(result.left.exists(_.isInstanceOf[Bootstrap.Error.Storage]))
        assert(!Files.exists((root / "db").toNioPath))
        emptyStage(root)
    }
  }

  test(
    "stale leased Mithril stages and nested import stages are removed while overlapping-name, cached-input, unleased, live, symlink and non-directory entries stay intact"
  ) {
    StorageTestKit.tempDir.use { root =>
      // Use a numeric-suffixed, marked directory as cached input so only the explicit exclusion
      // protects it, alongside an eligible stale sibling that is collected.
      val cache = root / s"${Bootstrap.stagePrefix("db")}88888"
      val requested = config(root, Client.Source.Cached(cache))
      val client = new Client[IO]:
        def acquire(request: Client.Request, work: Path)(using
            Raise[IO, Client.Error]
        ): IO[Client.Verified] =
          val directory = work / "verified"
          writeVerifiedInput(directory, requested.immutable.identity)
            .as(Client.Verified(directory, id, request.network, id, Bytes.empty))
      val staleMithril = root / s"${Bootstrap.stagePrefix("db")}10001"
      val staleNestedImport = root / s".${Bootstrap.stagePrefix("db")}10001.import-10002"
      val overlappingDbStage = root / s"${Bootstrap.stagePrefix("db.mithril-backup")}20002"
      val unleasedNumeric = root / s"${Bootstrap.stagePrefix("db")}30003"
      val symlinkStage = root / s"${Bootstrap.stagePrefix("db")}40004"
      val regularFile = root / s"${Bootstrap.stagePrefix("db")}50005"
      val nestedLockFile = root / s".${Bootstrap.stagePrefix("db")}10001.scarab-lock"
      val outsideTop = root / "outside-top"
      val outsideNested = root / "outside-nested"
      for
        _ <- IO.blocking {
          Files.createDirectory(cache.toNioPath)
          Files.writeString((cache / StaleStageCleanup.StageLockFile).toNioPath, "")
          Files.writeString((cache / "cached-input").toNioPath, "operator-cache")
          Files.createDirectories(outsideTop.toNioPath)
          Files.writeString((outsideTop / "keep.txt").toNioPath, "top-safe")
          Files.createDirectories(outsideNested.toNioPath)
          Files.writeString((outsideNested / "keep.txt").toNioPath, "nested-safe")
          Files.createDirectories(staleMithril.toNioPath)
          Files.writeString((staleMithril / StaleStageCleanup.StageLockFile).toNioPath, "")
          Files.writeString((staleMithril / "partial").toNioPath, "dead-mithril")
          Files.createSymbolicLink((staleMithril / "escape").toNioPath, outsideNested.toNioPath)
          Files.createDirectories(staleNestedImport.toNioPath)
          Files.writeString((staleNestedImport / StaleStageCleanup.StageLockFile).toNioPath, "")
          Files.writeString((staleNestedImport / "partial").toNioPath, "dead-import")
          Files.createDirectories(overlappingDbStage.toNioPath)
          Files.writeString((overlappingDbStage / StaleStageCleanup.StageLockFile).toNioPath, "")
          Files.createDirectories(unleasedNumeric.toNioPath)
          Files.writeString((unleasedNumeric / "operator").toNioPath, "unleased")
          Files.createSymbolicLink(symlinkStage.toNioPath, outsideTop.toNioPath)
          Files.writeString(regularFile.toNioPath, "not-a-dir")
          Files.writeString(nestedLockFile.toNioPath, "")
        }
        blocked <- StorageTestKit.ok(DatabaseOwnership.resource[IO](root / "db").use { _ =>
          attempt(bootstrap(requested, client))
        })
        stillThereWhileLocked <- IO.blocking(
          Files.isDirectory(staleMithril.toNioPath) &&
            Files.isDirectory(staleNestedImport.toNioPath)
        )
        succeeded <- attempt(bootstrap(requested, client))
      yield
        assertEquals(
          blocked,
          Left(Bootstrap.Error.Storage(StorageError.DatabaseInUse((root / "db").toString)))
        )
        assert(
          stillThereWhileLocked,
          "Mithril stages must not be removed while ownership lock is held"
        )
        assert(succeeded.isRight, succeeded.toString)
        assert(!Files.exists(staleMithril.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(
          !Files.exists(staleNestedImport.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        )
        assert(
          !Files.exists(
            (root / "db" / StaleStageCleanup.StageLockFile).toNioPath,
            java.nio.file.LinkOption.NOFOLLOW_LINKS
          ),
          "published destination must not retain .scarab-stage-lock"
        )
        assertEquals(Files.readString((cache / "cached-input").toNioPath), "operator-cache")
        assert(Files.isDirectory(overlappingDbStage.toNioPath))
        assert(Files.isDirectory(unleasedNumeric.toNioPath))
        assert(Files.isSymbolicLink(symlinkStage.toNioPath))
        assertEquals(Files.readString((outsideTop / "keep.txt").toNioPath), "top-safe")
        assertEquals(Files.readString((outsideNested / "keep.txt").toNioPath), "nested-safe")
        assert(Files.isRegularFile(regularFile.toNioPath))
        assert(Files.isRegularFile(nestedLockFile.toNioPath))
    }
  }
