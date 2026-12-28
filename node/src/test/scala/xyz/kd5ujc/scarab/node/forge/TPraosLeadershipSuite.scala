// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Order
import scala.collection.immutable.SortedMap
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.TPraos
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{ForgeError, GenDelegPair, PoolDistribution, TestGeometry, VrfCert}
import xyz.kd5ujc.scarab.ledger.state.{FutureGenDeleg, Genesis, KeyHash, SlotNo}

final class TPraosLeadershipSuite extends FunSuite with ForgeFixture:
  test("the Byron handover cannot sign a Shelley forecast when Allegra starts at the same epoch") {
    import xyz.kd5ujc.scarab.consensus.ForkTrigger
    import xyz.kd5ujc.scarab.ledger.ForgeProtocolProblem
    import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
    import xyz.kd5ujc.scarab.ledger.rules.{Globals, Handover}
    import xyz.kd5ujc.scarab.ledger.state.{EpochNo, ShelleyBasedEra}
    import xyz.kd5ujc.scarab.node.NodeSetup
    import xyz.kd5ujc.scarab.node.read.ChainRead.given
    import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, StateLayout}
    val setup = NodeSetup
      .fromDirectory(ReferenceBuild.Default)(java.nio.file.Path.of("fixtures/preprod/genesis"))
      .fold(e => fail(e.message), identity)
    val byron = setup.mirrorStart
    val first = EpochNo.fromUnsigned(1L)
    val eraGeometry = setup.geometry.resolved(first.toBigInt)
    val crossedLedger = Handover
      .toShelley(
        setup.handOver.get,
        first,
        byron.consensus.byron.ledger.get.utxo,
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)
    val parent = Forger.TipLedger.InEarlier(
      LedgerMempoolEra.SShelley,
      ShelleyBasedEra.SShelley,
      crossedLedger,
      0L
    )
    val forks = setup.praos.forks.copy(triggers =
      Map(Era.Shelley -> ForkTrigger.AtEpoch(1), Era.Allegra -> ForkTrigger.AtEpoch(1))
    )
    val g = Globals(setup.globals, eraGeometry)
    val forecast = Forger.crossed(
      (None, first.toBigInt),
      parent,
      byron.protocol,
      first.toBigInt,
      g,
      forks,
      Era.Byron
    )
    assertEquals(forecast.view.era, Era.Shelley)
    assertEquals(
      Forger.blockLedger(g, forks, forecast, eraGeometry.firstSlot(first.toBigInt)),
      Left(
        ForgeError.UnsupportedProtocol(
          ForgeProtocolProblem.ForecastEraMismatch(Era.Shelley, Era.Allegra)
        )
      )
    )
  }

  test("coincident Alonzo and Babbage triggers forecast only Alonzo from a Mary parent") {
    import xyz.kd5ujc.scarab.consensus.ForkTrigger
    import xyz.kd5ujc.scarab.ledger.ForgeProtocolProblem
    import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
    import xyz.kd5ujc.scarab.ledger.rules.{Globals, NativeRules}
    import xyz.kd5ujc.scarab.ledger.state.{Mary, ShelleyBasedEra}
    import xyz.kd5ujc.scarab.node.read.ChainRead.given
    import xyz.kd5ujc.scarab.protocol.Era
    given ShelleyBasedEra[Mary] = ShelleyBasedEra.SMary
    val parent = Forger.TipLedger.InEarlier(
      LedgerMempoolEra.SMary,
      ShelleyBasedEra.SMary,
      NativeRules.stateIn[Mary](4, Vector.empty),
      0L
    )
    val epoch = parent.epoch + 1
    val forks = config.forks.copy(triggers =
      Map(Era.Alonzo -> ForkTrigger.AtEpoch(epoch), Era.Babbage -> ForkTrigger.AtEpoch(epoch))
    )
    val g = Globals(globals, geometry)
    val crossed = Forger.crossed(
      (None, epoch),
      parent,
      mirrorState(ledgerWith(pool(0), 1)).protocol,
      epoch,
      g,
      forks,
      Era.Mary
    )
    assertEquals(crossed.view.era, Era.Alonzo)
    assert(crossed.view.overlay.nonEmpty)
    assertEquals(
      Forger.blockLedger(g, forks, crossed, geometry.firstSlot(epoch)),
      Left(
        ForgeError.UnsupportedProtocol(
          ForgeProtocolProblem.ForecastEraMismatch(Era.Alonzo, Era.Babbage)
        )
      )
    )
  }

  test("overlay slots use the genesis delegation in force at the slot, even with no pool stake") {
    val old = pool(0)
    val fresh = pool(0, seed = 2)
    val key = fresh.vrfRead
    val genesisKey = KeyHash.fromBytes[Genesis](Bytes(Vector.fill(28)(1.toByte))).toOption.get
    val delegated = GenDelegPair(fresh.id, Blake2b.hash256.hash(key.publicKey))
    val initial = GenDelegPair(old.id, old.creds.vrfKeyHash)
    given Ordering[KeyHash[Genesis]] = Order[KeyHash[Genesis]].toOrdering
    given Ordering[FutureGenDeleg] = Order[FutureGenDeleg].toOrdering
    val changes = SortedMap(FutureGenDeleg(SlotNo.fromUnsigned(2L), genesisKey) -> delegated)
    val overlay = EpochInputs.Overlay(
      Rational(1),
      TestGeometry.f("0.5"),
      SortedMap(genesisKey -> initial),
      changes
    )
    def inputs(schedule: EpochInputs.Overlay) =
      EpochInputs.of(
        geometry,
        0,
        epochNonce,
        PoolDistribution.Stake.none,
        1,
        config.activeSlotsCoeff,
        key.publicKey,
        EpochInputs.Election.Transitional(fresh.id, schedule)
      )
    val current = inputs(overlay)
    val led = (current.first until current.end).count(slot =>
      overlay.at(current.first, slot) == EpochInputs.OverlaySlot.Active(delegated)
    )
    assertEquals(Forger.expected(current), led.toDouble)
    assertEquals(LentKeys.check(0, current, key), Left(ForgeError.NotLeader(0)))
    assertEquals(LentKeys.check(1, current, key), Left(ForgeError.NotLeader(1)))
    val proof = key.prove(TPraos.seed(TPraos.SeedL, 2, epochNonce)).toOption.get
    assertEquals(LentKeys.check(2, current, key), Right(VrfCert(proof.output, proof.proof)))
    val stale = key.prove(TPraos.seed(TPraos.SeedL, 0, epochNonce)).toOption.get
    val cached =
      Leadership.Evaluator.again(Leadership.Evaluator.of(key), VrfCert(stale.output, stale.proof))
    assertEquals(Leadership.check(2, current, cached), Right(VrfCert(proof.output, proof.proof)))
    assertEquals(CannotForge.at(2, 0, 0, current), None)
    val wrong = inputs(
      overlay.copy(future =
        changes.updated(
          FutureGenDeleg(SlotNo.fromUnsigned(2L), genesisKey),
          delegated.copy(vrf = initial.vrf)
        )
      )
    )
    assertEquals(
      CannotForge.at(2, 0, 0, wrong),
      Some(CannotForge.TPraosWrongVRF(initial.vrf, delegated.vrf))
    )
    assertEquals(CannotForge.at(2, 0, 1, wrong), Some(CannotForge.TPraosKeyNotUsableYet(0, 1)))
  }
