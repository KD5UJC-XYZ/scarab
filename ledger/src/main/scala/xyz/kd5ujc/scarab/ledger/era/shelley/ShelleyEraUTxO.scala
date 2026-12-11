// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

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
  Shelley,
  Coin,
  Credential,
  KeyHash,
  ShelleyCertState,
  StakePool,
  Staking
}

/** Shelley's instance of the UTxO class (`instance EraUTxO ShelleyEra`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:164-179`).
  */
object ShelleyEraUTxO:
  val instance: EraUTxO[Shelley] { val txOf: EraTx.shelley.type } =
    new EraUTxO[Shelley]:
      override val txOf: EraTx.shelley.type = EraTx.shelley
      private val b = txOf.bodyOf

      // `getConsumedValue = getConsumedCoin`, `:167`
      override def getConsumedValue[L <: TxLevel](
          pp: PParams[Shelley],
          lookupStakingDeposit: Credential[Staking] => Option[Coin],
          utxo: UTxO[Shelley],
          body: TxBody[L, Shelley]
      )(using l: txOf.bodyOf.Level[L]): AdaValue =
        AdaValue(
          ShelleyUTxO
            .getConsumedCoin[Shelley, L](pp, lookupStakingDeposit, utxo, body)(using b, l)
            .value
        )

      // `getProducedValue = shelleyProducedValue`, `:169`
      override def getProducedValue(
          pp: PParams[Shelley],
          isPoolRegistered: KeyHash[StakePool] => Boolean,
          body: TxBody[TxLevel.Top, Shelley]
      ): AdaValue =
        ShelleyUTxO.shelleyProducedValue[Shelley](pp, isPoolRegistered, body)(using b)

      // `getScriptsProvided _ tx = ScriptsProvided (tx ^. witsTxL . scriptTxWitsL)`, `:171`
      override def getScriptsProvided(
          utxo: UTxO[Shelley],
          tx: Tx[TxLevel.Top, Shelley]
      ): ScriptsProvided[Shelley] =
        ScriptsProvided(txOf.witsOf.scriptTxWits(txOf.wits[TxLevel.Top](tx)(using txOf.bodyOf.top)))

      // `getScriptsNeeded = getShelleyScriptsNeeded`, `:173`
      override def getScriptsNeeded[L <: TxLevel](utxo: UTxO[Shelley], body: TxBody[L, Shelley])(
          using l: txOf.bodyOf.Level[L]
      ): ShelleyScriptsNeeded[Shelley] =
        ShelleyUTxO.getShelleyScriptsNeeded[Shelley, L](utxo, body)(using b, l)

      // `getScriptsHashesNeeded (ShelleyScriptsNeeded scriptHashes) = scriptHashes`, `:175`
      override def getScriptsHashesNeeded(
          scriptsNeeded: ShelleyScriptsNeeded[Shelley]
      ): Set[Bytes] =
        scriptsNeeded.scriptHashes

      // `getWitsVKeyNeeded = getShelleyWitsVKeyNeeded`, `:177`: the genesis delegations read from
      // the certificate state's delegation state (`Shelley/UTxO.hs:263`, cardano-ledger f649f975),
      // a body of the top level only
      override def getWitsVKeyNeeded[L <: TxLevel](
          certState: ShelleyCertState,
          utxo: UTxO[Shelley],
          body: TxBody[L, Shelley]
      )(using l: txOf.bodyOf.Level[L]): Set[Bytes] =
        l match
          case TopOnly.Top =>
            ShelleyUTxO.getShelleyWitsVKeyNeeded[Shelley](
              EraCertState.shelley.certDStateL.get(certState).genDelegs,
              utxo,
              body
            )(using b)

      // `getMinFeeTxUtxo pp tx _ = getShelleyMinFeeTxUtxo pp tx`, `:179`
      override def getMinFeeTxUtxo[L <: TxLevel](
          pp: PParams[Shelley],
          tx: Tx[L, Shelley],
          utxo: UTxO[Shelley]
      )(using l: txOf.bodyOf.Level[L]): Coin =
        ShelleyUTxO.getShelleyMinFeeTxUtxo[Shelley, L](pp, tx)(using txOf, l)
