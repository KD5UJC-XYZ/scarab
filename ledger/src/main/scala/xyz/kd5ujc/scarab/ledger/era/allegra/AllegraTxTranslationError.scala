// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.ledger.era.EraTxError

/** Why a Shelley transaction does not carry into Allegra ([[AllegraTx.translate]]). */
enum AllegraTxTranslationError derives CanEqual:
  /** The transaction does not read at Allegra's version: the `DecoderError` of `TranslateEra
    * AllegraEra (Tx TopTx)`, whose one read is labelled `"ShelleyTx"`
    * (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:74-76`, cardano-ledger
    * f649f975).
    */
  case Undecodable(cause: EraTxError)
