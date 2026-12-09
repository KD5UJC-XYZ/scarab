// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import monocle.{Focus, Lens}
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.PlutusStats
import xyz.kd5ujc.scarab.ledger.state.*

// What the rules of the Conway LEDGER share: the node's counters beside the Haskell state and
// the lenses into the state.

/** A state with the node's phase-2 counters beside it. The counters are the node's bookkeeping of
  * how many scripts were evaluated (`NodeExtras.plutus`); Haskell's `UTXOS` has no state for them,
  * and keeping them in the state of the rules, not in a side channel, is what lets the rules stay
  * pure and the counters be tested like the rest.
  */
final case class Counted[S](state: S, plutus: PlutusStats)

object Counted:
  def state[S]: Lens[Counted[S], S] = Focus[Counted[S]](_.state)
  def plutus[S]: Lens[Counted[S], PlutusStats] = Focus[Counted[S]](_.plutus)

  /** The same for the ledger state of any era. */
  def utxoOfEra[E <: EraTag]: Lens[Counted[LedgerState[E]], Counted[UTxOState[E]]] =
    Lens[Counted[LedgerState[E]], Counted[UTxOState[E]]](c => Counted(c.state.utxo, c.plutus))(u =>
      c => Counted(c.state.copy[E](utxo = u.state), u.plutus)
    )

  /** The counters beside the UTxO state of a ledger state counted together: what UTXOW sees. */
  val utxoOf: Lens[Counted[LedgerState[Conway]], Counted[UTxOState[Conway]]] =
    Lens[Counted[LedgerState[Conway]], Counted[UTxOState[Conway]]](c =>
      Counted(c.state.utxo, c.plutus)
    )(u => c => Counted(c.state.copy[Conway](utxo = u.state), u.plutus))

/** The lenses into the Conway certificate state that its rules use (each step of a path is one
  * concrete record, as `ConwayLedgerState` does).
  */
object CertLens:
  val accounts: Lens[ConwayCertState, SortedMap[Credential[Staking], ConwayAccountState]] =
    ConwayCertState.dState
      .andThen(DState.accounts[ConwayAccounts])
      .andThen(ConwayAccounts.states)

  val pools: Lens[ConwayCertState, SortedMap[KeyHash[StakePool], StakePoolState]] =
    ConwayCertState.pState.andThen(PState.stakePools)

  val dreps: Lens[ConwayCertState, SortedMap[Credential[DRepRole], DRepState]] =
    ConwayCertState.vState.andThen(VState.dreps)

  val committee
      : Lens[ConwayCertState, SortedMap[Credential[ColdCommittee], CommitteeAuthorization]] =
    ConwayCertState.vState.andThen(VState.committeeState).andThen(CommitteeState.creds)
