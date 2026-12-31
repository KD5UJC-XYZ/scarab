// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.ledger.EpochGeometry
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}
import xyz.kd5ujc.scarab.protocol.Era

/** What a ledger still in Byron forecasts for a slot, as the hard-fork combinator has it
  * (`oneForecast`, `HardFork/Combinator/Ledger.hs:499-562`, ouroboros-consensus 82ecba32): the era
  * a header of the slot has to be of, and how far the forecast reaches. Only the ledger decides it.
  */
enum ByronForecast:
  /** The slot is in Byron as far as the ledger knows: Shelley has no known start, or a later one.
    *
    * @param bound
    *   exclusive: `2k` slots past the slot after the ledger's last one, which is 0 at the origin
    *   (`ledgerViewForecastAt`, `Byron/Ledger/Ledger.hs:297-320`, ouroboros-consensus 82ecba32)
    */
  case InByron(epoch: BigInt, bound: BigInt)

  /** The slot is in Shelley, which starts at the known epoch `first`.
    *
    * @param bound
    *   exclusive: Shelley's stability window past its first slot
    *   (`crossEraForecastByronToShelleyWrapper`, `Cardano/CanHardFork.hs:421-470`,
    *   ouroboros-consensus 82ecba32)
    * @param geometry
    *   resolved for `first`
    */
  case InShelley(epoch: BigInt, bound: BigInt, first: BigInt, geometry: EpochGeometry)

  def epoch: BigInt
  def bound: BigInt

  /** The era of the forecast's ledger view. */
  def era: Era = this match
    case _: InByron   => Era.Byron
    case _: InShelley => Era.Shelley

object ByronForecast:
  def at(
      geometry: EpochGeometry,
      byron: ByronRules.Config,
      ledger: ByronLedgerState,
      slot: BigInt
  ): ByronForecast =
    byron.configuredShelleyEpoch
      .orElse(ByronLedger.transition(byron.ledger, ledger))
      .map(first => (first, geometry.resolved(first)))
      .collect {
        case (first, resolved) if slot >= resolved.firstSlot(first) =>
          InShelley(
            resolved.epochOf(slot),
            resolved.firstSlot(first) + resolved.stabilityWindow.toBigInt,
            first,
            resolved
          )
      }
      .getOrElse(
        InByron(
          slot / byron.ledger.epochSlots,
          ledger.lastSlot + 1 + 2 * byron.ledger.genesis.securityParam
        )
      )
