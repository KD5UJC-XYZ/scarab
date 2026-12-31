// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus

import xyz.kd5ujc.scarab.ledger.{BlockFailure, Header, LedgerGlobals}
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}

/** How a Shelley-based block meets the chain's Byron prefix, with the configuration and the
  * constants from then on: the epoch the chain enters Shelley is the configured one or, on a public
  * network, the one the Byron ledger's update state decided, and the configuration and the globals
  * are those of the resolved epoch history. Chains that start in Shelley pass through untouched.
  */
enum ShelleyEntry:
  /** The chain is in Shelley already, its first epoch known (or it started there). */
  case Within(config: PraosConfig, globals: LedgerGlobals)

  /** This block is the first of Shelley: the Byron ledger it ends with, the epoch the chain enters
    * Shelley in, and the configuration and constants from then on.
    */
  case Entering(
      first: BigInt,
      ledger: ByronLedgerState,
      config: PraosConfig,
      globals: LedgerGlobals
  )

  def configuration: PraosConfig = this match
    case Within(c, _)         => c
    case Entering(_, _, c, _) => c

  def constants: LedgerGlobals = this match
    case Within(_, g)         => g
    case Entering(_, _, _, g) => g

object ShelleyEntry:
  /** The entry of the chain into Shelley that the Shelley-based block `header` makes.
    *
    * @param firstShelleyEpoch
    *   the first Shelley epoch, once the chain has entered it
    * @param ledger
    *   the Byron ledger, while the chain is in Byron
    */
  def of(
      firstShelleyEpoch: Option[BigInt],
      ledger: Option[ByronLedgerState],
      header: Header.Shelley,
      config: PraosConfig,
      globals: LedgerGlobals,
      rules: Option[ByronRules.Config]
  ): Either[BlockFailure, ShelleyEntry] =
    def resolve(first: BigInt) =
      (config.copy(geometry = config.geometry.resolved(first)), globals.copy(firstEpoch = first))
    firstShelleyEpoch match
      case Some(first) =>
        val (cfg, glob) = resolve(first)
        Right(Within(cfg, glob))
      case None =>
        (rules, ledger) match
          case (Some(r), Some(byron)) =>
            for
              first <- r.configuredShelleyEpoch
                .orElse(ByronLedger.transition(r.ledger, byron))
                .toRight(BlockFailure.TransitionUndecided(header.era))
              (cfg, glob) = resolve(first)
              epoch = cfg.geometry.epochOf(header.slot)
              _ <- Either.cond(
                epoch >= first && byron.lastSlot < cfg.geometry.firstSlot(first),
                (),
                BlockFailure.ShelleyBeforeTransition(epoch, first, byron.lastSlot)
              )
            yield Entering(first, byron, cfg, glob)
          case _ => Right(Within(config, globals))
