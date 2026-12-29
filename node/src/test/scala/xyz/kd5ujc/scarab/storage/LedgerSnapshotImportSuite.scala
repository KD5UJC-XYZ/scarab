// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout
import cats.effect.{IO, Outcome}
import cats.mtl.{Ask, Handle}
import cats.syntax.all.*
import fs2.io.file.Path
import java.nio.file.{Files as JFiles, Path as JPath}
import java.security.{KeyPairGenerator, MessageDigest, Signature}
import scala.jdk.CollectionConverters.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.consensus.state.*
import xyz.kd5ujc.scarab.crypto.witness.PublicKey32
import xyz.kd5ujc.scarab.ledger as node
import xyz.kd5ujc.scarab.ledger.{Block, LedgerStateSource, StorageError, UnreachableStateProblem}
import xyz.kd5ujc.scarab.ledger.rules.EraLedger
import xyz.kd5ujc.scarab.ledger.state.{
  ConwayGovState,
  ConwayNewEpochState,
  NonZero,
  ShelleyBasedEra,
  VRFVerKeyHash
}
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.*
import xyz.kd5ujc.scarab.storage.scls.{
  SclsBase,
  SclsEntrySorter,
  SclsExport,
  SclsImport,
  SclsInterchange,
  SclsRecord,
  SclsStreaming
}

class LedgerSnapshotImportSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:
  import StorageTestKit.{ok, tempDir}
  private val dbLocksFixture =
    ResourceSuiteLocalFixture("db-locks", DatabaseOwnership.Locks.resource[IO])
  override def munitFixtures: Seq[munit.AnyFixture[?]] = super.munitFixtures :+ dbLocksFixture
  private given dbLocks(using DummyImplicit): DatabaseOwnership.Locks[IO] = dbLocksFixture()
  import LedgerSnapshotImport.{Error, Evidence, Trust}
  private val fixture = JPath.of("fixtures/eras")
  private val setup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixture.resolve("genesis"))
      .fold(e => fail(e.message), identity)
  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(setup.mirrorEnv())
  private val raws = JFiles
    .readAllLines(fixture.resolve("blocks.hex"))
    .asScala
    .toVector
    .filter(_.nonEmpty)
    .map(s => Bytes.fromHex(s).fold(e => fail(e.message), identity))
  private val blocks = raws.map(raw =>
    Block.decode(raw, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity)
  )
  private lazy val captures =
    val states = blocks.indices
      .scanLeft(setup.mirrorStart) { (before, index) =>
        MirrorSteps
          .block(setup, before, blocks(index).header, raws(index))
          .fold(e => fail(e.reason), identity)
      }
      .tail
    blocks.indices
      .groupBy(i => blocks(i).era)
      .view
      .mapValues(_.last)
      .toMap
      .map { (era, i) => (era, (states(i), raws(i))) }
  private val genesis = setup.handOver.fold(fail("expected Byron genesis"))(_.protocolParams)

  private def attempt[A](body: Handle[IO, Error] ?=> IO[A]): IO[Either[Error, A]] =
    Handle.allow[Error](body.map(_.asRight[Error])).rescue(e => IO.pure(Left(e)))
  private def config(source: Path, db: Path, trust: Trust = Trust.Unverified) =
    LedgerSnapshotImport.Config(
      source,
      db,
      setup.identity,
      setup.geometry.byron.epochSlots,
      genesis,
      trust
    )
  private def anchor(state: MirrorState): BlockRef =
    StateMirror.anchorOf(state.ext.headerState.tip).getOrElse(fail("capture has no tip"))
  private def fingerprint(root: Path): Map[String, Bytes] =
    val walk = JFiles.walk(root.toNioPath)
    try
      walk
        .iterator()
        .asScala
        .filter(JFiles.isRegularFile(_))
        .map { p =>
          root.toNioPath.relativize(p).toString -> Bytes.wrap(
            MessageDigest.getInstance("SHA-256").digest(JFiles.readAllBytes(p))
          )
        }
        .toMap
    finally walk.close()

  /** The capture of `era` written as a reference `state`, `meta` and `tables` under `root`, its
    * state first changed by `edit`.
    */
  private def source(
      root: Path,
      era: Era,
      edit: MirrorState => MirrorState = identity,
      written: Bytes => Bytes = identity
  ): IO[(Path, Path, MirrorState, Bytes)] =
    val (captured, rawBlock) = captures(era)
    val state = edit(captured)
    val ledger = root / "source" / "ledger" / anchor(state).slot.toString
    val db = root / "db"
    val file = HaskellLedgerFile.of(state.ext).fold(e => fail(e.toString), identity)
    val raw = written(HaskellLedgerFile.encode(file).fold(e => fail(e.toString), identity))
    val writeTables = state.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        given ShelleyBasedEra[e] = i.era
        ok {
          for
            store <- MemoryUtxoStore[IO]
            utxo = i.state.nes.es.ls.utxo.utxo.utxo
            _ <- store.write(utxo.toMap.map((key, out) => key -> Some(out)), 0)
            bytes <- IO.ref(Vector.empty[Bytes])
            summary <- Handle
              .allow[SnapshotTables.Error] {
                SnapshotTableStream.writeStore[IO, e](store, StateLayout.Node11_1)(b =>
                  bytes.update(_ :+ b)
                )
              }
              .rescue(e => IO.raiseError(new AssertionError(e.toString)))
            chunks <- bytes.get
            _ <- IO.blocking(
              JFiles.write((ledger / "tables").toNioPath, chunks.flatMap(_.toArray).toArray)
            )
          yield summary.crc
        }
      case _ => IO.pure(SnapshotCrc.empty)
    for
      _ <- IO.blocking(JFiles.createDirectories(ledger.toNioPath))
      _ <- IO.blocking(JFiles.write((ledger / "state").toNioPath, raw.toArray))
      crc <- writeTables
      meta = SnapshotMeta
        .encode(SnapshotMeta.fromCrcs(SnapshotCrc.of(raw), crc))
        .fold(e => fail(e.toString), identity)
      _ <- IO.blocking(JFiles.writeString((ledger / "meta").toNioPath, meta))
      _ <- ok {
        NetworkIdentityFile.write[IO](db, setup.identity) *>
          FileImmutableStore
            .open[IO](db / "immutable")
            .use((store, _) => store.append(anchor(state), rawBlock))
      }
    yield (ledger, db, state, raw)

  private def restored(db: Path, state: MirrorState): IO[StateSnapshot[MirrorState]] = ok {
    val format = SnapshotV10.format[IO](SnapshotCheck.Full, ReferenceLayout.Release11_1)
    val path = db / "snapshots" / FileLedgerSnapshots.nameOf(anchor(state))
    for
      bytes <- IO.blocking(JFiles.readAllBytes(path.toNioPath))
      read <- format
        .decode(bytes.dropRight(32))
        .flatMap(_.fold(e => IO.raiseError(new AssertionError(e.message)), IO.pure))
    yield read
  }

  // a Dijkstra ledger state is refused by its reader (#54)
  Era.values.filter(e => e != Era.Byron && e != Era.Dijkstra).foreach { era =>
    test(
      s"$era imports its state and tables into unchanged V5, preserving original bytes and immutable input"
    ) {
      tempDir.use { root =>
        for
          input <- source(root, era)
          (ledger, db, state, original) = input
          before <- IO(fingerprint(db / "immutable"))
          report <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
          _ <- IO(assertEquals(report.map(_.evidence), Right(Evidence.Unverified)))
          _ <- IO(assertEquals(report.map(_.build), Right(ReferenceBuild.Release11_1)))
          read <- restored(db, state)
          _ <- IO {
            val content = JFiles
              .readAllBytes(
                (db / "snapshots" / FileLedgerSnapshots.nameOf(anchor(state))).toNioPath
              )
              .dropRight(32)
            assert(content.takeRight(original.size).sameElements(original.toArray))
            // the build that wrote the input is recorded with its bytes
            assertEquals(SnapshotV10.recordedOf(content), Right("11.1"))
            val sidecar = SnapshotV10.sidecarOf(content).fold(e => fail(e.message), identity)
            assertEquals(sidecar.gaps, Set.empty)
            assertEquals(read.state.provenance.gaps, Set.empty)
            assertEquals(read.state.provenance.observed, sidecar.observed)
            assertEquals(fingerprint(db / "immutable"), before)
            assertEquals(read.anchor, Some(anchor(state)))
          }
          entries <- ok(RocksUtxoStore.resource[IO](root / "restored").use { store =>
            store
              .restore(db / "utxo" / "checkpoints" / StateBacking.stem(anchor(state))) *> store.all
          })
          _ <- IO(assertEquals(entries, MirrorStep.utxoOf(state).fold(Map.empty)(_.toMap)))
        yield ()
      }
    }
  }

  /** The Conway proposals of a state, as the node's flat record of them. */
  private def proposalsOf(ext: ExtLedgerState): node.Proposals =
    ext.ledgerState.state match
      case EraLedgerState.InShelleyEra(era, ls) =>
        era match
          case ShelleyBasedEra.SConway =>
            node.StoredProposals.stored(ConwayNewEpochState.gov.get(ls.nes).proposals)
          case _ => fail("not a Conway state")
      case _ => fail("not a Shelley-based state")

  test("an import keeps the first of two proposals with one id, as the reference reads the file") {
    // `decSharePlusCBOR` keeps the first proposal of an id and rebuilds the store with
    // `mkProposals` (cardano-ledger f649f975, `Conway/Governance/Proposals.hs:338-354,401-406`):
    // here the first attaches (an information action) and the second, under an action that is not
    // stored, would not. Conway's proposals hold neither the repeated id nor the second's parent, so
    // the file is written with others in their place and their ids' bytes then changed: a third
    // action, under the committee's root, stands for the second's parent until its id in the
    // second is written as the one not stored. The snapshot holds the state as read.
    def idOf(fill: Int, index: Int) =
      node.GovActionId(Bytes.wrap(Array.fill(32)(fill.toByte)), index)
    val id = idOf(3, 0)
    def gas(id: node.GovActionId, action: node.GovAction) = node.GovActionState(
      id,
      Map.empty,
      Map.empty,
      Map.empty,
      node.Proposal(
        0,
        node.RewardAccount(0, node.Credential.Key(Bytes.wrap(Array.fill(28)(9.toByte)))),
        action
      ),
      1,
      7
    )
    val first = gas(id, node.GovAction.Info)
    val (parentFill, secondFill) = (8, 4)
    def added(record: node.Proposals) = Vector(
      first,
      gas(idOf(parentFill, 1), node.GovAction.NoConfidence(record.roots.committee)),
      gas(idOf(secondFill, 0), node.GovAction.NoConfidence(Some(idOf(parentFill, 1))))
    )
    def repeated(m: MirrorState): MirrorState =
      m.ext.ledgerState.state match
        case EraLedgerState.InShelleyEra(era, ls) =>
          era match
            case ShelleyBasedEra.SConway =>
              val nes = ConwayNewEpochState.gov
                .andThen(ConwayGovState.proposals)
                .modify { p =>
                  val record = node.StoredProposals.stored(p)
                  node.StoredProposals.typed(record.actions ++ added(record), record.roots)
                }(ls.nes)
              m.copy(ext =
                m.ext.copy(ledgerState =
                  m.ext.ledgerState.withState(EraLedgerState.InShelleyEra(era, ls.copy(nes = nes)))
                )
              )
            case _ => fail("not a Conway capture")
        case _ => fail("not a Shelley-based capture")

    /** The `at` th of the `count` occurrences of the bytes of the id made from `from` written as
      * those of `id`.
      */
    def rewritten(text: String, from: Int, at: Int, count: Int): String =
      val (was, now) = (idOf(from, 0).txId.hex, id.txId.hex)
      val places = Iterator
        .iterate(text.indexOf(was))(i => text.indexOf(was, i + 1))
        .takeWhile(_ >= 0)
        .filter(_ % 2 == 0)
        .toVector
      assertEquals(places.size, count, s"the occurrences of $was")
      text.patch(places(at), now, was.length)
    def written(raw: Bytes): Bytes =
      val text = rewritten(rewritten(raw.hex, parentFill, at = 1, count = 2), secondFill, 0, 1)
      Bytes.fromHex(text).fold(e => fail(e.toString), identity)
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway, repeated, written)
        (ledger, db, state, _) = input
        record = proposalsOf(state.ext)
        _ <- IO(assertEquals(record.actions.takeRight(3), added(record)))
        report <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO(assertEquals(report.map(_.era), Right(Era.Conway)))
        read <- restored(db, state)
      yield assertEquals(
        proposalsOf(read.state.ext),
        node.Proposals(record.actions.dropRight(1), record.roots)
      )
    }
  }

  private def signed(root: Path, ledger: Path, omitMeta: Boolean = false): IO[(Path, PublicKey32)] =
    IO.blocking {
      val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
      val key = PublicKey32
        .fromArray(pair.getPublic.getEncoded.takeRight(32))
        .fold(e => fail(e.toString), identity)
      val relative = (root / "source").toNioPath.relativize(ledger.toNioPath).toString
      val data =
        Vector("state", "tables", "meta").filterNot(name => omitMeta && name == "meta").map {
          name =>
            val digest = Bytes.wrap(
              MessageDigest
                .getInstance("SHA-256")
                .digest(JFiles.readAllBytes((ledger / name).toNioPath))
            )
            s"$relative/$name" -> io.circe.Json.fromString(digest.hex)
        }
      val unsigned = io.circe.Json
        .obj("data" -> io.circe.Json.obj(data*), "signature" -> io.circe.Json.fromString("00" * 64))
      val manifest =
        AncillaryManifest.parse(unsigned.noSpaces).fold(e => fail(e.toString), identity)
      val signer = Signature.getInstance("Ed25519")
      signer.initSign(pair.getPrivate)
      signer.update(manifest.hash.toArray)
      val signed = unsigned.mapObject(
        _.add("signature", io.circe.Json.fromString(Bytes.wrap(signer.sign()).hex))
      )
      val path = root / "source" / "ancillary_manifest.json"
      JFiles.writeString(path.toNioPath, signed.noSpaces)
      path -> key
    }

  test(
    "a state that does not decode completely in the layout of its build is refused, nothing published"
  ) {
    // the Leios build's `ExtLedgerState` has a third part, the Peras state (ouroboros-consensus
    // 2416493b `Ledger/Extended.hs:420-442`): the 11.1 codec does not read it, nor trailing bytes
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, original) = input
        before <- IO(fingerprint(db))
        bytes = original.toArray
        _ <- IO(assertEquals(bytes(2) & 0xff, 0x82))
        threeParts = bytes.updated(2, 0x83.toByte) :+ 0xf6.toByte
        results <- Vector(threeParts, bytes :+ 0x00.toByte).traverse { state =>
          IO.blocking(JFiles.write((ledger / "state").toNioPath, state)) *>
            attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        }
        _ <- IO {
          results.foreach {
            case Left(Error.State(build, _)) => assertEquals(build, ReferenceBuild.Release11_1)
            case other                       => fail(s"not refused as undecodable: $other")
          }
          assertEquals(fingerprint(db), before)
          assert(!JFiles.exists((db / "snapshots").toNioPath))
        }
      yield ()
    }
  }

  test("signature and all file digests are required by the verified trust path") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        key <- signed(root, ledger)
        report <- attempt(
          LedgerSnapshotImport.run[IO](config(ledger, db, Trust.Verify(key._1, key._2)))
        )
        _ <- IO(assert(report.exists(_.evidence.isInstanceOf[Evidence.Verified])))
      yield ()
    }
  }

  /** A VRF key hash the captures' pools do not use. */
  private val taken = VRFVerKeyHash
    .fromBytes(Bytes.wrap(Array.fill(32)(7.toByte)))
    .fold(e => fail(e.toString), identity)

  /** `m` with `taken` among its pools' VRF key hashes, which no chain of 11.1.3 holds below 11
    * (POOL writes the map from 11, `Shelley/Era.hs:259-262`, cardano-ledger f649f975).
    */
  private def derived(m: MirrorState): MirrorState =
    m.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        given ShelleyBasedEra[e] = i.era
        val nes = i.state.nes
        val ls = nes.es.ls
        val pools = EraLedger.pState(ls)
        val counts = pools.vrfKeyHashes.updated(taken, NonZero.oneWord)
        val edited = nes.copy(es =
          nes.es.copy(ls = EraLedger.withPState(ls, pools.copy(vrfKeyHashes = counts)))
        )
        m.copy(ext =
          m.ext.copy(ledgerState =
            m.ext.ledgerState.withState(
              EraLedgerState.InShelleyEra(i.era, i.state.copy(nes = edited))
            )
          )
        )
      case _ => fail("not a Shelley-based capture")

  private def majorOf(m: MirrorState): BigInt = m.ext.ledgerState.state match
    case i: EraLedgerState.InShelleyEra[e] =>
      given ShelleyBasedEra[e] = i.era
      EraLedger.curPParams(i.state.nes.es.ls.utxo.gov).protocolMajor
    case _ => fail("not a Shelley-based capture")

  test("under 11.1 a state below 11 whose pools' VRF key hashes are not empty is not imported") {
    // its HARDFORK would add to the map (`StateAdmission`)
    Vector(Era.Babbage, Era.Conway).traverse_ { era =>
      tempDir.use { root =>
        for
          input <- source(root, era, derived)
          (ledger, db, state, _) = input
          _ <- IO(assert(majorOf(state) < 11, s"$era: the capture is at ${majorOf(state)}"))
          before <- IO(fingerprint(db))
          refused <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
          _ <- IO {
            assertEquals(
              refused.map(_.anchor),
              Left(
                Error.Storage(
                  StorageError.UnreachableLedgerState(
                    LedgerStateSource.ReferenceState((ledger / "state").toNioPath),
                    ReferenceBuild.Release11_1,
                    UnreachableStateProblem.VRFKeyHashesBeforeVersion11(majorOf(state), 1)
                  )
                )
              ),
              s"$era"
            )
            assertEquals(fingerprint(db), before, s"$era: nothing published")
          }
        yield ()
      }
    }
  }

  test("metadata failure and destination collision preserve every preexisting database byte") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        _ <- IO.blocking(
          JFiles.writeString(
            (ledger / "meta").toNioPath,
            "{\"backend\":\"utxohd-mem\",\"checksum\":0,\"tablesCodecVersion\":1}"
          )
        )
        before <- IO(fingerprint(db))
        bad <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO {
          assert(bad.left.exists {
            case Error.Metadata(_: MetaError.ChecksumMismatch) => true; case _ => false
          })
          assertEquals(fingerprint(db), before)
        }
        _ <- IO.blocking(JFiles.createDirectories((db / "received").toNioPath))
        _ <- IO.blocking(
          JFiles.write((db / "received" / "original").toNioPath, Array[Byte](1, 2, 3))
        )
        withReceived <- IO(fingerprint(db))
        collided <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO {
          assertEquals(collided, Left(Error.Collision("received")))
          assertEquals(fingerprint(db), withReceived)
        }
      yield ()
    }
  }

  test("an owned database refuses import and aliases share the same ownership inode") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        before <- IO(fingerprint(db))
        result <- ok(DatabaseOwnership.resource[IO](db).use { _ =>
          attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        })
        _ <- IO {
          assertEquals(result, Left(Error.Storage(StorageError.DatabaseInUse(db.toString))))
          assertEquals(fingerprint(db), before)
        }
      yield ()
    }
  }

  private def rewriteTables(ledger: Path, entries: Vector[SnapshotTables.Entry]): IO[Unit] =
    IO.blocking {
      val prefix = SnapshotTables.prefix(entries.size.toLong).fold(e => fail(e.toString), identity)
      val bodies =
        entries.map(e => SnapshotTables.encodeEntry(e).fold(e => fail(e.toString), identity))
      val raw = Bytes.wrap(
        (prefix +: bodies :+ SnapshotTables.suffix(entries.size.toLong)).flatMap(_.toArray).toArray
      )
      JFiles.write((ledger / "tables").toNioPath, raw.toArray)
      val state = Bytes.wrap(JFiles.readAllBytes((ledger / "state").toNioPath))
      val meta = SnapshotMeta
        .encode(SnapshotMeta.fromCrcs(SnapshotCrc.of(state), SnapshotCrc.of(raw)))
        .fold(e => fail(e.toString), identity)
      JFiles.writeString((ledger / "meta").toNioPath, meta)
      ()
    }
  private def tableEntries(ledger: Path): Vector[SnapshotTables.Entry] =
    SnapshotTables
      .decode(Bytes.wrap(JFiles.readAllBytes((ledger / "tables").toNioPath)))
      .fold(e => fail(e.toString), _._1)

  test("unsorted unique tables are accepted, and pre-protocol9 duplicates retain the last value") {
    Vector(Era.Babbage, Era.Conway).traverse_ { era =>
      tempDir.use { root =>
        for
          input <- source(root, era)
          (ledger, db, state, _) = input
          entries <- IO(tableEntries(ledger))
          changed =
            if era == Era.Babbage then entries.take(1) ++ entries.reverse else entries.reverse
          _ <- rewriteTables(ledger, changed)
          result <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
          _ <- IO(
            assertEquals(result.map(_.count), Right(MirrorStep.utxoOf(state).fold(0L)(_.count)))
          )
        yield ()
      }
    }
  }

  test("a nonadjacent protocol9 duplicate spanning disk batches is refused before publication") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        entries <- IO(tableEntries(ledger))
        first = entries.headOption.getOrElse(fail("missing captured output"))
        padding = Vector.tabulate(1024) { index =>
          val key = java.nio.ByteBuffer.allocate(34).putInt(index + 123456).array()
          first.copy(key = Bytes.wrap(key))
        }
        _ <- rewriteTables(ledger, first +: (padding :+ first))
        before <- IO(fingerprint(db))
        result <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO {
          assert(result.left.exists { case Error.Duplicate(_) => true; case _ => false })
          assertEquals(fingerprint(db), before)
        }
      yield ()
    }
  }

  test(
    "cancelling a source copy removes staging, preserves database bytes, and releases ownership"
  ) {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        before <- IO(fingerprint(db))
        copied <- cats.effect.Deferred[IO, Unit]
        copying = copied.complete(()).void *> IO.never[Unit]
        outcome <- cats.effect.Resource
          .make(attempt(LedgerSnapshotImport.run[IO](config(ledger, db), copying)).start)(_.cancel)
          .use { fiber =>
            copied.get.timeout(10.seconds) *> fiber.cancel *> fiber.join
          }
        _ <- IO {
          outcome match
            case Outcome.Canceled() => ()
            case other              => fail(s"expected cancellation: $other")
          assertEquals(fingerprint(db), before)
          val dirs = JFiles.list(root.toNioPath)
          try
            assert(
              !dirs.iterator().asScala.exists(_.getFileName.toString.startsWith(".db.import-"))
            )
          finally dirs.close()
        }
        _ <- ok(DatabaseOwnership.resource[IO](db).use(_ => IO.unit))
      yield ()
    }
  }

  test("verified imports refuse changed consumed bytes and incomplete manifest coverage") {
    Vector(false, true).traverse_ { missing =>
      tempDir.use { root =>
        for
          input <- source(root, Era.Conway)
          (ledger, db, _, _) = input
          key <- signed(root, ledger, omitMeta = missing)
          _ <-
            if missing then IO.unit
            else
              IO.blocking {
                JFiles.writeString((ledger / "meta").toNioPath, "changed after signing")
              }.void
          before <- IO(fingerprint(db))
          result <- attempt(
            LedgerSnapshotImport.run[IO](config(ledger, db, Trust.Verify(key._1, key._2)))
          )
          _ <- IO {
            assert(result.left.exists {
              case Error.Ancillary(_: AncillaryManifest.Error.Unlisted) if missing        => true
              case Error.Ancillary(_: AncillaryManifest.Error.DigestMismatch) if !missing => true
              case _                                                                      => false
            })
            assertEquals(fingerprint(db), before)
          }
        yield ()
      }
    }
  }

  test("database aliases acquire the same ownership inode") {
    tempDir.use { root =>
      val db = root / "db"
      val alias = root / "alias"
      for
        _ <- IO.blocking {
          JFiles.createDirectories(db.toNioPath)
          JFiles.createSymbolicLink(alias.toNioPath, db.toNioPath)
        }
        result <- ok(DatabaseOwnership.resource[IO](db).use { _ =>
          StorageTestKit.attempt(DatabaseOwnership.resource[IO](alias).use(_ => IO.unit))
        })
        _ <- IO(assertEquals(result, Left(StorageError.DatabaseInUse(alias.toString))))
      yield ()
    }
  }

  test(
    "Byron, missing immutable point, and source IO failure leave existing database bytes unchanged"
  ) {
    Vector("byron", "point", "io").traverse_ { failure =>
      tempDir.use { root =>
        for
          input <- source(root, Era.Conway)
          (ledger, db, state, _) = input
          _ <- IO.blocking[Unit] {
            failure match
              case "byron" =>
                Vector("state", "tables", "meta").foreach { name =>
                  JFiles.copy(
                    JPath.of("fixtures/haskell-state/byron-25", name),
                    (ledger / name).toNioPath,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                  )
                }
              case "point" =>
                val chunk = anchor(state).slot / FileImmutableStore.DefaultChunkSlots
                val index = (db / "immutable" / f"$chunk%05d.index").toNioPath
                JFiles.write(index, FileImmutableStore.IndexMagic)
              case "io" =>
                JFiles.setPosixFilePermissions(
                  (ledger / "meta").toNioPath,
                  Set.empty[java.nio.file.attribute.PosixFilePermission].asJava
                )
              case other => fail(other)
          }
          before <- IO(fingerprint(db))
          result <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
          _ <- IO {
            assert(
              result.left.exists {
                case Error.Byron if failure == "byron"                            => true
                case Error.Storage(_: StorageError.Missing) if failure == "point" => true
                case Error.Storage(_: StorageError.Io) if failure == "io"         => true
                case _                                                            => false
              },
              result.toString
            )
            assertEquals(fingerprint(db), before)
          }
          _ <- ok(DatabaseOwnership.resource[IO](db).use(_ => IO.unit))
        yield ()
      }
    }
  }

  test("metadata field errors survive import and leave the database unchanged") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        before <- IO(fingerprint(db))
        _ <- IO.blocking(JFiles.writeString((ledger / "meta").toNioPath, "{}"))
        result <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        after <- IO(fingerprint(db))
      yield
        assertEquals(result, Left(Error.Metadata(MetaError.MissingField(MetaField.Backend))))
        assertEquals(after, before)
        assert(!JFiles.exists((db / "snapshots").toNioPath))
    }
  }

  test("import reads the meta file as aeson does: a repeated key's first value, no invalid UTF-8") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        before <- IO(fingerprint(db))
        meta = (ledger / "meta").toNioPath
        run = attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        written <- IO.blocking(JFiles.readString(meta))
        // the snapshot's own metadata after a checksum of 0
        _ <- IO.blocking(JFiles.writeString(meta, written.replaceFirst("\\{", "{\"checksum\":0,")))
        repeated <- run
        _ <- IO.blocking(
          JFiles.write(
            meta,
            written.replaceFirst("\\{", "{\"x\":\"\u00e9\",").getBytes("ISO-8859-1")
          )
        )
        invalid <- run
        after <- IO(fingerprint(db))
      yield
        assert(
          repeated.left.exists {
            case Error.Metadata(MetaError.ChecksumMismatch(expected, _)) => expected == 0
            case _                                                       => false
          },
          s"$repeated"
        )
        assert(
          invalid.left.exists {
            case Error.Metadata(MetaError.JsonSyntax(_)) => true
            case _                                       => false
          },
          s"$invalid"
        )
        assertEquals(after, before)
    }
  }

  test("the import's message of a refused meta file is short and names what is wrong") {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        meta = (ledger / "meta").toNioPath
        written <- IO.blocking(JFiles.readString(meta))
        cases = Vector(
          s"""{"backend":"${"x" * 100000}"}""" -> "backend: unknown SnapshotBackend \"xxx",
          s"""{"backend":"utxohd-mem","checksum":${"9" * 100000}}""" ->
            "checksum: parsing Word32 failed",
          """{"backend":"utxohd-mem","checksum":true}""" ->
            "checksum: expected Number, but encountered Boolean",
          s"$written x" -> "not JSON: Trailing garbage"
        )
        messages <- cases.traverse((text, _) =>
          IO.blocking(JFiles.writeString(meta, text)) *>
            attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
              .map(_.fold(_.message, report => fail(s"imported: $report")))
        )
      yield cases.zip(messages).foreach { case ((_, expected), message) =>
        assert(
          message.startsWith(s"the snapshot's meta file is refused: $expected"),
          message.take(300)
        )
        assert(message.length < 300, s"${message.length} characters")
      }
    }
  }

  test(
    "SCLS file import publishes only at the exact immutable point and preserves source artifacts"
  ) {
    val codec = SclsExport.Config(
      SclsStreaming.Config.fromInts(1024 * 1024, 1000, 4096).fold(e => fail(e.toString), identity),
      SclsEntrySorter.Config.fromInt(1024 * 1024).fold(e => fail(e.toString), identity)
    )
    def interchange[A](
        body: Handle[IO, SclsInterchange.Error] ?=> IO[A]
    ): IO[Either[SclsInterchange.Error, A]] =
      Handle
        .allow[SclsInterchange.Error](body.map(_.asRight[SclsInterchange.Error]))
        .rescue(e => IO.pure(Left(e)))
    tempDir.use { root =>
      for
        inputs <- source(root, Era.Conway)
        (ledger, db, state, _) = inputs
        initialized <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO(assert(initialized.isRight, initialized.toString))
        before <- IO(fingerprint(db))
        base = SclsBase.Config(db, root, anchor(state), setup.identity)
        artifact = root / "export.scls"
        summary = SclsRecord.Summary("test", "test", None)
        exported <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(base, artifact, summary, codec)
          )
        )
        target = root / "target"
        _ <- ok {
          NetworkIdentityFile.write[IO](target, setup.identity) *>
            FileImmutableStore.open[IO](target / "immutable").use { (store, _) =>
              store.append(anchor(state), captures(Era.Conway)._2)
            }
        }
        immutable <- IO(fingerprint(target / "immutable"))
        _ <- IO.blocking(JFiles.createDirectories((target / "received").toNioPath))
        _ <- IO.blocking(
          JFiles.write((target / "received" / "original").toNioPath, Array[Byte](4, 5))
        )
        preexisting <- IO(fingerprint(target))
        receivedCollision <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              artifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
        _ <- IO {
          assertEquals(
            receivedCollision,
            Left(SclsInterchange.Error.Collision(target / "received"))
          )
          assertEquals(fingerprint(target), preexisting)
        }
        _ <- IO.blocking {
          JFiles.delete((target / "received" / "original").toNioPath)
          JFiles.delete((target / "received").toNioPath)
        }
        imported <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              artifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
        back <- restored(target, state)
        again <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(
              base.copy(db = target),
              root / "reexport.scls",
              summary,
              codec
            )
          )
        )
        collision <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              artifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
        _ <- IO {
          assert(exported.isRight, exported.toString)
          assert(imported.isRight, imported.toString)
          assertEquals(again.map(_.manifest), exported.map(_.manifest))
          assertEquals(back.anchor, Some(anchor(state)))
          assertEquals(fingerprint(db), before)
          assertEquals(fingerprint(target / "immutable"), immutable)
          assertEquals(collision, Left(SclsInterchange.Error.Collision(target / "utxo")))
          assertEquals(
            JFiles.readAllBytes((root / "reexport.scls").toNioPath).toVector,
            JFiles.readAllBytes(artifact.toNioPath).toVector
          )
        }
      yield ()
    }
  }

  test(
    "under 11.1 an SCLS import onto a base below 11 with VRF key hashes is refused, unpublished"
  ) {
    // the base snapshot holds a map no chain of 11.1.3 holds below 11, as the retired conversion
    // left one; its SCLS export carries it, and the import would rebuild it (`StateAdmission`)
    val codec = SclsExport.Config(
      SclsStreaming.Config.fromInts(1024 * 1024, 1000, 4096).fold(e => fail(e.toString), identity),
      SclsEntrySorter.Config.fromInt(1024 * 1024).fold(e => fail(e.toString), identity)
    )
    def interchange[A](
        body: Handle[IO, SclsInterchange.Error] ?=> IO[A]
    ): IO[Either[SclsInterchange.Error, A]] =
      Handle
        .allow[SclsInterchange.Error](body.map(_.asRight[SclsInterchange.Error]))
        .rescue(e => IO.pure(Left(e)))
    tempDir.use { root =>
      for
        inputs <- source(root, Era.Conway)
        (ledger, db, state, _) = inputs
        initialized <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO(assert(initialized.isRight, initialized.toString))
        // the base written again by the node's own format, with `taken` in its map
        file = db / "snapshots" / FileLedgerSnapshots.nameOf(anchor(state))
        clean <- restored(db, state)
        content <- SnapshotV10
          .format[IO](SnapshotCheck.Structure, ReferenceLayout.Release11_1)
          .encode(clean.copy(state = derived(clean.state)))
          .map(_.fold(e => fail(e.toString), identity))
        _ <- IO.blocking(JFiles.write(file.toNioPath, FileLedgerSnapshots.closed(content)))
        base = SclsBase.Config(db, root, anchor(state), setup.identity)
        artifact = root / "export.scls"
        exported <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(
              base,
              artifact,
              SclsRecord.Summary("test", "test", None),
              codec
            )
          )
        )
        _ <- IO(assert(exported.isRight, exported.toString))
        target = root / "target"
        _ <- ok {
          NetworkIdentityFile.write[IO](target, setup.identity) *>
            FileImmutableStore.open[IO](target / "immutable").use { (store, _) =>
              store.append(anchor(state), captures(Era.Conway)._2)
            }
        }
        before <- IO(fingerprint(target))
        imported <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              artifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
        _ <- IO {
          assertEquals(
            imported.map(_.anchor),
            Left(
              SclsInterchange.Error.Import(
                SclsImport.Error.Storage(
                  StorageError.UnreachableLedgerState(
                    LedgerStateSource.SclsImport(file.toNioPath),
                    ReferenceBuild.Release11_1,
                    UnreachableStateProblem.VRFKeyHashesBeforeVersion11(majorOf(state), 1)
                  )
                )
              )
            )
          )
          assertEquals(fingerprint(target), before, "nothing published")
        }
      yield ()
    }
  }

  test(
    "import-scls, export-scls and export-ledger-snapshot refuse a Scalus-marked database into an unmarked target"
  ) {
    val codec = SclsExport.Config(
      SclsStreaming.Config.fromInts(1024 * 1024, 1000, 4096).fold(e => fail(e.toString), identity),
      SclsEntrySorter.Config.fromInt(1024 * 1024).fold(e => fail(e.toString), identity)
    )
    def interchange[A](
        body: Handle[IO, SclsInterchange.Error] ?=> IO[A]
    ): IO[Either[SclsInterchange.Error, A]] =
      Handle
        .allow[SclsInterchange.Error](body.map(_.asRight[SclsInterchange.Error]))
        .rescue(e => IO.pure(Left(e)))
    tempDir.use { root =>
      for
        inputs <- source(root, Era.Conway)
        (ledger, db, state, _) = inputs
        initialized <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        _ <- IO(assert(initialized.isRight, initialized.toString))
        pt = anchor(state)
        base = SclsBase.Config(db, root, pt, setup.identity)
        artifact = root / "export.scls"
        // Export while unmarked so we have a real, valid SCLS artifact.
        exported <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(
              base,
              artifact,
              SclsRecord.Summary("test", "test", None),
              codec
            )
          )
        )
        _ <- IO(assert(exported.isRight, exported.toString))
        target = root / "target"
        _ <- ok {
          NetworkIdentityFile.write[IO](target, setup.identity) *>
            FileImmutableStore.open[IO](target / "immutable").use { (store, _) =>
              store.append(pt, captures(Era.Conway)._2)
            }
        }
        beforeTarget <- IO(fingerprint(target))
        // Inverse case: unmarked base into a Scalus-marked target must refuse naming the target
        // and preserve every byte of the target.
        markedTarget = root / "marked-target"
        _ <- ok {
          NetworkIdentityFile.write[IO](markedTarget, setup.identity) *>
            FileImmutableStore.open[IO](markedTarget / "immutable").use { (store, _) =>
              store.append(pt, captures(Era.Conway)._2)
            }
        }
        markTargetRes <- Handle
          .allow[xyz.kd5ujc.scarab.ledger.NodeError](
            PlutusVmDatabase
              .mark[IO](markedTarget.toNioPath, xyz.kd5ujc.scarab.plutus.PlutusVm.Scalus)
              .as(Right(()))
          )
          .rescue(e => IO.pure(Left(e)))
        _ <- IO(assertEquals(markTargetRes, Right(())))
        beforeMarkedTarget <- IO(fingerprint(markedTarget))
        importedIntoMarked <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              artifact,
              markedTarget,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
        _ <- IO {
          assertEquals(
            importedIntoMarked.map(_.anchor),
            Left(SclsInterchange.Error.Base(SclsBase.Error.EvaluationDatabase(markedTarget)))
          )
          assertEquals(
            fingerprint(markedTarget),
            beforeMarkedTarget,
            "nothing published to marked target"
          )
        }
        // Now mark the base DB as opened under evaluation-only --plutus-vm scalus.
        marked <- Handle
          .allow[xyz.kd5ujc.scarab.ledger.NodeError](
            PlutusVmDatabase
              .mark[IO](db.toNioPath, xyz.kd5ujc.scarab.plutus.PlutusVm.Scalus)
              .as(Right(()))
          )
          .rescue(e => IO.pure(Left(e)))
        _ <- IO(assertEquals(marked, Right(())))
        // Direct SCLS import from marked base into unmarked target fails on EvaluationDatabase.
        imported <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              artifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
        _ <- IO {
          assertEquals(
            imported.map(_.anchor),
            Left(SclsInterchange.Error.Base(SclsBase.Error.EvaluationDatabase(db)))
          )
          assertEquals(fingerprint(target), beforeTarget, "nothing published to unmarked target")
        }
        // Command-level regressions: import-scls, export-scls, export-ledger-snapshot all refuse.
        sclsCommon = List(
          "--db",
          db.toString,
          "--scratch",
          root.toString,
          "--genesis-dir",
          "fixtures/eras/genesis",
          "--slot",
          pt.slot.toString,
          "--block-no",
          pt.blockNo.toString,
          "--block-hash",
          pt.hash.hex
        )
        importExit <- xyz.kd5ujc.scarab.node.tools.SclsCommand.runImport(
          sclsCommon ++ List("--input", artifact.toString, "--target-db", target.toString)
        )
        exportExit <- xyz.kd5ujc.scarab.node.tools.SclsCommand.runExport(
          sclsCommon ++ List("--out", (root / "refused.scls").toString)
        )
        snapshotExit <- xyz.kd5ujc.scarab.node.tools.LedgerSnapshotExportCommand.run(
          List("--db", db.toString, "--out", (root / "refused-export").toString)
        )
        _ <- IO {
          assertEquals(importExit, cats.effect.ExitCode(1))
          assertEquals(exportExit, cats.effect.ExitCode(1))
          assertEquals(snapshotExit, cats.effect.ExitCode(1))
          assertEquals(fingerprint(target), beforeTarget, "CLI import-scls published nothing")
        }
      yield ()
    }
  }

  test(
    "stale leased import stages are removed while live, overlapping-name, unleased, symlink and non-directory entries stay intact"
  ) {
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, _, _) = input
        stale = root / s"${LedgerSnapshotImport.stagePrefix("db")}10001"
        overlappingDbStage = root / s"${LedgerSnapshotImport.stagePrefix("db.import-archive")}20002"
        unleasedNumeric = root / s"${LedgerSnapshotImport.stagePrefix("db")}30003"
        operatorBackup = root / s"${LedgerSnapshotImport.stagePrefix("db")}backup"
        liveStage = root / s"${LedgerSnapshotImport.stagePrefix("db")}40004"
        symlinkStage = root / s"${LedgerSnapshotImport.stagePrefix("db")}50005"
        regularFile = root / s"${LedgerSnapshotImport.stagePrefix("db")}60006"
        postPubStale = root / s"${LedgerSnapshotImport.stagePrefix("db")}70007"
        outsideTop = root / "outside-top"
        outsideNested = root / "outside-nested"
        _ <- IO.blocking {
          JFiles.createDirectories(outsideTop.toNioPath)
          JFiles.writeString((outsideTop / "keep.txt").toNioPath, "top-safe")
          JFiles.createDirectories(outsideNested.toNioPath)
          JFiles.writeString((outsideNested / "keep.txt").toNioPath, "nested-safe")
          JFiles.createDirectories(stale.toNioPath)
          JFiles.writeString((stale / StaleStageCleanup.StageLockFile).toNioPath, "")
          JFiles.writeString((stale / "partial").toNioPath, "dead-process")
          JFiles.createSymbolicLink((stale / "escape").toNioPath, outsideNested.toNioPath)
          JFiles.createDirectories(overlappingDbStage.toNioPath)
          JFiles.writeString((overlappingDbStage / StaleStageCleanup.StageLockFile).toNioPath, "")
          JFiles.createDirectories(unleasedNumeric.toNioPath)
          JFiles.writeString((unleasedNumeric / "operator").toNioPath, "unleased")
          JFiles.createDirectories(operatorBackup.toNioPath)
          JFiles.createDirectories(liveStage.toNioPath)
          JFiles.createSymbolicLink(symlinkStage.toNioPath, outsideTop.toNioPath)
          JFiles.writeString(regularFile.toNioPath, "not-a-dir")
        }
        // While a live owner holds DatabaseOwnership on db, import is refused and stale is NOT removed.
        blocked <- ok(DatabaseOwnership.resource[IO](db).use { _ =>
          attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        })
        stillThereWhileLocked <- IO.blocking(JFiles.isDirectory(stale.toNioPath))
        // Once db is unlocked, a stage with an active stage lease still survives while stale is swept.
        imported <- ok(StaleStageCleanup.holdStageLease[IO](liveStage.toNioPath).use { _ =>
          attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
        })
        liveSurvivedWhileLeased <- IO.blocking(JFiles.isDirectory(liveStage.toNioPath))
        // Even on a post-publication retry that fails with Collision, stale leased stages are collected
        // (including liveStage now that its lease has been released).
        _ <- IO.blocking {
          JFiles.createDirectories(postPubStale.toNioPath)
          JFiles.writeString((postPubStale / StaleStageCleanup.StageLockFile).toNioPath, "")
          JFiles.writeString((postPubStale / "source-copy").toNioPath, "abandoned-after-publish")
        }
        retryCollision <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
      yield
        assertEquals(blocked, Left(Error.Storage(StorageError.DatabaseInUse(db.toString))))
        assert(stillThereWhileLocked, "stage must not be removed while ownership lock is held")
        assert(imported.isRight, imported.toString)
        assert(liveSurvivedWhileLeased, "stage must not be removed while stage lease is held")
        assertEquals(retryCollision, Left(Error.Collision("utxo")))
        assert(!JFiles.exists(stale.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(!JFiles.exists(postPubStale.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(!JFiles.exists(liveStage.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(JFiles.isDirectory(overlappingDbStage.toNioPath))
        assert(JFiles.isDirectory(unleasedNumeric.toNioPath))
        assert(JFiles.isDirectory(operatorBackup.toNioPath))
        assert(JFiles.isSymbolicLink(symlinkStage.toNioPath))
        assertEquals(JFiles.readString((outsideTop / "keep.txt").toNioPath), "top-safe")
        assertEquals(JFiles.readString((outsideNested / "keep.txt").toNioPath), "nested-safe")
        assert(JFiles.isRegularFile(regularFile.toNioPath))
    }
  }

  test(
    "SCLS file import removes stale leased stages while preserving live-leased, unleased, symlink and non-directory entries"
  ) {
    val codec = SclsExport.Config(
      SclsStreaming.Config.fromInts(1024 * 1024, 1000, 4096).fold(e => fail(e.toString), identity),
      SclsEntrySorter.Config.fromInt(1024 * 1024).fold(e => fail(e.toString), identity)
    )
    def interchange[A](
        body: Handle[IO, SclsInterchange.Error] ?=> IO[A]
    ): IO[Either[SclsInterchange.Error, A]] =
      Handle
        .allow[SclsInterchange.Error](body.map(_.asRight[SclsInterchange.Error]))
        .rescue(e => IO.pure(Left(e)))
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, state, _) = input
        pt = anchor(state)
        _ <- attempt(LedgerSnapshotImport.run[IO](config(ledger, db)))
          .map(_.fold(e => fail(e.message), identity))
        base = SclsBase.Config(db, root, pt, setup.identity)
        artifact = root / "state.scls"
        _ <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(
              base,
              artifact,
              SclsRecord.Summary("stale cleanup test", "Scarab", None),
              codec
            )
          )
        ).map(_.fold(e => fail(e.toString), identity))
        target = root / "target"
        _ <- IO.blocking {
          JFiles.createDirectories((target / "immutable").toNioPath)
          val files = JFiles.list((db / "immutable").toNioPath)
          try
            files.iterator().asScala.foreach { p =>
              JFiles.copy(p, (target / "immutable").toNioPath.resolve(p.getFileName))
            }
          finally files.close()
        }
        _ <- ok(NetworkIdentityFile.write[IO](target, setup.identity))
        stale = root / s"${SclsImport.StagePrefix}10001"
        liveLeased = root / s"${SclsImport.StagePrefix}20002"
        unleased = root / s"${SclsImport.StagePrefix}30003"
        symlinkStage = root / s"${SclsImport.StagePrefix}40004"
        regularFile = root / s"${SclsImport.StagePrefix}50005"
        postPubStale = root / s"${SclsImport.StagePrefix}60006"
        outsideTop = root / "outside-top"
        outsideNested = root / "outside-nested"
        _ <- IO.blocking {
          JFiles.createDirectories(outsideTop.toNioPath)
          JFiles.writeString((outsideTop / "keep.txt").toNioPath, "top-safe")
          JFiles.createDirectories(outsideNested.toNioPath)
          JFiles.writeString((outsideNested / "keep.txt").toNioPath, "nested-safe")
          JFiles.createDirectories(stale.toNioPath)
          JFiles.writeString((stale / StaleStageCleanup.StageLockFile).toNioPath, "")
          JFiles.writeString((stale / "partial").toNioPath, "dead-scls")
          JFiles.createSymbolicLink((stale / "escape").toNioPath, outsideNested.toNioPath)
          JFiles.createDirectories(liveLeased.toNioPath)
          JFiles.createDirectories(unleased.toNioPath)
          JFiles.createSymbolicLink(symlinkStage.toNioPath, outsideTop.toNioPath)
          JFiles.writeString(regularFile.toNioPath, "not-a-dir")
        }
        importCfg = SclsInterchange.ImportConfig(
          base,
          artifact,
          target,
          setup.geometry.byron.epochSlots,
          SclsImport.Config(codec)
        )
        blocked <- ok(DatabaseOwnership.resource[IO](target).use { _ =>
          interchange(SclsInterchange.importFile[IO](importCfg))
        })
        stillThereWhileLocked <- IO.blocking(JFiles.isDirectory(stale.toNioPath))
        imported <- ok(StaleStageCleanup.holdStageLease[IO](liveLeased.toNioPath).use { _ =>
          interchange(SclsInterchange.importFile[IO](importCfg))
        })
        liveSurvivedWhileLeased <- IO.blocking(JFiles.isDirectory(liveLeased.toNioPath))
        _ <- IO.blocking {
          JFiles.createDirectories(postPubStale.toNioPath)
          JFiles.writeString((postPubStale / StaleStageCleanup.StageLockFile).toNioPath, "")
        }
        retryCollision <- interchange(SclsInterchange.importFile[IO](importCfg))
      yield
        assertEquals(
          blocked,
          Left(SclsInterchange.Error.Storage(StorageError.DatabaseInUse(target.toString)))
        )
        assert(stillThereWhileLocked, "SCLS stage must not be removed while ownership lock is held")
        assert(imported.isRight, imported.toString)
        assert(liveSurvivedWhileLeased, "SCLS stage must not be removed while stage lease is held")
        assertEquals(retryCollision, Left(SclsInterchange.Error.Collision(target / "utxo")))
        assert(!JFiles.exists(stale.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(!JFiles.exists(postPubStale.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(!JFiles.exists(liveLeased.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assert(JFiles.isDirectory(unleased.toNioPath))
        assert(JFiles.isSymbolicLink(symlinkStage.toNioPath))
        assertEquals(JFiles.readString((outsideTop / "keep.txt").toNioPath), "top-safe")
        assertEquals(JFiles.readString((outsideNested / "keep.txt").toNioPath), "nested-safe")
        assert(JFiles.isRegularFile(regularFile.toNioPath))
    }
  }

  test(
    "explicit ledger and SCLS inputs inside eligible marked stages survive sweep while stale siblings are collected"
  ) {
    val codec = SclsExport.Config(
      SclsStreaming.Config.fromInts(1024 * 1024, 1000, 4096).fold(e => fail(e.toString), identity),
      SclsEntrySorter.Config.fromInt(1024 * 1024).fold(e => fail(e.toString), identity)
    )
    def interchange[A](
        body: Handle[IO, SclsInterchange.Error] ?=> IO[A]
    ): IO[Either[SclsInterchange.Error, A]] =
      Handle
        .allow[SclsInterchange.Error](body.map(_.asRight[SclsInterchange.Error]))
        .rescue(e => IO.pure(Left(e)))
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (origLedger, db, state, _) = input
        pt = anchor(state)
        // Place the explicitly selected ledger input inside an otherwise eligible marked stage.
        inputStage = root / s"${LedgerSnapshotImport.stagePrefix("db")}88888"
        selectedLedger = inputStage / "source"
        staleLedgerStage = root / s"${LedgerSnapshotImport.stagePrefix("db")}10001"
        _ <- IO.blocking {
          JFiles.createDirectories(selectedLedger.toNioPath)
          JFiles.writeString((inputStage / StaleStageCleanup.StageLockFile).toNioPath, "")
          Vector("state", "tables", "meta").foreach { name =>
            JFiles.copy((origLedger / name).toNioPath, (selectedLedger / name).toNioPath)
          }
          JFiles.createDirectories(staleLedgerStage.toNioPath)
          JFiles.writeString((staleLedgerStage / StaleStageCleanup.StageLockFile).toNioPath, "")
        }
        ledgerReport <- attempt(LedgerSnapshotImport.run[IO](config(selectedLedger, db)))
        // Export SCLS artifact into an otherwise eligible marked SCLS stage.
        base = SclsBase.Config(db, root, pt, setup.identity)
        sclsInputStage = root / s"${SclsImport.StagePrefix}88888"
        selectedArtifact = sclsInputStage / "state.scls"
        staleSclsStage = root / s"${SclsImport.StagePrefix}10001"
        _ <- IO.blocking {
          JFiles.createDirectories(sclsInputStage.toNioPath)
          JFiles.writeString((sclsInputStage / StaleStageCleanup.StageLockFile).toNioPath, "")
          JFiles.createDirectories(staleSclsStage.toNioPath)
          JFiles.writeString((staleSclsStage / StaleStageCleanup.StageLockFile).toNioPath, "")
        }
        _ <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(
              base,
              selectedArtifact,
              SclsRecord.Summary("excluded input test", "Scarab", None),
              codec
            )
          )
        ).map(_.fold(e => fail(e.toString), identity))
        target = root / "target"
        _ <- IO.blocking {
          JFiles.createDirectories((target / "immutable").toNioPath)
          val files = JFiles.list((db / "immutable").toNioPath)
          try
            files.iterator().asScala.foreach { p =>
              JFiles.copy(p, (target / "immutable").toNioPath.resolve(p.getFileName))
            }
          finally files.close()
        }
        _ <- ok(NetworkIdentityFile.write[IO](target, setup.identity))
        sclsReport <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              selectedArtifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
      yield
        assert(ledgerReport.isRight, ledgerReport.toString)
        assert(JFiles.isRegularFile((selectedLedger / "state").toNioPath))
        assert(
          !JFiles.exists(staleLedgerStage.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        )
        assert(sclsReport.isRight, sclsReport.toString)
        assert(JFiles.isRegularFile(selectedArtifact.toNioPath))
        assert(!JFiles.exists(staleSclsStage.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }
  }

  test(
    "verified ledger manifest files and SCLS inputs inside marked base stages survive sweeps while unreferenced stale stages are collected"
  ) {
    val codec = SclsExport.Config(
      SclsStreaming.Config.fromInts(1024 * 1024, 1000, 4096).fold(e => fail(e.toString), identity),
      SclsEntrySorter.Config.fromInt(1024 * 1024).fold(e => fail(e.toString), identity)
    )
    def interchange[A](
        body: Handle[IO, SclsInterchange.Error] ?=> IO[A]
    ): IO[Either[SclsInterchange.Error, A]] =
      Handle
        .allow[SclsInterchange.Error](body.map(_.asRight[SclsInterchange.Error]))
        .rescue(e => IO.pure(Left(e)))
    tempDir.use { root =>
      for
        input <- source(root, Era.Conway)
        (ledger, db, state, _) = input
        pt = anchor(state)
        // Put a manifest-referenced ancillary file inside an eligible marked sibling stage.
        manifestAncillaryStage = root / s"${LedgerSnapshotImport.stagePrefix("db")}77777"
        extraFile = manifestAncillaryStage / "extra.bin"
        staleLedgerStage = root / s"${LedgerSnapshotImport.stagePrefix("db")}10002"
        manifestAndKey <- IO.blocking {
          JFiles.createDirectories(manifestAncillaryStage.toNioPath)
          JFiles.writeString(
            (manifestAncillaryStage / StaleStageCleanup.StageLockFile).toNioPath,
            ""
          )
          JFiles.writeString(extraFile.toNioPath, "manifest-owned-ancillary")
          JFiles.createDirectories(staleLedgerStage.toNioPath)
          JFiles.writeString((staleLedgerStage / StaleStageCleanup.StageLockFile).toNioPath, "")
          val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
          val key = PublicKey32
            .fromArray(pair.getPublic.getEncoded.takeRight(32))
            .fold(e => fail(e.toString), identity)
          val relLedger = root.toNioPath.relativize(ledger.toNioPath).toString
          val relExtra = root.toNioPath.relativize(extraFile.toNioPath).toString
          def sha(p: Path): String =
            Bytes
              .wrap(
                MessageDigest.getInstance("SHA-256").digest(JFiles.readAllBytes(p.toNioPath))
              )
              .hex
          val entries =
            Vector("state", "tables", "meta").map(n =>
              s"$relLedger/$n" -> io.circe.Json.fromString(sha(ledger / n))
            ) :+ (relExtra -> io.circe.Json.fromString(sha(extraFile)))
          val unsigned = io.circe.Json.obj(
            "data" -> io.circe.Json.obj(entries*),
            "signature" -> io.circe.Json.fromString("00" * 64)
          )
          val parsed =
            AncillaryManifest.parse(unsigned.noSpaces).fold(e => fail(e.toString), identity)
          val signer = Signature.getInstance("Ed25519")
          signer.initSign(pair.getPrivate)
          signer.update(parsed.hash.toArray)
          val signedJson = unsigned.mapObject(
            _.add("signature", io.circe.Json.fromString(Bytes.wrap(signer.sign()).hex))
          )
          val manifestPath = root / "ancillary_manifest.json"
          JFiles.writeString(manifestPath.toNioPath, signedJson.noSpaces)
          (manifestPath, key)
        }
        (manifestPath, key) = manifestAndKey
        verifiedReport <- attempt(
          LedgerSnapshotImport.run[IO](config(ledger, db, Trust.Verify(manifestPath, key)))
        )
        // Put the SCLS import input inside an eligible marked SCLS *base* stage (scarab-scls-base-).
        base = SclsBase.Config(db, root, pt, setup.identity)
        baseInputStage = root / s"${SclsBase.StagePrefix}88888"
        selectedBaseArtifact = baseInputStage / "state.scls"
        staleBaseStage = root / s"${SclsBase.StagePrefix}10002"
        _ <- IO.blocking {
          JFiles.createDirectories(baseInputStage.toNioPath)
          JFiles.writeString((baseInputStage / StaleStageCleanup.StageLockFile).toNioPath, "")
          JFiles.createDirectories(staleBaseStage.toNioPath)
          JFiles.writeString((staleBaseStage / StaleStageCleanup.StageLockFile).toNioPath, "")
        }
        _ <- interchange(
          SclsInterchange.exportFile[IO](
            SclsInterchange.ExportConfig(
              base,
              selectedBaseArtifact,
              SclsRecord.Summary("base-stage input test", "Scarab", None),
              codec
            )
          )
        ).map(_.fold(e => fail(e.toString), identity))
        // Recreate staleBaseStage since exportFile opened SclsBase and swept staleBaseStage above.
        _ <- IO.blocking {
          JFiles.createDirectories(staleBaseStage.toNioPath)
          JFiles.writeString((staleBaseStage / StaleStageCleanup.StageLockFile).toNioPath, "")
        }
        target = root / "target"
        _ <- IO.blocking {
          JFiles.createDirectories((target / "immutable").toNioPath)
          val files = JFiles.list((db / "immutable").toNioPath)
          try
            files.iterator().asScala.foreach { p =>
              JFiles.copy(p, (target / "immutable").toNioPath.resolve(p.getFileName))
            }
          finally files.close()
        }
        _ <- ok(NetworkIdentityFile.write[IO](target, setup.identity))
        sclsReport <- interchange(
          SclsInterchange.importFile[IO](
            SclsInterchange.ImportConfig(
              base,
              selectedBaseArtifact,
              target,
              setup.geometry.byron.epochSlots,
              SclsImport.Config(codec)
            )
          )
        )
      yield
        assert(verifiedReport.isRight, verifiedReport.toString)
        assert(JFiles.isRegularFile(extraFile.toNioPath))
        assert(
          !JFiles.exists(staleLedgerStage.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)
        )
        assert(sclsReport.isRight, sclsReport.toString)
        assert(JFiles.isRegularFile(selectedBaseArtifact.toNioPath))
        assert(!JFiles.exists(staleBaseStage.toNioPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }
  }
