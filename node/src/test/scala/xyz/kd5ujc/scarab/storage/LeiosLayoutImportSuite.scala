// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import cats.effect.IO
import cats.mtl.{Ask, Handle}
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.{Files as JFiles, Path as JPath}
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.{ConsensusMirrorEnv, EraLedgerState, StateMirror}
import xyz.kd5ujc.scarab.ledger.{Block, FormatVersion, StorageError}
import xyz.kd5ujc.scarab.ledger.era.{ConwayGovState as EraConwayGovState, GovStateRecord}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.{Dijkstra, EraTag, GovState, ShelleyBasedEra}
import xyz.kd5ujc.scarab.models.runtime.DecodeError
import xyz.kd5ujc.scarab.node.forge.OversizedOutput
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.haskell.state.{ReferenceLayout, SnapshotCrc, SnapshotMeta}

import DecodeError.Kind

/** Import and export the adjacent Conway and Dijkstra states of the W49 devnet. Both reference
  * snapshots and their actual blocks are retained.
  */
class LeiosLayoutImportSuite extends CatsEffectSuite:
  import StorageTestKit.{ok, tempDir}
  private val dbLocksFixture =
    ResourceSuiteLocalFixture("db-locks", DatabaseOwnership.Locks.resource[IO])
  override def munitFixtures: Seq[munit.AnyFixture[?]] = super.munitFixtures :+ dbLocksFixture
  private given dbLocks(using DummyImplicit): DatabaseOwnership.Locks[IO] = dbLocksFixture()
  private val fixture = JPath.of("fixtures/leios/state-w49")
  private val setup = LeiosStateFixture.setup
  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())
  // the devnet starts in Conway: the parameters are its genesis state's, as the import command
  // takes them (`LedgerSnapshotImportCommand.inputs`)
  private val genesis = setup.mirrorStart.ext.ledgerState.state match
    case i: EraLedgerState.InShelleyEra[e] =>
      given ShelleyBasedEra[e] = i.era
      EraLedger.curPParams(i.state.nes.es.ls.utxo.gov)
    case _ => fail("expected a Shelley-based genesis state")
  private val leios = LeiosStateFixture.layout

  private def read(name: String): Bytes =
    Bytes.wrap(JFiles.readAllBytes(fixture.resolve(s"conway-197/$name")))

  /** The block the state is the state after: slot 197 of the devnet's immutable chunks. */
  private val rawBlock = read("block")
  private val anchor =
    val h = Block
      .decode(rawBlock, setup.geometry.byron.epochSlots)
      .fold(e => fail(e.message), identity)
      .header
    BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary)

  /** The reference's `ledger/<slot>` directory of `files`, and a database that holds the network's
    * identity and `block` at `point`.
    */
  private def sourceOf(
      root: Path,
      slot: BigInt,
      files: Vector[(String, Bytes)],
      point: BlockRef,
      block: Bytes
  ): IO[(Path, Path)] =
    val ledger = root / "source" / "ledger" / slot.toString
    val db = root / "db"
    IO.blocking {
      JFiles.createDirectories(ledger.toNioPath)
      files.foreach((name, bytes) => JFiles.write((ledger / name).toNioPath, bytes.toArray))
    } *> ok {
      NetworkIdentityFile.write[IO](db, setup.identity) *>
        FileImmutableStore
          .open[IO](db / "immutable")
          .use((store, _) => store.append(point, block))
    }.as((ledger, db))

  /** The reference's `ledger/197` directory, and a database that holds the network's identity and
    * the block of the snapshot's point.
    */
  private def source(root: Path): IO[(Path, Path)] =
    sourceOf(
      root,
      197,
      Vector("state", "tables", "meta").map(name => name -> read(name)),
      anchor,
      rawBlock
    )

  private def readDijkstra(name: String): Bytes = LeiosStateFixture.read("dijkstra-207", name)

  private val dijkstraBlock = LeiosStateFixture.first.raw
  private val dijkstraPoint = LeiosStateFixture.first.point
  private val dijkstraState = readDijkstra("state")

  private def config(ledger: Path, db: Path, layout: ReferenceLayout) =
    LedgerSnapshotImport.Config(
      ledger,
      db,
      setup.identity,
      setup.geometry.byron.epochSlots,
      genesis,
      LedgerSnapshotImport.Trust.Unverified,
      layout
    )

  private def imported(
      config: LedgerSnapshotImport.Config
  ): IO[Either[LedgerSnapshotImport.Error, LedgerSnapshotImport.Report]] =
    Handle
      .allow[LedgerSnapshotImport.Error](
        LedgerSnapshotImport.run[IO](config).map(_.asRight[LedgerSnapshotImport.Error])
      )
      .rescue(e => IO.pure(Left(e)))

  private def exported(
      config: LedgerSnapshotExport.Config
  ): IO[Either[LedgerSnapshotExport.Error, LedgerSnapshotExport.Report]] =
    Handle
      .allow[LedgerSnapshotExport.Error](
        LedgerSnapshotExport.run[IO](config).map(_.asRight[LedgerSnapshotExport.Error])
      )
      .rescue(e => IO.pure(Left(e)))

  test("slot 197 imports under leios-rc-2026w51 and exports its state byte for byte") {
    tempDir.use { root =>
      for
        input <- source(root)
        (ledger, db) = input
        report <- imported(config(ledger, db, leios))
        _ <- IO {
          val r = report.fold(e => fail(e.message), identity)
          assertEquals(r.build, ReferenceBuild.Leios)
          assertEquals(r.anchor, anchor)
          assertEquals(r.era, Era.Conway)
          val content = JFiles
            .readAllBytes((db / "snapshots" / FileLedgerSnapshots.nameOf(anchor)).toNioPath)
            .dropRight(32)
          assertEquals(SnapshotV10.recordedOf(content), Right(ReferenceBuild.Leios.name))
          assert(content.takeRight(read("state").size).sameElements(read("state").toArray))
        }
        out <- exported(LedgerSnapshotExport.Config(db, root / "out", layout = leios))
        _ <- IO {
          val r = out.fold(e => fail(e.message), identity)
          assertEquals(r.build, ReferenceBuild.Leios)
          assertEquals(r.anchor, anchor)
          Vector("state", "tables", "meta").foreach(name =>
            assertEquals(
              Bytes.wrap(JFiles.readAllBytes((r.directory / name).toNioPath)),
              read(name),
              name
            )
          )
        }
        // the export of another layout is refused: there is no conversion between layouts
        other <- exported(LedgerSnapshotExport.Config(db, root / "other"))
        _ <- IO(
          assertEquals(
            other.leftMap(_.toString),
            Left(
              LedgerSnapshotExport.Error
                .Storage(
                  xyz.kd5ujc.scarab.ledger.StorageError.ReferenceBuildMismatch(
                    "snapshot",
                    ReferenceBuild.Leios,
                    ReferenceBuild.Release11_1
                  )
                )
                .toString
            )
          )
        )
      yield ()
    }
  }

  test("slot 197 is refused under 11.1 with the typed error, and nothing is published") {
    tempDir.use { root =>
      for
        input <- source(root)
        (ledger, db) = input
        report <- imported(config(ledger, db, ReferenceLayout.Release11_1))
        _ <- IO {
          report match
            case Left(LedgerSnapshotImport.Error.State(build, e)) =>
              assertEquals(build, ReferenceBuild.Release11_1)
              assertEquals(e.kind, Kind.LiteralMismatch("1", "2"))
            case other => fail(s"not refused as a state of another layout: $other")
          assert(!JFiles.exists((db / "snapshots").toNioPath))
        }
      yield ()
    }
  }

  test(
    "slot 207, the first Dijkstra state, imports under leios-rc-2026w51 and exports byte for byte"
  ) {
    val files = LeiosStateFixture.firstFiles
    tempDir.use { root =>
      for
        input <- sourceOf(root, dijkstraPoint.slot, files, dijkstraPoint, dijkstraBlock)
        (ledger, db) = input
        report <- imported(config(ledger, db, leios))
        _ <- IO {
          val r = report.fold(e => fail(e.message), identity)
          assertEquals(r.build, ReferenceBuild.Leios)
          assertEquals(r.anchor, dijkstraPoint)
          assertEquals(r.era, Era.Dijkstra)
          val content = JFiles
            .readAllBytes((db / "snapshots" / FileLedgerSnapshots.nameOf(dijkstraPoint)).toNioPath)
            .dropRight(32)
          assertEquals(SnapshotV10.recordedOf(content), Right(ReferenceBuild.Leios.name))
          assert(content.takeRight(dijkstraState.size).sameElements(dijkstraState.toArray))
        }
        out <- exported(LedgerSnapshotExport.Config(db, root / "out", layout = leios))
        _ <- IO {
          val r = out.fold(e => fail(e.message), identity)
          assertEquals(r.build, ReferenceBuild.Leios)
          assertEquals(r.era, Era.Dijkstra)
          files.foreach((name, bytes) =>
            assertEquals(
              Bytes.wrap(JFiles.readAllBytes((r.directory / name).toNioPath)),
              bytes,
              name
            )
          )
        }
      yield ()
    }
  }

  // the import writes the sidecar's parameter records whole, the fields of the eras before Dijkstra
  // from the genesis (`Params.completeIn`; the devnet starts in Conway with d = 1): a restore keeps
  // them, so the snapshot written again at the same anchor is the imported one, byte for byte, its
  // Dijkstra parameters still the governance state's (#826)
  test("slot 207 imported, restored and written again at its anchor is the same V10 file") {
    val files = LeiosStateFixture.firstFiles
    tempDir.use { root =>
      for
        input <- sourceOf(root, dijkstraPoint.slot, files, dijkstraPoint, dijkstraBlock)
        (ledger, db) = input
        report <- imported(config(ledger, db, leios))
        _ <- IO(report.fold(e => fail(e.message), identity))
        _ <- IO {
          val content = JFiles
            .readAllBytes((db / "snapshots" / FileLedgerSnapshots.nameOf(dijkstraPoint)).toNioPath)
            .dropRight(32)
          val sidecar = SnapshotV10.sidecarOf(content).fold(e => fail(e.message), identity)
          val params = sidecar.chain match
            case c: SnapshotSidecar.Chain.InShelley => c.params
            case other                              => fail(s"not a Shelley-based sidecar: $other")
          assertEquals(
            params.d,
            xyz.kd5ujc.scarab.codec.Rational.one,
            "the genesis's decentralisation"
          )
          val restored = SnapshotV10
            .decode(setup.mirrorEnv(), leios, content)
            .fold(e => fail(e.message), identity)
          assertEquals(restored.anchor, Some(dijkstraPoint))
          val again = SnapshotV10.encoded(restored, leios).fold(e => fail(e.toString), identity)
          assertEquals(Bytes.wrap(again).hex, Bytes.wrap(content).hex)
          // the governance state is authoritative for Dijkstra's fields: a change of its maximum
          // transaction size is the sidecar's, the genesis's decentralisation still kept
          val m = restored.state
          val changed = restored.copy(state = m.ext.ledgerState.state match
            case i: EraLedgerState.InShelleyEra[e] =>
              given ShelleyBasedEra[e] = i.era
              val nes = i.state.nes
              val ls = nes.es.ls
              def bumpDijkstra[E <: EraTag](
                  era: ShelleyBasedEra[E],
                  g: GovState[E]
              ): GovState[E] = era match
                case ShelleyBasedEra.SDijkstra =>
                  val dg: EraConwayGovState[Dijkstra] = g
                  dg.copy(cgsCurPParams =
                    GovStateRecord.dijkstra
                      .pparams(GovStateRecord.view(dg.cgsCurPParams).copy(maxTxSize = 12345))
                      .fold(e => fail(e.toString), identity)
                  )
                case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
                    ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway =>
                  fail("not Dijkstra's record")
              val gov = bumpDijkstra(i.era, ls.utxo.gov)
              val next =
                nes.copy[e](es = nes.es.copy[e](ls = ls.copy[e](utxo = ls.utxo.copy[e](gov = gov))))
              m.copy(ext =
                m.ext.copy(ledgerState =
                  m.ext.ledgerState.withState(EraLedgerState.inEra[e](i.state.copy[e](nes = next)))
                )
              )
            case other => fail(s"not a Shelley-based state: $other"))
          val written = SnapshotV10.encoded(changed, leios).fold(e => fail(e.toString), identity)
          val writtenParams =
            SnapshotV10.sidecarOf(written).fold(e => fail(e.message), identity).chain match
              case c: SnapshotSidecar.Chain.InShelley => c.params
              case other => fail(s"not a Shelley-based sidecar: $other")
          assertEquals(writtenParams.maxTxSize, BigInt(12345))
          assertEquals(writtenParams.d, xyz.kd5ujc.scarab.codec.Rational.one)
          assertEquals(writtenParams.copy(maxTxSize = params.maxTxSize), params)
        }
      yield ()
    }
  }

  private val node12 = ReferenceLayout.of(ReferenceBuild.Release12_0)

  /** A 12.0.0 node's state (`fixtures/haskell-state-12.0`), its tip renamed to a block that only
    * the 12.0 build reads: an output past the compact bound ([[OversizedOutput]]); the directory of
    * it, a database that holds that block, and its point.
    */
  private def source12(root: Path): IO[(Path, Path, BlockRef)] =
    def read(name: String) =
      Bytes.wrap(JFiles.readAllBytes(JPath.of(s"fixtures/haskell-state-12.0/dijkstra-1259/$name")))
    val recorded = read("state")
    val tip = node12
      .decode(recorded)
      .toOption
      .flatMap(_.ext)
      .flatMap(ext => StateMirror.anchorOf(ext.headerState.tip))
      .getOrElse(fail("no tip in the recorded state"))
    val made = OversizedOutput.block(tip.blockNo, tip.slot, None)
    val point = BlockRef(tip.slot, made.header.hash, tip.blockNo, false)
    val state = Bytes
      .fromHex(recorded.hex.replace(tip.hash.hex, point.hash.hex))
      .fold(e => fail(e.message), identity)
    val tables = read("tables")
    val meta = SnapshotMeta
      .encode(
        SnapshotMeta.fromCrcs(SnapshotCrc.empty.update(state), SnapshotCrc.empty.update(tables))
      )
      .fold(e => fail(e.message), text => Bytes.wrap(text.getBytes("UTF-8")))
    sourceOf(
      root,
      point.slot,
      Vector("state" -> state, "tables" -> tables, "meta" -> meta),
      point,
      made.raw
    ).map((ledger, db) => (ledger, db, point))

  /** Every file under `dir` and its bytes. */
  private def tree(dir: Path): IO[Map[String, Vector[Byte]]] = IO.blocking {
    Using.resource(JFiles.walk(dir.toNioPath))(
      _.iterator.asScala
        .filter(JFiles.isRegularFile(_))
        .map(file => dir.toNioPath.relativize(file).toString -> JFiles.readAllBytes(file).toVector)
        .toMap
    )
  }

  private def recordIdentity(db: Path, text: String): IO[Unit] =
    IO.blocking(JFiles.writeString((db / NetworkIdentityFile.FileName).toNioPath, text)).void

  private val unbound = setup.identity.copy(dijkstraGenesis = None)

  test("a 12.0 snapshot imports at an anchor block only the 12.0 build reads") {
    tempDir.use { root =>
      for
        (ledger, db, point) <- source12(root)
        report <- imported(config(ledger, db, node12))
        _ <- IO {
          val r = report.fold(e => fail(e.message), identity)
          assertEquals(r.build, ReferenceBuild.Release12_0)
          assertEquals(r.anchor, point)
          assertEquals(r.era, Era.Dijkstra)
        }
      yield ()
    }
  }

  // the database is another build's: 12.0 records its Dijkstra genesis in every one it makes
  List(
    "a V9 identity recording none" -> unbound.render,
    "a V6 identity" -> unbound.renderAs(FormatVersion.V6)
  ).foreach { (what, recorded) =>
    test(s"a 12.0 snapshot is refused for an 11.1 database with $what, which stays as it was") {
      tempDir.use { root =>
        for
          (ledger, db, _) <- source12(root)
          _ <- recordIdentity(db, recorded)
          before <- tree(db)
          report <- imported(config(ledger, db, node12))
          after <- tree(db)
          admitted <- StorageTestKit.attempt(
            StorageTestKit.checked(
              db,
              Some(unbound),
              byronEpochSlots = setup.geometry.byron.epochSlots,
              referenceBuild = ReferenceBuild.Release11_1
            )
          )
        yield
          assertEquals(
            report.leftMap(_.message),
            Left(
              LedgerSnapshotImport.Error
                .Storage(
                  StorageError
                    .DijkstraBindingNeedsConfirmation(db.toString, ReferenceBuild.Release12_0)
                )
                .message
            )
          )
          assertEquals(after, before)
          assertEquals(admitted, Right(NetworkIdentityFile.Admission.Unchanged))
      }
    }
  }

  test("a 12.0 snapshot is refused for an 11.1 database behind a link, or whose blocks are") {
    tempDir.use { root =>
      val (link, disk) = (root / "link", root / "disk")
      for
        (ledger, db, _) <- source12(root)
        _ <- recordIdentity(db, unbound.render)
        _ <- IO.blocking {
          JFiles.move((db / "immutable").toNioPath, disk.toNioPath)
          JFiles.createSymbolicLink((db / "immutable").toNioPath, disk.toNioPath)
          JFiles.createSymbolicLink(link.toNioPath, db.toNioPath)
        }
        before <- (tree(db), tree(disk)).tupled
        reports <- List(db, link).traverse(at => imported(config(ledger, at, node12)))
        after <- (tree(db), tree(disk)).tupled
      yield
        val refused = StorageError
          .DijkstraBindingNeedsConfirmation(db.toString, ReferenceBuild.Release12_0)
        reports.foreach(report =>
          assertEquals(
            report.leftMap(_.message),
            Left(LedgerSnapshotImport.Error.Storage(refused).message)
          )
        )
        assertEquals(after, before)
    }
  }

  // what tells a 12.0 database from another build's: its Dijkstra genesis, for a configuration that
  // names none, and its snapshots, for every one
  test("a snapshot of another build is refused for a 12.0 database, which stays as it was") {
    tempDir.use { root =>
      for
        (ledger, db, _) <- source12(root)
        bound <- tree(db)
        unnamed <- imported(
          config(ledger, db, ReferenceLayout.of(ReferenceBuild.Release11_2))
            .copy(identity = unbound)
        )
        kept <- tree(db)
        first <- imported(config(ledger, db, node12))
        written <- tree(db)
        others <- List(leios, ReferenceLayout.Release11_1).traverse(layout =>
          imported(config(ledger, db, layout))
        )
        after <- tree(db)
      yield
        assert(unnamed.isLeft, unnamed.toString)
        assertEquals(kept, bound)
        assert(first.isRight, first.toString)
        others.foreach(other => assert(other.isLeft, other.toString))
        assertEquals(after, written)
    }
  }

  // the known gap of #1979: the identity names the genesis files and not the build, so a database of
  // 12.0's without a snapshot, of the same files, is not told apart; the snapshot then says whose
  // the database is, and 12.0 refuses it
  test(
    "a 12.0 database without a snapshot takes a Leios one of the same genesis files, as its own"
  ) {
    tempDir.use { root =>
      for
        input <- sourceOf(
          root,
          dijkstraPoint.slot,
          LeiosStateFixture.firstFiles,
          dijkstraPoint,
          dijkstraBlock
        )
        (ledger, db) = input
        _ <- StorageTestKit.ok(AdmittedDatabase.admit[IO](db, request(ReferenceBuild.Release12_0)))
        report <- imported(config(ledger, db, leios))
        again <- StorageTestKit.attempt(
          AdmittedDatabase.check[IO](db, request(ReferenceBuild.Release12_0)).void
        )
      yield
        assert(report.isRight, report.toString)
        assert(
          again.left.exists {
            case StorageError.ReferenceBuildChanged(_, ReferenceBuild.Release12_0) => true
            case _                                                                 => false
          },
          again.toString
        )
    }
  }

  private def request(build: ReferenceBuild): AdmittedDatabase.Request =
    AdmittedDatabase.Request(Some(setup.identity), setup.geometry.byron.epochSlots, build)

  test("a snapshot labelled with a pre-W49 Leios build is refused on W49") {
    val files = LeiosStateFixture.firstFiles
    tempDir.use { root =>
      for
        input <- sourceOf(root, dijkstraPoint.slot, files, dijkstraPoint, dijkstraBlock)
        (ledger, db) = input
        report <- imported(config(ledger, db, leios))
        _ <- IO(report.fold(e => fail(e.message), identity))
        _ <- IO {
          val content = JFiles
            .readAllBytes((db / "snapshots" / FileLedgerSnapshots.nameOf(dijkstraPoint)).toNioPath)
            .dropRight(32)
          val current = leios.build.name.getBytes("US-ASCII")
          val former = "leios-b004fe0c".getBytes("US-ASCII")
          val renamed = SnapshotV10.Magic ++ Array(former.length.toByte) ++ former ++
            content.drop(SnapshotV10.Magic.length + 1 + current.length)
          assertEquals(SnapshotV10.recordedOf(renamed), Right("leios-b004fe0c"))
          assertEquals(
            SnapshotV10.decode(setup.mirrorEnv(), leios, renamed).left.toOption,
            Some(
              xyz.kd5ujc.scarab.ledger.StorageError.UnknownReferenceBuild(
                "snapshot",
                "leios-b004fe0c",
                ReferenceBuild.Leios
              )
            )
          )
        }
      yield ()
    }
  }

  test("slot 207 is refused under 11.1 with the typed error, and nothing is published") {
    val files = Vector("state", "tables", "meta").map(name => name -> readDijkstra(name))
    tempDir.use { root =>
      for
        input <- sourceOf(root, 207, files, dijkstraPoint, dijkstraBlock)
        (ledger, db) = input
        report <- imported(config(ledger, db, ReferenceLayout.Release11_1))
        _ <- IO {
          report match
            case Left(LedgerSnapshotImport.Error.State(build, e)) =>
              assertEquals(build, ReferenceBuild.Release11_1)
              assertEquals(e.kind, Kind.LiteralMismatch("1", "2"))
            case other => fail(s"not refused as a state of another layout: $other")
          assert(!JFiles.exists((db / "snapshots").toNioPath))
        }
      yield ()
    }
  }
