// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

import scala.collection.immutable.SortedSet
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{Address, ByteStrings, DecodeField, DecoderVersion, TxIn}
import xyz.kd5ujc.scarab.ledger.Value as FlatValue
import xyz.kd5ujc.scarab.ledger.era.{
  AllegraTxBodyRep,
  EraTxError,
  EraTxOut,
  KeptUpdate,
  LedgerLevelTxInfo,
  MaryEraTxBody,
  ShelleyEraTxBody,
  ShelleyEraTxCertToBabbage,
  TopOnly,
  TxBody,
  TxLevel,
  ValidityInterval
}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Mary, Withdrawals}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** A Mary transaction body: `TxBody TopTx MaryEra`
  * (`eras/mary/impl/src/Cardano/Ledger/Mary/TxBody.hs:173-174, 183`, cardano-ledger f649f975), the
  * representation the reference shares between Allegra and Mary ([[AllegraTxBodyRep]]) with Mary's
  * outputs, certificates and update, and a multi-asset to mint (`MaryTxBodyRaw l = AllegraTxBodyRaw
  * MultiAsset l MaryEra`, `eras/mary/impl/src/Cardano/Ledger/Mary/TxBody.hs:86`), a type of its
  * own. Made only by [[MaryTxBody.decode]].
  */
opaque type MaryTxBody = AllegraTxBodyRep[Mary, Map[Bytes, Map[Bytes, BigInt]]]

object MaryTxBody:
  given CanEqual[MaryTxBody, MaryTxBody] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Mary)

  extension (b: MaryTxBody)
    /** The shared representation, read only. */
    def rep: AllegraTxBodyRep[Mary, Map[Bytes, Map[Bytes, BigInt]]] = b

  // Mary's readers of its fields at `version`, a pool's parameters in `layout`
  private def readers(
      layout: StateLayout,
      version: DecoderVersion
  ): AllegraTxBodyRep.Readers[Mary, Map[Bytes, Map[Bytes, BigInt]]] =
    given ByteStrings = ByteStrings.forLayout(version, layout)
    val build = ByteStrings.buildOf(layout)
    val mode = Address.Mode.at(version)
    AllegraTxBodyRep.Readers[Mary, Map[Bytes, Map[Bytes, BigInt]]](
      Era.Mary,
      MaryTxOut.read(_, mode, version, build),
      MaryTxCert.build(_, layout, version),
      n =>
        FlatValue
          .multiasset(
            n,
            DecodeField.Mint,
            signed = true,
            FlatValue.Decoding.of(Era.Mary, version),
            build
          )
          .leftMap(EraTxError.Decode(_)),
      Map.empty,
      Some(version)
    )

  /** A Mary body from its bytes (`DecCBOR (Annotator (TxBody l MaryEra))`, `Mem` of the raw body,
    * `Mary/TxBody.hs:92-95`, cardano-ledger f649f975), read by the decoder the two eras share
    * ([[AllegraTxBodyRep.decode]]) at Mary's decoder version.
    */
  def decode(raw: Bytes, layout: StateLayout): Either[EraTxError, MaryTxBody] =
    decodeAt(raw, layout, version)

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      raw: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, MaryTxBody] =
    AllegraTxBodyRep.decode(raw, readers(layout, version))

  /** [[decode]] of a body's item, parsed already with no detached record in it. */
  private[era] def fromItem(n: Node, layout: StateLayout): Either[EraTxError, MaryTxBody] =
    fromItemAt(n, layout, version)

  private[era] def fromItemAt(
      n: Node,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, MaryTxBody] =
    AllegraTxBodyRep.fromItem(n, readers(layout, version))

  /** `EraTxBody MaryEra`, `ShelleyEraTxBody MaryEra` and `MaryEraTxBodyEra MaryEra`
    * (`Mary/TxBody.hs:182-240`, cardano-ledger f649f975).
    */
  val instance
      : (ShelleyEraTxBody[Mary] & MaryEraTxBody[Mary]) { type Level[L <: TxLevel] = TopOnly[L] } =
    new ShelleyEraTxBody[Mary] with MaryEraTxBody[Mary]:
      type Level[L <: TxLevel] = TopOnly[L]
      override def top: TopOnly[TxLevel.Top] = TopOnly.Top
      override def levelOf[L <: TxLevel](level: LedgerLevelTxInfo[L, Mary]): TopOnly[L] =
        // the information's sub-transactions are none at Mary, which has no script context: only
        // the level is read
        level match
          case _: LedgerLevelTxInfo.LedgerTopTxInfo[?] => TopOnly.Top
      override def outputsOf: EraTxOut[Mary] = MaryTxOut.instance
      override def certsOf: ShelleyEraTxCertToBabbage[Mary] = MaryTxCert.instance
      override def id[L <: TxLevel](body: TxBody[L, Mary])(using l: TopOnly[L]): Bytes =
        l match
          case TopOnly.Top => (body: MaryTxBody).id
      override def inputs[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): SortedSet[TxIn] =
        l match
          case TopOnly.Top => (body: MaryTxBody).inputs
      override def outputs[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): Vector[MaryTxOut] =
        l match
          case TopOnly.Top => (body: MaryTxBody).outputs
      override def fee(body: MaryTxBody): Coin = body.fee
      override def withdrawals[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): Withdrawals =
        l match
          case TopOnly.Top => (body: MaryTxBody).withdrawals
      override def auxDataHash[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): Option[Bytes] =
        l match
          case TopOnly.Top => (body: MaryTxBody).auxDataHash
      override def certs[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): Vector[MaryTxCert] =
        l match
          case TopOnly.Top => (body: MaryTxBody).certs
      // `allInputsTxBodyF = inputsTxBodyL`, `Mary/TxBody.hs:208`, cardano-ledger f649f975
      override def allInputs(body: MaryTxBody): SortedSet[TxIn] = body.inputs
      // `spendableInputsTxBodyF = inputsTxBodyL`, `Mary/TxBody.hs:205`, cardano-ledger f649f975
      override def spendableInputs[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): SortedSet[TxIn] =
        l match
          case TopOnly.Top => (body: MaryTxBody).inputs
      // `updateTxBodyL`, `Mary/TxBody.hs:225-228`, cardano-ledger f649f975, with the bytes the node keeps
      // the proposal by
      override def keptUpdate(body: MaryTxBody): Option[KeptUpdate[Mary]] = body.update
      // `vldtTxBodyL`, `Mary/TxBody.hs:230-233`, cardano-ledger f649f975
      override def vldt[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): ValidityInterval =
        l match
          case TopOnly.Top => (body: MaryTxBody).vldt
      // `mintTxBodyL`, `Mary/TxBody.hs:235-239`, cardano-ledger f649f975
      override def mint[L <: TxLevel](body: TxBody[L, Mary])(using
          l: TopOnly[L]
      ): Map[Bytes, Map[Bytes, BigInt]] =
        l match
          case TopOnly.Top => (body: MaryTxBody).mint
