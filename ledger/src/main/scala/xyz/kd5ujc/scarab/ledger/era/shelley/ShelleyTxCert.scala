// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import xyz.kd5ujc.scarab.codec.Node
import xyz.kd5ujc.scarab.ledger.DecoderVersion
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  IsShelleyTxCert,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCertRep,
  ShelleyTxCerts
}
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Shelley certificate: `ShelleyTxCert ShelleyEra` (`type TxCert ShelleyEra = ShelleyTxCert
  * ShelleyEra`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxCert.hs:122`), the representation the reference
  * shares up to Babbage ([[ShelleyTxCertRep]]), a type of its own.
  */
opaque type ShelleyTxCert = ShelleyTxCertRep

object ShelleyTxCert:
  given CanEqual[ShelleyTxCert, ShelleyTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Shelley)

  extension (c: ShelleyTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert ShelleyEra ~ ShelleyTxCert ShelleyEra` (`Shelley/TxCert.hs:122`, cardano-ledger
    * f649f975), which DELPL asks for (`Shelley/Rules/Delpl.hs:184`).
    */
  val isShelleyTxCert: IsShelleyTxCert[Shelley] = IsShelleyTxCert.of[Shelley]

  def decode(n: Node, layout: StateLayout): Either[EraTxError, ShelleyTxCert] =
    ShelleyTxCerts.decode(n, version, layout)

  private[era] def build(
      c: ShelleyTxCerts.Parsed,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTxCert] =
    ShelleyTxCerts.build(c, version, layout)

  /** `EraTxCert ShelleyEra` and `ShelleyEraTxCert ShelleyEra` (`Shelley/TxCert.hs:121-194`,
    * cardano-ledger f649f975).
    */
  val instance: ShelleyEraTxCertToBabbage[Shelley] = ShelleyTxCerts.Instance[Shelley]
