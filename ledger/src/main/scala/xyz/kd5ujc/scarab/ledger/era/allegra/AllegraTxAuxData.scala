// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.DecoderVersion
import xyz.kd5ujc.scarab.ledger.era.{AllegraEraTxAuxData, AllegraTxAuxDataRep, EraTxError}
import xyz.kd5ujc.scarab.ledger.state.Allegra
import xyz.kd5ujc.scarab.protocol.Era

/** Allegra's auxiliary data: `AllegraTxAuxData AllegraEra` (`type TxAuxData AllegraEra =
  * AllegraTxAuxData AllegraEra`, cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/TxAuxData.hs:97-98`), the representation Allegra
  * and Mary share ([[AllegraTxAuxDataRep]]) with Allegra's native scripts, a type of its own. Made
  * only by [[AllegraTxAuxData.decode]].
  */
opaque type AllegraTxAuxData = AllegraTxAuxDataRep[AllegraTimelock]

object AllegraTxAuxData:
  given CanEqual[AllegraTxAuxData, AllegraTxAuxData] = CanEqual.derived

  extension (a: AllegraTxAuxData)
    /** The shared representation, read only. */
    def rep: AllegraTxAuxDataRep[AllegraTimelock] = a

  /** Allegra's auxiliary data from its bytes, read by the decoder the two eras share at Allegra's
    * decoder version ([[AllegraTxAuxDataRep.decode]]), each native script by Allegra's reader.
    */
  def decode(raw: Bytes): Either[EraTxError, AllegraTxAuxData] =
    AllegraTxAuxDataRep.decode(raw, Era.Allegra)(n => AllegraTimelock.read(n))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def decodeAt(
      raw: Bytes,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxAuxData] =
    AllegraTxAuxDataRep.decodeAt(raw, Era.Allegra, version)(n => AllegraTimelock.read(n))

  /** [[decode]] of auxiliary data's item, parsed already with no detached record in it. */
  private[era] def fromItem(n: Node): Either[EraTxError, AllegraTxAuxData] =
    AllegraTxAuxDataRep.fromItem(n, Era.Allegra)(x => AllegraTimelock.read(x))

  private[era] def fromItemAt(
      n: Node,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxAuxData] =
    AllegraTxAuxDataRep.fromItemAt(n, version)(x => AllegraTimelock.read(x))

  /** `EraTxAuxData AllegraEra` and `AllegraEraTxAuxData AllegraEra`
    * ([[AllegraTxAuxDataRep.Instance]]).
    */
  val instance: AllegraEraTxAuxData[Allegra] = AllegraTxAuxDataRep.Instance[Allegra]
