// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import munit.FunSuite

/** Byron's sums at the ends of its machine words. The two version steps are the released ledger's
  * in `fixtures/reference/byron-mempool-payload` too, which `ledger-engine` replays.
  */
class ByronWordsSuite extends FunSuite:
  private def pow(n: Int): BigInt = BigInt(1) << n

  test("the parameters made of k wrap at 64 bits") {
    assertEquals(ByronWords.slotSecurityParam(2160), BigInt(4320))
    assertEquals(ByronWords.slotSecurityParam(pow(63) - 1), pow(64) - 2)
    assertEquals(ByronWords.slotSecurityParam(pow(63) + 1), BigInt(2))
    assertEquals(ByronWords.updateStabilityParam(2160), BigInt(8640))
    assertEquals(ByronWords.updateStabilityParam(pow(62)), BigInt(0))
  }

  test("a slot count added to a slot stops at the greatest slot, and the next slot wraps") {
    assertEquals(ByronWords.addSlotCount(4, 25), BigInt(29))
    assertEquals(ByronWords.addSlotCount(4, pow(64) - 5), pow(64) - 1)
    assertEquals(ByronWords.addSlotCount(4, pow(64) - 4), pow(64) - 1)
    assertEquals(ByronWords.nextSlot(25), BigInt(26))
    assertEquals(ByronWords.nextSlot(pow(64) - 1), BigInt(0))
  }

  test("the slot from which an update can take effect wraps, as consensus adds it") {
    assertEquals(ByronWords.addSlots(8, 10), BigInt(18))
    assertEquals(ByronWords.addSlots(8, pow(64) - 6), BigInt(2))
    val shelley = ByronVersion.from(2, 0, 0).fold(e => fail(e.message), identity)
    val stable = CandidateUpdate(pow(64) - 6, shelley, ByronTestKit.params)
    val config = ByronLedger.Config(ByronTestKit.genesis(Nil, Nil), requiresNetworkMagic = true)
    val state = ByronLedger.initial(config).fold(e => fail(e.toString), identity)
    val after = state.copy(
      lastSlot = pow(64) - 1,
      update = state.update.copy(candidates = Vector(stable))
    )
    assertEquals(ByronLedger.transition(2, 20, 2, after), Some(BigInt(1)))
  }

  test("the version steps wrap at 16 and 32 bits") {
    assertEquals(ByronWords.scriptVersionDiff(1, 0), BigInt(1))
    assertEquals(ByronWords.scriptVersionDiff(0, pow(16) - 1), BigInt(1))
    assertEquals(ByronWords.scriptVersionDiff(0, 1), pow(16) - 1)
    assertEquals(ByronWords.nextSoftwareVersion(1), BigInt(2))
    assertEquals(ByronWords.nextSoftwareVersion(pow(32) - 1), BigInt(0))
  }
