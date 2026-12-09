// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.mary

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
  AllegraTx as AllegraTxFunctions,
  EraTx,
  EraTxAuxData,
  EraTxBody,
  EraTxError,
  EraTxWits,
  Encoding,
  PParams,
  ShelleyTx as ShelleyTxFunctions,
  TopOnly,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.state.{Coin, Mary}

/** A Mary transaction: `MaryTx TopTx MaryEra` (`newtype Tx t MaryEra = MkMaryTx (MaryTx t
  * MaryEra)`, cardano-ledger f649f975 `eras/mary/impl/src/Cardano/Ledger/Mary/Tx.hs:46-47`, over
  * `data ShelleyTx l era`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:75-81`): its body,
  * witness set and auxiliary data, each Mary's, kept with the bytes they arrived as; the
  * transaction itself keeps none. Made only by [[MaryTx.decode]] and [[MaryTx.fromEnvelope]].
  */
final class MaryTx private (
    val body: MaryTxBody,
    val wits: MaryTxWits,
    val auxData: Option[MaryTxAuxData]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (body, wits, auxData)
  override def equals(that: Any): Boolean = that match
    case o: MaryTx => fields == o.fields
    case _         => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"MaryTx($fields)"

  /** `sizeShelleyTxF` (`Shelley/Tx.hs:151-173`, cardano-ledger f649f975): the length of
    * `toCBORForSizeComputation`, a list header of one byte and the parts' bytes as they arrived,
    * one for no auxiliary data.
    */
  def sizeTxForFeeCalculation: Long =
    1L + body.rep.raw.size + wits.raw.size + auxData.fold(1L)(_.rep.raw.size.toLong)

  /** `EncCBOR (ShelleyTx l era)` (`Shelley/Tx.hs:247-256`, cardano-ledger f649f975) of this
    * transaction: a definite list of three, its parts as the bytes they were read from
    * (`era.ShelleyTx.encCBOR`, which the three eras share).
    */
  def encCBOR: Encoding =
    ShelleyTxFunctions.encCBOR(body.rep.raw, wits.raw, auxData.map(_.rep.raw))

object MaryTx:
  given CanEqual[MaryTx, MaryTx] = CanEqual.derived

  /** A transaction of a Mary block, its parts read by Mary's decoders, a pool's parameters in
    * `layout` ([[MaryTxBody.decode]], [[MaryTxWits.decode]], [[MaryTxAuxData.decode]]): the body,
    * the witness set and the auxiliary data in that order, the first refusal the transaction's
    * (`segWitAnnTx` of the block body's decoder,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:277-284`, cardano-ledger
    * f649f975). A block's body reads each segment whole before the next
    * ([[xyz.kd5ujc.scarab.ledger.era.ShelleyBlockBody]]).
    */
  def decode(t: Block.Transaction, layout: StateLayout): Either[EraTxError, MaryTx] =
    decodeAt(t, layout, DecoderVersion.of(Era.Mary))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      t: Block.Transaction,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, MaryTx] =
    for
      body <- MaryTxBody.decodeAt(t.body, layout, version)
      wits <- MaryTxWits.decodeAt(t.witnesses, version)
      aux <- t.auxiliaryData.traverse(MaryTxAuxData.decodeAt(_, version))
    yield MaryTx(body, wits, aux)

  /** The transaction of parts each its era's decoder read, as a block's body assembles them
    * (`segWitAnnTx`, `Shelley/BlockBody/Internal.hs:277-284`, cardano-ledger f649f975).
    */
  private[era] def of(
      body: MaryTxBody,
      wits: MaryTxWits,
      auxData: Option[MaryTxAuxData]
  ): MaryTx = MaryTx(body, wits, auxData)

  /** A whole Mary transaction as a client or a peer submits it (`DecCBOR (Annotator (Tx t
    * MaryEra))`, `Mary/Tx.hs:84-85`, cardano-ledger f649f975, over
    * `DecCBOR (Annotator (ShelleyTx l era))`, the `RecD` record of the body, the witness set and
    * the auxiliary data or null, `Shelley/Tx.hs:175-194`, cardano-ledger f649f975), read as the
    * reference reads it ([[TxEnvelope.decodeRecordWithBodyId]]). Bytes that hold no empty
    * indefinite list hold no detached record ([[DetachedRecords.mayHold]]), and each part is then
    * read from its item in the transaction's tree; otherwise each part is parsed again from its
    * bytes, with the records its own walk finds, as the flat decoder reads it
    * ([[TxEnvelope.parts]]).
    */
  def fromEnvelope(bytes: Bytes, layout: StateLayout): Either[EraTxError, MaryTx] =
    fromEnvelopeAt(bytes, layout, DecoderVersion.of(Era.Mary))

  /** [[fromEnvelope]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def fromEnvelopeAt(
      bytes: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, MaryTx] =
    def syntax(e: Cbor.Error) = EraTxError.Decode(LedgerDecodeError.Syntax(e))
    if DetachedRecords.mayHold(bytes) then
      DetachedRecords
        .read(bytes, Cbor.Limits.Unbounded, DetachedRecords.Shapes.transaction(Era.Mary, version))(
          syntax
        )(n => fromEnvelopeNode(n, layout, version, detached = true).bimap(_._2, _._2))
    else
      Cbor
        .decode(bytes, Cbor.Limits.Unbounded)
        .leftMap(syntax)
        .flatMap(n => fromEnvelopeNode(n, layout, version, detached = false).bimap(_._2, _._2))

  /** `Ann (RecD ShelleyTx)` of a whole transaction's item (`Shelley/Tx.hs:184-191`, cardano-ledger
    * f649f975), decoded in wire order via [[TxEnvelope.decodeRecordWithBodyId]].
    */
  private[scarab] def fromEnvelopeNode(
      node: Node,
      layout: StateLayout,
      version: DecoderVersion,
      detached: Boolean
  ): Either[(Option[Bytes], EraTxError), (Block.Transaction, MaryTx)] =
    TxEnvelope.decodeRecordWithBodyId(node, Era.Mary)(
      if detached then n => MaryTxBody.decodeAt(n.original, layout, version)
      else MaryTxBody.fromItemAt(_, layout, version),
      if detached then n => MaryTxWits.decodeAt(n.original, version)
      else MaryTxWits.fromItemAt(_, version),
      if detached then n => MaryTxAuxData.decodeAt(n.original, version)
      else MaryTxAuxData.fromItemAt(_, version)
    )((parts, b, w, _, a) => (parts, MaryTx(b, w, a)))

  /** `TranslateEra MaryEra (Tx TopTx)`
    * (`eras/mary/impl/src/Cardano/Ledger/Mary/Translation.hs:63-65`, cardano-ledger f649f975): an
    * Allegra transaction written whole (`EncCBOR (ShelleyTx l era)`,
    * [[xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx.encCBOR]]: a definite list of three, each
    * part the bytes Allegra memoized it from, null for no auxiliary data) and read whole by Mary's
    * decoder of a transaction at Mary's lowest version, 4 ([[fromEnvelope]]), as
    * `translateEraThroughCBOR "AllegraTx"` writes and reads it
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/Core/Translation.hs:115-123`, through
    * `translateViaCBORAnnotator`, `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary.hs:60-70`,
    * cardano-ledger f649f975). The one read refused is the translation's refusal. Each part keeps
    * its bytes, so the id is Allegra's. A pool's parameters are read in `layout`.
    *
    * Its consumer, as the reference's, is the mempool's injection of an earlier era's transaction
    * (`hardForkInjectTxs`, ouroboros-consensus 82ecba329 `Cardano/CanHardFork.hs:182-224`).
    */
  def translate(
      allegra: xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx,
      layout: StateLayout
  ): Either[MaryTxTranslationError, MaryTx] =
    fromEnvelope(allegra.encCBOR.bytes, layout).leftMap(MaryTxTranslationError.Undecodable(_))

  /** `EraTx MaryEra` (`Mary/Tx.hs:46-76`, cardano-ledger f649f975): Mary's transaction, of the top
    * level only, its annotated form the transaction itself with no cache.
    */
  val instance: EraTx[Mary] { val bodyOf: EraTxBody.mary.type } =
    new EraTx[Mary]:
      override val bodyOf: EraTxBody.mary.type = EraTxBody.mary
      override def witsOf: EraTxWits[Mary] = EraTxWits.mary
      override def auxDataOf: EraTxAuxData[Mary] = EraTxAuxData.mary
      override def body[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary])(using
          l: TopOnly[L]
      ): xyz.kd5ujc.scarab.ledger.era.TxBody[L, Mary] =
        l match
          case TopOnly.Top => tx.body
      override def wits[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary])(using
          l: TopOnly[L]
      ): MaryTxWits =
        l match
          case TopOnly.Top => tx.wits
      override def auxData[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary])(using
          l: TopOnly[L]
      ): Option[MaryTxAuxData] =
        l match
          case TopOnly.Top => tx.auxData
      // `txStAnnTxG = id`, `Mary/Tx.hs:55`, cardano-ledger f649f975
      override def txStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Mary]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary] =
        l match
          case TopOnly.Top => stAnnTx
      // `cacheStAnnTxG = to (const ())`, `Mary/Tx.hs:57`, cardano-ledger f649f975
      override def cacheStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Mary]
      )(using l: TopOnly[L]): Unit = ()
      override def sizeTxForFeeCalculation[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary]
      )(using l: TopOnly[L]): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `sizeTxF = maryTxL . sizeShelleyTxF`, `Mary/Tx.hs:70`, cardano-ledger f649f975
      override def sizeTxF[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary])(using
          l: TopOnly[L]
      ): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `validateNativeScript = validateTimelock`, `Mary/Tx.hs:73`, cardano-ledger f649f975
      override def validateNativeScript[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary],
          native: MaryTimelock
      )(using l: TopOnly[L]): Boolean =
        AllegraTxFunctions.validateTimelock[Mary, L](tx, native.rep)(using this, l)
      // `getMinFeeTx pp tx _ = shelleyMinFeeTx pp tx`, `Mary/Tx.hs:76`, cardano-ledger
      // f649f975: Mary has no reference scripts to price
      override def getMinFeeTx[L <: TxLevel](
          pp: PParams[Mary],
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Mary],
          refScriptsSize: Long
      )(using l: TopOnly[L]): Coin =
        ShelleyTxFunctions.shelleyMinFeeTx[Mary, L](pp, tx)(using this, l)
