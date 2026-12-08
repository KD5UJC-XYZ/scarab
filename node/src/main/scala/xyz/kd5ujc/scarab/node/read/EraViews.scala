// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.read

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.state.*

/** The parts of the certificate and governance state that every era has, whichever record it is in
  * (`EraCertState`, `EraAccounts`, `EraGov` of the reference): one match on the witness each, in
  * whose branches the match types reduce.
  *
  * These are `EraLedger` 's accessors (`ledger/rules/`) over the certificate state alone: a reader
  * is given the parts of a ledger state one at a time ([[EraRead]]) and has no whole
  * `LedgerState[E]` to hand `EraLedger`. The functions are the same one match each; if `EraLedger`
  * takes the parts, these go.
  */
object EraViews:
  /** One stake account as every era's accounts see it. */
  final case class Account(
      balance: CompactCoin,
      deposit: CompactCoin,
      pool: Option[KeyHash[StakePool]],
      drep: Option[DRep]
  )

  import ShelleyBasedEra.*

  def pState[E <: EraTag](c: CertState[E])(using era: ShelleyBasedEra[E]): PState = era match
    case SShelley  => c.pState
    case SAllegra  => c.pState
    case SMary     => c.pState
    case SAlonzo   => c.pState
    case SBabbage  => c.pState
    case SConway   => c.pState
    case SDijkstra => c.pState

  def genDelegs[E <: EraTag](c: CertState[E])(using
      era: ShelleyBasedEra[E]
  ): SortedMap[KeyHash[Genesis], flat.GenDelegPair] = era match
    case SShelley  => c.dState.genDelegs
    case SAllegra  => c.dState.genDelegs
    case SMary     => c.dState.genDelegs
    case SAlonzo   => c.dState.genDelegs
    case SBabbage  => c.dState.genDelegs
    case SConway   => c.dState.genDelegs
    case SDijkstra => c.dState.genDelegs

  def futureGenDelegs[E <: EraTag](c: CertState[E])(using
      era: ShelleyBasedEra[E]
  ): SortedMap[FutureGenDeleg, flat.GenDelegPair] = era match
    case SShelley  => c.dState.futureGenDelegs
    case SAllegra  => c.dState.futureGenDelegs
    case SMary     => c.dState.futureGenDelegs
    case SAlonzo   => c.dState.futureGenDelegs
    case SBabbage  => c.dState.futureGenDelegs
    case SConway   => c.dState.futureGenDelegs
    case SDijkstra => c.dState.futureGenDelegs

  def iRewards[E <: EraTag](c: CertState[E])(using era: ShelleyBasedEra[E]): InstantaneousRewards =
    era match
      case SShelley  => c.dState.iRewards
      case SAllegra  => c.dState.iRewards
      case SMary     => c.dState.iRewards
      case SAlonzo   => c.dState.iRewards
      case SBabbage  => c.dState.iRewards
      case SConway   => c.dState.iRewards
      case SDijkstra => c.dState.iRewards

  def accounts[E <: EraTag](c: CertState[E])(using
      era: ShelleyBasedEra[E]
  ): Iterator[(Credential[Staking], Account)] =
    def shelley(s: ShelleyCertState) =
      s.dState.accounts.states.iterator.map((k, a) =>
        k -> Account(a.balance, a.deposit, a.pool, None)
      )
    def conway(s: ConwayCertState) =
      s.dState.accounts.states.iterator
        .map((k, a) => k -> Account(a.balance, a.deposit, a.pool, a.drep))
    era match
      case SShelley  => shelley(c)
      case SAllegra  => shelley(c)
      case SMary     => shelley(c)
      case SAlonzo   => shelley(c)
      case SBabbage  => shelley(c)
      case SConway   => conway(c)
      case SDijkstra => conway(c)

  def account[E <: EraTag](c: CertState[E], cred: Credential[Staking])(using
      era: ShelleyBasedEra[E]
  ): Option[Account] =
    def shelley(s: ShelleyCertState) =
      s.dState.accounts.states.get(cred).map(a => Account(a.balance, a.deposit, a.pool, None))
    def conway(s: ConwayCertState) =
      s.dState.accounts.states.get(cred).map(a => Account(a.balance, a.deposit, a.pool, a.drep))
    era match
      case SShelley  => shelley(c)
      case SAllegra  => shelley(c)
      case SMary     => shelley(c)
      case SAlonzo   => shelley(c)
      case SBabbage  => shelley(c)
      case SConway   => conway(c)
      case SDijkstra => conway(c)

  /** The voting state, from Conway. */
  def vState[E <: EraTag](c: CertState[E])(using era: ShelleyBasedEra[E]): Option[VState] =
    era match
      case SShelley | SAllegra | SMary | SAlonzo | SBabbage => None
      case SConway                                          => Some(c.vState)
      case SDijkstra                                        => Some(c.vState)

  /** The DRep as the node writes it. */
  def drep(d: DRep): flat.DRep = d match
    case DRep.DRepKeyHash(h)         => flat.DRep.Registered(flat.Credential.Key(h.bytes))
    case DRep.DRepScriptHash(h)      => flat.DRep.Registered(flat.Credential.Script(h.bytes))
    case DRep.DRepAlwaysAbstain      => flat.DRep.AlwaysAbstain
    case DRep.DRepAlwaysNoConfidence => flat.DRep.AlwaysNoConfidence
