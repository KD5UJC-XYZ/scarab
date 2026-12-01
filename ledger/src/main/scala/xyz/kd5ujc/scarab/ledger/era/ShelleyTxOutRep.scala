// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import xyz.kd5ujc.scarab.codec.Bytes
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.{Address, Datum}
import xyz.kd5ujc.scarab.ledger.state.{Coin, CompactCoin}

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
    * outputs cannot, native assets, a datum, a reference script or a coin outside `Word64`
    * ([[compactCoin]]).
    */
  private[era] def adaOnlyFromStored(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, ShelleyTxOutRep[AdaValue]] =
    for
      _ <- Either.cond(out.value.assets.isEmpty, (), EraTxError.NotInEra(EraField.MultiAsset))
      _ <- noDatumNorScript(out)
      coin <- compactCoin(out)
    yield ShelleyTxOutRep(out.raw, out.address, AdaValue(coin.toBigInt), out.valueSize)

  /** The stored output's coin as a compact coin, the proof the readers build the output's lovelace
    * from; refused if it is outside `Word64`, a negative one among them: an output holds its value
    * compact (`txOutCompactValue`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/TxOut.hs:56-59`),
    * a coin's compact form is a `Word64` (`instance Compactible Coin`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:147-154`), and so is the coin of Mary's
    * compact value (`CompactValueAdaOnly`, `CompactValueMultiAsset`,
    * `eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:420-426`), cardano-ledger f649f975. The
    * refusal is the vocabulary's of a compact coin out of range ([[CompactCoin.fromCoin]]).
    */
  private[era] def compactCoin(
      out: xyz.kd5ujc.scarab.ledger.TxOut
  ): Either[EraTxError, CompactCoin] =
    CompactCoin.fromCoin(Coin(out.value.coin)).leftMap(EraTxError.Vocab(_))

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

  /** The output in the form the store keeps: its bytes, address, value and the value's size as they
    * arrived, with no datum and no reference script. It gives back the stored output the era's read
    * took, but for a Mary value with a zero quantity or an empty policy, which Mary's canonical
    * value drops when it is read.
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
