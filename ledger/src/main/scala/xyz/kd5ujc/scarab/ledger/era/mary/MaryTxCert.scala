// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import xyz.kd5ujc.scarab.ledger.{Certificate, DecoderVersion}
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  IsShelleyTxCert,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCertRep,
  ShelleyTxCerts
}
import xyz.kd5ujc.scarab.ledger.state.Mary
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Mary certificate: `ShelleyTxCert MaryEra` (`type TxCert MaryEra = ShelleyTxCert MaryEra`,
  * cardano-ledger f649f975 `eras/mary/impl/src/Cardano/Ledger/Mary/TxCert.hs:26`), the
  * representation the reference shares from Shelley ([[ShelleyTxCertRep]]), a type of its own. Made
  * only by Mary's body decoder (through [[fromFlat]]) and the builders of its classes.
  */
opaque type MaryTxCert = ShelleyTxCertRep

object MaryTxCert:
  given CanEqual[MaryTxCert, MaryTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Mary)

  extension (c: MaryTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert MaryEra ~ ShelleyTxCert MaryEra`, which DELPL asks for: the representation, read only,
    * of the equality the compiler proves here alone, where the opaque type is its representation.
    */
  val isShelleyTxCert: IsShelleyTxCert[Mary] = IsShelleyTxCert.of[Mary]

  /** The Mary certificate of a flat one the flat certificate reader read at Mary, at its decoder
    * version ([[ShelleyTxCerts.fromFlat]]); a pool's parameters in `layout`.
    */
  private[era] def fromFlat(c: Certificate, layout: StateLayout): Either[EraTxError, MaryTxCert] =
    ShelleyTxCerts.fromFlat(c, version, layout)

  /** `EraTxCert MaryEra` and `ShelleyEraTxCert MaryEra`: Shelley's, over Mary's certificates
    * ([[ShelleyTxCerts.Instance]]).
    */
  val instance: ShelleyEraTxCertToBabbage[Mary] = ShelleyTxCerts.Instance[Mary]
