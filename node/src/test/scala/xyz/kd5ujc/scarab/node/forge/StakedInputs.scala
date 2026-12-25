// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold as Leader
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, Nonce, PoolDistribution}

extension (inputs: EpochInputs.type)
  /** The inputs of a pool that holds `stake` of `total`. */
  private[forge] def staked(
      geometry: EpochGeometry,
      epoch: BigInt,
      nonce: Nonce,
      stake: BigInt,
      total: BigInt,
      activeSlotsCoeff: Leader.Fraction,
      vrf: Bytes
  ): EpochInputs =
    inputs.of(
      geometry,
      epoch,
      nonce,
      PoolDistribution.Stake(Rational(stake, total), stake),
      total,
      activeSlotsCoeff,
      vrf
    )
