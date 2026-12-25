// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.syntax.all.*
import munit.{Assertions, Location}

/** The comparison of two values of the state in a test.
  *
  * munit's `assertEquals` asks the values' own `equals`. A [[RewardSet]] is a sorted set, whose
  * `equals` finds a reward by its type and pool only (`Reward.ordering`), so two reward updates
  * that differ in an amount pass it. The [[Diff]] of a state sees the amounts, as the reference's
  * `Eq` does, and like it takes two likelihoods a constant apart for one. Neither replaces the
  * other.
  */
object StateAssertions:
  /** `obtained` and `expected` have no [[Diff]], or the failure says where it is, and are equal by
    * their own `equals`.
    */
  def assertSame[A](obtained: A, expected: A, clue: => String = "the two values")(using
      diff: Diff[A],
      loc: Location
  ): Unit =
    diff
      .diff(obtained, expected)
      .foreach(d => Assertions.fail(s"$clue differ at ${d.show}"))
    Assertions.assertEquals(obtained, expected, clue)
