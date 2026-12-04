// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.ledger.{Certificate, DecoderVersion}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  IsShelleyTxCert,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCertRep,
  ShelleyTxCerts
}
import xyz.kd5ujc.scarab.ledger.state.Allegra
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** An Allegra certificate: `ShelleyTxCert AllegraEra` (`type TxCert AllegraEra = ShelleyTxCert
  * AllegraEra`, cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxCert.hs:12`), the representation the reference
  * shares from Shelley ([[ShelleyTxCertRep]]), a type of its own. Made only by Allegra's body
  * decoder (through [[fromFlat]]) and the builders of its classes.
  */
opaque type AllegraTxCert = ShelleyTxCertRep

object AllegraTxCert:
  given CanEqual[AllegraTxCert, AllegraTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Allegra)

  extension (c: AllegraTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert AllegraEra ~ ShelleyTxCert AllegraEra`, which DELPL asks for: the representation, read
    * only, of the equality the compiler proves here alone, where the opaque type is its
    * representation.
    */
  val isShelleyTxCert: IsShelleyTxCert[Allegra] = IsShelleyTxCert.of[Allegra]

  /** The Allegra certificate of a flat one the flat certificate reader read at Allegra, at its
    * decoder version ([[ShelleyTxCerts.fromFlat]]); a pool's parameters in `layout`.
    */
  private[era] def fromFlat(
      c: Certificate,
      layout: StateLayout
  ): Either[EraTxError, AllegraTxCert] =
    ShelleyTxCerts.fromFlat(c, version, layout)

  /** `EraTxCert AllegraEra` and `ShelleyEraTxCert AllegraEra`: Shelley's, over Allegra's
    * certificates ([[ShelleyTxCerts.Instance]]).
    */
  val instance: ShelleyEraTxCertToBabbage[Allegra] = ShelleyTxCerts.Instance[Allegra]
