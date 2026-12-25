// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Bytes

/** Stake and VRF key of each pool for the leader schedule of one epoch. */
final case class PoolDistribution(stake: Map[Bytes, BigInt], vrf: Map[Bytes, Bytes]):
  /** The total active stake, one lovelace when there is none, because it is a denominator
    * (`sumAllActiveStake`, `State/Stake.hs:156-159`, cardano-ledger f649f975).
    */
  lazy val total: BigInt =
    val sum = stake.values.sum
    if sum == 0 then 1 else sum
