// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.ledger.era.{EraTxError, PParamsError, ShelleyGovStateReadError}
import xyz.kd5ujc.scarab.ledger.era.rules.UtxoStateDefect

/** Why the node reaches no verdict on a Shelley, Allegra or Mary block its era rules apply (#85),
  * as [[AlonzoBlockDefect]] is for an Alonzo or Babbage block's: a state or a store of its own that
  * the reference cannot hold. None is a refusal of the block, so no peer is blamed for it, nothing
  * is recorded invalid ([[ChainError.ShelleyBlock]]), and the follower withholds the block and goes
  * on (issue 567); a restart's replay of the stored tail stops on it before adopting the tail.
  * These eras run no Plutus script (`era.rules.ShelleyRuleDefect`), so no case is a script without
  * a verdict. A record the node's own build or state cannot hold in its layout is no fault of the
  * peer either: the build's layout not implemented ([[LedgerFailure.LayoutNotYet]]) and a pool's
  * parameters in another layout than the node's state of the pool
  * ([[LedgerFailure.PoolParamsLayout]]) are here, the block withheld. The other defects the era
  * rules raise that the flat rules' routes already place are not here: a verifier's failure and a
  * quantity of the state out of range keep those routes, and the defects of a transaction's own
  * bytes the flat rules refuse the block for stay a refusal.
  */
enum ShelleyBlockDefect:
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

  /** The node's build has no implementation of the layout a rule builds a record in
    * ([[LedgerFailure.LayoutNotYet]]).
    */
  case LayoutNotYet(cause: LedgerFailure.LayoutNotYet)

  /** A pool's registration parameters in another layout than the node's state of the pool
    * ([[LedgerFailure.PoolParamsLayout]]): the node's state, not the block, holds the other layout.
    */
  case PoolParamsLayout(cause: LedgerFailure.PoolParamsLayout)

  /** The node's record of the governance state does not read into the era's
    * ([[ShelleyGovStateReadError]]), which only a damaged record gives.
    */
  case GovStateRead(cause: ShelleyGovStateReadError)

  def message: String = this match
    case Projection(cause)       => s"the node's readings of the block disagree: $cause"
    case Params(cause)           => s"the parameters in force are not the era's: $cause"
    case UtxoState(cause)        => s"the UTxO state cannot be changed: $cause"
    case GovStateRead(cause)     => s"the governance state cannot be read: $cause"
    case LayoutNotYet(cause)     => cause.message
    case PoolParamsLayout(cause) => s"the node's pool state is in another layout: ${cause.message}"
