// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.codec.Node
import xyz.kd5ujc.scarab.ledger.DecoderVersion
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
  * shares from Shelley ([[ShelleyTxCertRep]]), a type of its own.
  */
opaque type AllegraTxCert = ShelleyTxCertRep

object AllegraTxCert:
  given CanEqual[AllegraTxCert, AllegraTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Allegra)

  extension (c: AllegraTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert AllegraEra ~ ShelleyTxCert AllegraEra`, which DELPL asks for. */
  val isShelleyTxCert: IsShelleyTxCert[Allegra] = IsShelleyTxCert.of[Allegra]

  def decode(n: Node, layout: StateLayout): Either[EraTxError, AllegraTxCert] =
    ShelleyTxCerts.decode(n, version, layout)

  private[era] def build(
      c: ShelleyTxCerts.Parsed,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxCert] =
    ShelleyTxCerts.build(c, version, layout)

  /** `EraTxCert AllegraEra` and `ShelleyEraTxCert AllegraEra`: Shelley's, over Allegra's
    * certificates ([[ShelleyTxCerts.Instance]]).
    */
  val instance: ShelleyEraTxCertToBabbage[Allegra] = ShelleyTxCerts.Instance[Allegra]
