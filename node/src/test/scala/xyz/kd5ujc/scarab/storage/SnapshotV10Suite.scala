// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout
import cats.effect.IO
import cats.mtl.Ask
import cats.syntax.all.*
import java.nio.file.Files as JFiles
import munit.CatsEffectSuite
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockRef, Praos2}
import xyz.kd5ujc.scarab.consensus.state.{
  ConsensusMirrorEnv,
  EraLedgerState,
  MirrorState,
  ShelleyLedgerState
}
import xyz.kd5ujc.scarab.ledger.{Block, ParamUpdate, StorageError}
import xyz.kd5ujc.scarab.ledger.state.{
  Alonzo,
  BlockIssuer,
  EraTag,
  Hash32,
  KeyHash,
  ShelleyBasedEra,
  VocabError,
  Word64
}
import xyz.kd5ujc.scarab.node.{MirrorSteps, NodeSetup}
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.protocol.Era
import xyz.kd5ujc.scarab.codec.Cbor

import StorageTestKit.*

/** V10 writes and reads every era in the block capture. The maintained V10 conversions of the
  * previous fixture corpus retain its independently replayed chain position and UTxO accounting.
  */
class SnapshotV10Suite extends CatsEffectSuite:
  private val fixtures = java.nio.file.Path.of("fixtures/eras")

  private val setup: NodeSetup =
    NodeSetup
      .fromDirectory(ReferenceBuild.Default)(fixtures.resolve("genesis"))
      .fold(e => fail(e.message), identity)
  private val env = setup.mirrorEnv()

  private given Ask[IO, ConsensusMirrorEnv] = Ask.const(env)
  private given v10: SnapshotFormat[IO, MirrorState] =
    SnapshotV10.format[IO](SnapshotCheck.Full, ReferenceLayout.Release11_1)

  private val raws: Vector[Bytes] =
    JFiles
      .readAllLines(fixtures.resolve("blocks.hex"))
      .asScala
      .toVector
      .filter(_.nonEmpty)
      .map(l => Bytes.fromHex(l).fold(e => fail(e.message), identity))
  private val blocks: Vector[Block] =
    raws.map(Block.decode(_, setup.geometry.byron.epochSlots).fold(e => fail(e.message), identity))

  /** The snapshots the chain passes through: the state after each block, with its anchor. */
  private lazy val snapshots: Vector[(Era, StateSnapshot[MirrorState])] =
    blocks.indices
      .foldLeft(Vector.empty[(Era, StateSnapshot[MirrorState])]) { (acc, i) =>
        val before = acc.lastOption.fold(setup.mirrorStart)(_._2.state)
        val h = blocks(i).header
        MirrorSteps.block(setup, before, h, raws(i)) match
          case Right(next) =>
            acc :+ (blocks(i).era -> StateSnapshot(
              Some(BlockRef(h.slot, h.hash, h.blockNo, h.isBoundary)),
              next,
              CheckpointBinding.Unbacked
            ))
          case Left(f) => fail(s"block $i rejected by ${f.rule.name}: ${f.reason}")
      }

  private def decoded(bytes: Array[Byte]): IO[StateSnapshot[MirrorState]] =
    v10.decode(bytes).flatMap(_.fold(e => IO.raiseError(new AssertionError(e.message)), IO.pure))

  /** The writer's verdict on each state: the content, or the refusal. */
  private lazy val written
      : Vector[(Era, StateSnapshot[MirrorState], Either[SnapshotRefusal, Array[Byte]])] =
    snapshots.map((era, s) => (era, s, v10.encode(s).unsafeRunSync()))

  /** The states the writer accepts. */
  private lazy val accepted: Vector[(Era, StateSnapshot[MirrorState], Array[Byte])] =
    written.collect { case (era, s, Right(bytes)) => (era, s, bytes) }

  test("the eras fixture reaches every era the format must hold") {
    // the node does not enter Dijkstra (#54)
    val eras = Era.values.toSet - Era.Dijkstra
    assertEquals(snapshots.map(_._1).distinct.toSet, eras)
    assertEquals(accepted.map(_._1).distinct.toSet, eras)
  }

  private def sameState(back: MirrorState, written: MirrorState, clue: String): Unit =
    assertEquals(MirrorSteps.firstDifference(back, written), None, clue)

  test("every state of the eras fixture comes back from its V10 snapshot, as it was") {
    accepted.traverse_ { (era, snapshot, bytes) =>
      val label = s"$era block ${snapshot.anchor.map(_.blockNo)}"
      decoded(bytes).map { back =>
        assertEquals(back.anchor, snapshot.anchor, label)
        sameState(back.state, snapshot.state, label)
      }
    }
  }

  test("a state read back is written again to the same bytes: the format is stable") {
    accepted.traverse_ { (era, snapshot, bytes) =>
      for
        back <- decoded(bytes)
        again <- v10.encode(back).map(_.fold(r => fail(r.toString), identity))
      yield assert(java.util.Arrays.equals(bytes, again), s"$era block ${snapshot.anchor}")
    }
  }

  test(
    "the writer refuses no state of the eras fixture, Alonzo states with a pending update included"
  ) {
    val refused = written.collect { case (era, s, Left(r)) => (era, s.anchor.map(_.blockNo), r) }
    assertEquals(refused, Vector.empty)
    // the capture does hold Alonzo states with an update that raises the version
    val pending = snapshots.count((era, s) => era == Era.Alonzo && proposals(s.state).nonEmpty)
    assert(pending > 0, "the capture has no Alonzo state with a pending update")
    assertEquals(written.size, snapshots.size)
  }

  /** The update proposals of the current epoch of a state (before Conway), by genesis key hash. */
  private def proposals(m: MirrorState): Map[Bytes, ParamUpdate] =
    MirrorSteps
      .ledger(m)
      .flatMap { case InEra.Of(_, l) => l.ppup.toOption.map(_._1) }
      .getOrElse(Map.empty)

  /** The state with every proposal of the current epoch replaced by `update` (an Alonzo state). */
  private def withProposals(m: MirrorState, update: ParamUpdate): MirrorState =
    def replaceIn[E <: EraTag](
        era: ShelleyBasedEra[E],
        state: ShelleyLedgerState[E]
    ): MirrorState = era match
      case ShelleyBasedEra.SAlonzo =>
        val ls = state.nes.es.ls
        val gov = ls.utxo.gov
        val next = gov.copy(curProposals =
          xyz.kd5ujc.scarab.ledger.state.Sorted
            .map(gov.curProposals.toList.map((k, _) => k -> update))
        )
        val nes = state.nes.copy(es =
          state.nes.es.copy(ls = ls.copy[Alonzo](utxo = ls.utxo.copy[Alonzo](gov = next)))
        )
        m.copy(ext =
          m.ext.copy(ledgerState =
            m.ext.ledgerState.withState(
              EraLedgerState.InShelleyEra(era, state.copy(nes = nes))
            )
          )
        )
      case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
          ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra =>
        fail("not an Alonzo state")
    m.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] => replaceIn(i.era, i.state)
      case EraLedgerState.ByronCurrent(_)    => fail("not a Shelley-based state")

  test("an Alonzo update naming key 17, the lovelace per word, is written and comes back") {
    val Some((_, base)) =
      snapshots.find((era, s) => era == Era.Alonzo && proposals(s.state).nonEmpty): @unchecked
    val key17 = Bytes.fromHex("199c40").fold(e => fail(e.message), identity)
    val raise = Bytes.fromHex("820700").fold(e => fail(e.message), identity)
    List(Map(17 -> key17), Map(14 -> raise, 17 -> key17)).traverse_ { fields =>
      val snapshot = base.copy(state = withProposals(base.state, ParamUpdate(fields)))
      v10.encode(snapshot).flatMap {
        case Right(bytes) =>
          decoded(bytes).map(back => sameState(back.state, snapshot.state, fields.toString))
        case Left(r) => IO(fail(s"refused $fields: $r"))
      }
    }
  }

  /** The protocol parameters in force in the ledger state of a Shelley-based mirror. */
  private def params(m: MirrorState): xyz.kd5ujc.scarab.ledger.ProtocolParams =
    m.ledger(None).toOption.flatten.fold(fail("no Shelley-based ledger state")) {
      case InEra.Of(_, l) => l.params
    }

  /** ADR 0006: a state written before rationals were bounded as the reference does (`BoundedRatio`,
    * `BaseTypes.hs:348-374`, cardano-ledger f649f975) can carry a pending update the reference
    * could not have decoded, here a decentralisation parameter of 3/2. It still loads and is
    * written again byte for byte, with the update verbatim; the update is no longer adopted
    * (`UpdateChecks.voted` gives none, as it does for any update that cannot be read), where the
    * same update with d = 1/2 is.
    */
  test("a V10 state with a pending update outside its interval loads verbatim and is not adopted") {
    val Some((_, base)) =
      snapshots.find((era, s) => era == Era.Alonzo && proposals(s.state).nonEmpty): @unchecked
    def update(d: String) =
      ParamUpdate(Map(12 -> Bytes.fromHex(d).fold(e => fail(e.message), identity)))
    val outside = update("d81e820302")
    val inside = update("d81e820102")
    List(outside, inside).traverse_ { u =>
      val snapshot = base.copy(state = withProposals(base.state, u))
      v10.encode(snapshot).flatMap {
        case Right(bytes) =>
          decoded(bytes).flatMap { back =>
            sameState(back.state, snapshot.state, u.toString)
            val pending = proposals(back.state)
            assert(pending.nonEmpty && pending.values.forall(_ == u), "update changed on load")
            v10.encode(back).map { again =>
              assert(java.util.Arrays.equals(bytes, again.fold(r => fail(r.toString), identity)))
              val adopted =
                xyz.kd5ujc.scarab.ledger.UpdateChecks
                  .voted[xyz.kd5ujc.scarab.ledger.state.Shelley](
                    params(back.state),
                    pending,
                    xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(1L)
                  )
              if u == outside then assertEquals(adopted, None)
              else assertEquals(adopted.map(_.d), Some(xyz.kd5ujc.scarab.codec.Rational(1, 2)))
            }
          }
        case Left(r) => IO(fail(s"refused ${u.fields}: $r"))
      }
    }
  }

  /** The offset of the binding length: after the magic and the recorded build. */
  private def bindingAt(bytes: Array[Byte]): Int = 9 + (bytes(8) & 0xff)

  test("a Shelley-based snapshot has the Haskell state after the sidecar, Byron has none") {
    accepted.foreach { (era, _, bytes) =>
      val at = bindingAt(bytes)
      val binding = java.nio.ByteBuffer.wrap(bytes, at, 4).getInt
      val body = at + 4 + binding
      val sidecar = java.nio.ByteBuffer.wrap(bytes, body, 4).getInt
      val haskell = bytes.length - body - 4 - sidecar
      assertEquals(new String(bytes.take(8), "US-ASCII"), "SCRBSNPA")
      // the recorded build: its length, then its name
      assertEquals(new String(bytes.slice(9, at), "US-ASCII"), "11.1", era.toString)
      assertEquals(SnapshotV10.recordedOf(bytes), Right("11.1"), era.toString)
      if era == Era.Byron then assertEquals(haskell, 0, era.toString)
      // [1, [telescope, header state]]: the state file of the reference node
      else assert(haskell > 0 && (bytes(body + 4 + sidecar) & 0xff) == 0x82, era.toString)
    }
  }

  /** The framing as it was written before the copies were removed (#94, stage 0): the Haskell bytes
    * copied to an array, the output stream and its `toByteArray` (with the V10 build and binding in
    * front).
    */
  private def framedWithCopies(
      binding: CheckpointBinding,
      sidecar: SnapshotSidecar,
      haskell: Array[Byte]
  ): Array[Byte] =
    val bound =
      CheckpointBinding.fingerprint ++ Codec.encode(binding)(using CheckpointBinding.codec)
    val body = SnapshotSidecar.fingerprint ++ Codec.encode(sidecar)(using SnapshotSidecar.codec)
    val out = new java.io.ByteArrayOutputStream(16 + bound.length + body.length + haskell.length)
    out.write(SnapshotV10.Magic)
    out.write(Array(4.toByte))
    out.write("11.1".getBytes("US-ASCII"))
    out.write(java.nio.ByteBuffer.allocate(4).putInt(bound.length).array())
    out.write(bound)
    out.write(java.nio.ByteBuffer.allocate(4).putInt(body.length).array())
    out.write(body)
    out.write(haskell)
    out.toByteArray

  test("the framing without copies writes the bytes that the framing with copies wrote") {
    accepted.foreach { (era, _, bytes) =>
      val (build, binding, sidecar, haskell) =
        SnapshotV10
          .sections(bytes, ReferenceLayout.Release11_1)
          .fold(e => fail(e.message), identity)
      assertEquals(build, ReferenceBuild.Release11_1, era.toString)
      assert(
        java.util.Arrays.equals(framedWithCopies(binding, sidecar, haskell.toArray), bytes),
        era.toString
      )
      assert(
        java.util.Arrays
          .equals(SnapshotV10.framed(ReferenceBuild.Release11_1, binding, sidecar, haskell), bytes),
        era.toString
      )
    }
  }

  test("the structure check writes the bytes the full check writes, and refuses the same states") {
    val structure = SnapshotV10.format[IO](SnapshotCheck.Structure, ReferenceLayout.Release11_1)
    written.traverse_ { (era, snapshot, full) =>
      structure.encode(snapshot).map { cheap =>
        full match
          case Right(bytes) =>
            assert(cheap.exists(java.util.Arrays.equals(_, bytes)), s"$era ${snapshot.anchor}")
          // a state the full check refuses only on reading it back may pass the structure check;
          // what the encoder refuses, both refuse
          case Left(SnapshotRefusal.WouldNotRead(_) | SnapshotRefusal.WouldDiffer(_)) => ()
          case Left(refused) => assertEquals(cheap.left.toOption, Some(refused))
      }
    }
  }

  test("a pool's last operational certificate beside a state that is not Praos2's is refused") {
    val pool = KeyHash
      .fromBytes[BlockIssuer](Bytes(Vector.fill(28)(1.toByte)))
      .fold(e => fail(e.toString), identity)
    val certificate = Praos2.LastOpCert(
      Hash32.fromBytes(Bytes(Vector.fill(32)(2.toByte))).fold(e => fail(e.toString), identity),
      Word64.fromBigInt(VocabError.Kind.KesPeriod, BigInt(3)).fold(e => fail(e.toString), identity)
    )
    val shelleyBased = accepted.filter(_._1 != Era.Byron)
    assert(shelleyBased.nonEmpty)
    shelleyBased.traverse_ { (era, _, bytes) =>
      val (build, binding, sidecar, haskell) = SnapshotV10
        .sections(bytes, ReferenceLayout.Release11_1)
        .fold(e => fail(s"$era: ${e.message}"), identity)
      val certified = sidecar.chain match
        case SnapshotSidecar.Chain.InShelley(utxo, params, previous, extras, last) =>
          assert(last.isEmpty, era.toString)
          sidecar.copy(chain =
            SnapshotSidecar.Chain
              .InShelley(utxo, params, previous, extras, last.updated(pool, certificate))
          )
        case SnapshotSidecar.Chain.InByron(_, _) => fail(s"$era: a Byron sidecar")
      v10.decode(SnapshotV10.framed(build, binding, certified, haskell)).map { read =>
        assertEquals(
          read.left.toOption,
          Some(StorageError.Corrupt("snapshot", SnapshotReadError.LastOpCertsWithoutPraos2)),
          era.toString
        )
      }
    }
  }

  test("the structure check refuses content whose Haskell section is not one CBOR item") {
    accepted.filter(_._1 != Era.Byron).foreach { (era, _, bytes) =>
      assert(SnapshotV10.wellFormed(bytes).isRight, era.toString)
      assert(
        SnapshotV10.wellFormed(bytes.dropRight(1)) match {
          case Left(StorageError.Corrupt(_, Cbor.Error.TruncatedString)) => true
          case _                                                         => false
        },
        s"$era truncated"
      )
      assert(
        SnapshotV10.wellFormed(bytes :+ 0.toByte) match {
          case Left(StorageError.Corrupt(_, Cbor.Error.TrailingBytes)) => true
          case _                                                       => false
        },
        s"$era trailing byte"
      )
    }
    assertEquals(SnapshotCheck.parse("structure"), Some(SnapshotCheck.Structure))
    assertEquals(SnapshotCheck.parse("FULL"), Some(SnapshotCheck.Full))
    assertEquals(SnapshotCheck.parse("none"), None)
  }

  test("the store writes the content and then its checksum: the file is the closed content") {
    tempDir.use { dir =>
      ok {
        FileLedgerSnapshots.open[IO, MirrorState](dir, keep = 100).flatMap { store =>
          snapshots.takeRight(2).traverse { (_, s) =>
            for
              content <- v10.encode(s).map(_.fold(r => fail(r.toString), identity))
              written <- store.write(s).map(_.fold(r => fail(r.toString), identity))
              file = JFiles.readAllBytes((dir / written.name).toNioPath)
            yield
              assert(java.util.Arrays.equals(file, FileLedgerSnapshots.closed(content)))
              assertEquals(written.bytes, file.length.toLong)
          }
        }
      }.void
    }
  }

  test(
    "a damaged V10 file is a typed error: magic, build, binding, sidecar, fingerprints, Haskell section"
  ) {
    val bytes = accepted.last._3
    val at = bindingAt(bytes)
    val body = at + 4 + java.nio.ByteBuffer.wrap(bytes, at, 4).getInt
    val cases: List[(String, Array[Byte])] = List(
      "magic" -> bytes.updated(7, '6'.toByte),
      "build length" -> bytes.updated(8, 0xff.toByte),
      "empty build" -> bytes.updated(8, 0.toByte),
      "build name" -> bytes.updated(9, ' '.toByte),
      "unknown build" -> bytes.updated(10, '2'.toByte),
      "binding length" -> bytes.updated(at, 0x7f.toByte),
      "binding fingerprint" -> bytes.updated(at + 4, (bytes(at + 4) ^ 1).toByte),
      "binding variant" -> bytes.updated(body - 1, 0x7f.toByte),
      "sidecar length" -> bytes.updated(body, 0x7f.toByte),
      "sidecar fingerprint" -> bytes.updated(body + 4, (bytes(body + 4) ^ 1).toByte),
      "haskell section" -> bytes.take(bytes.length - 40),
      "too short" -> bytes.take(5)
    )
    cases.traverse_((what, damaged) =>
      v10
        .decode(damaged)
        .map(r =>
          assert(
            r match {
              case Left(StorageError.Corrupt(_, _)) |
                  Left(StorageError.UnknownReferenceBuild(_, _, _)) |
                  Left(StorageError.UnknownVersion(_, _, _)) |
                  Left(StorageError.VersionMismatch(_, _, _)) =>
                true
              case _ => false
            },
            what
          )
        )
    )
  }

  test(
    "current migration preserves files, refuses future versions and leaves missing stores absent"
  ) {
    tempDir.use { dir =>
      val missing = dir / "missing"
      for
        absent <- ok(SnapshotMigration.toCurrent[IO].run(missing))
        empty <- ok(SnapshotMigration.toCurrent[IO].run(dir))
        _ <- IO {
          assertEquals(absent, SnapshotMigration.Report.empty)
          assertEquals(empty, SnapshotMigration.Report.empty)
          assert(!JFiles.exists(missing.toNioPath))
          val listing = JFiles.list(dir.toNioPath)
          try assert(!listing.findAny().isPresent)
          finally listing.close()
        }
        (_, snapshot, content) = accepted.lastOption.getOrElse(fail("no accepted V10 state"))
        anchor = snapshot.anchor.getOrElse(fail("V10 fixture has no anchor"))
        current = dir / FileLedgerSnapshots.nameOf(anchor)
        original = FileLedgerSnapshots.closed(content)
        _ <- IO(JFiles.write(current.toNioPath, original))
        modified <- IO(JFiles.getLastModifiedTime(current.toNioPath))
        first <- ok(SnapshotMigration.toCurrent[IO].run(dir))
        second <- ok(SnapshotMigration.toCurrent[IO].run(dir))
        _ <- IO {
          assertEquals(first, SnapshotMigration.Report.empty)
          assertEquals(second, SnapshotMigration.Report.empty)
          assert(java.util.Arrays.equals(JFiles.readAllBytes(current.toNioPath), original))
          assertEquals(JFiles.getLastModifiedTime(current.toNioPath), modified)
        }
        future = dir / "snapshot-99999999999999999999-9.bin"
        futureBytes = "SCRBSNPB".getBytes(java.nio.charset.StandardCharsets.US_ASCII)
        _ <- IO(JFiles.write(future.toNioPath, futureBytes))
        refused <- attempt(SnapshotMigration.toCurrent[IO].run(dir))
        _ <- IO {
          assert(refused.left.exists(_.isInstanceOf[StorageError.UnknownVersion]))
          assert(java.util.Arrays.equals(JFiles.readAllBytes(current.toNioPath), original))
          assertEquals(JFiles.getLastModifiedTime(current.toNioPath), modified)
          assert(java.util.Arrays.equals(JFiles.readAllBytes(future.toNioPath), futureBytes))
          JFiles.delete(future.toNioPath)
        }
        damaged = original.updated(original.length - 1, (original.last ^ 1).toByte)
        _ <- IO(JFiles.write(current.toNioPath, damaged))
        unchanged <- ok(SnapshotMigration.toCurrent[IO].run(dir))
        migrated <- IO.blocking(JFiles.readAllBytes(current.toNioPath))
        restored <- ok(
          FileLedgerSnapshots.open[IO, MirrorState](dir).flatMap(_.restore(_ => IO.pure(Right(()))))
        )
      yield
        // Migration probes only current-version headers; the ordinary reader verifies the checksum,
        // and the restore deletes the damaged temporary snapshot, as the reference does
        assertEquals(unchanged, SnapshotMigration.Report.empty)
        assert(java.util.Arrays.equals(migrated, damaged))
        assert(FileLedgerSnapshots.verified(damaged) match {
          case Left(StorageError.Corrupt(_, SnapshotReadError.ChecksumMismatch)) => true
          case _                                                                 => false
        })
        assertEquals(restored.snapshot, None)
        assertEquals(restored.skipped.map(_.name), Vector(current.fileName.toString))
        assertEquals(restored.skipped.map(_.unused), Vector(LedgerSnapshots.Unused.Deleted))
        assert(!JFiles.exists(current.toNioPath))
    }
  }

  // ---- the verified current-format corpus converted from the previous era fixtures

  private lazy val recorded: Vector[(String, Array[Byte], StateSnapshot[MirrorState])] =
    val dir = java.nio.file.Path.of("fixtures/snapshot-v10/eras")
    val listing = JFiles.list(dir)
    try
      listing.iterator.asScala.toVector.sortBy(_.getFileName.toString).map { file =>
        val name = file.getFileName.toString
        val blockNo = BigInt(name.stripSuffix(".bin").split('-').last)
        val expected = snapshots
          .map(_._2)
          .find(_.anchor.exists(_.blockNo == blockNo))
          .getOrElse(fail(s"$name: no state after block $blockNo"))
        val content = FileLedgerSnapshots
          .verified(JFiles.readAllBytes(file))
          .fold(e => fail(e.message), identity)
        (name, content, expected)
      }
    finally listing.close()

  /** The historical bookkeeping is not claimed equal to the current rules. The conversion's
    * position, consensus state and UTxO accounting are independently anchored in the block capture.
    */
  private def sameChain(back: MirrorState, rules: MirrorState, clue: String): Unit =
    assertEquals(back.era, rules.era, clue)
    assertEquals(back.ext.headerState, rules.ext.headerState, clue)
    assertEquals(back.ext.ledgerState.past, rules.ext.ledgerState.past, clue)
    assertEquals(back.consensus, rules.consensus, clue)
    assertEquals(back.plutus, rules.plutus, clue)
    assertEquals(back.utxo.stake, rules.utxo.stake, clue)
    assertEquals(back.utxo.coin, rules.utxo.coin, clue)
    assertEquals(back.utxo.count, rules.utxo.count, clue)

  test("recorded V10 replacements retain each era's chain position and UTxO accounting") {
    assertEquals(recorded.map(_._1.takeWhile(_ != '-')).toSet.size, 7)
    recorded.traverse_ { (name, content, expected) =>
      decoded(content).map { back =>
        assertEquals(back.anchor, expected.anchor, name)
        sameChain(back.state, expected.state, name)
      }
    }
  }

  test(
    "maintained V10 files retain their exact source gaps and observed eras on read and rewrite"
  ) {
    recorded.traverse_ { (name, content, _) =>
      val original = SnapshotV10.sidecarOf(content).fold(e => fail(e.message), identity)
      for
        back <- decoded(content)
        _ = assertEquals(back.state.provenance.gaps, original.gaps, name)
        _ = assertEquals(back.state.provenance.observed, original.observed, name)
        again <- v10.encode(back).map(_.fold(r => fail(r.toString), identity))
      yield assert(java.util.Arrays.equals(again, content), name)
    }
  }

  test(
    "complete and incomplete sources keep every gap across repeated V10 rewrites and conflicting environments"
  ) {
    import xyz.kd5ujc.scarab.consensus.state.MirrorProvenance
    import xyz.kd5ujc.scarab.ledger.state.Gap
    val all = Set(
      Gap.NonMyopic,
      Gap.RewardAttribution,
      Gap.PendingPulsingUpdate,
      Gap.NumDelegatorsLowerBound,
      Gap.ShelleyTransition
    )
    val sources = Vector(Set.empty[Gap], all) ++ all.toVector.map(Set(_))
    val seen = Map(Era.Shelley -> BigInt(71), Era.Mary -> BigInt(93))
    val conflicting =
      env.copy(observed = Map(Era.Shelley -> BigInt(999), Era.Conway -> BigInt(1000)))
    val examples = accepted.groupBy(_._1).valuesIterator.map(_.head._2).toVector
    examples.traverse_ { original =>
      sources.traverse_ { gaps =>
        val snapshot = original.copy(state =
          original.state.copy(provenance = MirrorProvenance.recorded(gaps, seen))
        )
        (0 until 3).toList
          .foldM(snapshot) { (current, _) =>
            val raw = SnapshotV10
              .encoded(current, ReferenceLayout.Release11_1)
              .fold(r => fail(r.toString), identity)
            val back = SnapshotV10
              .decode(conflicting, ReferenceLayout.Release11_1, raw)
              .fold(e => fail(e.message), identity)
            val sidecar = SnapshotV10.sidecarOf(raw).fold(e => fail(e.message), identity)
            assertEquals(back.state.provenance.gaps, gaps)
            assertEquals(back.state.provenance.observed, seen)
            assertEquals(sidecar.gaps, gaps)
            assertEquals(sidecar.observed, seen)
            IO.pure(back)
          }
          .void
      }
    }
  }

  test("rollback restores source provenance before healing and before later era observations") {
    import xyz.kd5ujc.scarab.consensus.{Anchor, VolatileChain}
    import xyz.kd5ujc.scarab.consensus.state.MirrorProvenance
    import xyz.kd5ujc.scarab.ledger.state.Gap
    val source = MirrorProvenance.recorded(
      Set(Gap.NonMyopic, Gap.PendingPulsingUpdate, Gap.ShelleyTransition),
      Map(Era.Shelley -> BigInt(0))
    )
    val entries = snapshots.take(2).zipWithIndex.map { case ((_, s), i) =>
      val ref = s.anchor.getOrElse(fail("fixture block has no anchor"))
      val provenance = if i == 0 then source else source.epochBoundary.entered(Era.Conway, 9)
      ref -> s.state.copy(provenance = provenance)
    }
    val chain = VolatileChain(100, Anchor(None, setup.mirrorStart), entries)
    val back = chain.rollback(entries.head._1.point).fold(e => fail(e.message), identity)
    assertEquals(back.state.provenance, source)
    assertEquals(chain.state.provenance.gaps, Set(Gap.NonMyopic))
  }

  test("closing and reopening the snapshot store preserves incomplete source diagnostics") {
    import xyz.kd5ujc.scarab.consensus.state.MirrorProvenance
    import xyz.kd5ujc.scarab.ledger.state.Gap
    val original = snapshots.last._2
    val provenance = MirrorProvenance.recorded(
      Set(Gap.NonMyopic, Gap.RewardAttribution, Gap.NumDelegatorsLowerBound),
      Map(Era.Shelley -> BigInt(0), Era.Conway -> BigInt(6))
    )
    val snapshot = original.copy(state = original.state.copy(provenance = provenance))
    tempDir.use { dir =>
      ok {
        for
          store <- FileLedgerSnapshots.open[IO, MirrorState](dir)
          _ <- store.write(snapshot)
          _ <- (0 until 3).toList.traverse_ { _ =>
            for
              reopened <- FileLedgerSnapshots.open[IO, MirrorState](dir)
              restored <- reopened.restore(_ => IO.pure(Right(())))
              back = restored.snapshot.getOrElse(fail("the saved snapshot disappeared"))._2
              _ = assertEquals(back.state.provenance.gaps, provenance.gaps)
              _ = assertEquals(back.state.provenance.observed, provenance.observed)
              _ <- reopened.write(back)
            yield ()
          }
        yield ()
      }
    }
  }

  test(
    "actual block transitions preserve incomplete history and heal only after replacement boundaries"
  ) {
    import xyz.kd5ujc.scarab.consensus.state.MirrorProvenance
    import xyz.kd5ujc.scarab.ledger.state.Gap
    val first = snapshots.indexWhere(_._1 == Era.Shelley)
    assert(first >= 0)
    val source = MirrorProvenance.recorded(
      Set(
        Gap.NonMyopic,
        Gap.PendingPulsingUpdate,
        Gap.NumDelegatorsLowerBound,
        Gap.ShelleyTransition
      ),
      Map(Era.Shelley -> BigInt(77))
    )
    val start = snapshots(first)._2.state.copy(provenance = source)
    val initialEpoch = start.ledgerEpoch
    val history = ((first + 1) until blocks.size).foldLeft(Vector(start)) { (acc, i) =>
      val next = MirrorSteps
        .block(setup, acc.last, blocks(i).header, raws(i))
        .fold(e => fail(e.reason), identity)
      val boundaries = acc.sliding(2).count {
        case Vector(a, b) => a.ledgerEpoch < b.ledgerEpoch
        case _            => false
      } + (if next.ledgerEpoch > acc.last.ledgerEpoch then 1 else 0)
      assert(next.provenance.gaps.contains(Gap.NonMyopic))
      assertEquals(next.provenance.observed.get(Era.Shelley), Some(BigInt(77)))
      assertEquals(
        next.provenance.gaps.contains(Gap.PendingPulsingUpdate),
        next.ledgerEpoch == initialEpoch
      )
      assertEquals(
        next.provenance.gaps.contains(Gap.ShelleyTransition),
        next.ledgerEpoch == initialEpoch
      )
      assertEquals(next.provenance.gaps.contains(Gap.NumDelegatorsLowerBound), boundaries < 3)
      acc :+ next
    }
    assert(history.last.ledgerEpoch > initialEpoch + 2, "capture must reach recovery boundaries")
  }

  test("the mirror projection preserves a same-epoch counter across a Shelley-era translation") {
    import xyz.kd5ujc.scarab.consensus.state.{MirrorStep, Placement, ShelleyTransition, Word32}
    import xyz.kd5ujc.scarab.ledger.state.{SlotNo, WithOrigin}
    val targetIndex = snapshots.indexWhere(_._1 == Era.Mary)
    val previous = snapshots(targetIndex - 1)._2.state
    val after = snapshots(targetIndex)._2.state
    val block = blocks(targetIndex) match
      case b: Block.Shelley => b.copy(header = b.header.copy(slot = b.header.slot + 1))
      case _                => fail("expected a Shelley-based block")
    val header = block.header
    val nes = xyz.kd5ujc.scarab.consensus.state.MirrorStep
      .nesOf(after)
      .getOrElse(fail("expected Shelley-based state"))
    // Exercise only the pure consensus projection: an earlier era can end within the epoch
    // whose previous block already contributed 41 to the counter. No block is decoded or signed.
    val priorSlot = SlotNo.fromBigInt(header.slot - 1).fold(e => fail(e.toString), identity)
    val before = previous.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        val tip = i.state.tip match
          case WithOrigin.At(t)  => WithOrigin.At(t.copy(slot = priorSlot))
          case WithOrigin.Origin => fail("expected previous tip")
        val state = i.state.copy(tip = tip, transition = ShelleyTransition(Word32.fromUnsigned(41)))
        previous.copy(ext =
          previous.ext.copy(ledgerState =
            previous.ext.ledgerState.withState(EraLedgerState.InShelleyEra(i.era, state))
          )
        )
      case _ => fail("expected an earlier Shelley-based era")
    val projected = MirrorStep
      .block(
        before,
        Placement(setup.geometry, setup.byronHistory, setup.praos.forks),
        block,
        nes,
        after.protocol,
        after.consensus,
        after.plutus
      )
      .fold(e => fail(e.toString), identity)
    val epoch = setup.geometry.epochOf(header.slot)
    val deadline =
      (setup.geometry.firstSlot(epoch + 1) - 2 * setup.geometry.stabilityWindow.toBigInt).max(0)
    val expected = if header.slot >= deadline then 42L else 41L
    projected.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        assertEquals(i.state.transition.afterVoting.toLong, expected)
      case _ => fail("translation did not enter a Shelley-based era")
    assertEquals(projected.era, Era.Mary)
    val exhausted = before.ext.ledgerState.state match
      case i: EraLedgerState.InShelleyEra[e] =>
        val state = i.state.copy(transition = ShelleyTransition(Word32.fromUnsigned(-1)))
        before.copy(ext =
          before.ext.copy(ledgerState =
            before.ext.ledgerState.withState(EraLedgerState.InShelleyEra(i.era, state))
          )
        )
      case _ => fail("expected a Shelley-based state")
    val lastSlot =
      block.copy(header = header.copy(slot = setup.geometry.firstSlot(epoch + 1) - 1))
    assertEquals(
      MirrorStep.block(
        exhausted,
        Placement(setup.geometry, setup.byronHistory, setup.praos.forks),
        lastSlot,
        nes,
        after.protocol,
        after.consensus,
        after.plutus
      ),
      Left(xyz.kd5ujc.scarab.consensus.state.StateMirrorError.TransitionCounterOverflow)
    )
  }
