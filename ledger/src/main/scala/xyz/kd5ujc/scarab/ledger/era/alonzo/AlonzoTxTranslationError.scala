// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import xyz.kd5ujc.scarab.ledger.era.EraTxError

/** The part of a transaction that a translation through CBOR names when it fails: the labels
  * `translateEraThroughCBOR` is given (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/
  * Translation.hs:79-81`, cardano-ledger f649f975).
  */
enum AlonzoTxPart derives CanEqual:
  case TxBody
  case TxWits
  case TxAuxData

/** Why a Mary transaction does not carry into Alonzo ([[AlonzoTx.translate]]). */
enum AlonzoTxTranslationError derives CanEqual:
  /** A part does not read at Alonzo's version: the `DecoderError` of `TranslateEra AlonzoEra (Tx
    * TopTx)`, labelled with the part (`Translation.hs:73-81`, cardano-ledger f649f975).
    */
  case Undecodable(part: AlonzoTxPart, cause: EraTxError)
