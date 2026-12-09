// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.ledger.{
  Address,
  ByteStrings,
  DecodeField,
  DecoderVersion,
  LedgerDecodeError,
  TxIn
}
import xyz.kd5ujc.scarab.ledger.era.{
  AllegraEraTxBody,
  AllegraTxBodyRep,
  EraTxError,
  EraTxOut,
  KeptUpdate,
  LedgerLevelTxInfo,
  ShelleyEraTxBody,
  ShelleyEraTxCertToBabbage,
  TopOnly,
  TxBody,
  TxLevel,
  ValidityInterval
}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Allegra, Withdrawals}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** An Allegra transaction body: `TxBody TopTx AllegraEra`
  * (`eras/allegra/impl/src/Cardano/Ledger/Allegra/TxBody.hs:254-255`, cardano-ledger f649f975), the
  * representation the reference shares between Allegra and Mary ([[AllegraTxBodyRep]]) with
  * Allegra's outputs, certificates and update, and nothing to mint (`AllegraTxBodyRaw ()`), a type
  * of its own. Made only by [[AllegraTxBody.decode]].
  */
opaque type AllegraTxBody = AllegraTxBodyRep[Allegra, Unit]

object AllegraTxBody:
  given CanEqual[AllegraTxBody, AllegraTxBody] = CanEqual.derived

  private val version: DecoderVersion = DecoderVersion.of(Era.Allegra)

  extension (b: AllegraTxBody)
    /** The shared representation, read only. */
    def rep: AllegraTxBodyRep[Allegra, Unit] = b

  /** Allegra's mint, `()`, read as `DecCBOR ()` reads it: `decodeNull`
    * (`libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:125-126`,
    * cardano-ledger f649f975), as the flat decoder reads Allegra's key 9.
    */
  private def unit(n: Node): Either[EraTxError, Unit] = n.value match
    case xyz.kd5ujc.scarab.codec.Value.Null => Right(())
    case other =>
      Left(
        EraTxError.Decode(
          LedgerDecodeError.Expected(DecodeField.Mint, LedgerDecodeError.Shape.Null, other)
        )
      )

  // Allegra's readers of its fields at `version`, a pool's parameters in `layout`
  private def readers(
      layout: StateLayout,
      version: DecoderVersion
  ): AllegraTxBodyRep.Readers[Allegra, Unit] =
    given ByteStrings = ByteStrings.of(version)
    val mode = Address.Mode.at(version)
    AllegraTxBodyRep.Readers[Allegra, Unit](
      Era.Allegra,
      AllegraTxOut.read(_, mode),
      AllegraTxCert.build(_, layout, version),
      unit,
      (),
      Some(version)
    )

  /** An Allegra body from its bytes (`DecCBOR (Annotator (TxBody l AllegraEra))`, `Mem` of the raw
    * body, `Allegra/TxBody.hs:257-260`, cardano-ledger f649f975), read by the decoder the two eras
    * share ([[AllegraTxBodyRep.decode]]) at Allegra's decoder version.
    */
  def decode(raw: Bytes, layout: StateLayout): Either[EraTxError, AllegraTxBody] =
    decodeAt(raw, layout, version)

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      raw: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxBody] =
    AllegraTxBodyRep.decode(raw, readers(layout, version))

  /** [[decode]] of a body's item, parsed already with no detached record in it. */
  private[era] def fromItem(n: Node, layout: StateLayout): Either[EraTxError, AllegraTxBody] =
    fromItemAt(n, layout, version)

  private[era] def fromItemAt(
      n: Node,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTxBody] =
    AllegraTxBodyRep.fromItem(n, readers(layout, version))

  /** `EraTxBody AllegraEra`, `ShelleyEraTxBody AllegraEra` and `AllegraEraTxBodyEra AllegraEra`
    * (`Allegra/TxBody.hs:335-391`, cardano-ledger f649f975).
    */
  val instance: (ShelleyEraTxBody[Allegra] & AllegraEraTxBody[Allegra]) {
    type Level[L <: TxLevel] = TopOnly[L]
  } =
    new ShelleyEraTxBody[Allegra] with AllegraEraTxBody[Allegra]:
      type Level[L <: TxLevel] = TopOnly[L]
      override def top: TopOnly[TxLevel.Top] = TopOnly.Top
      override def levelOf[L <: TxLevel](level: LedgerLevelTxInfo[L, Allegra]): TopOnly[L] =
        // the information's sub-transactions are none at Allegra, which has no script context: only
        // the level is read
        level match
          case _: LedgerLevelTxInfo.LedgerTopTxInfo[?] => TopOnly.Top
      override def outputsOf: EraTxOut[Allegra] = AllegraTxOut.instance
      override def certsOf: ShelleyEraTxCertToBabbage[Allegra] = AllegraTxCert.instance
      override def id[L <: TxLevel](body: TxBody[L, Allegra])(using l: TopOnly[L]): Bytes =
        l match
          case TopOnly.Top => (body: AllegraTxBody).id
      override def inputs[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): SortedSet[TxIn] =
        l match
          case TopOnly.Top => (body: AllegraTxBody).inputs
      override def outputs[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): Vector[AllegraTxOut] =
        l match
          case TopOnly.Top => (body: AllegraTxBody).outputs
      override def fee(body: AllegraTxBody): Coin = body.fee
      override def withdrawals[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): Withdrawals =
        l match
          case TopOnly.Top => (body: AllegraTxBody).withdrawals
      override def auxDataHash[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): Option[Bytes] =
        l match
          case TopOnly.Top => (body: AllegraTxBody).auxDataHash
      override def certs[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): Vector[AllegraTxCert] =
        l match
          case TopOnly.Top => (body: AllegraTxBody).certs
      // `allInputsTxBodyF = inputsTxBodyL`, `Allegra/TxBody.hs:363`, cardano-ledger f649f975
      override def allInputs(body: AllegraTxBody): SortedSet[TxIn] = body.inputs
      // `spendableInputsTxBodyF = inputsTxBodyL`, `Allegra/TxBody.hs:360`, cardano-ledger f649f975
      override def spendableInputs[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): SortedSet[TxIn] =
        l match
          case TopOnly.Top => (body: AllegraTxBody).inputs
      // `updateTxBodyL`, `Allegra/TxBody.hs:382-385`, cardano-ledger f649f975, with the bytes the node keeps
      // the proposal by
      override def keptUpdate(body: AllegraTxBody): Option[KeptUpdate[Allegra]] = body.update
      // `vldtTxBodyL`, `Allegra/TxBody.hs:388-391`, cardano-ledger f649f975
      override def vldt[L <: TxLevel](body: TxBody[L, Allegra])(using
          l: TopOnly[L]
      ): ValidityInterval =
        l match
          case TopOnly.Top => (body: AllegraTxBody).vldt
