// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import xyz.kd5ujc.scarab.codec.Node
import xyz.kd5ujc.scarab.ledger.DecoderVersion
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  IsShelleyTxCert,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCertRep,
  ShelleyTxCerts
}
import xyz.kd5ujc.scarab.ledger.state.Alonzo
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** An Alonzo certificate: `ShelleyTxCert AlonzoEra` (`type TxCert AlonzoEra = ShelleyTxCert
  * AlonzoEra`, cardano-ledger f649f975 `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxCert.hs:12`),
  * the representation the reference shares from Shelley ([[ShelleyTxCertRep]]), a type of its own.
  */
opaque type AlonzoTxCert = ShelleyTxCertRep

object AlonzoTxCert:
  given CanEqual[AlonzoTxCert, AlonzoTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Alonzo)

  extension (c: AlonzoTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert AlonzoEra ~ ShelleyTxCert AlonzoEra` (`Alonzo/TxCert.hs:12`, cardano-ledger f649f975),
    * which DELPL asks for (`Shelley/Rules/Delpl.hs:184`).
    */
  val isShelleyTxCert: IsShelleyTxCert[Alonzo] = IsShelleyTxCert.of[Alonzo]

  def decode(n: Node, layout: StateLayout): Either[EraTxError, AlonzoTxCert] =
    ShelleyTxCerts.decode(n, version, layout)

  private[era] def build(
      c: ShelleyTxCerts.Parsed,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AlonzoTxCert] =
    ShelleyTxCerts.build(c, version, layout)

  /** `EraTxCert AlonzoEra` and `ShelleyEraTxCert AlonzoEra` (`Shelley/TxCert.hs:121-194`,
    * cardano-ledger f649f975).
    */
  val instance: ShelleyEraTxCertToBabbage[Alonzo] = ShelleyTxCerts.Instance[Alonzo]
