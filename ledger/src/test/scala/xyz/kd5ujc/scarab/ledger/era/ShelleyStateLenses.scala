// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import monocle.Lens
import xyz.kd5ujc.scarab.ledger.ProtocolParams
import xyz.kd5ujc.scarab.ledger.state.{
  CertState,
  EraTag,
  GovState,
  LedgerState,
  PState,
  ShelleyCertState,
  ShelleyGovState,
  UTxOState
}

/** The lenses into the state of an era from Shelley to Babbage that the suites read and set, given
  * the equalities its state families reduce to at a concrete era: the proposed updates of its
  * governance state, the parameters in force, and the pools of its certificate state.
  */
object ShelleyStateLenses:
  /** The governance state of the UTxO state: the proposed updates. */
  def gov[E <: EraTag](using
      g: GovState[E] =:= ShelleyGovState
  ): Lens[UTxOState[E], ShelleyGovState] =
    Lens[UTxOState[E], ShelleyGovState](u => g(u.gov))(s => u => u.copy[E](gov = g.flip(s)))

  /** The parameters in force. */
  def curPParams[E <: EraTag](using
      GovState[E] =:= ShelleyGovState
  ): Lens[UTxOState[E], ProtocolParams] =
    gov[E].andThen(ShelleyGovState.curPParams)

  /** The pools of the certificate state. */
  def pState[E <: EraTag](using
      c: CertState[E] =:= ShelleyCertState
  ): Lens[LedgerState[E], PState] =
    Lens[LedgerState[E], ShelleyCertState](l => c(l.cert))(s => l => l.copy[E](cert = c.flip(s)))
      .andThen(ShelleyCertState.pState)
