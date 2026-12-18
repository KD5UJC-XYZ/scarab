// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import java.nio.file.{Files, Path}
import cats.Applicative
import cats.effect.{ExitCode, IO, Ref, Resource}
import cats.mtl.{Handle, Tell}
import fs2.io.file.Path as FsPath
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, NodeError, StorageError}
import xyz.kd5ujc.scarab.node.log.{EventKind, Line, Log}
import xyz.kd5ujc.scarab.node.tools.{LedgerSnapshotExportCommand, SclsCommand}
import xyz.kd5ujc.scarab.plutus.{
  EvalFailure,
  EvalRequest,
  EvalResult,
  ExUnits,
  ParamNames,
  PlutusData,
  PlutusLanguage,
  PlutusVm
}
import xyz.kd5ujc.scarab.plutus.scalus.ScalusNativeCrypto
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.{LedgerSnapshotExport, PlutusVmDatabase}
import xyz.kd5ujc.scarab.storage.scls.SclsBase
import xyz.kd5ujc.scarab.uplc.flat.FlatEncoder
import xyz.kd5ujc.scarab.uplc.text.UplcParser

/** Fresh-JVM verification of Option 2b lazy start-up native-crypto checking in
  * [[Main.nativeLibrary]] (ADR 0020 amendment of 2026-12-14), backend factory selection in
  * [[Main.plutusBackend]], and Scalus evaluation database isolation in [[Main.databaseResources]]
  * and snapshot interchange/export commands (ADR 0027). Runs in its own forked JVM (`build.sbt`).
  */
final class NodePlutusVmStartupSuite extends CatsEffectSuite:
  private val dbLocksFixture = ResourceSuiteLocalFixture(
    "db-locks",
    xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks.resource[IO]
  )
  override def munitFixtures: Seq[munit.AnyFixture[?]] = super.munitFixtures :+ dbLocksFixture
  private given dbLocks(using
      DummyImplicit
  ): xyz.kd5ujc.scarab.storage.DatabaseOwnership.Locks[IO] =
    dbLocksFixture()
  private def capture(vm: PlutusVm): IO[(Either[NodeError, Unit], Vector[Line])] =
    Ref.of[IO, Vector[Line]](Vector.empty).flatMap { lines =>
      given Log[IO] = new Tell[IO, Line]:
        def functor = Applicative[IO]
        def tell(line: Line) = lines.update(_ :+ line)
      val outcome = Handle
        .allow[NodeError](Main.nativeLibrary(vm).map(Right(_)))
        .rescue(err => IO.pure(Left(err)))
      outcome.flatMap(res => lines.get.map(res -> _))
    }

  private def compileUplc(src: String) =
    UplcParser
      .program(src)
      .fold(
        e => fail(s"parse failed: $e"),
        FlatEncoder.script(_).fold(e => fail(s"flat encode failed: $e"), identity)
      )

  private def deleteTree(dir: Path): IO[Unit] = IO.blocking {
    if Files.exists(dir) then
      val stream = Files.walk(dir)
      try stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => Files.deleteIfExists(p))
      finally stream.close()
  }

  test(
    "scarab start-up checks jblst without initializing scalus-crypto-jni; scalus verifies both"
  ) {
    for
      beforeScarab <- IO(ScalusNativeCrypto.available)
      _ = assert(!beforeScarab, "fresh JVM must not have initialized ScalusNativeCrypto yet")
      (scarabRes, scarabLines) <- capture(PlutusVm.Scarab)
      afterScarab <- IO(ScalusNativeCrypto.available)
      _ = assertEquals(scarabRes, Right(()))
      _ = assert(
        !afterScarab,
        "--plutus-vm scarab must not initialize ScalusNativeCrypto at start-up"
      )
      _ = assertEquals(scarabLines.map(_.kind), Vector(EventKind.Blst))

      (scalusRes, scalusLines) <- capture(PlutusVm.Scalus)
      afterScalus <- IO(ScalusNativeCrypto.available)
      _ = assertEquals(scalusRes, Right(()))
      _ = assert(afterScalus, "--plutus-vm scalus must verify and enable ScalusNativeCrypto")
      _ = assertEquals(scalusLines.map(_.kind), Vector(EventKind.Blst, EventKind.PlutusCrypto))
    yield ()
  }

  test("Main.plutusBackend selects distinct Scarab and Scalus evaluators") {
    val maxHeap = Runtime.getRuntime.maxMemory
    val scarab = Main.plutusBackend(PlutusVm.Scarab, ReferenceBuild.Default, maxHeap)
    val scalus = Main.plutusBackend(PlutusVm.Scalus, ReferenceBuild.Default, maxHeap)

    // Non-BMP UTF-8 string costing at V3 PV 10 (F24): Scarab charges UTF-8 code points/bytes
    // per the Haskell reference, whereas Scalus charges UTF-16 .length, so at Scarab's exact
    // budget Scarab succeeds and Scalus hits OutOfBudget.
    val emoji = "\uD83D\uDE00" * 4
    val script = compileUplc(
      s"""(program 1.1.0 (lam c [ (lam r (con unit ())) [ [ (builtin appendString) (con string "$emoji") ] (con string "$emoji") ] ]))"""
    )
    val model = ParamNames.v3.map(_ => 100L)
    val baseReq = EvalRequest(
      PlutusLanguage.V3,
      10,
      script,
      Vector(PlutusData.unit),
      model,
      ExUnits(10_000_000L, 10_000_000_000L)
    )
    val scarabWide = scarab.evaluator.evaluate(baseReq)
    val scalusWide = scalus.evaluator.evaluate(baseReq)
    assert(scarabWide.isSuccess, s"Scarab failed wide evaluation: $scarabWide")
    assert(scalusWide.isSuccess, s"Scalus failed wide evaluation: $scalusWide")
    assert(
      scalusWide.spent.steps > scarabWide.spent.steps && scalusWide.spent.mem > scarabWide.spent.mem,
      s"expected distinct F24 budgets from Scarab (${scarabWide.spent}) vs Scalus (${scalusWide.spent})"
    )

    val tightReq = baseReq.copy(budget = scarabWide.spent)
    assert(scarab.evaluator.evaluate(tightReq).isSuccess, "Scarab must succeed at exact budget")
    scalus.evaluator.evaluate(tightReq) match
      case EvalResult.Failure(EvalFailure.OutOfBudget, _, _) => ()
      case other => fail(s"expected Scalus OutOfBudget at Scarab's exact budget, got $other")
  }

  test(
    "Scalus evaluation databases are isolated across Main.databaseResources, restarts, inconclusive I/O, and snapshot interchange/export"
  ) {
    val genesisDir = Path.of("fixtures/eras/genesis")
    def readGenesis(name: String): Option[Array[Byte]] =
      Option.when(Files.exists(genesisDir.resolve(name)))(
        Files.readAllBytes(genesisDir.resolve(name))
      )
    val setup = NodeSetup
      .fromFiles(ReferenceBuild.Default)(readGenesis)
      .fold(
        e => fail(e.message),
        identity
      )

    // 1. `run` default database is separate per VM (`mainnet/db/` vs `db-scalus`).
    val runScarab = Main
      .parse(List("run", "--config", "c.json", "--peer", "127.0.0.1:3001"))
      .fold(e => fail(e.message), identity)
    val runScalus = Main
      .parse(
        List("run", "--config", "c.json", "--peer", "127.0.0.1:3001", "--plutus-vm", "scalus")
      )
      .fold(e => fail(e.message), identity)
    val scarabDefaultDb =
      Main.completed(runScarab, setup, None).fold(e => fail(e.message), _._1.db)
    val scalusDefaultDb =
      Main.completed(runScalus, setup, None).fold(e => fail(e.message), _._1.db)
    assertEquals(scarabDefaultDb, Some(Path.of(RunFlags.DefaultDatabase)))
    assertEquals(scalusDefaultDb, Some(Path.of(PlutusVmDatabase.DefaultScalusDatabase)))
    assertNotEquals(scarabDefaultDb, scalusDefaultDb)

    // 2. Exercise the exact production `Main.databaseResources` used by `Main.started`.
    def runStartupDb(args: List[String]): IO[Either[NodeError, Unit]] =
      val opts = Main.parse(args).fold(e => fail(e.message), identity)
      Handle
        .allow[NodeError](Main.databaseResources(opts, setup).use(_ => IO.unit).map(Right(_)))
        .rescue(err => IO.pure(Left(err)))

    val baseFollow = List("follow", "--config", "c.json", "--peer", "127.0.0.1:3001")

    Resource
      .make(IO.blocking(Files.createTempDirectory("scarab-plutus-vm-startup-test-")))(deleteTree)
      .use { suiteRoot =>
        val scalusDb = suiteRoot.resolve("scalus-db")
        val scarabDb = suiteRoot.resolve("scarab-db")
        val scratchRoot = suiteRoot.resolve("scratch")
        for
          _ <- IO.blocking {
            Files.createDirectories(scalusDb)
            Files.createDirectories(scarabDb)
            Files.createDirectories(scratchRoot)
          }
          // Fresh Scarab DB writes no Scalus marker.
          scarabFresh <- runStartupDb(baseFollow ++ List("--db", scarabDb.toString))
          _ = assertEquals(scarabFresh, Right(()))
          _ = assert(!Files.exists(PlutusVmDatabase.markerPath(scarabDb)))

          // Holding the importer's lease on `sub/target-db` blocks the follower's
          // `Main.databaseResources` when opened through `link/../target-db` (`link -> sub/dir`).
          aliasSubDir = scratchRoot.resolve("sub/dir")
          aliasLink = scratchRoot.resolve("link")
          _ <- IO.blocking {
            Files.createDirectories(aliasSubDir)
            Files.createSymbolicLink(aliasLink, aliasSubDir)
          }
          canonicalDb = scratchRoot.resolve("sub/target-db")
          aliasedDb = aliasLink.resolve("../target-db")
          aliasBlocked <- Handle
            .allow[StorageError](
              xyz.kd5ujc.scarab.storage.DatabaseOwnership
                .resource[IO](FsPath.fromNioPath(canonicalDb))
                .use(_ => runStartupDb(baseFollow ++ List("--db", aliasedDb.toString)))
            )
            .rescue(err => IO.pure(Left(err)))
          _ = assert(
            aliasBlocked match
              case Left(_: StorageError.DatabaseInUse) => true
              case _                                   => false
            ,
            s"expected StorageError.DatabaseInUse through symlink/.. alias, got $aliasBlocked"
          )

          // Scalus follower opens via Main.databaseResources and durably marks scalusDb.
          scalusFirst <- runStartupDb(
            baseFollow ++ List("--db", scalusDb.toString, "--plutus-vm", "scalus")
          )
          _ = assertEquals(scalusFirst, Right(()))
          marker = PlutusVmDatabase.markerPath(scalusDb)
          _ = assertEquals(Files.readString(marker), "scalus\n")

          // Restarting on scalusDb with Scalus rewrites the marker durably (does not skip when
          // already visible, so a retry after an earlier directory-sync failure re-syncs).
          _ <- IO.blocking(Files.writeString(marker, "stale\n"))
          scalusSecond <- runStartupDb(
            baseFollow ++ List("--db", scalusDb.toString, "--plutus-vm", "scalus")
          )
          _ = assertEquals(scalusSecond, Right(()))
          _ = assertEquals(Files.readString(marker), "scalus\n")

          // Restarting on scalusDb with a Scarab forger is refused by Main.databaseResources.
          forgerRestart <- runStartupDb(
            baseFollow ++ List(
              "--db",
              scalusDb.toString,
              "--forge",
              "--vrf-skey",
              "v",
              "--kes-skey",
              "k",
              "--opcert",
              "o"
            )
          )
          _ = assertEquals(
            forgerRestart,
            Left(
              ConfigError(
                ConfigProblem.PlutusVmDatabaseMismatch(scalusDb, PlutusVm.Scalus, PlutusVm.Scarab)
              )
            )
          )

          // Inconclusive metadata lookup (not NoSuchFileException: chmod 000 directory -> EACCES /
          // AccessDeniedException) must raise StorageError.Io rather than admitting Scarab.
          unreadableDir <- IO.blocking {
            val dir = Files.createDirectory(scratchRoot.resolve("unreadable-db"))
            Files.setPosixFilePermissions(dir, java.util.Collections.emptySet())
            dir
          }
          inconclusive <- Handle
            .allow[NodeError](
              PlutusVmDatabase.admit[IO](unreadableDir, PlutusVm.Scarab).map(Right(_))
            )
            .rescue(err => IO.pure(Left(err)))
            .guarantee(
              IO.blocking(
                Files.setPosixFilePermissions(
                  unreadableDir,
                  java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")
                )
              ).void
            )
          _ = assert(
            inconclusive match
              case Left(StorageError.Io(_, _)) => true
              case _                           => false
            ,
            s"expected StorageError.Io on inconclusive marker lookup, got $inconclusive"
          )

          // Snapshot export refuses a Scalus-marked source database (both typed API and CLI).
          exportOut = scratchRoot.resolve("exported-snapshot")
          exportDirect <- Handle
            .allow[LedgerSnapshotExport.Error](
              LedgerSnapshotExport
                .run[IO](
                  LedgerSnapshotExport
                    .Config(FsPath.fromNioPath(scalusDb), FsPath.fromNioPath(exportOut))
                )
                .map(Right(_))
            )
            .rescue(err => IO.pure(Left(err)))
          _ = assertEquals(
            exportDirect,
            Left(LedgerSnapshotExport.Error.EvaluationDatabase(FsPath.fromNioPath(scalusDb)))
          )
          exportCli <- LedgerSnapshotExportCommand.run(
            List("--db", scalusDb.toString, "--out", exportOut.toString)
          )
          _ = assertEquals(exportCli, ExitCode(1))

          // SCLS base and export-scls refuse a Scalus-marked base DB (import-scls end-to-end is in LedgerSnapshotImportSuite).
          sclsScratch = scratchRoot.resolve("scls-scratch")
          _ <- IO.blocking(Files.createDirectories(sclsScratch))
          given cats.mtl.Ask[IO, xyz.kd5ujc.scarab.consensus.state.ConsensusMirrorEnv] =
            setup.mirrorAsk(IO.pure(Map.empty))
          sclsBaseErr <- Handle
            .allow[SclsBase.Error](
              SclsBase
                .resource[IO](
                  SclsBase.Config(
                    FsPath.fromNioPath(scalusDb),
                    FsPath.fromNioPath(sclsScratch),
                    BlockRef(0, Bytes.wrap(Array.fill[Byte](32)(0)), 0),
                    setup.identity
                  )
                )
                .use(_ => IO.unit)
                .map(Right(_))
            )
            .rescue(err => IO.pure(Left(err)))
          _ = assertEquals(
            sclsBaseErr,
            Left(SclsBase.Error.EvaluationDatabase(FsPath.fromNioPath(scalusDb)))
          )
          exportSclsCli <- SclsCommand.runExport(
            List(
              "--db",
              scalusDb.toString,
              "--scratch",
              sclsScratch.toString,
              "--config",
              genesisDir.resolve("configuration.yaml").toString,
              "--slot",
              "0",
              "--block-no",
              "0",
              "--block-hash",
              "0" * 64,
              "--out",
              scratchRoot.resolve("out.scls").toString
            )
          )
          _ = assertEquals(exportSclsCli, ExitCode(1))
        yield ()
      }
  }
