// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}
import xyz.kd5ujc.scarab.ledger.state.SlotNo

/** What Byron's rules read besides the state and the slot, made by [[ByronContext.of]].
  *
  * @param config
  *   the genesis, whether addresses carry the network's magic, and the signature verifier
  */
final class ByronContext private[engine] (val config: ByronLedger.Config)

/** Why a configuration of Byron is none the reference judges by. */
enum ByronContextError extends WordedError:
  /** An epoch of no slots, which the reference panics on (`fromSlotNumber`,
    * `Slotting/EpochAndSlotCount.hs`, cardano-ledger f649f975).
    */
  case EmptyEpochs

  /** More genesis keys than the reference's `Word8` counts. It panics on them at the end of an
    * epoch and on a proposal or a vote (`toNumGenKeys`, `Byron/API/Mempool.hs:178-182`,
    * cardano-ledger f649f975); they are refused here for every payload.
    */
  case GenesisKeys(count: Int)

  def message: String = this match
    case EmptyEpochs        => "an epoch has no slots"
    case GenesisKeys(count) => s"$count genesis keys are more than 255"

object ByronContext:
  /** The context of a Byron genesis. */
  def of(config: ByronLedger.Config): Either[ByronContextError, ByronContext] =
    val keys = config.genesis.genesisKeys.toSet.size
    for
      _ <- Either.cond(config.epochSlots > 0, (), ByronContextError.EmptyEpochs)
      _ <- Either.cond(keys <= 255, (), ByronContextError.GenesisKeys(keys))
    yield ByronContext(config)

/** Why a state cannot be ticked to a slot. */
enum ByronSessionError extends WordedError:
  /** The slot is before that of the state's last block. */
  case BeforeState(slot: SlotNo, last: BigInt)

  def message: String = this match
    case BeforeState(slot, last) =>
      s"slot ${slot.toBigInt} is before the state's last slot $last"

/** A Byron ledger state ticked to a slot, with everything the rules read there. Made by
  * [[ByronSession.at]], or by a payload that was accepted ([[ByronVerdict.Accepted]]).
  */
final class ByronSession private[engine] (
    val state: ByronLedgerState,
    val slot: SlotNo,
    val context: ByronContext
):
  private[engine] def after(next: ByronLedgerState): ByronSession =
    ByronSession(next, slot, context)

object ByronSession:
  /** A session at `slot` after the block that left `state`, which is ticked to the slot here
    * (`applyChainTick`, `Byron/API/Validation.hs`, cardano-ledger f649f975): a state that already
    * is ticked to it stays as it is.
    *
    * Four things cannot be told from the arguments and are the caller's to hold:
    *
    *   - `state` has every unspent output. One left out reads as one that does not exist;
    *   - `state` was not ticked to a later slot than `slot`, which its last block's slot does not
    *     say;
    *   - `state` is of the chain that the context's genesis starts;
    *   - `slot` is before the chain leaves Byron.
    */
  def at(
      state: ByronLedgerState,
      slot: SlotNo,
      context: ByronContext
  ): Either[ByronSessionError, ByronSession] =
    Either.cond(
      slot.toBigInt >= state.lastSlot,
      ByronSession(ByronLedger.tick(context.config, state, slot.toBigInt), slot, context),
      ByronSessionError.BeforeState(slot, state.lastSlot)
    )
