// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import monocle.{Getter, Lens}
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.Ptr
import xyz.kd5ujc.scarab.ledger.era.ShelleyEraAccounts
import xyz.kd5ujc.scarab.ledger.state.{
  Mary,
  CompactCoin,
  Credential,
  KeyHash,
  ShelleyAccountState,
  ShelleyAccounts,
  StakePool,
  Staking
}

/** Mary's instances of the state classes, over the records the node keeps ([[ShelleyAccounts]]), as
  * Shelley's and Allegra's are. Its certificate state (`Mary/State/CertState.hs:11-24`,
  * cardano-ledger f649f975) waits for Mary's transaction body (#85, stage 5 slice 3b).
  */
object MaryState:
  /** `instance EraAccounts MaryEra` and `instance ShelleyEraAccounts MaryEra`
    * (`eras/mary/impl/src/Cardano/Ledger/Mary/State/Account.hs:11-29`, cardano-ledger f649f975),
    * the class's defaults over Shelley's records (`Shelley/State/Account.hs:158-193`).
    */
  val accounts: ShelleyEraAccounts[Mary] = new ShelleyEraAccounts[Mary]:
    /** `addAccountState = shelleyAddAccountState`. */
    override def addAccountState(
        credential: Credential[Staking],
        accountState: ShelleyAccountState,
        accounts: ShelleyAccounts
    ): ShelleyAccounts =
      ShelleyEraAccounts.shelleyAddAccountState[Mary](credential, accountState, accounts)(using
        this
      )

    override val accountsMapL
        : Lens[ShelleyAccounts, SortedMap[Credential[Staking], ShelleyAccountState]] =
      ShelleyAccounts.states
    override val balanceAccountStateL: Lens[ShelleyAccountState, CompactCoin] =
      ShelleyAccountState.balance
    override val depositAccountStateL: Lens[ShelleyAccountState, CompactCoin] =
      ShelleyAccountState.deposit
    override val stakePoolDelegationAccountStateL
        : Lens[ShelleyAccountState, Option[KeyHash[StakePool]]] =
      ShelleyAccountState.pool

    /** `unregisterAccount = unregisterShelleyAccount`. */
    override def unregisterAccount(
        credential: Credential[Staking],
        accounts: ShelleyAccounts
    ): (Option[ShelleyAccountState], ShelleyAccounts) =
      ShelleyEraAccounts.unregisterShelleyAccount[Mary](credential, accounts)(using this)

    override def mkShelleyAccountState(ptr: Ptr, deposit: CompactCoin): ShelleyAccountState =
      ShelleyAccountState(ptr, CompactCoin.zero, deposit, None)

    override private[era] val accountsPtrsMapL
        : Lens[ShelleyAccounts, SortedMap[Ptr, Credential[Staking]]] =
      ShelleyAccounts.ptrs

    override val ptrAccountStateG: Getter[ShelleyAccountState, Ptr] =
      ShelleyAccountState.ptr.asGetter
