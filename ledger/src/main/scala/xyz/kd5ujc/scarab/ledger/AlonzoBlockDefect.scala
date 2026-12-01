// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  PParamsError,
  ScriptVerdictUnavailable,
  ShelleyGovStateReadError
}
import xyz.kd5ujc.scarab.ledger.era.rules.UtxoStateDefect

/** Why the node reaches no verdict on an Alonzo or Babbage block its era rules apply (#85), as
  * [[ConwayBlockDefect]] is for a Conway block's: a state or a store of its own that the reference
  * cannot hold, or a limit of this build. None is a refusal of the block, so no peer is blamed for
  * it, nothing is recorded invalid ([[ChainError.AlonzoBlock]]), and the follower withholds the
  * block and goes on (issue 567). The defects the era rules raise that the flat rules' routes
  * already place are not here: a script named by its transaction, a verifier's failure and a
  * quantity of the state out of range keep those routes, and the defects of a transaction the flat
  * rules refuse the block for stay a refusal.
  */
enum AlonzoBlockDefect:
  /** The evaluator gave no verdict on a script of the block that the rules could not name by its
    * transaction and redeemer ([[ScriptVerdictUnavailable]]).
    */
  case Unavailable(cause: ScriptVerdictUnavailable)

  /** The node's two readings of the block's bytes disagree, or a value its decoder's own bounds
    * rule out came of them (`era.AlonzoBlockError.Projection`): no fault of the bytes.
    */
  case Projection(cause: EraTxError)

  /** The parameters in force do not read into the era's ([[PParamsError]]), which only a damaged
    * state gives.
    */
  case Params(cause: PParamsError)

  /** A stored output the era does not read ([[UtxoStateDefect.StoredOutput]]). */
  case UtxoState(cause: UtxoStateDefect.StoredOutput)

  /** The node's record of the governance state does not read into the era's
    * ([[ShelleyGovStateReadError]]), which only a damaged record gives.
    */
  case GovStateRead(cause: ShelleyGovStateReadError)

  def message: String = this match
    case Unavailable(cause)  => s"a script has no verdict: ${cause.reason}"
    case Projection(cause)   => s"the node's readings of the block disagree: $cause"
    case Params(cause)       => s"the parameters in force are not the era's: $cause"
    case UtxoState(cause)    => s"the UTxO state cannot be changed: $cause"
    case GovStateRead(cause) => s"the governance state cannot be read: $cause"
