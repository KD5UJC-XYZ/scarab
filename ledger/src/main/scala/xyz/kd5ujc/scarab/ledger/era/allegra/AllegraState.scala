// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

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
  Allegra,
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

/** Allegra's instances of the state classes, over the records the node keeps ([[ShelleyAccounts]],
  * [[ShelleyCertState]]), as Shelley's and Mary's are.
  */
object AllegraState:
  /** `instance EraAccounts AllegraEra` and `instance ShelleyEraAccounts AllegraEra`
    * (`eras/allegra/impl/src/Cardano/Ledger/Allegra/State/Account.hs:11-29`, cardano-ledger
    * f649f975), the class's defaults over Shelley's records (`Shelley/State/Account.hs:158-193`).
    */
  val accounts: ShelleyEraAccounts[Allegra] = new ShelleyEraAccounts[Allegra]:
    /** `addAccountState = shelleyAddAccountState`. */
    override def addAccountState(
        credential: Credential[Staking],
        accountState: ShelleyAccountState,
        accounts: ShelleyAccounts
    ): ShelleyAccounts =
      ShelleyEraAccounts.shelleyAddAccountState[Allegra](credential, accountState, accounts)(using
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
      ShelleyEraAccounts.unregisterShelleyAccount[Allegra](credential, accounts)(using this)

    override def mkShelleyAccountState(ptr: Ptr, deposit: CompactCoin): ShelleyAccountState =
      ShelleyAccountState(ptr, CompactCoin.zero, deposit, None)

    override private[era] val accountsPtrsMapL
        : Lens[ShelleyAccounts, SortedMap[Ptr, Credential[Staking]]] =
      ShelleyAccounts.ptrs

    override val ptrAccountStateG: Getter[ShelleyAccountState, Ptr] =
      ShelleyAccountState.ptr.asGetter

  /** `instance EraCertState AllegraEra`
    * (`eras/allegra/impl/src/Cardano/Ledger/Allegra/State/CertState.hs:11-24`, cardano-ledger
    * f649f975): Shelley's record, lenses and functions (`Shelley/State/CertState.hs:77-94`).
    */
  val certState: EraCertState[Allegra] = new EraCertState[Allegra]:
    override def accountsOf: ShelleyEraAccounts[Allegra] = accounts

    /** `certDStateL = shelleyCertDStateL`. */
    override val certDStateL: Lens[ShelleyCertState, DState[ShelleyAccounts]] =
      ShelleyCertState.dState

    /** `certPStateL = shelleyCertPStateL`. */
    override val certPStateL: Lens[ShelleyCertState, PState] = ShelleyCertState.pState

    /** `obligationCertState = shelleyObligationCertState`. */
    override def obligationCertState(certState: ShelleyCertState): Obligations =
      EraCertState.shelleyObligationCertState[Allegra](certState)(using this)

    /** `certsTotalDepositsTxBody = shelleyCertsTotalDepositsTxBody`. */
    override def certsTotalDepositsTxBody(
        pp: PParams[Allegra],
        certState: ShelleyCertState,
        body: TxBody[TxLevel.Top, Allegra]
    )(using EraTxBody[Allegra]): Coin =
      EraCertState.shelleyCertsTotalDepositsTxBody[Allegra](pp, certState, body)(using this)

    /** `certsTotalRefundsTxBody = shelleyCertsTotalRefundsTxBody`. */
    override def certsTotalRefundsTxBody[L <: TxLevel](
        pp: PParams[Allegra],
        accounts: ShelleyAccounts,
        body: TxBody[L, Allegra]
    )(using b: EraTxBody[Allegra], l: b.Level[L]): Coin =
      EraCertState.shelleyCertsTotalRefundsTxBody[Allegra, L](pp, accounts, body)(using this)
