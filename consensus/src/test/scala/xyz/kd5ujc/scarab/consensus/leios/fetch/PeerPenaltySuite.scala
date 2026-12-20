// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.syntax.all.*
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import FetchTimes.at

/** `Test/Consensus/Leios/LeiosFetch/PeerPenalty.hs` of ouroboros-consensus ee9649b0, and the
  * score's limits.
  */
class PeerPenaltySuite extends ScalaCheckSuite:
  private val one = PeerPenalty.Clear.charge(at(0))

  private def charged(times: Int, from: PeerPenalty = PeerPenalty.Clear): PeerPenalty =
    (1 to times).foldLeft(from)((penalty, _) => penalty.charge(at(0)))

  test("empty evidence stays unpenalized") {
    assertEquals(PeerPenalty.Clear.effectiveScore(at(1000000)), Score.zero)
    assertEquals(PeerPenalty.Clear.snapshot, PenaltySnapshot(Score.zero, None))
  }

  test("isolated stall is forgiven at its inclusive ten-minute boundary") {
    assert(one.effectiveScore(at(BigDecimal("599.999"))).toDouble > 0.5)
    assertEquals(one.effectiveScore(at(600)), Score.zero)
    assertEquals(one.effectiveScore(at(BigDecimal("600.001"))), Score.zero)
    // Even repeated queries do not renew the baseline.
    assertEquals(
      List(0, 300, 600).map(s => one.effectiveScore(at(s))),
      List(one.effectiveScore(at(0)), one.effectiveScore(at(300)), Score.zero)
    )
    assertEquals(one.snapshot.savedAt, Some(at(0)))
  }

  test("accumulated evidence takes longer to forgive") {
    val eight = charged(8)
    assertEquals(eight.effectiveScore(at(600)).toDouble, 4.0)
    assertEquals(eight.effectiveScore(at(1200)).toDouble, 2.0)
    assertEquals(eight.effectiveScore(at(1800)).toDouble, 1.0)
    assertEquals(eight.effectiveScore(at(2400)), Score.zero)
  }

  test("fresh charge ages old evidence before adding one") {
    val next = one.charge(at(0)).charge(at(600))
    assertEquals(next.snapshot.savedScore.toDouble, 2.0)
    assertEquals(next.snapshot.savedAt, Some(at(600)))
    val afterForgiveness = one.charge(at(600))
    assertEquals(afterForgiveness.snapshot.savedScore.toDouble, 1.0)
    assert(afterForgiveness.effectiveScore(at(1199)) > Score.zero)
    assertEquals(afterForgiveness.effectiveScore(at(1200)), Score.zero)
  }

  test("stale reads cannot amplify and stale charges cannot rewind") {
    val first = PeerPenalty.Clear.charge(at(100))
    val stale = first.charge(at(50))
    assertEquals(first.effectiveScore(at(0)).toDouble, 1.0)
    assertEquals(stale.snapshot.savedScore.toDouble, 2.0)
    assertEquals(stale.snapshot.savedAt, Some(at(100)))
    assertEquals(stale.effectiveScore(at(700)).toDouble, 1.0)
  }

  test("continued repeated stalls retain evidence") {
    val persistent =
      (0 to 20).foldLeft(PeerPenalty.Clear)((penalty: PeerPenalty, n) => penalty.charge(at(n * 60)))
    assert(persistent.effectiveScore(at(1200)).toDouble > 10)
  }

  property("arbitrary charge times keep evidence finite and its baseline monotone") {
    Prop.forAll(Gen.choose(0, 100).flatMap(Gen.listOfN(_, Gen.choose(0, 100000)))) { times =>
      val states =
        times.scanLeft(PeerPenalty.Clear: PeerPenalty)((penalty, t) => penalty.charge(at(t)))
      val snapshots = states.drop(1).map(_.snapshot)
      snapshots.foreach { s =>
        val value = s.savedScore.toDouble
        assert(value >= 1 && value <= times.length && value.isFinite, value.toString)
      }
      val baselines = snapshots.flatMap(_.savedAt)
      assertEquals(baselines.length, snapshots.length)
      assert(baselines.zip(baselines.drop(1)).forall((a, b) => a <= b))
      assert(states.forall(s => s.effectiveScore(at(50000)) <= s.snapshot.savedScore))
    }
  }

  // `fromIntegral (maxBound :: Word32)`: the score itself never wraps or becomes infinite.
  test("a charge is capped at the largest Word32, and an old score ages to nothing") {
    val full = PeerPenalty.Charged(Score.greatest, at(0))
    assertEquals(Score.greatest.toDouble, 4294967295.0)
    assertEquals(full.charge(at(0)), full)
    assertEquals(full.charge(at(600)).snapshot.savedScore.toDouble, 2147483648.5)
    assertEquals(full.effectiveScore(at(BigDecimal(10).pow(30))), Score.zero)
  }

  // 2 ** (-1 / 600), 2 ** (-599.999 / 600) and 2 ** (-200 / 600), correctly rounded.
  test("ageing is one power of two of the exact elapsed seconds") {
    assertEquals(one.effectiveScore(at(1)).toDouble, 0.9988454217380301)
    assertEquals(one.effectiveScore(at(BigDecimal("599.999"))).toDouble, 0.5000005776229841)
    assertEquals(one.effectiveScore(at(200)).toDouble, 0.7937005259840998)
  }
