// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.{
  EraCertState,
  EraTx,
  EraUTxO,
  MaryUTxO,
  MultiAssetValue,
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
  Mary,
  Coin,
  Credential,
  KeyHash,
  ShelleyCertState,
  StakePool,
  Staking
}

/** Mary's instance of the UTxO class (`instance EraUTxO MaryEra`, cardano-ledger f649f975
  * `eras/mary/impl/src/Cardano/Ledger/Mary/UTxO.hs:39-54`).
  */
object MaryEraUTxO:
  val instance: EraUTxO[Mary] { val txOf: EraTx.mary.type } =
    new EraUTxO[Mary]:
      override val txOf: EraTx.mary.type = EraTx.mary
      private val b = txOf.bodyOf

      // `getConsumedValue = getConsumedMaryValue`, `:42`
      override def getConsumedValue[L <: TxLevel](
          pp: PParams[Mary],
          lookupStakingDeposit: Credential[Staking] => Option[Coin],
          utxo: UTxO[Mary],
          body: TxBody[L, Mary]
      )(using l: txOf.bodyOf.Level[L]): MultiAssetValue =
        MaryUTxO.getConsumedMaryValue[Mary, L](pp, lookupStakingDeposit, utxo, body)(using b, l)

      // `getProducedValue = getProducedMaryValue`, `:44`
      override def getProducedValue(
          pp: PParams[Mary],
          isPoolRegistered: KeyHash[StakePool] => Boolean,
          body: TxBody[TxLevel.Top, Mary]
      ): MultiAssetValue =
        MaryUTxO.getProducedMaryValue[Mary](pp, isPoolRegistered, body)(using b)

      // `getScriptsProvided _ tx = ScriptsProvided (tx ^. witsTxL . scriptTxWitsL)`, `:46`
      override def getScriptsProvided(
          utxo: UTxO[Mary],
          tx: Tx[TxLevel.Top, Mary]
      ): ScriptsProvided[Mary] =
        ScriptsProvided(txOf.witsOf.scriptTxWits(txOf.wits[TxLevel.Top](tx)(using txOf.bodyOf.top)))

      // `getScriptsNeeded = getMaryScriptsNeeded`, `:48`
      override def getScriptsNeeded[L <: TxLevel](utxo: UTxO[Mary], body: TxBody[L, Mary])(using
          l: txOf.bodyOf.Level[L]
      ): ShelleyScriptsNeeded[Mary] =
        MaryUTxO.getMaryScriptsNeeded[Mary, L](utxo, body)(using b, l)

      // `getScriptsHashesNeeded (ShelleyScriptsNeeded scriptHashes) = scriptHashes`, `:50`
      override def getScriptsHashesNeeded(scriptsNeeded: ShelleyScriptsNeeded[Mary]): Set[Bytes] =
        scriptsNeeded.scriptHashes

      // `getWitsVKeyNeeded = getShelleyWitsVKeyNeeded`, `:52`: the genesis delegations read from
      // the certificate state's delegation state (`Shelley/UTxO.hs:263`, cardano-ledger f649f975),
      // a body of the top level only
      override def getWitsVKeyNeeded[L <: TxLevel](
          certState: ShelleyCertState,
          utxo: UTxO[Mary],
          body: TxBody[L, Mary]
      )(using l: txOf.bodyOf.Level[L]): Set[Bytes] =
        l match
          case TopOnly.Top =>
            ShelleyUTxO.getShelleyWitsVKeyNeeded[Mary](
              EraCertState.mary.certDStateL.get(certState).genDelegs,
              utxo,
              body
            )(using b)

      // `getMinFeeTxUtxo pp tx _ = getShelleyMinFeeTxUtxo pp tx`, `:54`
      override def getMinFeeTxUtxo[L <: TxLevel](
          pp: PParams[Mary],
          tx: Tx[L, Mary],
          utxo: UTxO[Mary]
      )(using l: txOf.bodyOf.Level[L]): Coin =
        ShelleyUTxO.getShelleyMinFeeTxUtxo[Mary, L](pp, tx)(using txOf, l)
