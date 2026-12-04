// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.conway

import xyz.kd5ujc.scarab.ledger.era.EraTxError

/** The part of a transaction that a translation through CBOR names when it fails: the labels
  * `translateEraThroughCBOR` is given (`eras/conway/impl/src/Cardano/Ledger/Conway/
  * Translation.hs:95-97`, cardano-ledger f649f975).
  */
enum ConwayTxPart derives CanEqual:
  case TxBody
  case TxWitness
  case AuxData

/** Why a Babbage transaction does not carry into Conway ([[ConwayTx.translate]]). */
enum ConwayTxTranslationError derives CanEqual:
  /** A part does not read at Conway's version: the `DecoderError` of `TranslateEra ConwayEra (Tx
    * TopTx)`, labelled with the part (`Translation.hs:89-97`, cardano-ledger f649f975).
    */
  case Undecodable(part: ConwayTxPart, cause: EraTxError)
