// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.state.{Coin, NonZero}

/** Stake and VRF key of each pool for the leader schedule of one epoch.
  *
  * @param activeStake
  *   the total the ledger holds with them (`pdTotalActiveStake`, `State/PoolDistr.hs:98-104`,
  *   cardano-ledger f649f975), which the ledger takes a pool's share of. It is one lovelace when no
  *   stake is active (`sumAllActiveStake`, `State/Stake.hs:156-159`), and not the sum of `stake`,
  *   whose compact amounts can wrap
  */
final case class PoolDistribution(
    stake: Map[Bytes, PoolDistribution.Stake],
    vrf: Map[Bytes, Bytes],
    activeStake: NonZero[Coin]
):
  val total: BigInt = activeStake.value.value

object PoolDistribution:
  /** One pool's stake: the share of the total that elects it (`individualPoolStake`,
    * `State/PoolDistr.hs:54-62`, cardano-ledger f649f975), and the amount, which is for reports.
    * The two are apart because the amount is a compact coin, which can wrap, and the share is not
    * taken of it.
    */
  final case class Stake(share: Rational, amount: BigInt)
  object Stake:
    /** The stake of a pool the distribution does not have. */
    val none: Stake = Stake(Rational.zero, 0)

  /** No pool and no active stake (`def`, `State/PoolDistr.hs:108-109`, cardano-ledger f649f975). */
  val empty: PoolDistribution = PoolDistribution(Map.empty, Map.empty, Coin.oneNonZero)
