// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Address, Datum}

/** The output the reference shares from Shelley to Mary (`ShelleyTxOut era`, cardano-ledger
  * f649f975 `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:56-59`): an address and a value,
  * with the bytes it arrived as. Parameterised by what differs between the eras, the value: `V =`
  * [[AdaValue]] behind the Shelley and Allegra outputs, [[MultiAssetValue]] behind Mary's.
  *
  * Two outputs are equal when their address and value are, as the reference's derived `Eq` compares
  * its compact fields (`Shelley/TxOut.hs:124`, cardano-ledger f649f975): the bytes an output
  * arrived as, and its value's size, are kept beside them and are not compared.
  *
  * @param valueSize
  *   the size in bytes of the value as it arrived, as the flat output keeps it
  */
final case class ShelleyTxOutRep[V](raw: Bytes, address: Address, value: V, valueSize: Int):
  override def equals(that: Any): Boolean = that match
    case o: ShelleyTxOutRep[?] => address == o.address && value == o.value
    case _                     => false
  override def hashCode(): Int = (address, value).hashCode

object ShelleyTxOutRep:
  /** A stored output read as an output of lovelace only, Shelley's or Allegra's (the reference's
    * `indexedUnpackM` reads it in the era of the ledger state): refused if it holds what their
    * outputs cannot, native assets, a datum or a reference script.
    */
  private[era] def adaOnlyFromStored(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, ShelleyTxOutRep[AdaValue]] =
    for
      _ <- Either.cond(out.value.assets.isEmpty, (), EraTxError.NotInEra(EraField.MultiAsset))
      _ <- noDatumNorScript(out)
      // an output's coin is a `Word64` (`CompactForm Coin`), so no output holds a negative one
      ada <- Either.cond(
        out.value.coin >= 0,
        AdaValue(out.value.coin),
        EraTxError.NotInEra(EraField.NegativeValue)
      )
    yield ShelleyTxOutRep(out.raw, out.address, ada, out.valueSize)

  /** Refused if the stored output holds a datum or a reference script, which no output of Shelley,
    * Allegra or Mary has.
    */
  private[era] def noDatumNorScript(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, Unit] =
    for
      _ <- Either.cond(out.datum == Datum.NoDatum, (), EraTxError.NotInEra(EraField.Datum))
      _ <- Either.cond(out.scriptRef.isEmpty, (), EraTxError.NotInEra(EraField.ReferenceScript))
    yield ()

  /** The output in the form the store keeps, the inverse of the read from it: its bytes, address,
    * value and the value's size as they arrived, with no datum and no reference script.
    */
  private[era] def toStored[V](
      out: ShelleyTxOutRep[V]
  )(stored: V => xyz.kd5ujc.scarab.ledger.Value): xyz.kd5ujc.scarab.ledger.TxOut =
    xyz.kd5ujc.scarab.ledger.TxOut(
      out.raw,
      out.address,
      stored(out.value),
      Datum.NoDatum,
      None,
      out.valueSize
    )
