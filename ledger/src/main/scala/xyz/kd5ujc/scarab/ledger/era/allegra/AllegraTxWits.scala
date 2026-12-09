// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.DecoderVersion
import xyz.kd5ujc.scarab.ledger.era.{EraTxError, EraTxWits, ShelleyTxWitsRep}
import xyz.kd5ujc.scarab.ledger.state.Allegra
import xyz.kd5ujc.scarab.protocol.Era

/** Allegra's witness set: `ShelleyTxWits AllegraEra` (`type TxWits AllegraEra = ShelleyTxWits
  * AllegraEra`, cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxWits.hs:22-23`), the representation the eras
  * from Shelley to Mary share ([[ShelleyTxWitsRep]]) with Allegra's time-lock scripts, by hash, a
  * type of its own. Made only by [[AllegraTxWits.decode]].
  */
opaque type AllegraTxWits = ShelleyTxWitsRep[AllegraTimelock]

object AllegraTxWits extends ShelleyTxWitsRep.Fields[AllegraTxWits, AllegraTimelock]:
  given CanEqual[AllegraTxWits, AllegraTxWits] = CanEqual.derived

  private def readersAt(version: DecoderVersion): ShelleyTxWitsRep.Readers[AllegraTimelock] =
    ShelleyTxWitsRep.Readers(
      Era.Allegra,
      n => AllegraTimelock.read(n),
      AllegraTimelock.instance.hashScript(_),
      Some(version)
    )

  private val readers: ShelleyTxWitsRep.Readers[AllegraTimelock] =
    ShelleyTxWitsRep.Readers(
      Era.Allegra,
      n => AllegraTimelock.read(n),
      AllegraTimelock.instance.hashScript(_)
    )

  /** Allegra's witness set from its bytes, read by the reader the eras from Shelley to Mary share
    * ([[ShelleyTxWitsRep.decode]]) at Allegra's decoder version, a script by Allegra's time-lock
    * reader.
    */
  def decode(raw: Bytes): Either[EraTxError, AllegraTxWits] = ShelleyTxWitsRep.decode(raw, readers)

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      raw: Bytes,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxWits] =
    ShelleyTxWitsRep.decode(raw, readersAt(version))

  /** [[decode]] of a witness set's item, parsed already with no detached record in it. */
  private[era] def fromItem(n: Node): Either[EraTxError, AllegraTxWits] =
    ShelleyTxWitsRep.fromItem(n, readers)

  private[era] def fromItemAt(
      n: Node,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxWits] =
    ShelleyTxWitsRep.fromItem(n, readersAt(version))

  /** `EraTxWits AllegraEra`: Shelley's lenses over Allegra's witness set. */
  val instance: EraTxWits[Allegra] = ShelleyTxWitsRep.Instance[Allegra](AllegraTimelock.instance)
