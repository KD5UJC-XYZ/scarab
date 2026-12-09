// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  EraCertState,
  EraTx,
  EraUTxO,
  AdaValue,
  PParams,
  ScriptsProvided,
  ShelleyScriptsNeeded,
  ShelleyUTxO,
  TopOnly,
  Tx,
  TxBody,
  TxLevel,
  UTxO
}
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Coin,
  Credential,
  KeyHash,
  ShelleyCertState,
  StakePool,
  Staking
}

/** Allegra's instance of the UTxO class (`instance EraUTxO AllegraEra`, cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/UTxO.hs:23-38`).
  */
object AllegraEraUTxO:
  val instance: EraUTxO[Allegra] { val txOf: EraTx.allegra.type } =
    new EraUTxO[Allegra]:
      override val txOf: EraTx.allegra.type = EraTx.allegra
      private val b = txOf.bodyOf

      // `getConsumedValue = getConsumedCoin`, `:26`
      override def getConsumedValue[L <: TxLevel](
          pp: PParams[Allegra],
          lookupStakingDeposit: Credential[Staking] => Option[Coin],
          utxo: UTxO[Allegra],
          body: TxBody[L, Allegra]
      )(using l: txOf.bodyOf.Level[L]): AdaValue =
        AdaValue(
          ShelleyUTxO
            .getConsumedCoin[Allegra, L](pp, lookupStakingDeposit, utxo, body)(using b, l)
            .value
        )

      // `getProducedValue = shelleyProducedValue`, `:28`
      override def getProducedValue(
          pp: PParams[Allegra],
          isPoolRegistered: KeyHash[StakePool] => Boolean,
          body: TxBody[TxLevel.Top, Allegra]
      ): AdaValue =
        ShelleyUTxO.shelleyProducedValue[Allegra](pp, isPoolRegistered, body)(using b)

      // `getScriptsProvided _ tx = ScriptsProvided (tx ^. witsTxL . scriptTxWitsL)`, `:30`
      override def getScriptsProvided(
          utxo: UTxO[Allegra],
          tx: Tx[TxLevel.Top, Allegra]
      ): ScriptsProvided[Allegra] =
        ScriptsProvided(txOf.witsOf.scriptTxWits(txOf.wits[TxLevel.Top](tx)(using txOf.bodyOf.top)))

      // `getScriptsNeeded = getShelleyScriptsNeeded`, `:32`
      override def getScriptsNeeded[L <: TxLevel](utxo: UTxO[Allegra], body: TxBody[L, Allegra])(
          using l: txOf.bodyOf.Level[L]
      ): ShelleyScriptsNeeded[Allegra] =
        ShelleyUTxO.getShelleyScriptsNeeded[Allegra, L](utxo, body)(using b, l)

      // `getScriptsHashesNeeded (ShelleyScriptsNeeded scriptHashes) = scriptHashes`, `:34`
      override def getScriptsHashesNeeded(
          scriptsNeeded: ShelleyScriptsNeeded[Allegra]
      ): Set[Bytes] =
        scriptsNeeded.scriptHashes

      // `getWitsVKeyNeeded = getShelleyWitsVKeyNeeded`, `:36`: the genesis delegations read from
      // the certificate state's delegation state (`Shelley/UTxO.hs:263`, cardano-ledger f649f975),
      // a body of the top level only
      override def getWitsVKeyNeeded[L <: TxLevel](
          certState: ShelleyCertState,
          utxo: UTxO[Allegra],
          body: TxBody[L, Allegra]
      )(using l: txOf.bodyOf.Level[L]): Set[Bytes] =
        l match
          case TopOnly.Top =>
            ShelleyUTxO.getShelleyWitsVKeyNeeded[Allegra](
              EraCertState.allegra.certDStateL.get(certState).genDelegs,
              utxo,
              body
            )(using b)

      // `getMinFeeTxUtxo pp tx _ = getShelleyMinFeeTxUtxo pp tx`, `:38`
      override def getMinFeeTxUtxo[L <: TxLevel](
          pp: PParams[Allegra],
          tx: Tx[L, Allegra],
          utxo: UTxO[Allegra]
      )(using l: txOf.bodyOf.Level[L]): Coin =
        ShelleyUTxO.getShelleyMinFeeTxUtxo[Allegra, L](pp, tx)(using txOf, l)
