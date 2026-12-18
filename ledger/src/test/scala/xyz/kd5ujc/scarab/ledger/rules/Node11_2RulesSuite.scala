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

/** The rules a state of the 11.2 layout meets before the 11.2 build's rules are followed (#1002):
  * those whose 11.2.4 value is the 11.1 layout's for a Conway state with no key give it, and those
  * that would differ are refused with [[ReferenceBuildNotYet.Rules]]; a genesis pool's BLS key,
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

  test("the rules' layout of 11.2 is refused: its layout is read and written, its rules not") {
    assertEquals(StateLayout.of(ReferenceBuild.Release11_2), Right(StateLayout.Node11_2))
    assertEquals(StateLayout.followed(ReferenceBuild.Release11_2), Left(rulesNotYet))
    assertEquals(
      Handover.layoutOf(ReferenceBuild.Release11_2),
      Left(TickFailure.LayoutNotYet(rulesNotYet))
    )
  }

  test("the hand-over from Byron refuses the 11.2 layout, as its build's layoutOf does") {
    val context = FromByron(Map.empty, TestLedger.params(10), BigInt(45_000_000_000_000_000L))
    assertEquals(
      Handover.toShelley(context, epoch, Map.empty, StateLayout.Node11_2),
      Left(TickFailure.LayoutNotYet(rulesNotYet))
    )
    assert(Handover.toShelley(context, epoch, Map.empty, StateLayout.Node11_1).isRight)
  }

  test(
    "SNAP refuses the 11.2 layout: 11.2.4 records the mark's epoch (Snap.hs, SnapShots.hs:499-523)"
  ) {
    assertEquals(
      Sts(Snap.sts[Conway])(RewardPulserFixture.globals, es.ls, es.snapshots, epoch),
      Left(TickFailure.LayoutNotYet(rulesNotYet))
    )
  }

  test("the genesis seeding refuses the 11.2 layout (seedInitialStakeSnapshots, Node.hs:378-411)") {
    assertEquals(
      GenesisStart.resetStakeDistribution[Conway](nes),
      Left(GenesisStartError.RulesNotYet(rulesNotYet))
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
