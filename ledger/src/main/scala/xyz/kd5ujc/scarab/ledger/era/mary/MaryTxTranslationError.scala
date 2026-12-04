// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import xyz.kd5ujc.scarab.ledger.era.EraTxError

/** Why an Allegra transaction does not carry into Mary ([[MaryTx.translate]]). */
enum MaryTxTranslationError derives CanEqual:
  /** The transaction does not read at Mary's version: the `DecoderError` of `TranslateEra MaryEra
    * (Tx TopTx)`, whose one read is labelled `"AllegraTx"`
    * (`eras/mary/impl/src/Cardano/Ledger/Mary/Translation.hs:63-65`, cardano-ledger f649f975).
    */
  case Undecodable(cause: EraTxError)
