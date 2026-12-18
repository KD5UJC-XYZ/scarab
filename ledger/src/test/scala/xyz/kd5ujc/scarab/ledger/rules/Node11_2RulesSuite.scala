// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import io.circe.Json
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, GenesisPoolFields, TestLedger}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.{
  DijkstraNotYet,
  ReferenceBuild,
  ReferenceBuildNotYet,
  StateLayout
}

/** The rules a state of the 11.2 layout meets while `run` and `follow` still refuse the 11.2 build
  * (#1002): the hand-over, SNAP and the genesis's own seeding step give 11.2.4's values, the build
  * itself is still not followed ([[ReferenceBuildNotYet.Rules]]), and a genesis pool's BLS key,
  * which this build does not hold, is refused.
  */
class Node11_2RulesSuite extends FunSuite:
  private val rulesNotYet = ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2)

  private val epoch = EpochNo.fromUnsigned(7)

  private val es: EpochState[Conway] =
    Empty
      .epochState[Conway](TestLedger.params(10))
      .copy(snapshots = SnapShots.emptyOf(StateLayout.Node11_2))

  private val nes: NewEpochState[Conway] =
    NewEpochState[Conway](
      epoch,
      BlocksMade.empty,
      BlocksMade.empty,
      es,
      None,
      NewEpochState.Layout.empty(StateLayout.Node11_2),
      Empty.stashedAvvm[Conway]
    )

  /** A Conway state of three pools and six delegating accounts in the 11.2 layout, its mark empty
    * and its set and go the stake (RewardPulserFixture's `conway`, its pools holding no voting key
    * as an 11.2 state's do).
    */
  private val staked: NewEpochState[Conway] =
    val c = RewardPulserFixture.conway(7, 6, 3)
    val ls = c.es.ls
    val pState = ls.cert.pState
    val pools = pState.stakePools.transform((_, p) => p.copy(blsKey = PoolBlsKey.Node11_2))
    val go = c.es.snapshots.go
    c.copy(
      es = c.es.copy(
        ls = ls.copy[Conway](cert = ls.cert.copy(pState = pState.copy(stakePools = pools))),
        snapshots = SnapShots(
          SnapShot.empty,
          go,
          go,
          c.es.snapshots.fee,
          SnapShots.Layout.Node11_2(EpochNo.fromUnsigned(6))
        )
      ),
      layout = NewEpochState.Layout.Node11_2(PoolDistr.of(go))
    )

  private val stake: SnapShot =
    StakeDistribution.snapshot(
      EraLedger.activeStake(staked.es.ls),
      EraLedger.pState(staked.es.ls).stakePools
    )

  test("the 11.2 build is still not followed: its layout is read and written, its rules seeded") {
    assertEquals(StateLayout.of(ReferenceBuild.Release11_2), Right(StateLayout.Node11_2))
    assertEquals(StateLayout.followed(ReferenceBuild.Release11_2), Left(rulesNotYet))
    assertEquals(
      Handover.layoutOf(ReferenceBuild.Release11_2),
      Left(TickFailure.LayoutNotYet(rulesNotYet))
    )
  }

  test(
    "the hand-over from Byron builds 11.1's state in the 11.2 layout (ByronTranslation.hs:110, 149)"
  ) {
    val context = FromByron(Map.empty, TestLedger.params(10), BigInt(45_000_000_000_000_000L))
    def handOver(layout: StateLayout) =
      Handover.toShelley(context, epoch, Map.empty, layout).fold(e => fail(e.toString), identity)
    val node11_2 = handOver(StateLayout.Node11_2)
    val node11_1 = handOver(StateLayout.Node11_1)
    assertEquals(node11_2.es.snapshots, SnapShots.emptyOf(StateLayout.Node11_2))
    assertEquals(node11_2.layout, NewEpochState.Layout.Node11_2(PoolDistr.empty))
    assertEquals(
      node11_2.copy(
        es = node11_2.es.copy(snapshots = node11_1.es.snapshots),
        layout = node11_1.layout
      ),
      node11_1
    )
  }

  test(
    "SNAP under 11.2 records the epoch in the new mark and rotates the old mark and set (Snap.hs:93-104)"
  ) {
    assert(stake != SnapShot.empty, "the fixture's pools have stake")
    val before = staked.es
    assertEquals(
      Sts(Snap.sts[Conway])(RewardPulserFixture.globals, before.ls, before.snapshots, epoch),
      Right(
        SnapShots(
          stake,
          before.snapshots.mark,
          before.snapshots.set,
          before.ls.utxo.fees,
          SnapShots.Layout.Node11_2(epoch)
        )
      )
    )
  }

  test(
    "the genesis's own step under 11.2 is 11.1's: the mark from the stake, its epoch kept (Transition.hs:596-614)"
  ) {
    assertEquals(
      GenesisStart.resetStakeDistribution[Conway](staked),
      Right(
        staked.copy(
          es = staked.es.copy(snapshots = staked.es.snapshots.copy(mark = stake)),
          layout = NewEpochState.Layout.Node11_2(PoolDistr.of(stake))
        )
      )
    )
  }

  test(
    "the boundary's pool distribution is the mark's, as in the 11.1 layout (NewEpoch.hs:178-187)"
  ) {
    assertEquals(
      NewEpoch.boundaryLayout[Conway](nes),
      NewEpochState.Layout.Node11_2(nes.es.snapshots.markPoolDistr)
    )
  }

  test("a genesis pool's BLS key under 11.2: none read as none, a key refused") {
    val absent = Json.obj()
    val nul = Json.obj("blsKey" -> Json.Null)
    Vector(absent, nul).foreach(j =>
      assertEquals(
        GenesisPoolFields.blsKey(StateLayout.Node11_2, j),
        Right(PoolParamsBlsKey.Node11_2)
      )
    )
    val key = Json.obj(
      "blsKey" -> Json.obj(
        "blsPubKey" -> Json.fromString("00" * 96),
        "blsPossessionProof" -> Json.fromString("00" * 48)
      )
    )
    assertEquals(
      GenesisPoolFields.blsKey(StateLayout.Node11_2, key),
      Left(
        ConfigError(
          ConfigProblem.GenesisPool(GenesisPoolFields.Error.NotYet(DijkstraNotYet.BlsKey))
        )
      )
    )
  }
