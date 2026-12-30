// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import scala.collection.immutable.SortedMap
import cats.Order
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.GenDelegPair
import xyz.kd5ujc.scarab.ledger.state.{FutureGenDeleg, Genesis, KeyHash, SlotNo}

/** The genesis delegations of a forecast (`adoptGenesisDelegs`, `Shelley/Rules/Tick.hs:112-138`,
  * cardano-ledger f649f975).
  */
class MirrorForecastSuite extends FunSuite:
  private given Ordering[FutureGenDeleg] = Order[FutureGenDeleg].toOrdering
  private given Ordering[KeyHash[Genesis]] = Order[KeyHash[Genesis]].toOrdering

  private def bytes(n: Int, size: Int): Bytes = Bytes(Vector.fill(size)(n.toByte))
  private def key(n: Int): KeyHash[Genesis] =
    KeyHash.fromBytes[Genesis](bytes(n, 28)).fold(e => fail(e.toString), identity)
  private def pair(n: Int): GenDelegPair = GenDelegPair(bytes(n, 28), bytes(n, 32))
  private def due(slot: Long, genesis: Int): FutureGenDeleg =
    FutureGenDeleg(SlotNo.fromUnsigned(slot), key(genesis))

  private val current = SortedMap(key(1) -> pair(11), key(2) -> pair(12))
  // the later change of key 1 has the smaller delegate, so that only the slot can decide
  private val future =
    SortedMap(due(10, 1) -> pair(29), due(20, 1) -> pair(21), due(20, 2) -> pair(22))

  private def at(slot: Int): Map[Bytes, GenDelegPair] =
    MirrorForecast.genDelegsAt(current, future, slot)

  test("a change counts from its own slot, and the latest due one of a genesis key is in force") {
    def expected(one: Int, two: Int) = Map(bytes(1, 28) -> pair(one), bytes(2, 28) -> pair(two))
    assertEquals(at(9), expected(11, 12))
    assertEquals(at(10), expected(29, 12))
    assertEquals(at(19), expected(29, 12))
    assertEquals(at(20), expected(21, 22))
  }
