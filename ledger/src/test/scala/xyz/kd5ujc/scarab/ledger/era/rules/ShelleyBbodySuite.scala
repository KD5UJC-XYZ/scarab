// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.rules

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational

/** Shelley's functions of BBODY on their own ([[ShelleyBbody]]): the overlay schedule's slots
  * (`isOverlaySlot`). The rest is held where the era runs use it: a block counted for its issuer,
  * once each and not on an overlay slot (`incrBlocks`), in `DijkstraBbodySuite` and
  * `ConwayBlockRunSuite`, and on the captured blocks of Shelley, Allegra and Mary in the node's
  * `PreAlonzoBbodySuite`; a block in an overlay slot of a nonzero stored decentralisation, not
  * counted by Alonzo's run at version 7 and counted by Babbage's at 6, in the node's
  * `AlonzoBbodySuite` and `BabbageBbodySuite`; the decentralisation parameter each era's `ppDG`
  * reads in `AlonzoPParamsSuite`, `BabbagePParamsSuite` and `ShelleyPParamsSuite`; the body's
  * commitment and the block's execution units (`validateExUnits`, every transaction's summed, the
  * limit point-wise) in `DijkstraBbodySuite`, `ConwayBbodySuite` and the node's
  * `PreConwayBbodySuite`.
  */
class ShelleyBbodySuite extends FunSuite:
  test("isOverlaySlot is the reference's: the slots of the schedule spread over the epoch") {
    // d = 1/5: one slot in five, the first of each five
    val overlay = (0 until 20).filter(i => ShelleyBbody.isOverlaySlot(0, Rational(1, 5), i))
    assertEquals(overlay, Vector(0, 5, 10, 15))
    assert((0 until 100).forall(i => !ShelleyBbody.isOverlaySlot(0, Rational.zero, i)))
    assert((0 until 100).forall(i => ShelleyBbody.isOverlaySlot(0, Rational(1), i)))
    // with d = 1/2 the slots at an even offset of the epoch are the overlay's, wherever it starts
    val first = BigInt(5000)
    assertEquals(
      (0 until 6).filter(i => ShelleyBbody.isOverlaySlot(first, Rational(1, 2), first + i)),
      Vector(0, 2, 4)
    )
  }
