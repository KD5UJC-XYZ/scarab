// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import org.scalacheck.Prop.*

/** The reference's properties of the controller's step
  * (`Test/Consensus/Leios/AdaptiveEndorsements.hs`, ouroboros-consensus d6856cd1), whole, on the
  * same configuration.
  */
class LeiosAdaptiveEndorsementsPropertySuite extends ScalaCheckSuite:
  private val config = LeiosAdaptiveEndorsements.Config.default
  private def step(missed: Boolean)(scale: Double): Double =
    LeiosAdaptiveEndorsements.step(config, missed, scale)

  property("scale stays within its bounds") {
    forAll(Gen.listOf(Gen.oneOf(true, false))) { misses =>
      val scales = misses.scanLeft(1.0)((s, missed) => step(missed)(s))
      Prop.all(scales.map(s => Prop(s >= config.minScale && s <= 1) :| s.toString)*)
    }
  }

  property("quorums made keep the full capacity") {
    forAll(Gen.posNum[Int]) { n =>
      Iterator.iterate(1.0)(step(missed = false)).drop(n).next() == 1.0
    }
  }

  test("persistent misses sink to the minimum") {
    assertEquals(Iterator.iterate(1.0)(step(missed = true)).drop(100).next(), config.minScale)
  }

  // one miss takes `(1 - decrease) / increase` quorums made to undo, and one more for rounding
  test("a miss cuts and quorums made recover") {
    val cut = step(missed = true)(1.0)
    val steps = math.ceil((1 - config.decrease) / config.increase).toInt
    val recovered = Iterator.iterate(cut)(step(missed = false)).drop(steps + 1).next()
    assert(cut < 1, (cut, recovered).toString)
    assertEquals(recovered, 1.0)
  }
