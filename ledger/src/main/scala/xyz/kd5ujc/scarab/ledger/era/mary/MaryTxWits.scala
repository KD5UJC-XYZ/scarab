// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, EraTxWits, ShelleyTxWitsRep}
import xyz.kd5ujc.scarab.ledger.state.Mary
import xyz.kd5ujc.scarab.protocol.Era

/** Mary's witness set: `ShelleyTxWits MaryEra` (`type TxWits MaryEra = ShelleyTxWits MaryEra`,
  * cardano-ledger f649f975 `eras/mary/impl/src/Cardano/Ledger/Mary/TxWits.hs:22-23`), the
  * representation the eras from Shelley to Mary share ([[ShelleyTxWitsRep]]) with Mary's time-lock
  * scripts, by hash, a type of its own. Made only by [[MaryTxWits.decode]].
  */
opaque type MaryTxWits = ShelleyTxWitsRep[MaryTimelock]

object MaryTxWits extends ShelleyTxWitsRep.Fields[MaryTxWits, MaryTimelock]:
  given CanEqual[MaryTxWits, MaryTxWits] = CanEqual.derived

  private val readers: ShelleyTxWitsRep.Readers[MaryTimelock] =
    ShelleyTxWitsRep.Readers(
      Era.Mary,
      n => MaryTimelock.read(n),
      MaryTimelock.instance.hashScript(_)
    )

  /** Mary's witness set from its bytes, read by the reader the eras from Shelley to Mary share
    * ([[ShelleyTxWitsRep.decode]]) at Mary's decoder version, a script by Mary's time-lock reader.
    */
  def decode(raw: Bytes): Either[EraTxError, MaryTxWits] = ShelleyTxWitsRep.decode(raw, readers)

  /** [[decode]] of a witness set's item, parsed already with no detached record in it. */
  private[era] def fromItem(n: Node): Either[EraTxError, MaryTxWits] =
    ShelleyTxWitsRep.fromItem(n, readers)

  /** `EraTxWits MaryEra`: Shelley's lenses over Mary's witness set. */
  val instance: EraTxWits[Mary] = ShelleyTxWitsRep.Instance[Mary](MaryTimelock.instance)
