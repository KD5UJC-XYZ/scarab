// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.read

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.state.*

/** The leader check's pools take their total from the ledger's distribution. */
class LeaderPoolsSuite extends FunSuite:
  private def ok[A](r: Either[Any, A]): A = r.fold(e => fail(s"$e"), identity)

  private val pool = ok(KeyHash.fromBytes[StakePool](Bytes(Vector.fill(28)(1.toByte))))
  private val vrf = ok(VRFVerKeyHash.fromBytes(Bytes(Vector.fill(32)(2.toByte))))

  private def total(active: NonZero[Coin]): BigInt =
    val wrapped = IndividualPoolStake(Rational.zero, CompactCoin.zero, vrf, None)
    EraRead.leaderPools(PoolDistr(Sorted.map(List(pool -> wrapped)), active)).total

  test("the total is the ledger's, also where the pools' compact stakes wrap to 0") {
    val active = BigInt(2).pow(64)
    assertEquals(total(ok(NonZero.from(Coin(active)))), active)
    assertEquals(total(Coin.oneNonZero), BigInt(1))
  }
