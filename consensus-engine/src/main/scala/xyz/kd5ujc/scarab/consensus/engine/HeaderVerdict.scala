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
  */
enum HeaderVerdict:
  /** The header extends the candidate, and `next` is the candidate with it. */
  case Valid(next: Candidate)

  /** The rules refuse the header. */
  case Refused(error: HeaderRefusal)

  /** The bytes do not decode as a header of the era. */
  case Malformed(error: ChainError)

/** Why the reference refuses a header: the first failure, in its order. */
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

  /** The reference computes `quantity` in 64 bits, where `value` wraps. */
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

/** The 64-bit quantities a header's check depends on. */
enum WideQuantity:
  /** The first slot past the forecast. */
  case Horizon

  /** The header's slot plus the window in which its nonce no longer counts for the next epoch. */
  case NonceWindow

  /** The first slot of the epoch after the header's. */
  case NextEpoch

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
