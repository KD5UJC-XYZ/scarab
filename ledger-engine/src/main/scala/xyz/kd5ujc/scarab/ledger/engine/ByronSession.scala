// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.engine

import xyz.kd5ujc.scarab.codec.WordedError
import xyz.kd5ujc.scarab.ledger.byron.{ByronLedger, ByronLedgerState}
import xyz.kd5ujc.scarab.ledger.state.SlotNo

/** What Byron's rules read besides the state and the slot, made by [[ByronContext.of]].
  *
  * No address is asset-locked (`tcAssetLockedSrcAddrs`, `UTxO/UTxOConfiguration.hs`, cardano-ledger
  * f649f975), as cardano-node configures its ledger: one configured otherwise refuses payments from
  * the addresses it locks.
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

  /** A protocol magic that is no `Word32` (`ProtocolMagicId`, `Cardano/Crypto/ProtocolMagic.hs`,
    * cardano-ledger f649f975). A genesis file's is narrowed to one when it is read.
    */
  case ProtocolMagic(magic: Long)

  /** A security parameter that is no `Word64` (`BlockCount`, `Common/BlockCount.hs`, cardano-ledger
    * f649f975).
    */
  case SecurityParameter(k: BigInt)

  def message: String = this match
    case ProtocolMagic(magic) => s"the protocol magic $magic is outside 32 bits"
    case SecurityParameter(k) => s"the security parameter $k is outside 64 bits"
    case EmptyEpochs          => "an epoch has no slots"
    case GenesisKeys(count)   => s"$count genesis keys are more than 255"

object ByronContext:
  /** The context of a Byron genesis, one as [[xyz.kd5ujc.scarab.ledger.ByronGenesisFile]] reads it.
    * Of a genesis made by hand only what [[ByronContextError]] names is checked: that each parameter
    * is a value the reference's types hold (a size is a `Natural`, an amount a `Lovelace`) is the
    * caller's to see to.
    */
  def of(config: ByronLedger.Config): Either[ByronContextError, ByronContext] =
    val keys = config.genesisKeys.size
    for
      _ <- word(config.magicId, 32, ByronContextError.ProtocolMagic(config.genesis.protocolMagic))
      _ <- word(config.k, 64, ByronContextError.SecurityParameter(config.k))
      _ <- Either.cond(config.epochSlots > 0, (), ByronContextError.EmptyEpochs)
      _ <- Either.cond(keys <= 255, (), ByronContextError.GenesisKeys(keys))
    yield ByronContext(config)

  private def word(value: BigInt, bits: Int, error: ByronContextError) =
    Either.cond(value >= 0 && value.bitLength <= bits, (), error)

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
    * (`applyChainTick`, `Byron/API/Validation.hs`, cardano-ledger f649f975).
    *
    * Four things cannot be told from the arguments and are the caller's to hold:
    *
    *   - `state` has every unspent output. One left out reads as one that does not exist;
    *   - `state` is as its last block left it and was not ticked since, as a session's own `state`
    *     is. The reference ticks once from the block; two ticks can adopt another update or another
    *     delegation;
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
