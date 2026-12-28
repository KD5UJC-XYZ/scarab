// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.vrf.{Draft03Prover, PraosLeaderThreshold as Leader}
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, ForgeError, Nonce, PoolDistribution, VrfCert}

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

extension (leadership: Leadership.type)
  /** The Praos check of `slot` of a pool that holds `stake` of `total`. */
  private[forge] def checkStake(
      slot: BigInt,
      epochNonce: Nonce,
      key: Draft03Prover.SigningKey,
      stake: BigInt,
      total: BigInt,
      activeSlotsCoeff: Leader.Fraction
  ): Either[ForgeError, VrfCert] =
    Leader.Fraction
      .checked(stake, total)
      .leftMap(ForgeError.LeaderThreshold(_))
      .flatMap(
        leadership.decide(slot, epochNonce, Leadership.Evaluator.of(key), _, activeSlotsCoeff)
      )
