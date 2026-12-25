// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import java.nio.file.{Files, Path}
import munit.FunSuite
import org.scalacheck.Arbitrary
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.state.EraLedgerState
import xyz.kd5ujc.scarab.ledger.state.{
  Conway,
  LedgerState,
  NewEpochState,
  PoolBlsKey,
  PoolParamsBlsKey,
  PulsingRewUpdate,
  RewardPulser,
  RewardSnapShot,
  RewardFreeVars,
  ShelleyBasedEra,
  SlotNo,
  SnapShots
}
import xyz.kd5ujc.scarab.ledger.state.StateAssertions.assertSame
import xyz.kd5ujc.scarab.protocol.{NtcVersion, StateLayout}
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellLedgerFile, LedgerFileEra}

/** [[DebugStateForm]]: which form a debug state is answered in, and a state of the 11.2 layout as
  * the 11.1 layout holds it, on the states cardano-node 11.2.4 wrote
  * (`fixtures/haskell-state-11.2`): at genesis, with a completed reward update, and with a future
  * pool registration; and on one of them given a pulsing reward update of the 11.2 layout, which
  * none of them holds.
  */
class DebugStateFormSuite extends FunSuite:
  private val era = ShelleyBasedEra.SConway

  private def nes(name: String): NewEpochState[Conway] =
    val raw =
      Bytes.fromArray(Files.readAllBytes(Path.of(s"fixtures/haskell-state-11.2/$name/state")))
    HaskellLedgerFile
      .decode(raw, StateLayout.Node11_2)
      .fold(e => fail(s"$name: ${e.render}"), identity)
      .ledger
      .state match
      case LedgerFileEra.Mirrored(EraLedgerState.InShelleyEra(ShelleyBasedEra.SConway, s)) => s.nes
      case other => fail(s"$name: not a Conway state: $other")

  /** `conway-1487`, its reward update replaced by a pulsing one of the 11.2 layout: no minimums,
    * and the pools' snapshots without a key.
    */
  private val pulsing: NewEpochState[Conway] =
    import xyz.kd5ujc.scarab.ledger.state.EpochStateGen.given
    val seed = org.scalacheck.rng.Seed(1002L)
    def sample[A](using a: Arbitrary[A]): A =
      a.arbitrary.pureApply(org.scalacheck.Gen.Parameters.default.withSize(4), seed)
    val pulser = sample[RewardPulser]
    val free = pulser.free.copy(
      minimums = RewardFreeVars.Minimums.Node11_2,
      pools = pulser.free.pools.transform((_, info) =>
        info.copy(snapshot = info.snapshot.copy(blsKey = PoolBlsKey.Node11_2))
      )
    )
    nes("conway-1487").copy(ru =
      Some(PulsingRewUpdate.Pulsing(sample[RewardSnapShot], pulser.copy(free = free)))
    )

  private val captures = Vector("conway-317", "conway-1487", "conway-3184")

  test(
    "the 11.2 build answers V16 to V22 in the 11.1 layout and V23 in its own; the others theirs"
  ) {
    NtcVersion.values.foreach { version =>
      val older = version.number < NtcVersion.V23.number
      assertEquals(
        DebugStateForm.of(StateLayout.Node11_2, version),
        if older then DebugStateForm.Release11_1 else DebugStateForm.Own(StateLayout.Node11_2),
        s"$version"
      )
      assertEquals(DebugStateForm.of(StateLayout.Node11_1, version).written, StateLayout.Node11_1)
      assertEquals(DebugStateForm.of(StateLayout.Leios, version).written, StateLayout.Leios)
    }
  }

  test("only a debug state written in the 11.1 layout is labelled") {
    val q = DebugStateForm.Query.DebugEpochState
    assertEquals(
      DebugStateForm.rewritten(Some(q), DebugStateForm.Release11_1, NtcVersion.V22),
      Some(DebugStateForm.Rewritten(q, NtcVersion.V22))
    )
    assertEquals(DebugStateForm.rewritten(None, DebugStateForm.Release11_1, NtcVersion.V22), None)
    StateLayout.values.foreach { layout =>
      assertEquals(
        DebugStateForm.rewritten(Some(q), DebugStateForm.Own(layout), NtcVersion.V22),
        None
      )
    }
  }

  test(
    "an 11.2 state written in the 11.1 layout reads back as written, every place of the 11.2 layout converted and nothing else"
  ) {
    // between them a completed and a pulsing reward update, and a future pool registration
    assert(nes("conway-1487").ru.exists(_.isInstanceOf[PulsingRewUpdate.Complete]))
    assert(pulsing.ru.exists {
      case PulsingRewUpdate.Pulsing(_, p) => p.free.pools.nonEmpty
      case PulsingRewUpdate.Complete(_)   => false
    })
    assert(LedgerState.pState[Conway](using era).get(nes("conway-3184").es.ls).future.nonEmpty)
    val codec =
      HaskellLedgerFile.codecs(StateLayout.Node11_1).newEpochState[Conway](using era)
    (captures.map(name => name -> nes(name)) :+ ("conway-1487, pulsing" -> pulsing)).foreach {
      (name, held) =>
        val older = DebugStateForm.newEpochState11_1(era, held)
        val bytes = codec.write(older).fold(e => fail(s"$name: $e"), identity)
        assertSame(
          codec.decodeBytes(bytes).fold(e => fail(s"$name: ${e.render}"), identity),
          older,
          name
        )
        // the 11.2 layout's own state is not written in the 11.1 layout as it is
        assert(codec.write(held).isLeft, name)
        val ps = LedgerState.pState[Conway](using era).get(older.es.ls)
        assert(ps.stakePools.values.forall(_.blsKey == PoolBlsKey.Node11_1), name)
        assert(ps.future.values.forall(_.blsKey == PoolParamsBlsKey.Node11_1), name)
        val snapshots = older.es.snapshots
        assertEquals(snapshots.layout, SnapShots.Layout.Node11_1, name)
        List(snapshots.mark, snapshots.set, snapshots.go).foreach(s =>
          assert(s.pools.values.forall(_.blsKey == PoolBlsKey.Node11_1), name)
        )
        (older.ru, held.ru) match
          case (
                Some(PulsingRewUpdate.Pulsing(s, pulser)),
                Some(PulsingRewUpdate.Pulsing(s0, p0))
              ) =>
            assertEquals(pulser.free.minimums, RewardFreeVars.Minimums.Node11_1, name)
            assert(pulser.free.pools.values.forall(_.snapshot.blsKey == PoolBlsKey.Node11_1), name)
            assertEquals(pulser.free.pools.keySet, p0.free.pools.keySet, name)
            assertSame(s, s0, name)
            assertSame(pulser.answer, p0.answer, name)
            assertEquals(pulser.remaining, p0.remaining, name)
          case (ru, ru0) => assertSame(ru, ru0, name)
        assertEquals(older.layout, NewEpochState.Layout.Node11_1(held.pd), name)
        // what the layouts share is untouched
        assertEquals(
          (
            older.epoch,
            older.bprev,
            older.bcur,
            older.avvm,
            older.es.chainAccount,
            older.es.nonMyopic
          ),
          (held.epoch, held.bprev, held.bcur, held.avvm, held.es.chainAccount, held.es.nonMyopic),
          name
        )
        assertEquals(older.es.ls.utxo, held.es.ls.utxo, name)
        assertEquals(
          (
            snapshots.mark.activeStake,
            snapshots.set.activeStake,
            snapshots.go.activeStake,
            snapshots.fee
          ),
          (
            held.es.snapshots.mark.activeStake,
            held.es.snapshots.set.activeStake,
            held.es.snapshots.go.activeStake,
            held.es.snapshots.fee
          ),
          name
        )
        assertEquals(
          DebugStateForm.epochState11_1(era, held.es),
          older.es,
          name
        )
    }
  }

  test("a part of another layout than 11.2 is kept, so that the 11.1 layout refuses it") {
    val codec =
      HaskellLedgerFile.codecs(StateLayout.Node11_1).newEpochState[Conway](using era)
    val leios = nes("conway-317").copy(layout = NewEpochState.Layout.Leios(SlotNo.fromUnsigned(0L)))
    val kept = DebugStateForm.newEpochState11_1(era, leios)
    assertEquals(kept.layout, leios.layout)
    assert(codec.write(kept).isLeft)
  }
