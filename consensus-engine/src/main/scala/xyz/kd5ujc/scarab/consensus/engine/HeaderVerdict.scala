// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.engine

import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.consensus.BlockRef
import xyz.kd5ujc.scarab.ledger.{
  ChainError,
  EnvelopeError,
  HeaderDefect,
  HeaderError,
  PraosError,
  ProviderDefect,
  TPraosError
}
import xyz.kd5ujc.scarab.protocol.Era

/** What the reference answers on a header from a ledger, as this build computes it. What this build
  * could not decide is a [[NoVerdict]].
  *
  * One answer is the engine's own: the reference has no forecast for a slot before the ledger's
  * block, and its client asks for none. Such a header's slot is not after its parent's either, so
  * it is refused for the first part of the envelope that is wrong. There is still no verdict where
  * that check needs the successor of a number or a slot that has none ([[WideQuantity]]).
  *
  * A verdict is no better than the ledger given ([[LedgerAnchor]]): the engine cannot tell that a
  * part of it is wrong, and may then refuse a good header.
  */
enum HeaderVerdict:
  /** The header extends the candidate, and `next` is the candidate with it. */
  case Valid(next: Candidate)

  /** The rules refuse the header. */
  case Refused(error: HeaderRefusal)

  /** The bytes do not decode as a header of the era. */
  case Malformed(error: ChainError)

/** Why the reference refuses a header: the first failure, in its order. What is said here of the
  * cases holds for those [[Candidate.extend]] returns; a value made elsewhere can hold any error.
  */
enum HeaderRefusal:
  /** The header's block number is not the one after its parent's. */
  case BlockNumber(actual: BigInt, expected: BigInt)

  /** The header's slot is not after its parent's. */
  case SlotNumber(actual: BigInt, minimum: BigInt)

  /** The header names another block as its parent. */
  case PreviousHash(actual: Option[Bytes], expected: Option[Bytes])

  /** A configured checkpoint, the era, the protocol version or a size. */
  case Envelope(error: EnvelopeError)

  /** The protocol of Shelley to Alonzo. Never a case that tells of this build's own state: those
    * are a [[RuleDefect]].
    */
  case TPraos(error: TPraosError)

  /** The protocol of Babbage and Conway, with the same exception. */
  case Praos(error: PraosError)

/** Why there is no verdict: in no case does it say anything of the header's validity. */
enum NoVerdict:
  /** The engine does not judge headers of the era yet. */
  case EraNotYet(era: Era)

  /** The slot is at or past the horizon, the first slot the anchor's ledger gives no view of. The
    * reference's ChainSync client waits there for its own chain to advance.
    */
  case BeyondForecast(slot: BigInt, horizon: BigInt)

  /** The ledger is not one of a block the candidate keeps. */
  case Anchor(error: AnchorError)

  /** This build's reader reached a limit the reference's decoder does not have. */
  case Unreadable(limit: Cbor.Error)

  /** A cryptographic library failed. */
  case Provider(defect: ProviderDefect)

  /** The reference computes `quantity` in 64 bits, where `value` does not fit: it wraps, or for the
    * two successors has no result.
    */
  case OutOfRange(quantity: WideQuantity, value: BigInt)

  /** The rules of this build ended without an answer. */
  case Defect(cause: RuleDefect)

  /** The reader, the ledger or the rules threw, an exhausted stack included. */
  case Thrown(cause: Throwable)

/** Why a ledger is not one to judge a candidate's headers from. */
enum AnchorError:
  /** The candidate does not keep the block, with this slot, hash and number. */
  case NotKept(block: Option[BlockRef])

  /** The ledger is in another era than the block it is said to be the state after. */
  case OtherEra(ledger: Era, block: Era)

  /** The ledger is in a later epoch than its block. It can be in an earlier one: the first block
    * after an epoch without blocks leaves it behind (`Shelley/Rules/NewEpoch.hs:150-157`,
    * cardano-ledger f649f975).
    */
  case LaterEpoch(ledger: BigInt, block: BigInt)

  /** The ledger's forecast for the header's slot is in an era before the parent's. The reference
    * aligns the parent's state with the forecast, which it takes never to be behind
    * (`State/Types.hs:74-83`, `HardFork/Combinator/Protocol.hs:179-191`, ouroboros-consensus
    * 82ecba32).
    */
  case BehindParent(forecast: Era, parent: Era)

  /** The ledger has the pool's stake and not its VRF key, or the key and not the stake. The
    * reference reads both from one record.
    */
  case IncompletePool(pool: Bytes)

  /** The slot is one of the overlay schedule's active ones, and the ledger has no genesis
    * delegation. The reference takes one by its index and has no answer without any.
    */
  case NoGenesisDelegations(slot: BigInt)

/** The 64-bit quantities a header's check depends on. */
enum WideQuantity:
  /** The first slot past the forecast. */
  case Horizon

  /** The header's slot plus the window in which its nonce no longer counts for the next epoch. */
  case NonceWindow

  /** The first slot of the epoch after the header's. */
  case NextEpoch

  /** The block number after the parent's. */
  case NextBlockNumber

  /** The slot after the parent's. */
  case NextSlot

/** What ended the rules without an answer. */
enum RuleDefect:
  /** The rules named a problem of this build's own state or input, not of the header. */
  case OwnProblem(error: HeaderError)

  /** The rules reported a defect of the node's. */
  case Undecided(defect: HeaderDefect)

  /** The rules had no forecast where the engine had found the slot in its range. */
  case NoForecast

  /** The envelope let a header through whose slot is before its ledger's. */
  case SlotBeforeAnchor(slot: BigInt, anchor: BigInt)
