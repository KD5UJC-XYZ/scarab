// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.read

import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.consensus.MirrorForecast
import xyz.kd5ujc.scarab.ledger.PoolDistribution
import xyz.kd5ujc.scarab.ledger.state.*

/** The leader check's pools take each share and the total from the ledger's distribution. */
class LeaderPoolsSuite extends FunSuite:
  private def ok[A](r: Either[Any, A]): A = r.fold(e => fail(s"$e"), identity)

  private val pool = ok(KeyHash.fromBytes[StakePool](Bytes(Vector.fill(28)(1.toByte))))
  private val vrf = ok(VRFVerKeyHash.fromBytes(Bytes(Vector.fill(32)(2.toByte))))

  test("the share and the total are the ledger's, and not worked out from the amounts") {
    val active = BigInt(2).pow(64)
    val share = Rational(1, 2)
    val held = IndividualPoolStake(share, CompactCoin.zero, vrf, None)
    val pools = MirrorForecast.leaderPools(
      PoolDistr(Sorted.map(List(pool -> held)), ok(NonZero.from(Coin(active))))
    )
    assertEquals(pools.total, active)
    assertEquals(pools.stake, Map(pool.bytes -> PoolDistribution.Stake(share, 0)))
    assertEquals(MirrorForecast.leaderPools(PoolDistr.empty).total, BigInt(1))
  }
