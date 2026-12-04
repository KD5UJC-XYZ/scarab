// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, EraTxWits, ShelleyTxWitsRep}
import xyz.kd5ujc.scarab.ledger.state.Shelley
import xyz.kd5ujc.scarab.protocol.Era

/** Shelley's witness set: `ShelleyTxWits ShelleyEra` (`type TxWits ShelleyEra = ShelleyTxWits
  * ShelleyEra`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxWits.hs:162`), the representation Shelley's
  * witness set has ([[ShelleyTxWitsRep]]) with Shelley's scripts, by hash, a type of its own. Made
  * only by [[ShelleyTxWits.decode]].
  */
opaque type ShelleyTxWits = ShelleyTxWitsRep[ShelleyMultiSig]

object ShelleyTxWits extends ShelleyTxWitsRep.Fields[ShelleyTxWits, ShelleyMultiSig]:
  given CanEqual[ShelleyTxWits, ShelleyTxWits] = CanEqual.derived

  private val readers: ShelleyTxWitsRep.Readers[ShelleyMultiSig] =
    ShelleyTxWitsRep.Readers(
      Era.Shelley,
      n => ShelleyMultiSig.read(n),
      ShelleyMultiSig.instance.hashScript(_)
    )

  /** A Shelley witness set from its bytes, read by the reader the eras from Shelley to Mary share
    * ([[ShelleyTxWitsRep.decode]]) at Shelley's decoder version, 2, a script by Shelley's reader.
    */
  def decode(raw: Bytes): Either[EraTxError, ShelleyTxWits] =
    ShelleyTxWitsRep.decode(raw, readers)

  /** [[decode]] of a witness set's item, parsed already with no detached record in it
    * ([[ShelleyTx.fromEnvelope]]).
    */
  private[shelley] def fromItem(n: Node): Either[EraTxError, ShelleyTxWits] =
    ShelleyTxWitsRep.fromItem(n, readers)

  /** `EraTxWits ShelleyEra` (`Shelley/TxWits.hs:161-173`, cardano-ledger f649f975): Shelley's
    * lenses.
    */
  val instance: EraTxWits[Shelley] = ShelleyTxWitsRep.Instance[Shelley](ShelleyMultiSig.instance)
