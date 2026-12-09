// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  TxEnvelope
}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}
import xyz.kd5ujc.scarab.ledger.era.{
  AllegraTx,
  AlonzoEraTx,
  AlonzoEraTxAuxData,
  AlonzoEraTxWits,
  AlonzoTx as AlonzoTxFunctions,
  EraTxAuxData,
  EraTxBody,
  EraTxError,
  EraTxWits,
  IsPhase2Valid,
  PParams,
  TopOnly,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.state.{Alonzo, Coin}

/** An Alonzo transaction: `AlonzoTx TopTx AlonzoEra` (`newtype Tx l AlonzoEra = MkAlonzoTx
  * (AlonzoTx l AlonzoEra)`, cardano-ledger f649f975
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:218`, over `data AlonzoTx l era`, `:205-212`):
  * its body, witness set, phase-two flag and auxiliary data, each Alonzo's. Made only by
  * [[AlonzoTx.decode]] and [[AlonzoTx.fromEnvelope]].
  */
final class AlonzoTx private (
    val body: AlonzoTxBody,
    val wits: AlonzoTxWits,
    val isValid: IsPhase2Valid,
    val auxData: Option[AlonzoTxAuxData]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (body, wits, isValid, auxData)
  override def equals(that: Any): Boolean = that match
    case o: AlonzoTx => fields == o.fields
    case _           => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"AlonzoTx($fields)"

  /** The transaction with the phase-two flag `valid` (`isValidTxL`), its parts as they are. */
  def withIsValid(valid: IsPhase2Valid): AlonzoTx = new AlonzoTx(body, wits, valid, auxData)

  /** `sizeTxForFeeCalculation`: a list header of one byte and the parts' bytes, one for no
    * auxiliary data.
    */
  def sizeTxForFeeCalculation: Long =
    1L + body.raw.size + wits.raw.size + auxData.fold(1L)(_.raw.size.toLong)

object AlonzoTx:
  given CanEqual[AlonzoTx, AlonzoTx] = CanEqual.derived

  /** A transaction of an Alonzo block, its parts read by Alonzo's decoders, a pool's parameters in
    * `layout` ([[AlonzoTxBody.decode]], [[AlonzoTxWits.decode]], [[AlonzoTxAuxData.decode]]): the
    * body, the witness set and the auxiliary data in that order, the first refusal the
    * transaction's (`DecCBOR (Annotator (Tx l AlonzoEra))`, `Alonzo/Tx.hs:282-283`, through
    * `DecCBOR (Annotator (AlonzoTx l era))`, `:526-554`, cardano-ledger f649f975).
    */
  def decode(t: Block.Transaction, layout: StateLayout): Either[EraTxError, AlonzoTx] =
    decodeAt(t, layout, DecoderVersion.of(Era.Alonzo))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      t: Block.Transaction,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AlonzoTx] =
    (
      AlonzoTxBody.decodeAt(t.body, layout, version),
      AlonzoTxWits.decodeAt(t.witnesses, version),
      t.auxiliaryData.traverse(AlonzoTxAuxData.decodeAt(_, version))
    ).mapN((body, wits, aux) => AlonzoTx(body, wits, IsPhase2Valid.of(t.isValid), aux))

  /** A whole Alonzo transaction as a client or a peer submits it (`decodeRecordNamed "AlonzoTx"`,
    * `Alonzo/Tx.hs:526-554`, cardano-ledger f649f975), read as the reference reads it
    * ([[TxEnvelope.decodeRecordWithBodyId]]). Bytes that hold no empty indefinite list hold no
    * detached record ([[DetachedRecords.mayHold]]), and each part is then read from its item in the
    * transaction's tree; otherwise each part is parsed again from its bytes, with the records its
    * own walk finds, as the flat decoder reads it ([[TxEnvelope.parts]]).
    */
  def fromEnvelope(bytes: Bytes, layout: StateLayout): Either[EraTxError, AlonzoTx] =
    fromEnvelopeAt(bytes, layout, DecoderVersion.of(Era.Alonzo))

  /** [[fromEnvelope]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def fromEnvelopeAt(
      bytes: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AlonzoTx] =
    def syntax(e: Cbor.Error) = EraTxError.Decode(LedgerDecodeError.Syntax(e))
    if DetachedRecords.mayHold(bytes) then
      DetachedRecords
        .read(
          bytes,
          Cbor.Limits.Unbounded,
          DetachedRecords.Shapes.transaction(Era.Alonzo, version)
        )(
          syntax
        )(n => fromEnvelopeNode(n, layout, version, detached = true).bimap(_._2, _._2))
    else
      Cbor
        .decode(bytes, Cbor.Limits.Unbounded)
        .leftMap(syntax)
        .flatMap(n => fromEnvelopeNode(n, layout, version, detached = false).bimap(_._2, _._2))

  /** `decodeRecordNamed "AlonzoTx"` of a whole transaction's item (`Alonzo/Tx.hs:538-553`,
    * cardano-ledger f649f975), decoded in wire order via [[TxEnvelope.decodeRecordWithBodyId]].
    */
  private[scarab] def fromEnvelopeNode(
      node: Node,
      layout: StateLayout,
      version: DecoderVersion,
      detached: Boolean
  ): Either[(Option[Bytes], EraTxError), (Block.Transaction, AlonzoTx)] =
    TxEnvelope.decodeRecordWithBodyId(node, Era.Alonzo)(
      if detached then n => AlonzoTxBody.decodeAt(n.original, layout, version)
      else AlonzoTxBody.fromItemAt(_, layout, version),
      if detached then n => AlonzoTxWits.decodeAt(n.original, version)
      else AlonzoTxWits.fromItemAt(_, version),
      if detached then n => AlonzoTxAuxData.decodeAt(n.original, version)
      else AlonzoTxAuxData.fromItemAt(_, version)
    )((parts, b, w, valid, a) => (parts, AlonzoTx(b, w, IsPhase2Valid.of(valid), a)))

  /** `TranslateEra AlonzoEra (Tx TopTx)` (`eras/alonzo/impl/src/Cardano/Ledger/Alonzo/
    * Translation.hs:73-88`, cardano-ledger f649f975): the body, the witness set and the auxiliary
    * data of a Mary transaction, in that order, each written as Mary memoized it (`toCBOR` of a
    * memoized part is the bytes it was read from) and read by Alonzo's decoder of the part at
    * Alonzo's lowest version, 5 (`translateEraThroughCBOR`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Core/Translation.hs:115-123`, through
    * `translateViaCBORAnnotator`, `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary.hs:60-70`,
    * cardano-ledger f649f975). The first part refused is named, as the label each read is given
    * names it. A Mary transaction passes phase two (`Phase2Valid`, `Translation.hs:82-83`). Each
    * part keeps its bytes, so the id is Mary's; the transaction keeps no bytes of its own
    * (`Translation.hs:76-78`), so its list is written anew. A pool's parameters are read in
    * `layout` ([[AlonzoTxBody.decode]]). The translation context, Alonzo's genesis, is not read
    * (`translateEra _ctxt tx`, `Translation.hs:75`).
    *
    * Its consumer, as the reference's, is the mempool's injection of an earlier era's transaction
    * (`hardForkInjectTxs`, ouroboros-consensus 82ecba329 `Cardano/CanHardFork.hs:182-224`).
    */
  def translate(
      mary: xyz.kd5ujc.scarab.ledger.era.mary.MaryTx,
      layout: StateLayout
  ): Either[AlonzoTxTranslationError, AlonzoTx] =
    throughCbor(mary.body.rep.raw, mary.wits.raw, mary.auxData.map(_.rep.raw), layout)

  /** [[translate]] of a Mary transaction's parts, as the bytes Mary memoized them from: each read
    * by Alonzo's decoder of the part, labelled with it (`translateEraThroughCBOR "TxBody"`,
    * `"TxWits"`, `"TxAuxData"`, `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Translation.hs:79-81`,
    * cardano-ledger f649f975).
    */
  private[alonzo] def throughCbor(
      body: Bytes,
      wits: Bytes,
      auxData: Option[Bytes],
      layout: StateLayout
  ): Either[AlonzoTxTranslationError, AlonzoTx] =
    def labelled[A](part: AlonzoTxPart)(
        read: Either[EraTxError, A]
    ): Either[AlonzoTxTranslationError, A] =
      read.leftMap(AlonzoTxTranslationError.Undecodable(part, _))
    for
      b <- labelled(AlonzoTxPart.TxBody)(AlonzoTxBody.decode(body, layout))
      w <- labelled(AlonzoTxPart.TxWits)(AlonzoTxWits.decode(wits))
      a <- auxData.traverse(raw => labelled(AlonzoTxPart.TxAuxData)(AlonzoTxAuxData.decode(raw)))
    yield AlonzoTx(b, w, IsPhase2Valid.Phase2Valid, a)

  /** `EraTx AlonzoEra` and `AlonzoEraTx AlonzoEra` (`Alonzo/Tx.hs:217-246, 285-287`, cardano-ledger
    * f649f975): Alonzo's transaction, of the top level only.
    */
  val instance: AlonzoEraTx[Alonzo] { val bodyOf: EraTxBody.alonzo.type } =
    new AlonzoEraTx[Alonzo]:
      override val bodyOf: EraTxBody.alonzo.type = EraTxBody.alonzo
      override def witsOf: AlonzoEraTxWits[Alonzo] = EraTxWits.alonzo
      override def auxDataOf: AlonzoEraTxAuxData[Alonzo] = EraTxAuxData.alonzo
      override def body[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo])(using
          l: TopOnly[L]
      ): xyz.kd5ujc.scarab.ledger.era.TxBody[L, Alonzo] =
        l match
          case TopOnly.Top => tx.body
      override def wits[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo])(using
          l: TopOnly[L]
      ): AlonzoTxWits =
        l match
          case TopOnly.Top => tx.wits
      override def auxData[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo])(using
          l: TopOnly[L]
      ): Option[AlonzoTxAuxData] =
        l match
          case TopOnly.Top => tx.auxData
      // `txStAnnTxG` and `cacheStAnnTxG`, `Alonzo/Tx.hs:226-228`, cardano-ledger f649f975
      override def txStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Alonzo]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo] =
        l match
          case TopOnly.Top => stAnnTx.asatTx
      override def cacheStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Alonzo]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.StAnnTxCache[Alonzo] =
        l match
          case TopOnly.Top => stAnnTx.asatPlutusRunnableCache
      override def sizeTxForFeeCalculation[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo]
      )(using l: TopOnly[L]): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `sizeTxF = alonzoTxL . sizeAlonzoTxF`, `Alonzo/Tx.hs:241`, cardano-ledger f649f975: a list
      // header of one byte and the parts' bytes
      override def sizeTxF[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo])(using
          l: TopOnly[L]
      ): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `validateNativeScript = validateTimelock`, `Alonzo/Tx.hs:244`, cardano-ledger f649f975
      override def validateNativeScript[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo],
          native: AlonzoTimelock
      )(using l: TopOnly[L]): Boolean =
        AllegraTx.validateTimelock[Alonzo, L](tx, native.rep)(using this, l)
      // `getMinFeeTx pp tx _ = alonzoMinFeeTx pp tx`, `Alonzo/Tx.hs:247`, cardano-ledger f649f975:
      // Alonzo has no reference scripts to price
      override def getMinFeeTx[L <: TxLevel](
          pp: PParams[Alonzo],
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Alonzo],
          refScriptsSize: Long
      )(using l: TopOnly[L]): Coin =
        AlonzoTxFunctions.alonzoMinFeeTx[Alonzo, L](pp, tx)(using this, l)
      // `isPhase2ValidTxL`, `Alonzo/Tx.hs:286`, cardano-ledger f649f975
      override def isValid(tx: AlonzoTx): IsPhase2Valid = tx.isValid
