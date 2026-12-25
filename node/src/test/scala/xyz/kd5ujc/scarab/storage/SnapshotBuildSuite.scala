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

/** A database whose newest intact snapshot was written under another reference build than the
  * configured one is refused at start, and nothing in it changes (#1969): the refusal comes before
  * any store is opened, so every snapshot, checkpoint and UTxO file stays byte for byte as it was.
  * A snapshot the restore or the migration would pass over as corrupt is not judged by its build,
  * and older snapshots do not decide.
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

  /** Names that sort after and before the fixture's, the order the restore tries them in. */
  private val newer = "snapshot-99999999999999999999-1.bin"
  private val older = "snapshot-00000000000000000001-1.bin"

  private def put(dir: Path, file: String, bytes: Array[Byte]): IO[Unit] =
    IO.blocking(JFiles.write((dir / "snapshots" / file).toNioPath, bytes)).void

  private def changed(
      dir: Path,
      file: String,
      recorded: RecordedBuild,
      configured: ReferenceBuild,
      older: List[RecordedBuild] = Nil
  ): Either[StorageError, Unit] =
    Left(
      StorageError.ReferenceBuildChanged(
        (dir / "snapshots" / file).toString,
        recorded,
        configured,
        older
      )
    )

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

  /** Open the database in `dir` under `build`, as the node does: the result, and how many times the
    * backing was reset.
    */
  private def open(dir: Path, build: ReferenceBuild) =
    given SnapshotFormat[IO, MirrorState] =
      SnapshotV10.format[IO](SnapshotCheck.Full, ReferenceLayout.of(build))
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
                referenceBuild = Some(build)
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

  for (recorded, configured) <- pairs do
    if ReferenceLayout.of(configured).reads(recorded) then
      test(
        s"a database of ${recorded.name} passes the check under ${configured.name}, of its layout"
      ) {
        tempDir.use { dir =>
          for
            _ <- seed(dir, underBuild(recorded))
            before <- tree(dir)
            result <- preflight(dir, configured)
            after <- tree(dir)
          yield
            assert(result.isRight, result.toString)
            assertEquals(after, before)
        }
      }
    else
      test(s"a database of ${recorded.name} is refused under ${configured.name}; nothing changes") {
        tempDir.use { dir =>
          for
            _ <- seed(dir, underBuild(recorded))
            before <- tree(dir)
            (result, resets) <- open(dir, configured)
            after <- tree(dir)
          yield
            assertEquals(result, changed(dir, name, RecordedBuild.Known(recorded), configured))
            assertEquals(after, before)
            assertEquals(resets, 0)
        }
      }

  test("a database recorded under a build this build does not know is refused; nothing changes") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, FileLedgerSnapshots.closed(recordedAs("leios-rc-2026w47")))
        before <- tree(dir)
        (result, resets) <- open(dir, ReferenceBuild.Leios)
        after <- tree(dir)
      yield
        assertEquals(
          result,
          changed(dir, name, RecordedBuild.Unknown("leios-rc-2026w47"), ReferenceBuild.Leios)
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
          changed(
            dir,
            name,
            RecordedBuild.Known(ReferenceBuild.Release11_1),
            ReferenceBuild.Release11_2
          )
        )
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

  test("the newest intact snapshot decides: Leios over an older 11.2 one admits Leios alone") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Leios))
        _ <- put(dir, older, underBuild(ReferenceBuild.Release11_2))
        before <- tree(dir)
        underLeios <- preflight(dir, ReferenceBuild.Leios)
        under112 <- preflight(dir, ReferenceBuild.Release11_2)
        under111 <- preflight(dir, ReferenceBuild.Release11_1)
        after <- tree(dir)
      yield
        assert(underLeios.isRight, s"the build the refusal names is admitted: $underLeios")
        val beside = List(RecordedBuild.Known(ReferenceBuild.Release11_2))
        assertEquals(
          under112.void,
          changed(
            dir,
            name,
            RecordedBuild.Known(ReferenceBuild.Leios),
            ReferenceBuild.Release11_2,
            beside
          )
        )
        assertEquals(
          under111.void,
          changed(
            dir,
            name,
            RecordedBuild.Known(ReferenceBuild.Leios),
            ReferenceBuild.Release11_1,
            beside
          )
        )
        assertEquals(after, before)
    }
  }

  test("an intact snapshot older than one of this build does not decide, of any version") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_2))
        _ <- put(dir, older, fixture(8))
        _ <- put(dir, "snapshot-00000000000000000002-2.bin", underBuild(ReferenceBuild.Leios))
        before <- tree(dir)
        result <- preflight(dir, ReferenceBuild.Release11_2)
        after <- tree(dir)
      yield
        assert(result.isRight, result.toString)
        assertEquals(after, before)
    }
  }

  test("a corrupt newest snapshot is passed over: the intact older one of another build refuses") {
    tempDir.use { dir =>
      val closed = underBuild(ReferenceBuild.Release11_1)
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Leios))
        _ <- put(dir, newer, closed.updated(closed.length - 1, (closed.last ^ 1).toByte))
        before <- tree(dir)
        result <- preflight(dir, ReferenceBuild.Release11_1)
        after <- tree(dir)
      yield
        assertEquals(
          result.void,
          changed(dir, name, RecordedBuild.Known(ReferenceBuild.Leios), ReferenceBuild.Release11_1)
        )
        assertEquals(after, before)
    }
  }

  test(
    "a short V10 file names no build, its checksum not read as one: the older snapshot decides"
  ) {
    val short =
      FileLedgerSnapshots.closed(
        SnapshotV10.Magic ++ Array[Byte](6) ++ "leios".getBytes(StandardCharsets.US_ASCII)
      )
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_1))
        _ <- put(dir, newer, short)
        before <- tree(dir)
        result <- preflight(dir, ReferenceBuild.Release11_1)
        after <- tree(dir)
      yield
        FileLedgerSnapshots.verified(short).flatMap(SnapshotV10.recordedOf) match
          case Left(error) =>
            assertEquals(
              LedgerSnapshots.Fallback.of(error),
              LedgerSnapshots.Fallback.Delete,
              error.toString
            )
          case Right(found) => fail(s"the restore reads a build from it: $found")
        assert(result.isRight, result.toString)
        assertEquals(after, before)
    }
  }

  test(
    "a previous-version file that does not convert is passed over, as the migration passes it over"
  ) {
    val corrupt = FileLedgerSnapshots.closed(SnapshotV8.Magic)
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_2))
        _ <- put(dir, newer, corrupt)
        before <- tree(dir)
        result <- preflight(dir, ReferenceBuild.Release11_2)
        after <- tree(dir)
      yield
        FileLedgerSnapshots
          .verified(corrupt)
          .flatMap(SnapshotMigration.converted(FormatVersion.V8, _)) match
          case Left(error) =>
            assertEquals(
              LedgerSnapshots.Fallback.of(error),
              LedgerSnapshots.Fallback.Delete,
              error.toString
            )
          case Right(_) => fail("the migration converts it")
        assert(result.isRight, result.toString)
        assertEquals(after, before)
    }
  }

  /** `follow` on the database in `dir`, through the node's own entry point, with `flags` added: its
    * exit status and the messages of its `error` lines.
    */
  private def follow(dir: Path, flags: List[String]) =
    tempDir.use { logs =>
      val log = logs / "node.log"
      for
        code <- Main.run(
          List(
            "follow",
            "--genesis-dir",
            "fixtures/eras/genesis",
            "--db",
            dir.toString,
            "--peer",
            "127.0.0.1:1",
            "--log-stdout",
            "off",
            "--log-file",
            log.toString
          ) ++ flags
        )
        lines <- IO.blocking(
          if JFiles.exists(log.toNioPath) then JFiles.readAllLines(log.toNioPath).asScala.toList
          else Nil
        )
      yield code -> lines
        .flatMap(io.circe.parser.parse(_).toOption)
        .filter(_.hcursor.get[String]("event").toOption.contains("error"))
        .flatMap(_.hcursor.get[String]("message").toOption)
    }

  for (recorded, flags) <- Vector(
      ReferenceBuild.Release11_1 -> List("--reference-build", ReferenceBuild.Release11_2.name),
      ReferenceBuild.Release11_2 -> Nil
    )
  do
    val started = flags.lastOption.fold("no --reference-build (11.1)")(b => s"--reference-build $b")
    test(
      s"the node refuses a ${recorded.name} database started with $started: exit 1, nothing changes"
    ) {
      tempDir.use { dir =>
        for
          _ <- seed(dir, underBuild(recorded))
          before <- tree(dir)
          outcome <- follow(dir, flags)
          after <- tree(dir)
        yield
          val (code, errors) = outcome
          assertEquals(code, cats.effect.ExitCode(1))
          assert(
            errors.exists(message =>
              message.startsWith("the database's newest intact ledger snapshot (") &&
                message.contains(s"was written under the reference build ${recorded.describe},")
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
      ReferenceBuild.Release11_1,
      Nil
    )
    val unknown = StorageError.ReferenceBuildChanged(
      "db/snapshots/snapshot-1-1.bin",
      RecordedBuild.Unknown("11.9"),
      ReferenceBuild.Release11_1,
      Nil
    )
    val mixed = StorageError.ReferenceBuildChanged(
      "db/snapshots/snapshot-2-2.bin",
      RecordedBuild.Known(ReferenceBuild.Leios),
      ReferenceBuild.Release11_2,
      List(RecordedBuild.Known(ReferenceBuild.Release11_2))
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
    Vector(known, unknown).foreach(single =>
      assert(!single.message.contains("older snapshots"), single.message)
    )
    Vector(
      s"its older snapshots, of the reference build ${ReferenceBuild.Release11_2.describe}, are not used",
      "a start restores from the newest intact one",
      s"start with --reference-build ${ReferenceBuild.Leios.name}"
    ).foreach(part => assert(mixed.message.contains(part), s"$part in ${mixed.message}"))
  }
