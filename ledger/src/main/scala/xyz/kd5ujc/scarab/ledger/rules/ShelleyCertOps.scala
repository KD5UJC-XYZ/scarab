// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import monocle.Lens
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.{GenDelegPair, Ptr}
import xyz.kd5ujc.scarab.ledger.state.*

// What the genesis (`GenesisStart`) registers its staking keys with in the Shelley certificate
// state: the lenses into it and the changes certificates make to it.

/** The lenses into the Shelley certificate state that its rules use. */
object ShelleyCertLens:
  val accounts: Lens[ShelleyCertState, ShelleyAccounts] =
    ShelleyCertState.dState.andThen(DState.accounts[ShelleyAccounts])

  val states: Lens[ShelleyCertState, SortedMap[Credential[Staking], ShelleyAccountState]] =
    accounts.andThen(ShelleyAccounts.states)

  val ptrs: Lens[ShelleyCertState, SortedMap[Ptr, Credential[Staking]]] =
    accounts.andThen(ShelleyAccounts.ptrs)

  val pools: Lens[ShelleyCertState, SortedMap[KeyHash[StakePool], StakePoolState]] =
    ShelleyCertState.pState.andThen(PState.stakePools)

  val genDelegs: Lens[ShelleyCertState, SortedMap[KeyHash[Genesis], GenDelegPair]] =
    ShelleyCertState.dState.andThen(DState.genDelegs[ShelleyAccounts])

  val futureGenDelegs: Lens[ShelleyCertState, SortedMap[FutureGenDeleg, GenDelegPair]] =
    ShelleyCertState.dState.andThen(DState.futureGenDelegs[ShelleyAccounts])

  val iRewards: Lens[ShelleyCertState, InstantaneousRewards] =
    ShelleyCertState.dState.andThen(DState.iRewards[ShelleyAccounts])

/** The pure changes the certificates make to the Shelley certificate state, each the Haskell
  * function of the same name (cited).
  */
object ShelleyCertOps:
  private val zeroCoin: CompactCoin = CompactCoin.fromUnsigned(0L)

  /** `registerShelleyAccount` (`Shelley/State/Account.hs:206`, cardano-ledger f649f975): a new
    * account with no balance and no delegation, its pointer recorded in the pointer map.
    */
  def register(
      s: ShelleyCertState,
      c: Credential[Staking],
      ptr: Ptr,
      deposit: CompactCoin
  ): ShelleyCertState =
    ShelleyCertLens.accounts.modify(a =>
      a.copy(
        states = a.states.updated(c, ShelleyAccountState(ptr, zeroCoin, deposit, None)),
        ptrs = a.ptrs.updated(ptr, c)
      )
    )(s)

  /** `unregisterShelleyAccount` (`Account.hs:221`, cardano-ledger f649f975) and
    * `unDelegReDelegStakePool` (`State/CertState.hs:281`): the account and its pointer are removed,
    * and the pool it delegated to forgets it.
    */
  def unregister(
      s: ShelleyCertState,
      c: Credential[Staking],
      account: ShelleyAccountState
  ): ShelleyCertState =
    val removed = ShelleyCertLens.accounts.modify(a =>
      a.copy(states = a.states.removed(c), ptrs = a.ptrs.removed(account.ptr))
    )(s)
    ShelleyCertState.pState.modify(CertOps.reDelegatePool(_, c, account.pool, None))(removed)

  /** The delegation of the account to `pool`, and the pools' delegators with it. */
  def delegate(
      s: ShelleyCertState,
      c: Credential[Staking],
      account: ShelleyAccountState,
      pool: KeyHash[StakePool]
  ): ShelleyCertState =
    val moved = ShelleyCertLens.states.modify(_.updated(c, account.copy(pool = Some(pool))))(s)
    ShelleyCertState.pState.modify(CertOps.reDelegatePool(_, c, account.pool, Some(pool)))(moved)

  /** The accounts of `withdrawals` have nothing left (`drainAccounts`). */
  def drain(s: ShelleyCertState, withdrawals: Iterable[Credential[Staking]]): ShelleyCertState =
    withdrawals.foldLeft(s)((cs, c) =>
      ShelleyCertLens.states.modify(
        _.updatedWith(c)(_.map(ShelleyAccountState.balance.replace(zeroCoin)))
      )(
        cs
      )
    )
