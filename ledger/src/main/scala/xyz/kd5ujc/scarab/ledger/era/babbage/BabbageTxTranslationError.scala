// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

import xyz.kd5ujc.scarab.ledger.era.EraTxError

/** The part of a transaction that a translation through CBOR names when it fails: the labels
  * `translateEraThroughCBOR` is given (`eras/babbage/impl/src/Cardano/Ledger/Babbage/
  * Translation.hs:68-72`, cardano-ledger f649f975).
  */
enum BabbageTxPart derives CanEqual:
  case TxBody
  case TxWitness
  case AuxData

/** Why an Alonzo transaction does not carry into Babbage ([[BabbageTx.translate]]). */
enum BabbageTxTranslationError derives CanEqual:
  /** A part does not read at Babbage's version: the `DecoderError` of `TranslateEra BabbageEra (Tx
    * TopTx)`, labelled with the part (`Translation.hs:61-72`, cardano-ledger f649f975).
    */
  case Undecodable(part: BabbageTxPart, cause: EraTxError)
