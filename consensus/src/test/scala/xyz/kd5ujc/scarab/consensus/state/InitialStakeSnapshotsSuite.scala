// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.state

import munit.FunSuite
import xyz.kd5ujc.scarab.consensus.ForkTrigger
import xyz.kd5ujc.scarab.ledger.rules.{EraNes, RewardPulserFixture}
import xyz.kd5ujc.scarab.ledger.state.*

/** `seedInitialStakeSnapshots` (ouroboros-consensus 88ae3dbc `Cardano/Node.hs:378-411`) on the
  * state of the era a chain starts in: by that era's trigger in the 11.2 layout, and never in the
  * 11.1 or the Leios layout, whose builds' consensus has no such step.
  */
class InitialStakeSnapshotsSuite extends FunSuite:
  private val c = RewardPulserFixture.conway(0, 6, 3)
  private val stake = c.es.snapshots.go

  private def state(layout: SnapShots.Layout): NewEpochState[Conway] =
    c.copy(es =
      c.es.copy(snapshots = SnapShots(stake, SnapShot.empty, SnapShot.empty, Coin.zero, layout))
    )

  private val node11_2 = SnapShots.Layout.Node11_2(EpochNo.fromUnsigned(0))

  private def seeded(trigger: ForkTrigger, layout: SnapShots.Layout): SnapShots =
    InitialStakeSnapshots.seed(trigger, EraNes.InEra(ShelleyBasedEra.SConway, state(layout))) match
      case i: EraNes.InEra[e] => i.nes.es.snapshots

  test("the fixture's mark holds stake, its set and go none") {
    assertNotEquals(stake, SnapShot.empty)
  }

  test("an era entered at epoch 0 seeds go = set = mark") {
    assertEquals(
      seeded(ForkTrigger.AtEpoch(0), node11_2),
      SnapShots(stake, stake, stake, Coin.zero, node11_2)
    )
  }

  test("an era entered at epoch 1 seeds set = mark only") {
    assertEquals(
      seeded(ForkTrigger.AtEpoch(1), node11_2),
      SnapShots(stake, stake, SnapShot.empty, Coin.zero, node11_2)
    )
  }

  test("an era entered at a later epoch or by version is left as the ledger leaves it") {
    Vector(ForkTrigger.AtEpoch(2), ForkTrigger.AtEpoch(10), ForkTrigger.AtVersion(9)).foreach(t =>
      assertEquals(seeded(t, node11_2), state(node11_2).es.snapshots, t.toString)
    )
  }

  test("the 11.1 and Leios layouts are never seeded here") {
    val leios = SnapShots.emptyOf(xyz.kd5ujc.scarab.protocol.StateLayout.Leios).layout
    Vector(SnapShots.Layout.Node11_1, leios).foreach(layout =>
      assertEquals(seeded(ForkTrigger.AtEpoch(0), layout), state(layout).es.snapshots)
    )
  }
