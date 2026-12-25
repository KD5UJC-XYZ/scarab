// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.{IO, Ref}
import cats.mtl.{Ask, Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.charset.StandardCharsets
import java.nio.file.{Files as JFiles, Path as JPath}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, MirrorState}
import xyz.kd5ujc.scarab.ledger.{FormatVersion, NodeError, RecordedBuild, StorageError}
import xyz.kd5ujc.scarab.node.{Main, MirrorRules, NodeSetup, ReceivedBlockRecovery}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

import StorageTestKit.*

/** A database whose snapshots were written under another reference build than the configured one is
  * refused at start, and nothing in it changes (#1969): the refusal comes before any store is
  * opened, so every snapshot, checkpoint and UTxO file stays byte for byte as it was. A corrupt
  * snapshot is not judged by its build: the restore's fallback keeps deleting it.
  */
class SnapshotBuildSuite extends CatsEffectSuite:
  private val setup = NodeSetup
    .fromDirectory(ReferenceBuild.Default)(JPath.of("fixtures/eras/genesis"))
    .fold(e => fail(e.message), identity)
  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())

  private def fixture(version: Int): Array[Byte] =
    JFiles.readAllBytes(JPath.of(s"fixtures/snapshot-v$version/eras/conway-730.bin"))

  private val v10 = FileLedgerSnapshots.verified(fixture(10)).fold(e => fail(e.message), identity)
  private val name = SnapshotV10
    .sidecarOf(v10)
    .toOption
    .flatMap(_.anchor)
    .map(FileLedgerSnapshots.nameOf)
    .getOrElse(fail("a fixture without an anchor"))
  private val stem = name.stripSuffix(".bin")

  /** The fixture's content recorded under the build named `build`, its other sections unchanged. */
  private def recordedAs(build: String): Array[Byte] =
    val written = ReferenceBuild.Release11_1.name.getBytes(StandardCharsets.US_ASCII)
    val named = build.getBytes(StandardCharsets.US_ASCII)
    SnapshotV10.Magic ++ Array(named.length.toByte) ++ named ++
      v10.drop(SnapshotV10.Magic.length + 1 + written.length)

  private def underBuild(build: ReferenceBuild): Array[Byte] =
    FileLedgerSnapshots.closed(recordedAs(build.name))

  private val builds = ReferenceBuild.values.toVector
  private val pairs = for recorded <- builds; configured <- builds yield (recorded, configured)

  /** A database: its identity, `snapshot` as its only snapshot, a UTxO store and the snapshot's
    * checkpoint, and immutable and volatile files that an open would have to repair (so that an
    * open of any store changes them).
    */
  private def seed(dir: Path, snapshot: Array[Byte]): IO[Unit] =
    Vector(
      NetworkIdentityFile.FileName -> setup.identity
        .renderAs(FormatVersion.V6)
        .getBytes(StandardCharsets.UTF_8),
      s"snapshots/$name" -> snapshot,
      s"utxo/checkpoints/$stem/CURRENT" -> "MANIFEST-000004\n".getBytes(StandardCharsets.US_ASCII),
      s"utxo/checkpoints/$stem/000009.sst" -> Array[Byte](9, 9, 9),
      "utxo/live/CURRENT" -> "MANIFEST-000004\n".getBytes(StandardCharsets.US_ASCII),
      "utxo/live/000008.sst" -> Array[Byte](8, 8, 8),
      "immutable/format" -> s"${FileImmutableStore.FormatText} chunkSlots=100\n"
        .getBytes(StandardCharsets.UTF_8),
      "immutable/00000.index" -> (FileImmutableStore.IndexMagic ++ Array[Byte](1, 2, 3)),
      "immutable/00000.chunk" -> Array[Byte](1, 2, 3, 4),
      "volatile/00000000.log" -> Array[Byte](1, 2, 3)
    ).traverse_ { (file, bytes) =>
      IO.blocking {
        val path = (dir / file).toNioPath
        JFiles.createDirectories(path.getParent)
        JFiles.write(path, bytes)
      }.void
    }

  /** Every file under `dir` and its bytes. */
  private def tree(dir: Path): IO[Map[String, Vector[Byte]]] = IO.blocking {
    val stream = JFiles.walk(dir.toNioPath)
    try
      stream
        .iterator()
        .asScala
        .filter(JFiles.isRegularFile(_))
        .map(path => dir.toNioPath.relativize(path).toString -> JFiles.readAllBytes(path).toVector)
        .toMap
    finally stream.close()
  }

  private def preflight(dir: Path, build: ReferenceBuild) =
    attempt(
      ChainStorage.preflight[IO](
        dir,
        Some(setup.identity),
        byronEpochSlots = setup.geometry.byron.epochSlots,
        chunkSlots = 100,
        referenceBuild = Some(build)
      )
    )

  /** Open the database in `dir` under `build` (none: the configuration names no build, and the
    * snapshot format's layout is `layout` 's): the result, and how many times the backing was
    * reset.
    */
  private def open(dir: Path, build: Option[ReferenceBuild], layout: ReferenceLayout) =
    given SnapshotFormat[IO, MirrorState] = SnapshotV10.format[IO](SnapshotCheck.Full, layout)
    for
      resets <- Ref.of[IO, Int](0)
      backing = new StateBacking[IO, MirrorState]:
        def advance(state: MirrorState)(using Raise[IO, StorageError]) = IO.unit
        def settled(state: MirrorState)(using Raise[IO, StorageError]) = IO.pure(state)
        def checkpoint(anchor: BlockRef)(using Raise[IO, StorageError]) =
          IO.pure(CheckpointBinding.Unbacked)
        def admit(anchor: Option[BlockRef], binding: CheckpointBinding)(using
            Raise[IO, StorageError]
        ) = IO.pure(Right(()))
        def restore(anchor: Option[BlockRef])(using Raise[IO, StorageError]) = IO.pure(true)
        def reset(using Raise[IO, StorageError]) = resets.update(_ + 1)
        def retain(stems: Set[String])(using Raise[IO, StorageError]) = IO.unit
        def trim(stems: Set[String])(using Raise[IO, StorageError]) =
          IO.pure(Vector.empty[(String, StorageError)])
      result <- Handle
        .allow[NodeError](
          ChainStorage
            .open[IO, MirrorState](
              dir,
              ChainStorage.Config(
                SnapshotPolicy.EverySlots(100),
                byronEpochSlots = setup.geometry.byron.epochSlots,
                chunkSlots = 100,
                identity = Some(setup.identity),
                referenceBuild = build
              ),
              MirrorRules[IO](
                setup.praos,
                setup.globals,
                setup.byronRules,
                setup.handOver,
                setup.byronHistory,
                xyz.kd5ujc.scarab.plutus.PlutusBackend.default
              ),
              setup.mirrorStart,
              _ => IO.unit,
              backing,
              _ => IO.unit,
              snapshotMigration = Some(SnapshotMigration.toCurrent[IO])
            )(ReceivedBlockRecovery.startUp(setup.geometry.byron.epochSlots))
            .use(_ => IO.unit)
            .map(_.asRight[NodeError])
        )
        .rescue(e => IO.pure(e.asLeft[Unit]))
      resetCount <- resets.get
    yield (result, resetCount)

  // ---- what a header says, and what the reader admits

  test("a V10 header names its build; a renamed one is read as the build it became") {
    assertEquals(
      SnapshotBuild.recorded(v10),
      Some(RecordedBuild.Known(ReferenceBuild.Release11_1))
    )
    builds.foreach(build =>
      assertEquals(
        SnapshotBuild.recorded(recordedAs(build.name).take(SnapshotBuild.HeaderBytes)),
        Some(RecordedBuild.Known(build)),
        build.name
      )
    )
    ReferenceBuild.renamed.foreach((former, build) =>
      assertEquals(
        SnapshotBuild.recorded(recordedAs(former)),
        Some(RecordedBuild.Known(build)),
        former
      )
    )
    assertEquals(SnapshotBuild.recorded(recordedAs("11.9")), Some(RecordedBuild.Unknown("11.9")))
  }

  test("a file of an earlier version holds 11.1, the build its migration records") {
    Vector(
      FormatVersion.V5 -> 5,
      FormatVersion.V7 -> 7,
      FormatVersion.V8 -> 8,
      FormatVersion.V9 -> 9
    )
      .foreach { (version, n) =>
        val content = FileLedgerSnapshots.verified(fixture(n)).fold(e => fail(e.message), identity)
        val migrated = SnapshotMigration
          .converted(version, content)
          .flatMap(SnapshotV10.recordedOf)
          .fold(e => fail(e.message), identity)
        assertEquals(migrated, ReferenceBuild.Release11_1.name, s"V$n migrated")
        assertEquals(
          SnapshotBuild.recorded(content.take(SnapshotBuild.HeaderBytes)),
          Some(RecordedBuild.Known(ReferenceBuild.Release11_1)),
          s"V$n"
        )
      }
  }

  test("a header of no readable version, or a V10 one whose build is not framed, is not judged") {
    assertEquals(SnapshotBuild.recorded("SCRBSNPB".getBytes(StandardCharsets.US_ASCII)), None)
    assertEquals(SnapshotBuild.recorded("SCRBSNP4".getBytes(StandardCharsets.US_ASCII)), None)
    assertEquals(SnapshotBuild.recorded(SnapshotV10.Magic ++ Array[Byte](0)), None)
    assertEquals(SnapshotBuild.recorded(SnapshotV10.Magic ++ Array[Byte](4, 0x31)), None)
  }

  test("the check admits exactly what the V10 reader reads, for every pair of builds") {
    pairs.foreach { (recorded, configured) =>
      val reader = SnapshotV10.sections(recordedAs(recorded.name), ReferenceLayout.of(configured))
      val refused = reader match
        case Left(_: StorageError.ReferenceBuildMismatch) => true
        case _                                            => false
      assertEquals(
        SnapshotBuild.reads(configured, RecordedBuild.Known(recorded)),
        !refused,
        s"${recorded.name} under ${configured.name}: $reader"
      )
    }
    builds.foreach(configured =>
      assert(!SnapshotBuild.reads(configured, RecordedBuild.Unknown("11.9")), configured.name)
    )
  }

  // ---- the start

  for (recorded, configured) <- pairs if recorded != configured do
    test(s"a database of ${recorded.name} is refused under ${configured.name}; nothing changes") {
      tempDir.use { dir =>
        for
          _ <- seed(dir, underBuild(recorded))
          before <- tree(dir)
          (result, resets) <- open(dir, Some(configured), ReferenceLayout.of(configured))
          after <- tree(dir)
        yield
          assertEquals(
            result,
            Left(
              StorageError.ReferenceBuildChanged(
                (dir / "snapshots" / name).toString,
                RecordedBuild.Known(recorded),
                configured
              )
            )
          )
          assertEquals(after, before)
          assertEquals(resets, 0)
      }
    }

  test("a database recorded under a build this build does not know is refused; nothing changes") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, FileLedgerSnapshots.closed(recordedAs("leios-rc-2026w47")))
        before <- tree(dir)
        (result, resets) <- open(
          dir,
          Some(ReferenceBuild.Leios),
          ReferenceLayout.of(ReferenceBuild.Leios)
        )
        after <- tree(dir)
      yield
        assertEquals(
          result,
          Left(
            StorageError.ReferenceBuildChanged(
              (dir / "snapshots" / name).toString,
              RecordedBuild.Unknown("leios-rc-2026w47"),
              ReferenceBuild.Leios
            )
          )
        )
        assertEquals(after, before)
        assertEquals(resets, 0)
    }
  }

  test("a previous-version database, which holds 11.1, is refused under 11.2 before it migrates") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, fixture(8))
        before <- tree(dir)
        result <- preflight(dir, ReferenceBuild.Release11_2)
        after <- tree(dir)
      yield
        assertEquals(
          result.void,
          Left(
            StorageError.ReferenceBuildChanged(
              (dir / "snapshots" / name).toString,
              RecordedBuild.Known(ReferenceBuild.Release11_1),
              ReferenceBuild.Release11_2
            )
          )
        )
        assertEquals(after, before)
    }
  }

  for build <- builds do
    test(s"a database of ${build.name} passes the check under ${build.name}") {
      tempDir.use { dir =>
        for
          _ <- seed(dir, underBuild(build))
          before <- tree(dir)
          result <- preflight(dir, build)
          after <- tree(dir)
        yield
          assert(result.isRight, result.toString)
          assertEquals(after, before)
      }
    }

  test("a snapshot of another build whose checksum fails is corrupt: left to the restore") {
    tempDir.use { dir =>
      val closed = underBuild(ReferenceBuild.Leios)
      for
        _ <- seed(dir, closed.updated(closed.length - 1, (closed.last ^ 1).toByte))
        result <- preflight(dir, ReferenceBuild.Release11_1)
      yield assert(result.isRight, result.toString)
    }
  }

  test("the newest snapshot of another build is named, whatever the older ones hold") {
    tempDir.use { dir =>
      val older = "snapshot-00000000000000000001-1.bin"
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Leios))
        _ <- IO.blocking(
          JFiles.write(
            (dir / "snapshots" / older).toNioPath,
            underBuild(ReferenceBuild.Release11_2)
          )
        )
        result <- preflight(dir, ReferenceBuild.Release11_1)
      yield assertEquals(
        result.void,
        Left(
          StorageError.ReferenceBuildChanged(
            (dir / "snapshots" / name).toString,
            RecordedBuild.Known(ReferenceBuild.Leios),
            ReferenceBuild.Release11_1
          )
        )
      )
    }
  }

  test(
    "with no build configured, the restore stops on a snapshot of another layout; nothing deleted"
  ) {
    tempDir.use { dir =>
      val snapshot = dir / "snapshots" / name
      for
        _ <- IO.blocking {
          JFiles.createDirectories(snapshot.toNioPath.getParent)
          JFiles.write(
            (dir / NetworkIdentityFile.FileName).toNioPath,
            setup.identity.renderAs(FormatVersion.V6).getBytes(StandardCharsets.UTF_8)
          )
          JFiles.write(snapshot.toNioPath, underBuild(ReferenceBuild.Release11_1))
        }
        (result, resets) <- open(dir, None, ReferenceLayout.of(ReferenceBuild.Leios))
        kept <- IO.blocking(JFiles.readAllBytes(snapshot.toNioPath).toVector)
      yield
        assertEquals(
          result,
          Left(
            StorageError.ReferenceBuildChanged(
              (dir / "snapshots").toString,
              RecordedBuild.Known(ReferenceBuild.Release11_1),
              ReferenceBuild.Leios
            )
          )
        )
        assertEquals(kept, underBuild(ReferenceBuild.Release11_1).toVector)
        assertEquals(resets, 0)
    }
  }

  test(
    "Main refuses an 11.1 database under --reference-build 11.2, exit status 1; nothing changes"
  ) {
    (tempDir, tempDir).tupled.use { (dir, logs) =>
      val log = logs / "node.log"
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_1))
        before <- tree(dir)
        code <- Main.run(
          List(
            "follow",
            "--genesis-dir",
            "fixtures/eras/genesis",
            "--db",
            dir.toString,
            "--reference-build",
            ReferenceBuild.Release11_2.name,
            "--peer",
            "127.0.0.1:1",
            "--log-stdout",
            "off",
            "--log-file",
            log.toString
          )
        )
        after <- tree(dir)
        lines <- IO.blocking(
          if JFiles.exists(log.toNioPath) then JFiles.readAllLines(log.toNioPath).asScala.toList
          else Nil
        )
      yield
        val errors = lines
          .flatMap(io.circe.parser.parse(_).toOption)
          .filter(_.hcursor.get[String]("event").toOption.contains("error"))
          .flatMap(_.hcursor.get[String]("message").toOption)
        assertEquals(code, cats.effect.ExitCode(1))
        assert(
          errors.exists(
            _.contains(
              s"the database was written under the reference build ${ReferenceBuild.Release11_1.describe}"
            )
          ),
          errors.toString
        )
        assertEquals(after, before)
    }
  }

  test("the refusal names both builds and the two ways out") {
    val known = StorageError.ReferenceBuildChanged(
      "db/snapshots/snapshot-1-1.bin",
      RecordedBuild.Known(ReferenceBuild.Release11_2),
      ReferenceBuild.Release11_1
    )
    val unknown = StorageError.ReferenceBuildChanged(
      "db/snapshots/snapshot-1-1.bin",
      RecordedBuild.Unknown("11.9"),
      ReferenceBuild.Release11_1
    )
    Vector(
      ReferenceBuild.Release11_2.describe,
      ReferenceBuild.Release11_1.describe,
      "db/snapshots/snapshot-1-1.bin",
      "nothing was changed",
      s"start with --reference-build ${ReferenceBuild.Release11_2.name}",
      "remove <db>/snapshots and <db>/utxo",
      "sync a new database"
    ).foreach(part => assert(known.message.contains(part), s"$part in ${known.message}"))
    Vector("'11.9'", "the Scarab build that wrote it", "remove <db>/snapshots and <db>/utxo")
      .foreach(part => assert(unknown.message.contains(part), s"$part in ${unknown.message}"))
  }
