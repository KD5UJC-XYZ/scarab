// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.Temporal
import cats.syntax.all.*
import fs2.Stream
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.node.read.{ChainRead, InEra, Read}

/** What the reference's `LedgerMetrics` line says of the ledger state at the chain's tip
  * (cardano-node 11.1.3 `Cardano/Node/Tracing/Tracers/LedgerMetrics.hs`).
  *
  * @param slot
  *   the slot by the node's clock, not the tip's
  * @param utxoSize
  *   the unspent outputs; 0 while the chain is in Byron, whose ledger has no table to count
  * @param delegMapSize
  *   the credentials that delegate to a registered pool (`ledgerDelegMapSize`)
  * @param chainDensity
  *   the blocks per slot of the volatile chain ([[LedgerMetrics.density]])
  */
final case class LedgerMetrics(
    slot: BigInt,
    utxoSize: Long,
    delegMapSize: Int,
    chainDensity: Double
)

object LedgerMetrics:
  /** How long after a slot's start the reference reads the ledger, the delay its benchmarks found
    * to disturb forging and diffusion least (`Note [Interval]`).
    */
  val AfterOnset: FiniteDuration = 700.millis

  /** The figures of `chain`'s tip at `slot`, or why its ledger state could not be read. */
  def of[S](slot: BigInt, chain: VolatileChain[S])(using read: ChainRead[S]): Read[LedgerMetrics] =
    chain.state
      .ledger(chain.tipRef)
      .map(_.fold((0L, 0)) { case InEra.Of(_, l) => (l.utxo.count, l.delegationCount) })
      .map((utxo, delegations) => LedgerMetrics(slot, utxo, delegations, density(chain)))

  /** `fragmentChainDensity` (cardano-node 11.1.3 `Tracers/ChainDB.hs` 2800-2822): the blocks after
    * the oldest volatile one per slot since it, 0 for none. A boundary block, whose number is 0 at
    * genesis, does not add to them.
    */
  def density[S](chain: VolatileChain[S]): Double =
    (chain.blocks.headOption, chain.blocks.lastOption).tupled.fold(0.0) {
      case ((oldest, _), (newest, _)) =>
        val slots = newest.slot - oldest.slot
        if slots.signum <= 0 then 0.0
        else ((newest.blockNo - oldest.blockNo.max(1)).toDouble / slots.toDouble).max(0.0)
    }

  /** `figure` of each slot `time` publishes, [[AfterOnset]] after it; of the slots that begin
    * before the previous one's figure is taken only the last has its own, and a slot published
    * again, as after the wall clock moved back within the permitted rewind, has none, as the
    * reference waits for a slot other than the last it read (`startLedgerMetricsTracer`,
    * cardano-node 938cba99 `LedgerMetrics.hs` 60-81).
    */
  def perSlot[F[_], A](time: BlockchainTime[F])(figure: BigInt => F[A])(using
      F: Temporal[F]
  ): Stream[F, A] =
    time.published.unNone.changes.evalMap(slot => F.sleep(AfterOnset) *> figure(slot))
