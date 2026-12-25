// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import scala.collection.immutable.SortedMap
import cats.Eq
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.crypto.vrf.PraosLeaderThreshold as Leader
import xyz.kd5ujc.scarab.ledger.{EpochGeometry, GenDelegPair, Nonce, PoolDistribution}
import xyz.kd5ujc.scarab.ledger.state.{FutureGenDeleg, Genesis, KeyHash, PositiveUnitInterval}
import xyz.kd5ujc.scarab.node.read.EraRead
import xyz.kd5ujc.scarab.consensus.TPraos

/** The inputs of the leader check of every slot of one epoch (#1101): the epoch and its slots, the
  * epoch nonce, the pool's stake and the total of the distribution that elects the epoch's leaders,
  * the active-slot coefficient and the pool's VRF key, by its verification key.
  * [[Leadership.check]] of a slot of the epoch reads these and the evaluations of that key, and
  * nothing else, so two equal values decide every slot alike. The signing key is not among them: an
  * evaluation borrows it from the credentials in force, if their key is the one named
  * ([[Leadership.Keys]], #1418).
  *
  * They are compared by value, as the first parameter list: the coefficient as an exact fraction.
  * The second list holds the coefficient the check takes, which has no equality of its own;
  * [[EpochInputs.of]] makes both lists from the same coefficient, so they cannot disagree.
  *
  * @param end
  *   The first slot of the next epoch.
  */
final case class EpochInputs private (
    geometry: EpochGeometry,
    epoch: BigInt,
    first: BigInt,
    end: BigInt,
    nonce: Nonce,
    stake: PoolDistribution.Stake,
    total: BigInt,
    activeSlots: Rational,
    vrf: Bytes,
    election: EpochInputs.Election
)(val activeSlotsCoeff: Leader.Fraction)

object EpochInputs:
  /** The genesis delegations in the forecast. A future delegation takes effect at its own slot,
    * even when the tip and epoch used to cache the forecast are the same.
    */
  final case class Overlay(
      d: Rational,
      active: PositiveUnitInterval,
      current: SortedMap[KeyHash[Genesis], GenDelegPair],
      future: SortedMap[FutureGenDeleg, GenDelegPair]
  ):
    def at(first: BigInt, slot: BigInt): OverlaySlot =
      if !TPraos.isOverlaySlot(first, d, slot) then OverlaySlot.Stake
      else
        val delegations = EraRead.genDelegsAt(current, future, slot)
        TPraos
          .overlayOwner(first, delegations.keys.toVector.sortBy(_.hex), d, active, slot)
          .flatMap(delegations.get)
          .fold[OverlaySlot](OverlaySlot.Inactive)(OverlaySlot.Active(_))

    /** The number of stake slots and the number of active overlay slots belonging to the issuer.
      * Overlay positions count from zero and rotate across ordered genesis keys. Split at
      * delegation changes so a delegate's expected slots reflect its effective interval.
      */
    def counts(first: BigInt, end: BigInt, issuer: Bytes): (BigInt, BigInt) =
      val slots = end - first
      if d.numerator == 0 then (slots, 0)
      else
        def position(slot: BigInt) = (Rational(slot - first) * d).ceil
        val stride = Rational(active.denominator, active.numerator).floor
        val changes = future.keysIterator
          .map(_.slot.toBigInt)
          .filter(s => first < s && s < end)
          .toVector
          .distinct
        val bounds = first +: changes :+ end
        val led = bounds
          .zip(bounds.drop(1))
          .map { (lo, hi) =>
            val delegations = EraRead.genDelegsAt(current, future, lo)
            val keys = delegations.keys.toVector.sortBy(_.hex)
            keys.zipWithIndex.collect {
              case (key, index) if delegations(key).delegate == issuer =>
                val period = stride * keys.size
                val offset = stride * index
                def before(slot: BigInt): BigInt = (position(slot) + period - 1 - offset) / period
                before(hi) - before(lo)
            }.sum
          }
          .sum
        (slots - position(end), led)

  enum OverlaySlot:
    case Stake, Inactive
    case Active(delegation: GenDelegPair)

  enum Election:
    case Praos
    case Transitional(issuer: Bytes, overlay: Overlay)

  /** The inputs of `epoch`, whose slots `geometry` places. */
  def of(
      geometry: EpochGeometry,
      epoch: BigInt,
      nonce: Nonce,
      stake: PoolDistribution.Stake,
      total: BigInt,
      activeSlotsCoeff: Leader.Fraction,
      vrf: Bytes,
      election: Election = Election.Praos
  ): EpochInputs =
    new EpochInputs(
      geometry,
      epoch,
      geometry.firstSlot(epoch),
      geometry.firstSlot(epoch + 1),
      nonce,
      stake,
      total,
      Rational(activeSlotsCoeff.numerator, activeSlotsCoeff.denominator),
      vrf,
      election
    )(activeSlotsCoeff)

  given Eq[EpochInputs] = Eq.fromUniversalEquals
