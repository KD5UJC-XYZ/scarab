// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, Globals}
import xyz.kd5ujc.scarab.ledger.state.*

/** What the header rules read of the ledger state of one Shelley-based era `E` to forecast a ledger
  * view from it.
  */
trait LedgerForecast[E <: EraTag]:
  def era: ShelleyBasedEra[E]

  /** The epoch the ledger state is in. */
  def epoch: EpochNo

  /** The protocol parameters in force, with every field the node holds: the mirror's parameters
    * have zero in the fields the era has no place for (`GovState.curPParams`).
    */
  def params: flat.ProtocolParams

  /** The pool distribution of the leader check: the one in force this epoch (`nesPd`), or the one
    * the next boundary puts in force (the newest snapshot, `mark`).
    */
  def leaderPools(nextEpoch: Boolean): flat.PoolDistribution

  /** The protocol parameters of the ledger view forecast to `slot`: those in force, or in the next
    * epoch the ones TICKF puts in force there ([[EraLedger.nextEpochParamsAt]]).
    */
  def forecastParams(globals: Globals, slot: BigInt): flat.ProtocolParams

  /** The protocol major version of the definite parameter update the next boundary adopts: what the
    * hard-fork combinator reads of the state (`ShelleyHFC.hs:222`, ouroboros-consensus 82ecba32).
    */
  def definiteUpdateMajor: Option[BigInt]

  /** The genesis delegations in force at `slot`: the current ones with those that fall due by then
    * applied, in the order of their slot and key (`LedgerView` of TPraos).
    */
  def genDelegsAt(slot: BigInt): Map[Bytes, flat.GenDelegPair]

/** The forecast of a `NewEpochState`, by its fields. */
trait MirrorForecast[E <: EraTag] extends LedgerForecast[E]:
  def state: NewEpochState[E]

  private given ShelleyBasedEra[E] = era

  private def ls: LedgerState[E] = state.es.ls

  def epoch: EpochNo = state.epoch

  def params: flat.ProtocolParams = EraLedger.curPParams(ls.utxo.gov)

  def leaderPools(nextEpoch: Boolean): flat.PoolDistribution =
    (if nextEpoch then MirrorForecast.leaderPools(PoolDistr.of(state.es.snapshots.mark))
     else MirrorForecast.leaderPools(state.pd))

  def forecastParams(globals: Globals, slot: BigInt): flat.ProtocolParams =
    EraLedger
      .nextEpochParamsAt(globals, epoch, params, EraLedger.futurePParams(ls.utxo.gov), slot)
      .getOrElse(params)

  def definiteUpdateMajor: Option[BigInt] =
    EraLedger.futurePParams(ls.utxo.gov).definite.map(_.protocolMajor)

  def genDelegsAt(slot: BigInt): Map[Bytes, flat.GenDelegPair] =
    MirrorForecast.genDelegsAt(EraLedger.genDelegs(ls), EraLedger.futureGenDelegs(ls), slot)

object MirrorForecast:
  /** The pool distribution of the leader check from a snapshot's pool distribution
    * (`calculatePoolDistr`): each pool's share, stake and VRF key hash, and its total.
    */
  def leaderPools(pd: PoolDistr): flat.PoolDistribution =
    flat.PoolDistribution(
      pd.distribution.iterator
        .map((id, p) => id.bytes -> flat.PoolDistribution.Stake(p.stake, p.totalPoolStake.toBigInt))
        .toMap,
      pd.distribution.iterator.map((id, p) => id.bytes -> p.vrf.bytes).toMap,
      pd.totalActiveStake
    )

  /** The genesis delegations at `slot` of a certificate state (any era's): `FutureGenDeleg` s are
    * ordered by slot and key, which is the order they are applied in.
    */
  def genDelegsAt(
      current: SortedMap[KeyHash[Genesis], flat.GenDelegPair],
      future: SortedMap[FutureGenDeleg, flat.GenDelegPair],
      slot: BigInt
  ): Map[Bytes, flat.GenDelegPair] =
    val base = current.iterator.map((k, p) => k.bytes -> p).toMap
    future.iterator
      .takeWhile((f, _) => f.slot.toBigInt <= slot)
      .foldLeft(base)((m, entry) => m.updated(entry._1.genKeyHash.bytes, entry._2))
