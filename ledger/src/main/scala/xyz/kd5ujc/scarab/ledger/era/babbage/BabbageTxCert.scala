// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

import xyz.kd5ujc.scarab.codec.Node
import xyz.kd5ujc.scarab.ledger.DecoderVersion
import xyz.kd5ujc.scarab.ledger.era.{
  EraTxError,
  IsShelleyTxCert,
  ShelleyEraTxCertToBabbage,
  ShelleyTxCertRep,
  ShelleyTxCerts
}
import xyz.kd5ujc.scarab.ledger.state.Babbage
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Babbage certificate: `ShelleyTxCert BabbageEra` (`type TxCert BabbageEra = ShelleyTxCert
  * BabbageEra`, cardano-ledger f649f975
  * `eras/babbage/impl/src/Cardano/Ledger/Babbage/TxCert.hs:12`), the representation the reference
  * shares from Shelley ([[ShelleyTxCertRep]]), a type of its own.
  */
opaque type BabbageTxCert = ShelleyTxCertRep

object BabbageTxCert:
  given CanEqual[BabbageTxCert, BabbageTxCert] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Babbage)

  extension (c: BabbageTxCert)
    /** The shared representation, read only. */
    def rep: ShelleyTxCertRep = c

  /** `TxCert BabbageEra ~ ShelleyTxCert BabbageEra` (`Babbage/TxCert.hs:12`, cardano-ledger
    * f649f975), which DELPL asks for (`Shelley/Rules/Delpl.hs:184`).
    */
  val isShelleyTxCert: IsShelleyTxCert[Babbage] = IsShelleyTxCert.of[Babbage]

  def decode(n: Node, layout: StateLayout): Either[EraTxError, BabbageTxCert] =
    ShelleyTxCerts.decode(n, version, layout)

  private[era] def build(
      c: ShelleyTxCerts.Parsed,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, BabbageTxCert] =
    ShelleyTxCerts.build(c, version, layout)

  /** `EraTxCert BabbageEra` and `ShelleyEraTxCert BabbageEra` (`Shelley/TxCert.hs:121-194`,
    * cardano-ledger f649f975).
    */
  val instance: ShelleyEraTxCertToBabbage[Babbage] = ShelleyTxCerts.Instance[Babbage]
