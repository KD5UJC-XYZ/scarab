// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.{Arbitrary, Gen}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.EpochStateGen.given
import xyz.kd5ujc.scarab.ledger.state.VocabularyGen.given
import xyz.kd5ujc.scarab.models.runtime.{Codec, ConstraintViolation, DecodeError}
import xyz.kd5ujc.scarab.protocol.{DijkstraNotYet, StateLayout}

import DecodeError.{Arity, Kind}

/** The `state` layout of the cardano-node 11.2 line ([[StateLayout.Node11_2]], #1002): the states
  * an 11.2.4 node wrote (`fixtures/haskell-state-11.2`) read and written byte for byte and refused
  * by the 11.1 and Leios layouts, the 11.1 and Leios captures refused by it, the laws of the
  * records it writes otherwise, and, on hand-built bytes, the refusal of what this build does not
  * hold: a pool's BLS key and a Leios committee, which 11.2.4 has places for and fills only in
  * Dijkstra (cardano-ledger 29a7d656 `State/StakePool.hs:220-262`,
  * `State/SnapShots.hs:184-208, 378-560`, `State/PoolDistr.hs:84-120`).
  */
class Node11_2LayoutSuite extends ScalaCheckSuite:
  private val codecs = Node11_2StateCodecs

  private def file(path: String): Bytes = Bytes.wrap(Files.readAllBytes(Path.of(path)))

  private val captures: Vector[String] = Vector("conway-317", "conway-1487", "conway-3184")

  private def capture(name: String): Bytes = file(s"fixtures/haskell-state-11.2/$name/state")

  private def hex(s: String): Bytes =
    Bytes.fromHex(s.filterNot(_.isWhitespace)).fold(e => fail(e.toString), identity)

  private def read[A](codec: Codec[A], bytes: Bytes): Either[DecodeError, A] =
    codec.decodeBytes(bytes, HaskellState.limits)

  private def readOk[A](codec: Codec[A], bytes: Bytes): A =
    read(codec, bytes).fold(e => fail(e.render), identity)

  private def kindOf[A](codec: Codec[A], bytes: Bytes): Kind =
    read(codec, bytes).fold(_.kind, a => fail(s"decoded $a"))

  private given ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)

  // ---- the captures

  captures.foreach { name =>
    test(s"$name (11.2.4) is read and written byte for byte in the 11.2 layout") {
      val bytes = capture(name)
      val decoded =
        HaskellLedgerFile.decode(bytes, StateLayout.Node11_2).fold(e => fail(e.render), identity)
      assertEquals(HaskellLedgerFile.encode(decoded, StateLayout.Node11_2), Right(bytes))
    }

    test(s"$name (11.2.4) is refused by the 11.1 and Leios layouts") {
      // 11.1's `ExtLedgerState` has two parts, 11.2.4's three; the Leios envelope is version 2
      assertEquals(
        HaskellLedgerFile.decode(capture(name), StateLayout.Node11_1).left.map(_.kind),
        Left(Kind.BadArity(Arity.Exactly(2), 3))
      )
      assertEquals(
        HaskellLedgerFile.decode(capture(name), StateLayout.Leios).left.map(_.kind),
        Left(Kind.LiteralMismatch("2", "1"))
      )
    }
  }

  test("the 11.1.3 and Leios captures of Conway are refused by the 11.2 layout") {
    // 11.1.3's Shelley ledger state has four fields (`enforceSize 3` at 88ae3dbc); the Leios
    // envelope is version 2
    Vector(
      "fixtures/haskell-state/conway-4593/state" -> Kind.BadArity(Arity.Exactly(3), 4),
      "fixtures/leios/state-w49/conway-197/state" -> Kind.LiteralMismatch("1", "2")
    ).foreach((path, kind) =>
      assertEquals(
        HaskellLedgerFile.decode(file(path), StateLayout.Node11_2).left.map(_.kind),
        Left(kind),
        path
      )
    )
  }

  test("the captures hold no key and no committee: every place is empty") {
    captures.foreach { name =>
      val decoded = HaskellLedgerFile
        .decode(capture(name), StateLayout.Node11_2)
        .fold(e => fail(e.render), identity)
      decoded.ledger.state match
        case LedgerFileEra.Mirrored(
              xyz.kd5ujc.scarab.consensus.state.EraLedgerState
                .InShelleyEra(ShelleyBasedEra.SConway, s)
            ) =>
          val nes = s.nes
          assert(nes.es.snapshots.layout.isInstanceOf[SnapShots.Layout.Node11_2], name)
          assert(nes.layout.isInstanceOf[NewEpochState.Layout.Node11_2], name)
          assert(
            nes.es.ls.cert.pState.stakePools.values.forall(_.blsKey == PoolBlsKey.Node11_2),
            name
          )
        case other => fail(s"$name: not a Conway state: $other")
    }
  }

  /** `conway-317` is in epoch 0 of a devnet that entered every era at epoch 0: no boundary has
    * rotated its snapshots, so they are the ones its start left, the genesis stake as the mark and
    * seeded into the set and go (`seedInitialStakeSnapshots`, ouroboros-consensus 88ae3dbc
    * `Cardano/Node.hs:378-411`), the mark's epoch 0. The node's start of the 11.2 build seeds them
    * so (`InitialStakeSnapshots`, `GenesisStartSuite`).
    */
  test("conway-317, the 11.2.4 genesis snapshots: go = set = mark, the mark's epoch 0") {
    val decoded = HaskellLedgerFile
      .decode(capture("conway-317"), StateLayout.Node11_2)
      .fold(e => fail(e.render), identity)
    decoded.ledger.state match
      case LedgerFileEra.Mirrored(
            xyz.kd5ujc.scarab.consensus.state.EraLedgerState
              .InShelleyEra(ShelleyBasedEra.SConway, s)
          ) =>
        val snapshots = s.nes.es.snapshots
        assertEquals(s.nes.epoch, EpochNo.fromUnsigned(0))
        assertNotEquals(snapshots.mark, SnapShot.empty)
        assertEquals((snapshots.set, snapshots.go), (snapshots.mark, snapshots.mark))
        assertEquals(snapshots.layout, SnapShots.Layout.Node11_2(EpochNo.fromUnsigned(0)))
      case other => fail(s"conway-317: not a Conway state: $other")
  }

  // ---- the laws of the records the 11.2 layout writes otherwise

  private def laws[A](name: String, gen: Gen[A], codec: Codec[A]): Unit =
    property(s"$name (11.2): decode after encode is the identity, and encode after decode too") {
      forAll(gen) { a =>
        assertEquals(codec.check(a), None, "a generated value is writable")
        val bytes = codec.encodeUnchecked(a)
        val back = readOk(codec, bytes)
        assertEquals(back, a)
        assertEquals(codec.encodeUnchecked(back), bytes)
      }
    }

  private val pool: Gen[StakePoolState] =
    StateGen.stakePoolState.map(_.copy(blsKey = PoolBlsKey.Node11_2))

  private def inLayout(s: SnapShot): SnapShot =
    s.copy(pools = s.pools.transform((_, p) => p.copy(blsKey = PoolBlsKey.Node11_2)))

  private val snapShots: Gen[SnapShots] =
    Gen
      .zip(StateGen.snapShots, Arbitrary.arbitrary[EpochNo])
      .map((s, epoch) =>
        SnapShots(
          inLayout(s.mark),
          inLayout(s.set),
          inLayout(s.go),
          s.fee,
          SnapShots.Layout.Node11_2(epoch)
        )
      )

  private val poolDistr: Gen[PoolDistr] =
    Arbitrary
      .arbitrary[PoolDistr]
      .map(pd => pd.copy(distribution = pd.distribution.transform((_, s) => s.copy(blsKey = None))))

  laws("StakePoolState", pool, codecs.stakePoolState)
  laws("SnapShots", snapShots, codecs.snapShots)
  laws("PoolDistr", poolDistr, codecs.poolDistr)

  test("a value of another layout is not written in the 11.2 layout, nor the converse") {
    val node11_2 = pool.sample.getOrElse(fail("no sample"))
    Vector(PoolBlsKey.Node11_1, PoolBlsKey.Leios(None)).foreach { other =>
      assertEquals(
        codecs.stakePoolState.check(node11_2.copy(blsKey = other)).map(_.path),
        Some(List("blsKey"))
      )
    }
    assert(HaskellStateCodecs.stakePoolState.check(node11_2).isDefined)
    assert(LeiosStateCodecs.stakePoolState.check(node11_2).isDefined)
    val withKey = Arbitrary.arbitrary[IndividualPoolStake].sample.getOrElse(fail("no sample"))
    assertEquals(
      codecs.individualPoolStake.check(withKey.copy(blsKey = Some(hex("00" * 96)))),
      Some(
        ConstraintViolation(
          "IndividualPoolStake",
          "no voting key in the 11.2 layout before Dijkstra",
          "voting key present"
        )
      )
    )
    // a pool's stake snapshot of the Leios layout, with or without a key, is not written here
    forAll(LeiosGen.stakePoolSnapShot) { leios =>
      assertEquals(
        codecs.stakePoolSnapShot.check(leios),
        Some(
          ConstraintViolation("PoolBlsKey", "a part of the 11.2 layout", "Leios", List("blsKey"))
        )
      )
    }
  }

  // ---- hand-built bytes: what this build does not hold

  test("a pool's state with a BLS key is refused, typed (StakePool.hs:220-262)") {
    // the Leios layout writes a pool's state in the same eleven fields, the key sixth
    forAll(LeiosGen.stakePoolState) { leios =>
      val bytes = LeiosStateCodecs.stakePoolState.encodeUnchecked(leios)
      leios.blsKey match
        case PoolBlsKey.Leios(Some(_)) =>
          assertEquals(kindOf(codecs.stakePoolState, bytes), Kind.Domain(DijkstraNotYet.BlsKey))
        case PoolBlsKey.Leios(None) =>
          assertEquals(readOk(codecs.stakePoolState, bytes).blsKey, PoolBlsKey.Node11_2)
        case other => fail(s"not a Leios pool: $other")
    }
  }

  test("a pool's stake snapshot with a BLS key is refused, typed (SnapShots.hs:184-208)") {
    // its eleven fields hold the key sixth, as a pool's state does
    forAll(LeiosGen.stakePoolSnapShot) { leios =>
      val bytes = LeiosStateCodecs.stakePoolSnapShot.encodeUnchecked(leios)
      leios.blsKey match
        case PoolBlsKey.Leios(Some(_)) =>
          assertEquals(
            kindOf(codecs.stakePoolSnapShot, bytes),
            Kind.Domain(DijkstraNotYet.BlsKey)
          )
        case PoolBlsKey.Leios(None) =>
          assertEquals(readOk(codecs.stakePoolSnapShot, bytes).blsKey, PoolBlsKey.Node11_2)
        case other => fail(s"not a Leios pool: $other")
    }
  }

  /** `SnapShots` of the 11.2 layout, the three snapshots empty: `[mark [snapshot, epoch, size], set
    * [snapshot, committee], go [snapshot], fee]`.
    */
  private def snapShotsBytes(size: String, committee: String): Bytes =
    val snap = codecs.snapShot.encodeUnchecked(SnapShot.empty).hex
    hex(s"84 83 $snap 05 $size 82 $snap $committee 81 $snap 00")

  test("SnapShots: a committee size of zero and an empty committee are read, others refused") {
    val empty = snapShotsBytes("00", "80")
    val read = readOk(codecs.snapShots, empty)
    assertEquals(read.layout, SnapShots.Layout.Node11_2(EpochNo.fromUnsigned(5)))
    assertEquals(codecs.snapShots.encodeUnchecked(read), empty)
    // a size other than zero: a committee the mark would seat (cardano-ledger 29a7d656
    // `SnapShots.hs:378-411`)
    assertEquals(
      kindOf(codecs.snapShots, snapShotsBytes("02", "80")),
      Kind.Domain(DijkstraNotYet.LeiosCommittee)
    )
    // a seat in the set's committee (cardano-ledger 29a7d656 `SnapShots.hs:421-459`)
    assertEquals(
      kindOf(codecs.snapShots, snapShotsBytes("00", "81 82 d81e820102 80")),
      Kind.Domain(DijkstraNotYet.LeiosCommittee)
    )
  }

  test("IndividualPoolStake: three items, or a fourth empty, are read; a key is refused") {
    val stake = Arbitrary.arbitrary[IndividualPoolStake].sample.getOrElse(fail("no sample"))
    val three = codecs.individualPoolStake.encodeUnchecked(stake.copy(blsKey = None))
    assertEquals(three.hex.take(2), "83")
    val fields = three.hex.drop(2)
    // `StrictMaybe BlsKey` fourth, definite or indefinite (cardano-ledger 29a7d656
    // `PoolDistr.hs:84-120`)
    Vector(s"84 $fields 80", s"9f $fields 80 ff").foreach { four =>
      val read = readOk(codecs.individualPoolStake, hex(four))
      assertEquals(read, stake.copy(blsKey = None))
      assertEquals(codecs.individualPoolStake.encodeUnchecked(read), three)
    }
    val key = s"81 82 5860 ${"00" * 96} 5830 ${"00" * 48}"
    assertEquals(
      kindOf(codecs.individualPoolStake, hex(s"84 $fields $key")),
      Kind.Domain(DijkstraNotYet.BlsKey)
    )
  }
