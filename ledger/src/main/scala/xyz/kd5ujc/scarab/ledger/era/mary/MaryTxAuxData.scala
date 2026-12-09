// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.DecoderVersion
import xyz.kd5ujc.scarab.ledger.era.{AllegraEraTxAuxData, AllegraTxAuxDataRep, EraTxError}
import xyz.kd5ujc.scarab.ledger.state.Mary
import xyz.kd5ujc.scarab.protocol.Era

/** Mary's auxiliary data: `AllegraTxAuxData MaryEra` (`type TxAuxData MaryEra = AllegraTxAuxData
  * MaryEra`, cardano-ledger f649f975 `eras/mary/impl/src/Cardano/Ledger/Mary/TxAuxData.hs:27-28`),
  * the representation Allegra and Mary share ([[AllegraTxAuxDataRep]]) with Mary's native scripts,
  * a type of its own. Made only by [[MaryTxAuxData.decode]].
  */
opaque type MaryTxAuxData = AllegraTxAuxDataRep[MaryTimelock]

object MaryTxAuxData:
  given CanEqual[MaryTxAuxData, MaryTxAuxData] = CanEqual.derived

  extension (a: MaryTxAuxData)
    /** The shared representation, read only. */
    def rep: AllegraTxAuxDataRep[MaryTimelock] = a

  /** Mary's auxiliary data from its bytes, read by the decoder the two eras share at Mary's decoder
    * version ([[AllegraTxAuxDataRep.decode]]), each native script by Mary's reader.
    */
  def decode(raw: Bytes): Either[EraTxError, MaryTxAuxData] =
    AllegraTxAuxDataRep.decode(raw, Era.Mary)(n => MaryTimelock.read(n))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def decodeAt(
      raw: Bytes,
      version: DecoderVersion
  ): Either[EraTxError, MaryTxAuxData] =
    AllegraTxAuxDataRep.decodeAt(raw, Era.Mary, version)(n => MaryTimelock.read(n))

  /** [[decode]] of auxiliary data's item, parsed already with no detached record in it. */
  private[era] def fromItem(n: Node): Either[EraTxError, MaryTxAuxData] =
    AllegraTxAuxDataRep.fromItem(n, Era.Mary)(x => MaryTimelock.read(x))

  private[era] def fromItemAt(
      n: Node,
      version: DecoderVersion
  ): Either[EraTxError, MaryTxAuxData] =
    AllegraTxAuxDataRep.fromItemAt(n, version)(x => MaryTimelock.read(x))

  /** `EraTxAuxData MaryEra` and `AllegraEraTxAuxData MaryEra` ([[AllegraTxAuxDataRep.Instance]]).
    */
  val instance: AllegraEraTxAuxData[Mary] = AllegraTxAuxDataRep.Instance[Mary]
