// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.mtl.{Ask, Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.charset.StandardCharsets
import java.nio.file.{Files as JFiles, LinkOption, Path as JPath}
import java.nio.file.attribute.{BasicFileAttributes, PosixFilePermissions}
import munit.CatsEffectSuite
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, MirrorState}
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import xyz.kd5ujc.scarab.ledger.{
  FormatVersion,
  GenesisFileHash,
  NetworkIdentity,
  NodeError,
  RecordedBuild,
  RecordedSnapshot,
  StorageError,
  StorageStructureError
}
import xyz.kd5ujc.scarab.node.{Main, MirrorRules, NodeSetup, ReceivedBlockRecovery}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

import StorageTestKit.*

/** A database holding an intact snapshot written under another reference build than the configured
  * one, published or left complete as the writer's temporary file, is refused at start, and nothing
  * in it changes (#1969): the refusal comes before any store is opened, so every snapshot,
  * checkpoint and UTxO file stays byte for byte as it was, and no start deletes such a snapshot. A
  * snapshot whose checksum fails is not judged by its build.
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

  /** The refusal of a start under `configured` naming `found`, newest first. */
  private def changed(
      dir: Path,
      configured: ReferenceBuild,
      first: (String, RecordedBuild),
      rest: (String, RecordedBuild)*
  ): Either[StorageError, Unit] =
    Left(
      StorageError.ReferenceBuildChanged(
        NonEmptyList(first, rest.toList)
          .map((file, build) => RecordedSnapshot((dir / "snapshots" / file).toString, build)),
        configured
      )
    )

  private def known(build: ReferenceBuild) = RecordedBuild.Known(build)

  /** The network as `build` is configured for it: 12.0 always has a Dijkstra genesis. */
  private def network(build: ReferenceBuild): NetworkIdentity = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      setup.identity
    case ReferenceBuild.Release12_0 =>
      setup.identity.copy(dijkstraGenesis = Some(GenesisFileHash(Bytes(Vector.fill(32)(7)))))

  /** The identity file of a database that `build` can go on with: of the previous version, but
    * under 12.0, which records its genesis in every database it makes.
    */
  private def recordedIdentity(build: ReferenceBuild): String = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
      network(build).renderAs(FormatVersion.V6)
    case ReferenceBuild.Release12_0 => network(build).render

  /** A database: its identity, `snapshots` in its snapshot directory, a UTxO store and the
    * fixture's checkpoint, and immutable and volatile files that an open would have to repair (so
    * that an open of any store changes them, and every anchor is beyond the immutable tip).
    */
  private def seedWith(
      dir: Path,
      snapshots: List[(String, Array[Byte])],
      configured: ReferenceBuild
  ): IO[Unit] =
    (Vector(
      NetworkIdentityFile.FileName -> recordedIdentity(configured).getBytes(StandardCharsets.UTF_8),
      s"utxo/checkpoints/$stem/CURRENT" -> "MANIFEST-000004\n".getBytes(StandardCharsets.US_ASCII),
      s"utxo/checkpoints/$stem/000009.sst" -> Array[Byte](9, 9, 9),
      "utxo/live/CURRENT" -> "MANIFEST-000004\n".getBytes(StandardCharsets.US_ASCII),
      "utxo/live/000008.sst" -> Array[Byte](8, 8, 8),
      "immutable/format" -> s"${FileImmutableStore.FormatText} chunkSlots=100\n"
        .getBytes(StandardCharsets.UTF_8),
      "immutable/00000.index" -> (FileImmutableStore.IndexMagic ++ Array[Byte](1, 2, 3)),
      "immutable/00000.chunk" -> Array[Byte](1, 2, 3, 4),
      "volatile/00000000.log" -> Array[Byte](1, 2, 3)
    ) ++ snapshots.map((file, bytes) => s"snapshots/$file" -> bytes)).traverse_ { (file, bytes) =>
      IO.blocking {
        val path = (dir / file).toNioPath
        JFiles.createDirectories(path.getParent)
        JFiles.write(path, bytes)
      }.void
    }

  /** A database with `snapshot` as its only snapshot, under the fixture's name. */
  private def seed(
      dir: Path,
      snapshot: Array[Byte],
      configured: ReferenceBuild = ReferenceBuild.Release11_1
  ): IO[Unit] =
    seedWith(dir, List(name -> snapshot), configured)

  private def broken(file: Array[Byte]): Array[Byte] =
    file.updated(file.length - 1, (file.last ^ 1).toByte)

  /** A V10 file of the magic, a complete build name and its checksum, with no binding or body. */
  private def bare(build: ReferenceBuild): Array[Byte] =
    val named = build.name.getBytes(StandardCharsets.US_ASCII)
    FileLedgerSnapshots.closed(SnapshotV10.Magic ++ Array(named.length.toByte) ++ named)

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
      StorageTestKit.checked(
        dir,
        Some(network(build)),
        byronEpochSlots = setup.geometry.byron.epochSlots,
        chunkSlots = 100,
        referenceBuild = build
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
          StorageTestKit
            .opened[IO, MirrorState](
              dir,
              StorageTestKit.Opening(
                SnapshotPolicy.EverySlots(100),
                byronEpochSlots = setup.geometry.byron.epochSlots,
                chunkSlots = 100,
                identity = Some(network(build)),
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
            )(ReceivedBlockRecovery.startUp(setup.geometry.byron.epochSlots, build))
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
            _ <- seed(dir, underBuild(recorded), configured)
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
            assertEquals(result, changed(dir, configured, name -> known(recorded)))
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
          changed(dir, ReferenceBuild.Leios, name -> RecordedBuild.Unknown("leios-rc-2026w47"))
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
          changed(dir, ReferenceBuild.Release11_2, name -> known(ReferenceBuild.Release11_1))
        )
        assertEquals(after, before)
    }
  }

  test("a snapshot of another build whose checksum fails is corrupt: left to the restore") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, broken(underBuild(ReferenceBuild.Leios)))
        result <- preflight(dir, ReferenceBuild.Release11_1)
      yield assert(result.isRight, result.toString)
    }
  }

  test("a short V10 file names no build, its checksum not read as one: it is left to the restore") {
    val short = FileLedgerSnapshots.closed(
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
        assertEquals(FileLedgerSnapshots.verified(short).map(SnapshotBuild.recorded), Right(None))
        assert(result.isRight, result.toString)
        assertEquals(after, before)
    }
  }

  // ---- the examples of the reviews of #1980: no start deletes an intact snapshot of another build

  test("a newer snapshot of this build that the restore rejects is no way past the check") {
    // the 11.1 snapshot's anchor is beyond the immutable tip: the restore would delete it and then
    // the older 11.2 one; the check refuses on the 11.2 one, whichever the restore would use
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_1))
        _ <- put(dir, older, underBuild(ReferenceBuild.Release11_2))
        before <- tree(dir)
        (result, resets) <- open(dir, ReferenceBuild.Release11_1)
        after <- tree(dir)
      yield
        assertEquals(
          result,
          changed(dir, ReferenceBuild.Release11_1, older -> known(ReferenceBuild.Release11_2))
        )
        assertEquals(after, before)
        assertEquals(resets, 0)
    }
  }

  test("every intact snapshot of another build is named, so moving the named files out ends it") {
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Leios))
        _ <- put(dir, older, underBuild(ReferenceBuild.Release11_2))
        before <- tree(dir)
        underLeios <- preflight(dir, ReferenceBuild.Leios)
        under112 <- preflight(dir, ReferenceBuild.Release11_2)
        under111 <- preflight(dir, ReferenceBuild.Release11_1)
        after <- tree(dir)
        _ <- IO.blocking(JFiles.delete((dir / "snapshots" / older).toNioPath))
        moved <- preflight(dir, ReferenceBuild.Leios)
      yield
        assertEquals(
          underLeios.void,
          changed(dir, ReferenceBuild.Leios, older -> known(ReferenceBuild.Release11_2))
        )
        assertEquals(
          under112.void,
          changed(dir, ReferenceBuild.Release11_2, name -> known(ReferenceBuild.Leios))
        )
        assertEquals(
          under111.void,
          changed(
            dir,
            ReferenceBuild.Release11_1,
            name -> known(ReferenceBuild.Leios),
            older -> known(ReferenceBuild.Release11_2)
          )
        )
        assertEquals(after, before)
        assert(moved.isRight, s"with the named 11.2 file moved out, Leios starts: $moved")
    }
  }

  test("a snapshot of another build is judged by its header and checksum alone, its body unread") {
    // a V10 file with no binding or body, and a V8 file that does not convert: each names a build
    // and passes its checksum, so each refuses; the operator moves a file known to be bad out
    tempDir.use { dir =>
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_1))
        _ <- put(dir, newer, bare(ReferenceBuild.Release11_2))
        bare112 <- preflight(dir, ReferenceBuild.Release11_1)
        under112 <- preflight(dir, ReferenceBuild.Release11_2)
        _ <- put(dir, newer, FileLedgerSnapshots.closed(SnapshotV8.Magic))
        bareV8 <- preflight(dir, ReferenceBuild.Release11_2)
      yield
        assertEquals(
          bare112.void,
          changed(dir, ReferenceBuild.Release11_1, newer -> known(ReferenceBuild.Release11_2))
        )
        assertEquals(
          under112.void,
          changed(dir, ReferenceBuild.Release11_2, name -> known(ReferenceBuild.Release11_1))
        )
        assertEquals(
          bareV8.void,
          changed(
            dir,
            ReferenceBuild.Release11_2,
            newer -> known(ReferenceBuild.Release11_1),
            name -> known(ReferenceBuild.Release11_1)
          )
        )
    }
  }

  // ---- the guarantee, over arbitrary snapshot directories

  /** A snapshot file of any kind a directory can hold: V10 under a known, former or unknown name,
    * an earlier version, either with its checksum or with it broken, a file cut short anywhere, a
    * V10 file with no body, and a V10 file whose name runs into its checksum.
    */
  private val snapshotFile: Gen[Array[Byte]] =
    val names =
      builds.map(_.name) ++ ReferenceBuild.renamed.keys ++ Vector("leios-rc-2026w47", "11.9")
    val whole = Gen.oneOf(
      Gen.oneOf(names).map(n => FileLedgerSnapshots.closed(recordedAs(n))),
      Gen.oneOf(5, 7, 8, 9).map(fixture),
      Gen.oneOf(builds).map(bare),
      Gen.const(FileLedgerSnapshots.closed(SnapshotV8.Magic)),
      Gen.const(
        FileLedgerSnapshots.closed(
          SnapshotV10.Magic ++ Array[Byte](6) ++ "leios".getBytes(StandardCharsets.US_ASCII)
        )
      )
    )
    Gen.frequency(
      4 -> whole,
      2 -> whole.map(broken),
      1 -> whole.flatMap(file =>
        Gen
          .oneOf(
            Gen.const(0),
            Gen.const(SnapshotV10.Magic.length + 1),
            Gen.choose(0, file.length - 1)
          )
          .map(file.take)
      )
    )

  private val directory: Gen[(ReferenceBuild, List[(String, Array[Byte])])] =
    for
      configured <- Gen.oneOf(builds)
      count <- Gen.choose(0, 4)
      slots <- Gen.pick(count, 1 to 40).map(_.toList.sorted)
      files <- Gen.listOfN(count, snapshotFile)
      temporaries <- Gen.listOfN(count, Gen.frequency(5 -> "", 1 -> ".tmp"))
      atAnchor <- Gen.oneOf(true, false)
    yield
      val named = slots
        .lazyZip(files)
        .lazyZip(temporaries)
        .toList
        .map((slot, bytes, suffix) => f"snapshot-$slot%020d-$slot.bin$suffix" -> bytes)
      // the fixture's own name, whose checkpoint the database holds, for one of them
      configured -> named.headOption
        .filter(_ => atAnchor)
        .fold(named)(first => (name -> first._2) :: named.tail)

  /** The files of `files` a start under `configured` must not delete or rewrite, newest first: the
    * checksum holds (read whole) and the header names a build of another layout.
    */
  private def guarded(configured: ReferenceBuild, files: List[(String, Array[Byte])]) =
    files
      .sortBy(_._1)
      .reverse
      .flatMap((file, bytes) =>
        FileLedgerSnapshots
          .verified(bytes)
          .toOption
          .flatMap(content => SnapshotBuild.recorded(content.take(SnapshotBuild.HeaderBytes)))
          .filterNot(SnapshotBuild.reads(configured, _))
          .map(file -> _)
      )

  /** The refusals of the format check, which keeps its place before the stores open: a file of no
    * snapshot kind, a short version header, and a version this build no longer reads.
    */
  private def formatRefusal(error: StorageError): Boolean = error match
    case StorageError.Corrupt(_, StorageStructureError.WrongFileKind(_))      => true
    case StorageError.Corrupt(_, SnapshotReadError.VersionHeaderLength(_, _)) => true
    case _: StorageError.VersionMismatch                                      => true
    case _                                                                    => false

  test("no start deletes or rewrites an intact snapshot of another build: it refuses unchanged") {
    val cases = Gen
      .listOfN(80, directory)
      .apply(Gen.Parameters.default, Seed(1969L))
      .getOrElse(fail("no directories"))
    cases.zipWithIndex
      .traverse { case ((configured, files), n) =>
        tempDir.use { dir =>
          val kept = guarded(configured, files)
          val shown = s"case $n under ${configured.name}: ${files.map(_._1)}, guarded $kept"
          for
            _ <- seedWith(dir, files, configured)
            before <- tree(dir)
            checked <- preflight(dir, configured)
            (result, resets) <- open(dir, configured)
            after <- tree(dir)
          yield kept match
            case first :: rest =>
              val refusal = changed(dir, configured, first, rest*)
              assertEquals(checked.void, refusal, shown)
              assertEquals(result, refusal, shown)
              assertEquals(after, before, shown)
              assertEquals(resets, 0, shown)
              "refused for its build"
            case Nil =>
              // nothing guarded: whatever the admitted start's restore, migration or pruning does,
              // it touches no intact snapshot of another build, as there is none
              checked match
                case Right(_) =>
                  assertEquals(result, Right(()), shown)
                  "admitted"
                case Left(error) =>
                  assert(formatRefusal(error), s"$shown: $error")
                  assertEquals(result, Left(error), shown)
                  assertEquals(after, before, shown)
                  "refused by the format check"
        }
      }
      .map { outcomes =>
        val counts = outcomes.groupMapReduce(identity)(_ => 1)(_ + _)
        println(s"outcomes: $counts")
        assert(counts.getOrElse("admitted", 0) >= 10, counts.toString)
        assert(counts.getOrElse("refused for its build", 0) >= 10, counts.toString)
      }
  }

  test("a complete temporary snapshot of another build refuses; a half-written one is cleaned up") {
    tempDir.use { dir =>
      val temporary = s"$newer.tmp"
      val leios = underBuild(ReferenceBuild.Leios)
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release11_1))
        // the name the writer gives its temporary file, seen while it writes
        seen <- Ref.of[IO, List[String]](Nil)
        _ <- ok(
          AtomicFile.replaceStreaming[IO](dir / "snapshots" / newer)(_ =>
            IO.blocking(JFiles.list((dir / "snapshots").toNioPath).iterator.asScala.toList)
              .flatMap(paths => seen.set(paths.map(_.getFileName.toString)))
          )
        )
        _ <- IO.blocking(JFiles.delete((dir / "snapshots" / newer).toNioPath))
        written <- seen.get
        _ <- put(dir, temporary, leios)
        before <- tree(dir)
        (complete, resets) <- open(dir, ReferenceBuild.Release11_1)
        after <- tree(dir)
        _ <- put(dir, temporary, leios.take(leios.length / 2))
        halfChecked <- preflight(dir, ReferenceBuild.Release11_1)
        (half, _) <- open(dir, ReferenceBuild.Release11_1)
        cleaned <- tree(dir)
      yield
        assertEquals(written.filter(SnapshotBuild.temporary), List(temporary), written.toString)
        assertEquals(
          complete,
          changed(dir, ReferenceBuild.Release11_1, temporary -> known(ReferenceBuild.Leios))
        )
        assertEquals(after, before)
        assertEquals(resets, 0)
        assertEquals(halfChecked.void, Right(()))
        assertEquals(half, Right(()))
        assert(!cleaned.contains(s"snapshots/$temporary"), cleaned.keySet.toString)
    }
  }

  /** A start under the database's own build after `make` put an entry that is no regular file at a
    * temporary snapshot's name: not refused, and the entry cleaned up as before. A FIFO is not
    * among the cases: opening one blocks its thread until a writer comes, which no timeout in this
    * JVM ends, so a regression would hang the suite rather than fail it.
    */
  private def notJudged(make: JPath => IO[Unit]) =
    tempDir
      .use { dir =>
        val entry = (dir / "snapshots" / s"$newer.tmp").toNioPath
        for
          _ <- seed(dir, underBuild(ReferenceBuild.Release11_1))
          _ <- make(entry)
          checked <- preflight(dir, ReferenceBuild.Release11_1)
          (result, _) <- open(dir, ReferenceBuild.Release11_1)
          left <- IO.blocking(JFiles.exists(entry, LinkOption.NOFOLLOW_LINKS))
        yield
          assertEquals(checked.void, Right(()))
          assertEquals(result, Right(()))
          assert(!left, s"$entry is still there")
      }
      .timeout(20.seconds)

  // the restore follows the link, and would delete it as a snapshot that does not decode
  test("a link to a snapshot of another build, kept on another disk, refuses the start") {
    tempDir.use { root =>
      val (dir, disk) = (root / "db", root / "disk")
      val entry = (dir / "snapshots" / name).toNioPath
      for
        _ <- seed(dir, underBuild(ReferenceBuild.Release12_0))
        _ <- IO.blocking {
          JFiles.move(entry, disk.toNioPath)
          JFiles.createSymbolicLink(entry, disk.toNioPath)
        }
        before <- tree(dir)
        others <- builds
          .filterNot(_ == ReferenceBuild.Release12_0)
          .traverse(build => preflight(dir, build).map(build -> _.void))
        (opened, _) <- open(dir, ReferenceBuild.Release11_2)
        after <- tree(dir)
        _ <- IO.blocking(
          JFiles.writeString(
            (dir / NetworkIdentityFile.FileName).toNioPath,
            recordedIdentity(ReferenceBuild.Release12_0)
          )
        )
        own <- preflight(dir, ReferenceBuild.Release12_0)
        linked <- IO.blocking(JFiles.isSymbolicLink(entry))
      yield
        others.foreach((build, result) =>
          assertEquals(
            result,
            changed(dir, build, name -> known(ReferenceBuild.Release12_0)),
            build.toString
          )
        )
        assertEquals(own.void, Right(()))
        assert(opened.isLeft, opened.toString)
        assertEquals(after, before)
        assert(linked)
    }
  }

  test("a dangling link at a temporary snapshot's name is not opened: the start goes on") {
    notJudged(entry =>
      IO.blocking(JFiles.createSymbolicLink(entry, entry.resolveSibling("absent"))).void
    )
  }

  /** Links that no file system follows, made at the path given. */
  private val unfollowed: List[(String, JPath => Unit)] = List(
    "to itself" -> (entry => { val _ = JFiles.createSymbolicLink(entry, entry.getFileName) }),
    "through a file" -> { entry =>
      val file = JFiles.write(entry.resolveSibling("file"), Array[Byte](1))
      val _ = JFiles.createSymbolicLink(entry, file.resolve("snapshot"))
    }
  )

  unfollowed.foreach { (what, make) =>
    test(s"a link $what at a temporary snapshot's name is not opened: the start goes on") {
      notJudged(entry => IO.blocking(make(entry)))
    }

    test(s"a link $what at a snapshot's name is not judged, under any build") {
      builds.traverse_ { build =>
        tempDir.use { dir =>
          for
            _ <- IO.blocking(JFiles.createDirectories((dir / "snapshots").toNioPath))
            _ <- IO.blocking(make((dir / "snapshots" / newer).toNioPath))
            _ <- IO
              .blocking(make((dir / "snapshots" / s"$older.tmp").toNioPath))
              .whenA(what == "to itself")
            result <- attempt(SnapshotBuild.admit[IO](dir / "snapshots", build))
          yield assertEquals(result, Right(()), build.name)
        }
      }
    }
  }

  // the second link looks as if it led through a directory that is missing
  List("disk/snapshot", "disk/sub/../snapshot").foreach { target =>
    test(s"a link to a snapshot that is there and cannot be read, as $target, stops the check") {
      tempDir.use { dir =>
        val snapshots = (dir / "snapshots").toNioPath
        val disk = snapshots.resolve("disk")
        def mode(permissions: String) = IO
          .blocking(
            JFiles.setPosixFilePermissions(disk, PosixFilePermissions.fromString(permissions))
          )
          .void
        for
          _ <- IO.blocking {
            JFiles.createDirectories(disk.resolve("sub"))
            JFiles.write(disk.resolve("snapshot"), underBuild(ReferenceBuild.Leios))
            JFiles.createSymbolicLink(snapshots.resolve(newer), JPath.of(target))
          }
          (refused, results) <- (
            mode("---------") *>
              IO.blocking(JFiles.readAllBytes(disk.resolve("snapshot"))).attempt.map(_.isLeft),
            builds.traverse(build => attempt(SnapshotBuild.admit[IO](dir / "snapshots", build)))
          ).tupled.guarantee(mode("rwx------"))
        yield
          assume(refused, "the file is not out of reach here, as when the suite runs as root")
          results.foreach {
            case Left(StorageError.Io(_, _: java.nio.file.AccessDeniedException)) => ()
            case other => fail(s"expected the file's refusal as an Io error, got $other")
          }
      }
    }
  }

  test("a directory at a temporary snapshot's name is not opened: the start goes on") {
    notJudged(entry => IO.blocking(JFiles.createDirectory(entry)).void)
  }

  test("a snapshot whose file type cannot be read stops the check instead of leaving it out") {
    tempDir.use { dir =>
      val snapshots = (dir / "snapshots").toNioPath
      val entry = snapshots.resolve(s"$newer.tmp")
      // listed but not searchable: the names are read, the type of each is refused
      def mode(permissions: String) =
        IO.blocking(
          JFiles.setPosixFilePermissions(snapshots, PosixFilePermissions.fromString(permissions))
        ).void
      val denied =
        IO.blocking(
          JFiles.readAttributes(entry, classOf[BasicFileAttributes], LinkOption.NOFOLLOW_LINKS)
        ).attempt
          .map(_.isLeft)
      for
        _ <- IO.blocking(JFiles.createDirectories(snapshots))
        _ <- put(dir, s"$newer.tmp", underBuild(ReferenceBuild.Leios))
        (refused, checked) <- (
          mode("r--------") *> denied,
          attempt(SnapshotBuild.admit[IO](dir / "snapshots", ReferenceBuild.Release11_1))
        ).tupled.guarantee(mode("rwx------"))
      yield
        assume(refused, "the type lookup is not refused here, as when the suite runs as root")
        checked match
          case Left(StorageError.Io(_, _: java.nio.file.AccessDeniedException)) => ()
          case other => fail(s"expected the lookup's refusal as an Io error, got $other")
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
              message.startsWith(
                "the database holds ledger snapshots of another reference build"
              ) &&
                message.contains(s"$name (the reference build ${recorded.describe})")
            ),
            errors.toString
          )
          assertEquals(after, before)
      }
    }

  test("the refusal names each file and its build, and the ways out") {
    def refusal(
        configured: ReferenceBuild,
        first: (String, RecordedBuild),
        rest: (String, RecordedBuild)*
    ) =
      StorageError.ReferenceBuildChanged(
        NonEmptyList(first, rest.toList).map((file, build) => RecordedSnapshot(file, build)),
        configured
      )
    val one = refusal(
      ReferenceBuild.Release11_1,
      "db/snapshots/snapshot-1-1.bin" -> known(ReferenceBuild.Release11_2)
    )
    val unknown = refusal(
      ReferenceBuild.Release11_1,
      "db/snapshots/snapshot-1-1.bin" -> RecordedBuild.Unknown("11.9")
    )
    val mixed = refusal(
      ReferenceBuild.Release11_1,
      "db/snapshots/snapshot-2-2.bin" -> known(ReferenceBuild.Leios),
      "db/snapshots/snapshot-1-1.bin" -> known(ReferenceBuild.Release11_2)
    )
    val common = Vector(
      ReferenceBuild.Release11_1.describe,
      "nothing was changed, and no start deletes a snapshot of another build",
      "move the snapshot files not wanted out of <db>/snapshots, with their checkpoints",
      "remove <db>/snapshots and <db>/utxo",
      "sync a new database"
    )
    (common ++ Vector(
      s"db/snapshots/snapshot-1-1.bin (the reference build ${ReferenceBuild.Release11_2.describe})",
      s"start with --reference-build ${ReferenceBuild.Release11_2.name}"
    )).foreach(part => assert(one.message.contains(part), s"$part in ${one.message}"))
    (common ++ Vector("'11.9'", "the Scarab build that wrote them"))
      .foreach(part => assert(unknown.message.contains(part), s"$part in ${unknown.message}"))
    (common ++ Vector(
      s"db/snapshots/snapshot-2-2.bin (the reference build ${ReferenceBuild.Leios.describe})",
      s"db/snapshots/snapshot-1-1.bin (the reference build ${ReferenceBuild.Release11_2.describe})",
      "start with the build they were written under"
    )).foreach(part => assert(mixed.message.contains(part), s"$part in ${mixed.message}"))
  }
