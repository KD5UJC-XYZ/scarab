// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.syntax.all.*
import munit.FunSuite
import scala.compiletime.testing.typeCheckErrors
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.Committee
import xyz.kd5ujc.scarab.ledger.state.LedgerStateGen.params

/** The empty state of each era, built by the witness. */
class EmptySuite extends FunSuite:
  private val epoch = EpochNo.fromUnsigned(7L)

  private def assertShelleyGov(g: ShelleyGovState): Unit =
    assertEquals(g.curPParams, params)
    assertEquals(g.prevPParams, params)
    assertEquals(g.futurePParams, FuturePParams.NoPParamsUpdate)

  private def assertConwayGov(g: ConwayGovState): Unit =
    assertEquals(g.curPParams, params)
    assertEquals(g.prevPParams, params)
    assertEquals(g.futurePParams, FuturePParams.NoPParamsUpdate)
    assertEquals(g.committee, None)
    // Compatibility checks for Empty's pre-existing ConwayGovState behavior (see Empty.json;
    // tracked under #85 / docs/design/era-typed-transactions.md for moving enact state off the
    // legacy flat representation): the nested completed pulser preserves an empty committee and
    // the caller's params.
    assertEquals(
      g.drepPulsing.ratify.enact.committee,
      Some(Committee(Map.empty, Rational.zero)),
      "compatibility: EmptyGov.conway seeds enact.committee as Some(empty committee)"
    )
    assertEquals(
      g.drepPulsing.ratify.enact.params,
      params,
      "compatibility: EmptyGov.conway seeds enact.params with caller params"
    )
    assertEquals(
      g.drepPulsing.ratify.enact.prevParams,
      params,
      "compatibility: EmptyGov.conway seeds enact.prevParams with caller params"
    )

  /** An empty state of the era, read through the era-generic paths. */
  private def check[E <: EraTag](using ShelleyBasedEra[E], EmptyGov[E]): NewEpochState[E] =
    val nes = NewEpochState.empty[E](epoch, params)
    assertEquals(nes.epoch, epoch)
    assertEquals(nes, NewEpochState.empty[E](epoch, params))
    assertEquals(NewEpochState.ledger[E].get(nes), Empty.ledgerState[E](params))
    assert(LedgerState.pState[E].get(NewEpochState.ledger[E].get(nes)) === Empty.pState)
    nes

  test("every era has an empty new-epoch state") {
    assertShelleyGov(check[Shelley].es.ls.utxo.gov)
    assertShelleyGov(check[Allegra].es.ls.utxo.gov)
    assertShelleyGov(check[Mary].es.ls.utxo.gov)
    assertShelleyGov(check[Alonzo].es.ls.utxo.gov)
    assertShelleyGov(check[Babbage].es.ls.utxo.gov)
    assertConwayGov(check[Conway].es.ls.utxo.gov)
  }

  test("the empty parts are those of the era's side of the split") {
    val conway: ConwayCertState = Empty.certState[Conway]
    val dijkstra: ConwayCertState = Empty.certState[Dijkstra]
    val babbage: ShelleyCertState = Empty.certState[Babbage]
    val conwayStake: ConwayInstantStake = Empty.instantStake[Conway]
    val dijkstraStake: ConwayInstantStake = Empty.instantStake[Dijkstra]
    val babbageStake: ShelleyInstantStake = Empty.instantStake[Babbage]
    val conwayGov: ConwayGovState = Empty.govState[Conway](params)
    val shelleyGov: ShelleyGovState = Empty.govState[Shelley](params)
    val allegraGov: ShelleyGovState = Empty.govState[Allegra](params)
    val maryGov: ShelleyGovState = Empty.govState[Mary](params)
    val alonzoGov: ShelleyGovState = Empty.govState[Alonzo](params)
    val babbageGov: ShelleyGovState = Empty.govState[Babbage](params)
    val shelleyAvvm: UtxoTables = Empty.stashedAvvm[Shelley]
    val allegraAvvm: Unit = Empty.stashedAvvm[Allegra]
    val dijkstraAvvm: Unit = Empty.stashedAvvm[Dijkstra]
    assertEquals(conway.vState.dreps.size, 0)
    assertEquals(dijkstra.vState.dreps.size, 0)
    assertEquals(babbage.dState.accounts.states.size, 0)
    assertEquals(conwayStake.credentialStake.size, 0)
    assertEquals(dijkstraStake.credentialStake.size, 0)
    assertEquals(babbageStake.credentialStake.size, 0)
    assertShelleyGov(shelleyGov)
    assertShelleyGov(allegraGov)
    assertShelleyGov(maryGov)
    assertShelleyGov(alonzoGov)
    assertShelleyGov(babbageGov)
    assertConwayGov(conwayGov)
    assertEquals(shelleyAvvm, check[Shelley].avvm)
    assertEquals(allegraAvvm, ())
    assertEquals(dijkstraAvvm, ())
  }

  test("Dijkstra has no EmptyGov instance and EmptyGov cannot be extended outside Empty.scala") {
    assert(typeCheckErrors("summon[EmptyGov[Dijkstra]]").nonEmpty)
    assert(
      typeCheckErrors(
        "NewEpochState.empty[Dijkstra](EpochNo.fromUnsigned(7L), LedgerStateGen.params)"
      ).nonEmpty
    )
    assert(
      typeCheckErrors(
        "given EmptyGov[Dijkstra] = new EmptyGov[Dijkstra] { def govState(p: xyz.kd5ujc.scarab.ledger.ProtocolParams) = xyz.kd5ujc.scarab.ledger.era.ConwayGovState.empty[Dijkstra](using xyz.kd5ujc.scarab.ledger.era.EraPParams.dijkstra) }"
      ).nonEmpty
    )
  }

  test("an empty state has no stake, no pools and no treasury") {
    val nes = check[Conway]
    assertEquals(ConwayNewEpochState.treasury.get(nes), Coin.zero)
    assertEquals(ConwayNewEpochState.reserves.get(nes), Coin.zero)
    assertEquals(ConwayNewEpochState.pools.get(nes).size, 0)
    assertEquals(nes.pd, PoolDistr.empty)
    assertEquals(nes.es.snapshots, SnapShots.empty)
  }
