// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The order in which the decision walks the focused points ([[FetchDecision.priorityTiers]]). */
class PriorityTiersSuite extends munit.FunSuite:
  private def eb(c: Char): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(c.toByte)))
  private def point(slot: Long, c: Char): EbPoint = EbPoint(Word64.fromUnsigned(slot), eb(c))

  /** At `current`, with a window of ten slots. */
  private def horizon(current: Long): Option[LeiosVotingHorizon] =
    Some(LeiosVotingHorizon(Word64.fromUnsigned(current), Word64.fromUnsigned(10)))

  /** Offers of one endorser block at `slots`, the payload the slot: a certified focus at the slots
    * of `certified`, an announced one at the others.
    */
  private def ranked(certified: Set[Long], slots: Long*): Vector[(EbPoint, ElectionFocus, Long)] =
    slots.toVector.map { a =>
      val p = point(a, 'x')
      val focus =
        if certified(a) then ElectionFocus.Certified(p.hash) else ElectionFocus.Announced(p.hash)
      (p, focus, a)
    }

  test("consensus voting tiers precede freshest stale work") {
    val offers = ranked(Set.empty, 0, 105, 90, 50, 100, 89, 101, 95)
    assertEquals(
      FetchDecision.priorityTiers(horizon(100), offers),
      (Vector.empty[Long], Vector[Long](90, 95, 100, 101, 105), Vector[Long](89, 50, 0))
    )
    // with the horizon unknown, everything is worth voting on, oldest first
    assertEquals(
      FetchDecision.priorityTiers(None, offers),
      (Vector.empty[Long], Vector[Long](0, 50, 89, 90, 95, 100, 101, 105), Vector.empty[Long])
    )
  }

  test("certified points precede both other tiers, oldest first") {
    assertEquals(
      FetchDecision
        .priorityTiers(
          horizon(100),
          ranked(Set(100, 0, 95), 0, 105, 90, 50, 100, 89, 101, 95)
        ),
      (Vector[Long](0, 95, 100), Vector[Long](90, 101, 105), Vector[Long](89, 50))
    )
  }

  test("certified points precede other points while syncing") {
    assertEquals(
      FetchDecision.priorityTiers(None, ranked(Set(50, 95), 100, 95, 90, 50, 0)),
      (Vector[Long](50, 95), Vector[Long](0, 90, 100), Vector.empty[Long])
    )
  }

  test("priority window arithmetic does not wrap at the maximum slot") {
    val last = Word64.fromUnsigned(-1L)
    assertEquals(
      FetchDecision.priorityTiers(
        Some(LeiosVotingHorizon(last, last)),
        Vector((EbPoint(last, eb('x')), ElectionFocus.Announced(eb('x')), ()))
      ),
      (Vector.empty[Unit], Vector(()), Vector.empty[Unit])
    )
  }

  test("offers of one slot keep their order in every tier") {
    def at(s: Long, c: Char, certified: Boolean): (EbPoint, ElectionFocus, Char) =
      val focus =
        if certified then ElectionFocus.Certified(eb(c)) else ElectionFocus.Announced(eb(c))
      (point(s, c), focus, c)
    val offers = Vector(
      at(5, 'f', certified = false),
      at(5, 'e', certified = false),
      at(95, 'd', certified = false),
      at(95, 'c', certified = false),
      at(7, 'b', certified = true),
      at(7, 'a', certified = true)
    )
    assertEquals(
      FetchDecision.priorityTiers(horizon(100), offers),
      (Vector('b', 'a'), Vector('d', 'c'), Vector('f', 'e'))
    )
  }
