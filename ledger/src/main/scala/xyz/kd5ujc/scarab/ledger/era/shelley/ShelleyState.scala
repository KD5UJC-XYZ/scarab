// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import monocle.{Getter, Lens}
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.ledger.Ptr
import xyz.kd5ujc.scarab.ledger.era.{
  EraCertState,
  EraTxBody,
  Obligations,
  PParams,
  ShelleyEraAccounts,
  TxBody,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.state.{
  Shelley,
  Coin,
  CompactCoin,
  Credential,
  DState,
  KeyHash,
  PState,
  ShelleyAccountState,
  ShelleyAccounts,
  ShelleyCertState,
  StakePool,
  Staking
}

/** Shelley's instances of the state classes, over the records the node keeps ([[ShelleyAccounts]],
  * [[ShelleyCertState]]), as Allegra's and Mary's are.
  */
object ShelleyState:
  /** `instance EraAccounts ShelleyEra` and `instance ShelleyEraAccounts ShelleyEra`
    * (`eras/shelley/impl/src/Cardano/Ledger/Shelley/State/Account.hs:138-193`, cardano-ledger
    * f649f975), with the class's defaults (`:158-193`).
    */
  val accounts: ShelleyEraAccounts[Shelley] = new ShelleyEraAccounts[Shelley]:
    /** `addAccountState = shelleyAddAccountState`. */
    override def addAccountState(
        credential: Credential[Staking],
        accountState: ShelleyAccountState,
        accounts: ShelleyAccounts
    ): ShelleyAccounts =
      ShelleyEraAccounts.shelleyAddAccountState[Shelley](credential, accountState, accounts)(using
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
      ShelleyEraAccounts.unregisterShelleyAccount[Shelley](credential, accounts)(using this)

    override def mkShelleyAccountState(ptr: Ptr, deposit: CompactCoin): ShelleyAccountState =
      ShelleyAccountState(ptr, CompactCoin.zero, deposit, None)

    override private[era] val accountsPtrsMapL
        : Lens[ShelleyAccounts, SortedMap[Ptr, Credential[Staking]]] =
      ShelleyAccounts.ptrs

    override val ptrAccountStateG: Getter[ShelleyAccountState, Ptr] =
      ShelleyAccountState.ptr.asGetter

  /** `instance EraCertState ShelleyEra`
    * (`eras/shelley/impl/src/Cardano/Ledger/Shelley/State/CertState.hs:96-109`, cardano-ledger
    * f649f975): Shelley's record, lenses and functions (`:77-94`).
    */
  val certState: EraCertState[Shelley] = new EraCertState[Shelley]:
    override def accountsOf: ShelleyEraAccounts[Shelley] = accounts

    /** `certDStateL = shelleyCertDStateL`. */
    override val certDStateL: Lens[ShelleyCertState, DState[ShelleyAccounts]] =
      ShelleyCertState.dState

    /** `certPStateL = shelleyCertPStateL`. */
    override val certPStateL: Lens[ShelleyCertState, PState] = ShelleyCertState.pState

    /** `obligationCertState = shelleyObligationCertState`. */
    override def obligationCertState(certState: ShelleyCertState): Obligations =
      EraCertState.shelleyObligationCertState[Shelley](certState)(using this)

    /** `certsTotalDepositsTxBody = shelleyCertsTotalDepositsTxBody`. */
    override def certsTotalDepositsTxBody(
        pp: PParams[Shelley],
        certState: ShelleyCertState,
        body: TxBody[TxLevel.Top, Shelley]
    )(using EraTxBody[Shelley]): Coin =
      EraCertState.shelleyCertsTotalDepositsTxBody[Shelley](pp, certState, body)(using this)

    /** `certsTotalRefundsTxBody = shelleyCertsTotalRefundsTxBody`. */
    override def certsTotalRefundsTxBody[L <: TxLevel](
        pp: PParams[Shelley],
        accounts: ShelleyAccounts,
        body: TxBody[L, Shelley]
    )(using b: EraTxBody[Shelley], l: b.Level[L]): Coin =
      EraCertState.shelleyCertsTotalRefundsTxBody[Shelley, L](pp, accounts, body)(using this)
