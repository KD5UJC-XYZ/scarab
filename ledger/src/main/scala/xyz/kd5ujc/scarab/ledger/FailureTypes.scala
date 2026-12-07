// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.plutus.{EvalFailure, EvalRequest}
import xyz.kd5ujc.scarab.codec.Bytes

/** A pair of values a rule compared (`Mismatch r a` in the ledger): what the transaction supplied
  * and what the rule expected.
  */
final case class Mismatch[A](supplied: A, expected: A)

/** The period an update proposal is made for (`VotingPeriod`, `Shelley/Rules/Ppup.hs:67`,
  * cardano-ledger f649f975).
  */
enum VotingPeriod:
  case VoteForThisEpoch
  case VoteForNextEpoch

/** PPUP failures (`ShelleyPpupPredFailure`, `Shelley/Rules/Ppup.hs:85-107`, cardano-ledger
  * f649f975): the update proposals of the eras before Conway, which have no PPUP rule.
  */
enum PpupFailure:
  /** An update proposed by a key hash that is not a genesis key (`NonGenesisUpdatePPUP`): the
    * proposers are the supplied side, the genesis keys the expected.
    */
  case NonGenesisUpdate(mismatch: Mismatch[Set[Bytes]])

  /** An update for the wrong epoch (`PPUpdateWrongEpoch`): the current epoch, the epoch of the
    * update and the period it was meant for.
    */
  case PPUpdateWrongEpoch(current: BigInt, proposed: BigInt, period: VotingPeriod)

  /** A protocol version that does not follow the one in force (`PVCannotFollowPPUP`). */
  case PVCannotFollow(major: BigInt, minor: BigInt)

/** The evaluator's cause, retained until node-to-client serialization. The reference's
  * `FailureDescription.PlutusFailure` holds text and reconstruction bytes (`cardano-ledger`
  * f649f975, `Alonzo/Rules/Utxos.hs:259-290`); keeping the cause here preserves its cases and
  * nested exceptions instead of discarding them into the wire presentation.
  */
final case class PlutusFailure(
    cause: EvalFailure,
    reconstructionDetail: Bytes,
    request: Option[EvalRequest] = None
)
