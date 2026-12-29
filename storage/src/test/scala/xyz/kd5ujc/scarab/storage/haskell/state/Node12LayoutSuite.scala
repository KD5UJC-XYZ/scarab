// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.storage.haskell.state

import cats.effect.{Ref, SyncIO}
import cats.mtl.Handle
import cats.syntax.bifunctor.*
import fs2.{Chunk, Stream}
import java.nio.file.{Files, Path}
import munit.ScalaCheckSuite
import org.scalacheck.{Arbitrary, Gen}
import org.scalacheck.Prop.forAll
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.state.{Bound, EraLedgerState}
import xyz.kd5ujc.scarab.ledger.{
  CostModelLanguage,
  LedgerDecodeError,
  ParamUpdate,
  StoredProposals,
  TxIn,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.mempack.{MultiAssetForm, TxOutMemPack}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.state.EpochStateGen.given
import xyz.kd5ujc.scarab.ledger.state.StateAssertions.assertSame
import xyz.kd5ujc.scarab.models.runtime.DecodeError.Kind
import xyz.kd5ujc.scarab.models.runtime.{Codec, ConstraintViolation, DecodeError}
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.UtxoStore

/** The `state` layout of the cardano-node 12.0 line and the tables beside it
  * ([[StateLayout.Node12]], #1979): snapshots a 12.0.0 node wrote in Conway and in Dijkstra, with
  * outputs that hold several assets (`fixtures/haskell-state-12.0`), read and written byte for byte
  * and refused by every other layout; the records of the Leios layout on generated values, which
  * the two layouts write alike and neither writes for the other; and the version of the file, 3.
  */
class Node12LayoutSuite extends ScalaCheckSuite:
  private given ProtVer = Versions.eraLow(ShelleyBasedEra.SConway)

  private def file(name: String, part: String): Bytes =
    Bytes.wrap(Files.readAllBytes(Path.of("fixtures", "haskell-state-12.0", name, part)))

  /** The directories of the fixture, each with whether its state is Dijkstra's. */
  private val captures: Vector[(String, Boolean)] =
    Vector(
      "conway-43" -> false,
      "conway-239" -> false,
      "dijkstra-341" -> true,
      "dijkstra-1259" -> true
    )

  private val others: Vector[StateLayout] =
    StateLayout.values.toVector.filterNot(_ == StateLayout.Node12)

  private def decoded(name: String): HaskellLedgerFile =
    HaskellLedgerFile
      .decode(file(name, "state"), StateLayout.Node12)
      .fold(e => fail(e.render), identity)

  /** The tables' outputs, and the bytes they are written back as, both in `layout` 's form. */
  private def tables[E <: EraTag: ShelleyBasedEra](
      raw: Bytes,
      layout: StateLayout
  ): Either[SnapshotTables.Error, (Vector[(TxIn, TxOut)], Bytes)] =
    Handle
      .allow[SnapshotTables.Error] {
        for
          held <- Ref.of[SyncIO, Vector[(TxIn, TxOut)]](Vector.empty)
          sink = new SnapshotTableStream.SemanticSink[SyncIO, E]:
            def insert(key: TxIn, value: TxOut): SyncIO[Unit] = held.update(_ :+ (key -> value))
          _ <- SnapshotTableStream.readInto[SyncIO, E](
            Stream.chunk(Chunk.array(raw.toArray)),
            layout,
            sink
          )
          outputs <- held.get
          back <- Ref.of[SyncIO, Bytes](Bytes.empty)
          _ <- SnapshotTableStream.writeOutputs[SyncIO, E](
            outputs.size.toLong,
            Stream.emits(outputs),
            layout
          )(b => back.update(_ ++ b))
          bytes <- back.get
        yield Right((outputs, bytes)): Either[SnapshotTables.Error, (Vector[(TxIn, TxOut)], Bytes)]
      }
      .rescue(e => SyncIO.pure(Left(e)))
      .unsafeRunSync()

  private def tablesOf(
      name: String,
      dijkstra: Boolean,
      layout: StateLayout
  ): Either[SnapshotTables.Error, (Vector[(TxIn, TxOut)], Bytes)] =
    if dijkstra then tables[Dijkstra](file(name, "tables"), layout)
    else tables[Conway](file(name, "tables"), layout)

  captures.foreach { (name, dijkstra) =>
    test(s"$name (12.0.0): the state is read and written byte for byte") {
      assertEquals(
        HaskellLedgerFile.encode(decoded(name), StateLayout.Node12),
        Right(file(name, "state"))
      )
    }

    test(s"$name (12.0.0): the tables are read and written byte for byte, with their assets") {
      val raw = file(name, "tables")
      val (outputs, back) =
        tablesOf(name, dijkstra, StateLayout.Node12).fold(e => fail(e.toString), identity)
      assertEquals(back, raw)
      val assets = outputs.map(_._2.value.assets).filter(_.nonEmpty)
      assertEquals(assets.size, 5)
      assertEquals(assets.map(_.size).max, 4, "policies in one output")
      val quantities = assets.flatMap(_.values.flatMap(_.values)).toSet
      Vector(BigInt(255), BigInt(256), BigInt(65535), BigInt(65536), (BigInt(1) << 32) - 1)
        .appendedAll(Vector(BigInt(1) << 32, (BigInt(1) << 63) - 1))
        .foreach(q => assert(quantities.contains(q), s"no asset of quantity $q"))
      val lengths = assets.flatMap(_.values.flatMap(_.keys.map(_.size))).toSet
      assert(Set(0, 1, 2, 5, 31, 32).subsetOf(lengths), s"names of $lengths bytes")
    }

    test(s"$name (12.0.0): no other layout reads the state or the tables") {
      others.foreach { layout =>
        val version = if layout == StateLayout.Leios then "2" else "1"
        assertEquals(
          HaskellLedgerFile.decode(file(name, "state"), layout).left.map(_.kind),
          Left(Kind.LiteralMismatch(version, "3")),
          s"$layout"
        )
        assert(tablesOf(name, dijkstra, layout).isLeft, s"$layout")
      }
    }
  }

  test("an asset of quantity zero and a policy without assets go through the store unchanged") {
    val (outputs, _) = tablesOf("conway-239", dijkstra = false, StateLayout.Node12)
      .fold(e => fail(e.toString), identity)
    val address = outputs.headOption.getOrElse(fail("no output"))._2.address.raw
    def id(b: Int): Bytes = Bytes.fromArray(Array.fill(28)(b.toByte))
    // 100 lovelace, a policy without assets and one with an asset of quantity zero
    val rep = Bytes.fromArray(Array[Byte](2)) ++ id(3) ++ Bytes.fromArray(Array[Byte](0)) ++
      id(1) ++ Bytes.fromArray(Array[Byte](1, 4, 0, 0x61))
    val value = Bytes.fromArray(Array[Byte](0, address.size.toByte)) ++ address ++
      Bytes.fromArray(Array[Byte](1, 100, rep.size.toByte)) ++ rep
    val out = TxOutMemPack
      .decode[Conway](value, MultiAssetForm.Packed)
      .fold(e => fail(e.toString), identity)
    assertEquals(
      out.value.assets,
      Map(
        id(3) -> Map.empty[Bytes, BigInt],
        id(1) -> Map(Bytes.fromArray(Array[Byte](0x61)) -> BigInt(0))
      )
    )
    val stored = UtxoStore.Coding
      .decodeValue(UtxoStore.Coding.encodeValue(out))
      .fold(e => fail(e.toString), identity)
    assertEquals(stored, out)
    assertEquals(TxOutMemPack.encode[Conway](stored, MultiAssetForm.Packed), Right(value))
  }

  private def snapshots(name: String): SnapShots =
    decoded(name).ledger.state match
      case LedgerFileEra.Mirrored(EraLedgerState.InShelleyEra(_, s)) => s.nes.es.snapshots
      case other                                                     => fail(s"$name: $other")

  test("dijkstra-1259 (12.0.0): two pools have voting keys, and the set's committee seats them") {
    val held = snapshots("dijkstra-1259")
    Vector(held.mark, held.set).foreach(s =>
      assertEquals(s.pools.values.flatMap(_.blsKey.held).size, 2)
    )
    held.layout match
      case SnapShots.Layout.Node12(_, size, _, committee) =>
        assertEquals(size, BigInt(900))
        assertEquals(committee.seats.flatMap(_.verificationKey).size, 2)
      case other => fail(s"not the 12.0 layout: $other")
  }

  test("conway-239 (12.0.0): two pools' future parameters and an action are pending") {
    decoded("conway-239").ledger.state match
      case LedgerFileEra.Mirrored(EraLedgerState.InShelleyEra(ShelleyBasedEra.SConway, s)) =>
        val future = s.nes.es.ls.cert.pState.future
        assertEquals(
          future.values.map(_.blsKey).toVector,
          Vector.fill(2)(PoolParamsBlsKey.Node12(None))
        )
        assertEquals(
          StoredProposals
            .stored(ConwayNewEpochState.ls.andThen(ConwayLedgerState.proposals).get(s.nes))
            .actions
            .size,
          1
        )
      case other => fail(s"not a Conway state: $other")
  }

  test("the captures at slots 43 and 341 (12.0.0) hold a reward update in progress") {
    Vector("conway-43", "dijkstra-341").foreach { name =>
      decoded(name).ledger.state match
        case LedgerFileEra.Mirrored(EraLedgerState.InShelleyEra(_, s)) =>
          s.nes.ru match
            case Some(PulsingRewUpdate.Pulsing(_, pulser)) =>
              assert(pulser.free.minimums.isInstanceOf[RewardFreeVars.Minimums.Node12], name)
            case other => fail(s"$name: no pulsing reward update: $other")
        case other => fail(s"$name: $other")
    }
  }

  test("the captures of the other builds are refused by the 12.0 layout, by their version") {
    Vector(
      "fixtures/haskell-state/conway-4593/state" -> "1",
      "fixtures/haskell-state-11.2/conway-3184/state" -> "1",
      "fixtures/leios/state-w49/conway-197/state" -> "2",
      "fixtures/leios/state-w49/dijkstra-207/state" -> "2"
    ).foreach((path, version) =>
      assertEquals(
        HaskellLedgerFile
          .decode(Bytes.wrap(Files.readAllBytes(Path.of(path))), StateLayout.Node12)
          .left
          .map(_.kind),
        Left(Kind.LiteralMismatch("3", version)),
        path
      )
    )
  }

  // ---- the records, on the Leios layout's generated values

  private def pool(k: PoolBlsKey): PoolBlsKey = PoolBlsKey.Node12(k.held)

  private def snapShot(s: SnapShot): SnapShot =
    s.copy(pools = s.pools.transform((_, p) => p.copy(blsKey = pool(p.blsKey))))

  private def snapShots(s: SnapShots): SnapShots =
    val layout = s.layout match
      case l: SnapShots.CommitteeLayout =>
        SnapShots.Layout.Node12(l.markEpoch, l.markCommitteeSize, l.markMaxKeyAge, l.setCommittee)
      case other => fail(s"not a Leios layout: $other")
    SnapShots(snapShot(s.mark), snapShot(s.set), snapShot(s.go), s.fee, layout)

  private def update(ru: PulsingRewUpdate): PulsingRewUpdate = ru match
    case PulsingRewUpdate.Pulsing(snapshot, pulser) =>
      val free = pulser.free
      val minimums = free.minimums match
        case RewardFreeVars.Minimums.Leios(c, m) => RewardFreeVars.Minimums.Node12(c, m)
        case other                               => fail(s"not a Leios layout: $other")
      PulsingRewUpdate.Pulsing(
        snapshot,
        pulser.copy(free =
          free.copy(
            pools = free.pools.transform((_, i) =>
              i.copy(snapshot = i.snapshot.copy(blsKey = pool(i.snapshot.blsKey)))
            ),
            minimums = minimums
          )
        )
      )
    case complete => complete

  private def state[E <: EraTag: ShelleyBasedEra](nes: NewEpochState[E]): NewEpochState[E] =
    nes.copy(
      es = nes.es.copy(
        snapshots = snapShots(nes.es.snapshots),
        ls = LedgerState
          .pState[E]
          .modify(ps =>
            ps.copy(
              stakePools = ps.stakePools.transform((_, p) => p.copy(blsKey = pool(p.blsKey))),
              future = ps.future
                .transform((_, p) => p.copy(blsKey = PoolParamsBlsKey.Node12(p.blsKey.named)))
            )
          )(nes.es.ls)
      ),
      ru = nes.ru.map(update),
      layout = NewEpochState.Layout.empty(StateLayout.Node12)
    )

  /** What the 12.0 codec writes of `there(a)` is what the Leios codec writes of `a`, it reads back
    * as written, and neither codec writes the other's value.
    */
  private def alike[A](
      name: String,
      gen: Gen[A],
      leios: Codec[A],
      node12: Codec[A],
      same: (A, A) => Unit = (back: A, a: A) => assertEquals(back, a)
  )(there: A => A): Unit =
    property(s"$name: the 12.0 layout writes what the Leios layout writes, each only its own") {
      forAll(gen) { a =>
        val b = there(a)
        val bytes = node12.write(b).fold(v => fail(v.render), identity)
        assertEquals(bytes, leios.encodeUnchecked(a))
        same(node12.decodeBytes(bytes, HaskellState.limits).fold(e => fail(e.render), identity), b)
        assert(refused(node12, a), "the Leios value in the 12.0 layout")
        assert(refused(leios, b), "the 12.0 value in the Leios layout")
      }
    }

  private def refused[A](codec: Codec[A], a: A): Boolean = codec.write(a) match
    case Left(ConstraintViolation(_, _, _, _)) => true
    case Right(_)                              => false

  private def records(family: String, leios: LedgerFileCodecs, node12: LedgerFileCodecs): Unit =
    alike(
      s"$family, StakePoolState",
      LeiosGen.stakePoolState,
      leios.stakePoolState,
      node12.stakePoolState
    )(p => p.copy(blsKey = pool(p.blsKey)))
    alike(
      s"$family, StakePoolSnapShot",
      LeiosGen.stakePoolSnapShot,
      leios.stakePoolSnapShot,
      node12.stakePoolSnapShot
    )(p => p.copy(blsKey = pool(p.blsKey)))
    alike(s"$family, SnapShots", LeiosGen.snapShots, leios.snapShots, node12.snapShots)(snapShots)
    alike(
      s"$family, NewEpochState[Mary]",
      LeiosGen.newEpochState[Mary],
      leios.newEpochState[Mary],
      node12.newEpochState[Mary],
      assertSame(_, _)
    )(state)
    alike(
      s"$family, NewEpochState[Conway]",
      LeiosGen.newEpochState[Conway],
      leios.newEpochState[Conway],
      node12.newEpochState[Conway],
      assertSame(_, _)
    )(state)

  records("a state file's codecs", LeiosStateCodecs, Node12StateCodecs)
  records("a snapshot's codecs", NativeLeiosStateCodecs, NativeNode12StateCodecs)

  alike(
    "Bound",
    LeiosGen.leiosBound,
    Envelope.bound(StateLayout.Leios),
    Envelope.bound(StateLayout.Node12)
  )(b =>
    b.layout match
      case Bound.Layout.Leios(round) => b.copy(layout = Bound.Layout.Node12(round))
      case other                     => fail(s"not a Leios layout: $other")
  )

  test("a pool's stake with a voting key is no record of a 12.0 state: refused both ways") {
    val stake = Arbitrary.arbitrary[IndividualPoolStake].sample.getOrElse(fail("no sample"))
    val keyed = stake.copy(blsKey = Some(LeiosGen.keys(0).key))
    assert(refused(Node12StateCodecs.individualPoolStake, keyed))
    val bytes = LeiosStateCodecs.individualPoolStake.encodeUnchecked(keyed)
    assert(Node12StateCodecs.individualPoolStake.decodeBytes(bytes, HaskellState.limits).isLeft)
  }

  // ---- the snapshot's two forms (`State/SnapShots.hs:344-372`, cardano-ledger 48bf9494)

  private def hex(s: String): Bytes = Bytes.fromHex(s).fold(e => fail(e.toString), identity)

  private def readSnapShot(codecs: LedgerFileCodecs, bytes: Bytes)(using
      ProtVer
  ): Either[Kind, SnapShot] =
    codecs.snapShot.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)

  private val node12Families: Vector[LedgerFileCodecs] =
    Vector(Node12StateCodecs, NativeNode12StateCodecs)

  test("an empty snapshot is a definite list of two maps or of three, and no other length") {
    node12Families.foreach { codecs =>
      Vector("82a0a0", "83a0a0a0").foreach { form =>
        val read = readSnapShot(codecs, hex(form))
        assertEquals(read, Right(SnapShot.empty), form)
        assertEquals(read.map(codecs.snapShot.encodeUnchecked(_).hex), Right("82a0a0"), form)
      }
      Vector("80" -> 0, "81a0" -> 1, "84a0a0a0a0" -> 4).foreach((form, size) =>
        assertEquals(
          readSnapShot(codecs, hex(form)),
          Left(Kind.BadArity(DecodeError.Arity.OneOf(2, 3), size)),
          form
        )
      )
    }
  }

  test("a snapshot of indefinite length is refused by the 12.0 layout, with any fields") {
    for
      codecs <- node12Families
      form <- Vector("9fff", "9fa0a0ff", "9fa0a0a0ff")
    do
      assertEquals(
        readSnapShot(codecs, hex(form)),
        Left(Kind.TypeMismatch("definite array", "indefinite array")),
        form
      )
  }

  test("the other layouts read a snapshot as before: two fields, definite or not") {
    Vector[LedgerFileCodecs](HaskellStateCodecs, Node11_2StateCodecs, LeiosStateCodecs).foreach {
      codecs =>
        Vector("82a0a0", "9fa0a0ff").foreach(form =>
          assertEquals(readSnapShot(codecs, hex(form)), Right(SnapShot.empty), form)
        )
        assertEquals(
          readSnapShot(codecs, hex("83a0a0a0")),
          Left(Kind.BadArity(DecodeError.Arity.Exactly(2), 3))
        )
    }
  }

  private val poolId = "aa" * 28
  private def staking(b: String): String = "8200581c" + b * 28
  private def delegations(of: String*): String =
    s"a${of.size}" + of.map(staking(_) + "581c" + poolId).mkString

  test("the three-field form keeps the stake that is delegated, and is written as two fields") {
    // 5 lovelace of 01, delegated; 7 of 02, not delegated; 03 delegated, without stake
    val old = hex(
      "83" + "a2" + staking("01") + "05" + staking("02") + "07" +
        delegations("01", "03") + "a0"
    )
    val two = "82" + "a1" + staking("01") + "82" + "05" + "581c" + poolId + "a0"
    node12Families.foreach { codecs =>
      val read = readSnapShot(codecs, old).fold(k => fail(k.toString), identity)
      assertEquals(codecs.snapShot.encodeUnchecked(read).hex, two)
      assertEquals(readSnapShot(codecs, hex(two)), Right(read))
    }
  }

  test("the three-field form: the pools of a 12.0.0 snapshot are read as in the two-field form") {
    val held = snapshots("dijkstra-1259").set
    val codecs = Node12StateCodecs
    val pools = Wire.mapOf(codecs.keyHash[StakePool], codecs.stakePoolSnapShot)
    val stake = Wire.mapOf(codecs.credential[Staking], codecs.compactCoin)
    val to = Wire.mapOf(codecs.credential[Staking], codecs.keyHash[StakePool])
    val entries = held.activeStake.entries
    assert(held.pools.nonEmpty && entries.nonEmpty)
    val old = hex("83") ++ stake.encodeUnchecked(entries.transform((_, s) => s.stake.value)) ++
      to.encodeUnchecked(entries.transform((_, s) => s.delegation)) ++
      pools.encodeUnchecked(held.pools)
    assertEquals(readSnapShot(codecs, old), Right(held))
  }

  test("the three-field form refuses a delegated stake of zero and drops one not delegated") {
    val stake = "a1" + staking("01") + "00"
    node12Families.foreach { codecs =>
      assertEquals(readSnapShot(codecs, hex("83" + stake + "a0a0")), Right(SnapShot.empty))
      assert(
        readSnapShot(codecs, hex("83" + stake + delegations("01") + "a0")) match
          case Left(Kind.Domain(_: VocabError)) => true
          case _                                => false
      )
    }
  }

  test("a repeated key in a snapshot's maps is refused at every version, by the 12.0 layout only") {
    val twice = "a2" + staking("01") + "01" + staking("01") + "02"
    val entry = staking("01") + "82" + "01" + "581c" + poolId
    val captured = snapshots("dijkstra-1259").set.pools
    val (id, held) = captured.headOption.getOrElse(fail("no pool"))
    def pool(codecs: LedgerFileCodecs, p: StakePoolSnapShot)(using ProtVer): String =
      "581c" + id.bytes.hex + codecs.stakePoolSnapShot.write(p).fold(v => fail(v.render), _.hex)
    val repeated = Left(Kind.DuplicateKey("1 repeated"))
    Vector(ShelleyBasedEra.SBabbage, ShelleyBasedEra.SConway).foreach { era =>
      given ProtVer = Versions.eraLow(era)
      node12Families.foreach { codecs =>
        val pools = pool(codecs, held)
        Vector(
          "83" + twice + "a0a0",
          "83a0" + delegations("01", "01") + "a0",
          "83a0a0" + "a2" + pools + pools,
          "82" + "a2" + entry + entry + "a0",
          "82a0" + "a2" + pools + pools
        ).foreach(form => assertEquals(readSnapShot(codecs, hex(form)), repeated, s"$era $form"))
      }
    }
    // the other layouts, below version 9: the last entry wins, as before
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SBabbage)
    otherFamilies.foreach(codecs =>
      assertEquals(
        readSnapShot(codecs, hex("82" + "a2" + entry + entry + "a0"))
          .map(_.activeStake.entries.size),
        Right(1)
      )
    )
  }

  private val otherFamilies: Vector[LedgerFileCodecs] =
    Vector(HaskellStateCodecs, Node11_2StateCodecs, LeiosStateCodecs)

  /** A pulsing reward update with one entry in each of the maps the reference holds as a `VMap`, in
    * the layout of `codecs`, and, for each map by name, the update's bytes with that entry twice.
    */
  private def repeatedInUpdate(codecs: LedgerFileCodecs)(using
      ProtVer
  ): (PulsingRewUpdate, Vector[(String, Bytes)]) =
    val (id, held) = snapshots("dijkstra-1259").set.pools.headOption.getOrElse(fail("no pool"))
    val (key, minimums) = codecs.stateLayout match
      case StateLayout.Node11_1 => (PoolBlsKey.Node11_1, RewardFreeVars.Minimums.Node11_1)
      case StateLayout.Node11_2 => (PoolBlsKey.Node11_2, RewardFreeVars.Minimums.Node11_2)
      case StateLayout.Leios =>
        (PoolBlsKey.Leios(None), RewardFreeVars.Minimums.Leios(Coin(3), Rational.zero))
      case StateLayout.Node12 =>
        (PoolBlsKey.Node12(None), RewardFreeVars.Minimums.Node12(Coin(3), Rational.zero))
    def right[E, A](e: Either[E, A]): A = e.fold(x => fail(x.toString), identity)
    val info = PoolRewardInfo(
      Rational.zero,
      Coin(5),
      held.copy(blsKey = key),
      right(RewardBlockCount.fromBigInt(1)),
      LeaderOnlyReward(id, Coin(6))
    )
    def weights(w: Float): Likelihood = Likelihood(Vector(LogWeight(w)))
    val (past, current) = (weights(1.5f), weights(2.5f))
    val staker = right(codecs.credential[Staking].decodeBytes(hex(staking("01"))))
    val stake =
      right(codecs.stakeWithDelegation.decodeBytes(hex("8207" + "581c" + poolId)))
    val version = summon[ProtVer]
    val update = PulsingRewUpdate.Pulsing(
      RewardSnapShot(
        Coin(1),
        version,
        NonMyopic(Sorted.map(Vector(id -> past)), Coin(2)),
        Coin(1),
        Coin(1),
        Coin(1),
        Sorted.map(Vector(id -> current)),
        Sorted.empty
      ),
      RewardPulser(
        right(RewardPulseSize.fromBigInt(1)),
        RewardFreeVars(Sorted.emptySet, Coin(9), version, minimums, Sorted.map(Vector(id -> info))),
        Sorted.map(Vector(staker -> stake)),
        RewardAns(Sorted.empty, Sorted.empty)
      )
    )
    def written[A](codec: Codec[A], a: A): String =
      codec.write(a).fold(v => fail(v.render), _.hex)
    val whole = written(codecs.pulsingRewUpdate, update)
    val pool = "581c" + id.bytes.hex
    val forms = Vector(
      "non-myopic likelihoods" -> (pool + written(codecs.likelihood, past)),
      "likelihoods" -> (pool + written(codecs.likelihood, current)),
      "pool reward information" -> (pool + written(codecs.poolRewardInfo, info)),
      "stake still to pulse" -> (staking("01") + written(codecs.stakeWithDelegation, stake))
    ).map { (name, entry) =>
      val at = whole.indexOf("a1" + entry)
      assert(at >= 0 && whole.indexOf("a1" + entry, at + 1) < 0, s"$name: not in one place")
      name -> hex(whole.patch(at, "a2" + entry + entry, 2 + entry.length))
    }
    (update, forms)

  test("a repeated key in a reward update's likelihoods, pools and stake: refused by 12.0 only") {
    def read(codecs: LedgerFileCodecs, bytes: Bytes)(using ProtVer) =
      codecs.pulsingRewUpdate.decodeBytes(bytes, HaskellState.limits).left.map(_.kind)
    Vector(ShelleyBasedEra.SBabbage, ShelleyBasedEra.SConway).foreach { era =>
      given ProtVer = Versions.eraLow(era)
      node12Families.foreach { codecs =>
        val (update, forms) = repeatedInUpdate(codecs)
        assertEquals(read(codecs, codecs.pulsingRewUpdate.encodeUnchecked(update)), Right(update))
        forms.foreach((name, form) =>
          assertEquals(read(codecs, form), Left(Kind.DuplicateKey("1 repeated")), s"$era $name")
        )
      }
    }
    // the other layouts, below version 9: the last entry wins, as before
    given ProtVer = Versions.eraLow(ShelleyBasedEra.SBabbage)
    otherFamilies.foreach { codecs =>
      val (update, forms) = repeatedInUpdate(codecs)
      forms.foreach((name, form) =>
        assertEquals(read(codecs, form), Right(update), s"${codecs.stateLayout} $name")
      )
    }
  }

  test("a repeated issuer in a Praos state's certificate counters: refused by 12.0 only") {
    val nonces = "8100" * 6
    val issuer = "581c" + poolId
    val twice = "a2" + issuer + "01" + issuer + "02"
    def state(codecs: LedgerFileCodecs, counters: String): Bytes = hex(codecs.stateLayout match
      case StateLayout.Node11_1 | StateLayout.Node11_2 => "820088" + "820105" + counters + nonces
      case StateLayout.Leios | StateLayout.Node12      => "88" + "8105" + counters + nonces)
    def read(codecs: LedgerFileCodecs, counters: String): Either[Kind, Vector[BigInt]] =
      codecs.praosState
        .decodeBytes(state(codecs, counters), HaskellState.limits)
        .bimap(_.kind, _.ocertCounters.values.map(_.toBigInt).toVector)
    (node12Families ++ otherFamilies).foreach(codecs =>
      assertEquals(read(codecs, "a1" + issuer + "02"), Right(Vector(BigInt(2))))
    )
    node12Families.foreach(codecs =>
      assertEquals(read(codecs, twice), Left(Kind.DuplicateKey("1 repeated")))
    )
    otherFamilies.foreach(codecs => assertEquals(read(codecs, twice), Right(Vector(BigInt(2)))))
  }

  // ---- the pending updates and the cost models of a state before Conway

  private val legacyModels: Map[Int, String] =
    Map(0 -> ("9f" + "01" * 166 + "ff"), 1 -> ("9f" + "02" * 175 + "ff"))

  /** An Alonzo update of all its 24 fields, each value as the reference's encoder writes it (the
    * tags of `eraPParams`, `Alonzo/PParams.hs:343-368`, cardano-ledger 89d02d31).
    */
  private val alonzoFields: Vector[(Int, String)] = Vector(
    0 -> "182c",
    1 -> "1a00025ef5",
    2 -> "1a00010000",
    3 -> "194000",
    4 -> "19044c",
    5 -> "1a001e8480",
    6 -> "1a1dcd6500",
    7 -> "12",
    8 -> "1901f4",
    9 -> "d81e82030a",
    10 -> "d81e82031903e8",
    11 -> "d81e820105",
    12 -> "d81e820102",
    13 -> "8100",
    14 -> "820600",
    16 -> "1a1443fd00",
    17 -> "1986ce",
    18 -> ("a2" + "00" + legacyModels(0) + "01" + legacyModels(1)),
    19 -> "82d81e82010ad81e820114",
    20 -> "821903e81903e8",
    21 -> "821907d01907d0",
    22 -> "191388",
    23 -> "1896",
    24 -> "03"
  )

  private def updateBytes(head: String, fields: Vector[(Int, String)], end: String): Bytes =
    def key(k: Int): String = if k < 24 then f"$k%02x" else f"18$k%02x"
    hex(head + fields.map((k, v) => key(k) + v).mkString + end)

  test("a pending update of Alonzo's 24 parameters is a definite map in the 12.0 layout only") {
    val definite = updateBytes("b818", alonzoFields, "")
    val indefinite = updateBytes("bf", alonzoFields, "ff")
    node12Families.foreach { codecs =>
      val read = codecs.paramUpdate.decodeBytes(definite).fold(e => fail(e.render), identity)
      assertEquals(read.fields.size, 24)
      assertEquals(codecs.paramUpdate.write(read), Right(definite))
      assertEquals(codecs.paramUpdate.decodeBytes(indefinite), Right(read))
    }
    otherFamilies.foreach { codecs =>
      val read = codecs.paramUpdate.decodeBytes(definite).fold(e => fail(e.render), identity)
      assertEquals(codecs.paramUpdate.write(read), Right(indefinite))
    }
    // up to 23 fields every layout writes the same
    val fewer = updateBytes("b7", alonzoFields.init, "")
    (node12Families ++ otherFamilies).foreach(codecs =>
      assertEquals(
        codecs.paramUpdate.decodeBytes(fewer).map(codecs.paramUpdate.encodeUnchecked),
        Right(fewer)
      )
    )
  }

  /** Cost models the reference's decoder before version 9 refuses, by what is wrong. */
  private val refusedModels: Vector[(String, String, Kind)] = Vector(
    ("language 255", "a118ff80", Kind.OutOfRange("0..1", BigInt(255))),
    ("PlutusV3", "a10280", Kind.OutOfRange("0..1", BigInt(2))),
    (
      "a PlutusV1 model one short",
      "a100" + "98a5" + "01" * 165,
      Kind.Domain(LedgerDecodeError.CostModelLength(0, 166, 165))
    ),
    (
      "a PlutusV2 model of PlutusV1's length",
      "a101" + "98a6" + "01" * 166,
      Kind.Domain(LedgerDecodeError.CostModelLength(1, 175, 166))
    )
  )

  /** PlutusV1 twice, the second with other values, and what is kept of it. */
  private val repeatedModel = "a200" + legacyModels(0) + "00" + "98a6" + "03" * 166
  private val lastModel = "a100" + "9f" + "03" * 166 + "ff"

  /** A governance state of `era` whose current, previous and future parameters and whose pending
    * updates, present and future, hold `models` one at a time; the five by name.
    */
  private def withModels[E <: EraTag](
      codecs: LedgerFileCodecs,
      era: ShelleyBasedEra[E],
      models: String
  ): Vector[(String, Bytes)] =
    val params = Params.codecIn(codecs.stateLayout, era).encodeUnchecked(Params.empty).hex
    val price = "82d81e820001d81e820001"
    val at = params.indexOf("a0" + price)
    assert(at >= 0 && params.indexOf("a0" + price, at + 1) < 0, "the cost models are in one place")
    val held = params.patch(at, models, 2)
    val updates = "a1" + "581c" + poolId + "a112" + models
    Vector(
      "current" -> s"85a0a0$held${params}8100",
      "previous" -> s"85a0a0$params${held}8100",
      "future" -> s"85a0a0$params${params}8201$held",
      "pending" -> s"85${updates}a0$params${params}8100",
      "pending later" -> s"85a0$updates$params${params}8100"
    ).map((name, form) => name -> hex(form))

  test("cost models before Conway: PlutusV1 and V2 at their original counts, in 12.0 only") {
    def each[E <: EraTag](era: ShelleyBasedEra[E]): Unit =
      given ProtVer = Versions.eraLow(era)
      given ShelleyBasedEra[E] = era
      def read(codecs: LedgerFileCodecs, bytes: Bytes) =
        codecs.govState[E].decodeBytes(bytes, HaskellState.limits)
      node12Families.foreach { codecs =>
        val good = "a200" + legacyModels(0) + "01" + legacyModels(1)
        withModels(codecs, era, good).foreach((where, bytes) =>
          assertEquals(
            read(codecs, bytes).map(codecs.govState[E].encodeUnchecked),
            Right(bytes),
            s"$era $where"
          )
        )
        refusedModels.foreach((what, models, _) =>
          withModels(codecs, era, models).foreach((where, bytes) =>
            assert(read(codecs, bytes).isLeft, s"$era $where: $what")
          )
        )
        withModels(codecs, era, repeatedModel).zip(withModels(codecs, era, lastModel)).foreach {
          case ((where, twice), (_, last)) =>
            assertEquals(
              read(codecs, twice).map(codecs.govState[E].encodeUnchecked),
              Right(last),
              s"$era $where"
            )
        }
      }
      // the other layouts: as before
      otherFamilies.foreach { codecs =>
        withModels(codecs, era, "a118ff80").foreach((where, bytes) =>
          assertEquals(
            read(codecs, bytes).map(codecs.govState[E].encodeUnchecked),
            Right(bytes),
            s"$era $where"
          )
        )
        withModels(codecs, era, repeatedModel)
          .take(3)
          .foreach((where, bytes) =>
            assertEquals(
              read(codecs, bytes).left.map(_.kind).left.toOption,
              Some(Kind.DuplicateKey("a language")),
              s"$era $where"
            )
          )
      }
    each(ShelleyBasedEra.SAlonzo)
    each(ShelleyBasedEra.SBabbage)
    refusedModels.foreach((what, models, kind) =>
      assertEquals(
        Params.legacyCostModels.decodeBytes(hex(models)).left.map(_.kind),
        Left(kind),
        what
      )
    )
    // the counts are the ledger's
    assertEquals(
      CostModelLanguage.values.take(2).map(l => l.tag -> l.initialCount).toMap,
      Map(0 -> 166, 1 -> 175)
    )
  }

  test("cost models in Conway are read as before by every layout: any language, any length") {
    (node12Families ++ otherFamilies).foreach { codecs =>
      val codec = Params.codecIn(codecs.stateLayout, ShelleyBasedEra.SConway)
      val params = Params.empty.copy(costModels = Map(0 -> Vector(BigInt(1)), 255 -> Vector.empty))
      assertEquals(codec.decodeBytes(codec.encodeUnchecked(params)), Right(params))
    }
  }

  test("a pending update whose cost models the reference would not read is not written by 12.0") {
    val update = ParamUpdate(Map(18 -> hex("a118ff80")))
    node12Families.foreach(codecs => assert(refused(codecs.paramUpdate, update)))
    otherFamilies.foreach(codecs => assert(!refused(codecs.paramUpdate, update)))
  }
