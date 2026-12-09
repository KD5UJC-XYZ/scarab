// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.allegra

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
import xyz.kd5ujc.scarab.ledger.state.{Coin, Allegra}

/** An Allegra transaction: `AllegraTx TopTx AllegraEra` (`newtype Tx t AllegraEra = MkAllegraTx
  * (AllegraTx t AllegraEra)`, cardano-ledger f649f975
  * `eras/allegra/impl/src/Cardano/Ledger/Allegra/Tx.hs:55-56`, over `data ShelleyTx l era`,
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:75-81`): its body, witness set and auxiliary
  * data, each Allegra's, kept with the bytes they arrived as; the transaction itself keeps none.
  * Made only by [[AllegraTx.decode]] and [[AllegraTx.fromEnvelope]].
  */
final class AllegraTx private (
    val body: AllegraTxBody,
    val wits: AllegraTxWits,
    val auxData: Option[AllegraTxAuxData]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (body, wits, auxData)
  override def equals(that: Any): Boolean = that match
    case o: AllegraTx => fields == o.fields
    case _            => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"AllegraTx($fields)"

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

object AllegraTx:
  given CanEqual[AllegraTx, AllegraTx] = CanEqual.derived

  /** A transaction of an Allegra block, its parts read by Allegra's decoders, a pool's parameters
    * in `layout` ([[AllegraTxBody.decode]], [[AllegraTxWits.decode]], [[AllegraTxAuxData.decode]]):
    * the body, the witness set and the auxiliary data in that order, the first refusal the
    * transaction's (`segWitAnnTx` of the block body's decoder,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:277-284`, cardano-ledger
    * f649f975). A block's body reads each segment whole before the next
    * ([[xyz.kd5ujc.scarab.ledger.era.ShelleyBlockBody]]).
    */
  def decode(t: Block.Transaction, layout: StateLayout): Either[EraTxError, AllegraTx] =
    decodeAt(t, layout, DecoderVersion.of(Era.Allegra))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      t: Block.Transaction,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTx] =
    for
      body <- AllegraTxBody.decodeAt(t.body, layout, version)
      wits <- AllegraTxWits.decodeAt(t.witnesses, version)
      aux <- t.auxiliaryData.traverse(AllegraTxAuxData.decodeAt(_, version))
    yield AllegraTx(body, wits, aux)

  /** The transaction of parts each its era's decoder read, as a block's body assembles them
    * (`segWitAnnTx`, `Shelley/BlockBody/Internal.hs:277-284`, cardano-ledger f649f975).
    */
  private[era] def of(
      body: AllegraTxBody,
      wits: AllegraTxWits,
      auxData: Option[AllegraTxAuxData]
  ): AllegraTx = AllegraTx(body, wits, auxData)

  /** A whole Allegra transaction as a client or a peer submits it (`DecCBOR (Annotator (Tx t
    * AllegraEra))`, `Allegra/Tx.hs:93-94`, cardano-ledger f649f975, over
    * `DecCBOR (Annotator (ShelleyTx l era))`, the `RecD` record of the body, the witness set and
    * the auxiliary data or null, `Shelley/Tx.hs:175-194`, cardano-ledger f649f975), read as the
    * reference reads it ([[TxEnvelope.decodeRecordWithBodyId]]). Bytes that hold no empty
    * indefinite list hold no detached record ([[DetachedRecords.mayHold]]), and each part is then
    * read from its item in the transaction's tree; otherwise each part is parsed again from its
    * bytes, with the records its own walk finds, as the flat decoder reads it
    * ([[TxEnvelope.parts]]).
    */
  def fromEnvelope(bytes: Bytes, layout: StateLayout): Either[EraTxError, AllegraTx] =
    fromEnvelopeAt(bytes, layout, DecoderVersion.of(Era.Allegra))

  /** [[fromEnvelope]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def fromEnvelopeAt(
      bytes: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, AllegraTx] =
    def syntax(e: Cbor.Error) = EraTxError.Decode(LedgerDecodeError.Syntax(e))
    if DetachedRecords.mayHold(bytes) then
      DetachedRecords
        .read(
          bytes,
          Cbor.Limits.Unbounded,
          DetachedRecords.Shapes.transaction(Era.Allegra, version)
        )(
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
  ): Either[(Option[Bytes], EraTxError), (Block.Transaction, AllegraTx)] =
    TxEnvelope.decodeRecordWithBodyId(node, Era.Allegra)(
      if detached then n => AllegraTxBody.decodeAt(n.original, layout, version)
      else AllegraTxBody.fromItemAt(_, layout, version),
      if detached then n => AllegraTxWits.decodeAt(n.original, version)
      else AllegraTxWits.fromItemAt(_, version),
      if detached then n => AllegraTxAuxData.decodeAt(n.original, version)
      else AllegraTxAuxData.fromItemAt(_, version)
    )((parts, b, w, _, a) => (parts, AllegraTx(b, w, a)))

  /** `TranslateEra AllegraEra (Tx TopTx)`
    * (`eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:74-76`, cardano-ledger
    * f649f975): a Shelley transaction written whole (`EncCBOR (ShelleyTx l era)`,
    * [[xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx.encCBOR]]: a definite list of three, each
    * part the bytes Shelley memoized it from, null for no auxiliary data) and read whole by
    * Allegra's decoder of a transaction at Allegra's lowest version, 3 ([[fromEnvelope]]), as
    * `translateEraThroughCBOR "ShelleyTx"` writes and reads it
    * (`libs/cardano-ledger-core/src/Cardano/Ledger/Core/Translation.hs:115-123`, through
    * `translateViaCBORAnnotator`, `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary.hs:60-70`,
    * cardano-ledger f649f975). The one read refused is the translation's refusal. Each part keeps
    * its bytes, so the id is Shelley's. A pool's parameters are read in `layout`.
    *
    * Its consumer, as the reference's, is the mempool's injection of an earlier era's transaction
    * (`hardForkInjectTxs`, ouroboros-consensus 82ecba329 `Cardano/CanHardFork.hs:182-224`).
    */
  def translate(
      shelley: xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx,
      layout: StateLayout
  ): Either[AllegraTxTranslationError, AllegraTx] =
    fromEnvelope(shelley.encCBOR.bytes, layout).leftMap(AllegraTxTranslationError.Undecodable(_))

  /** `EraTx AllegraEra` (`Allegra/Tx.hs:55-85`, cardano-ledger f649f975): Allegra's transaction, of
    * the top level only, its annotated form the transaction itself with no cache.
    */
  val instance: EraTx[Allegra] { val bodyOf: EraTxBody.allegra.type } =
    new EraTx[Allegra]:
      override val bodyOf: EraTxBody.allegra.type = EraTxBody.allegra
      override def witsOf: EraTxWits[Allegra] = EraTxWits.allegra
      override def auxDataOf: EraTxAuxData[Allegra] = EraTxAuxData.allegra
      override def body[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra])(using
          l: TopOnly[L]
      ): xyz.kd5ujc.scarab.ledger.era.TxBody[L, Allegra] =
        l match
          case TopOnly.Top => tx.body
      override def wits[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra])(using
          l: TopOnly[L]
      ): AllegraTxWits =
        l match
          case TopOnly.Top => tx.wits
      override def auxData[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra])(using
          l: TopOnly[L]
      ): Option[AllegraTxAuxData] =
        l match
          case TopOnly.Top => tx.auxData
      // `txStAnnTxG = id`, `Allegra/Tx.hs:64`, cardano-ledger f649f975
      override def txStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Allegra]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra] =
        l match
          case TopOnly.Top => stAnnTx
      // `cacheStAnnTxG = to (const ())`, `Allegra/Tx.hs:66`, cardano-ledger f649f975
      override def cacheStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Allegra]
      )(using l: TopOnly[L]): Unit = ()
      override def sizeTxForFeeCalculation[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra]
      )(using l: TopOnly[L]): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `sizeTxF = allegraTxL . sizeShelleyTxF`, `Allegra/Tx.hs:79`, cardano-ledger f649f975
      override def sizeTxF[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra])(using
          l: TopOnly[L]
      ): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `validateNativeScript = validateTimelock`, `Allegra/Tx.hs:82`, cardano-ledger f649f975
      override def validateNativeScript[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra],
          native: AllegraTimelock
      )(using l: TopOnly[L]): Boolean =
        AllegraTxFunctions.validateTimelock[Allegra, L](tx, native.rep)(using this, l)
      // `getMinFeeTx pp tx _ = shelleyMinFeeTx pp tx`, `Allegra/Tx.hs:85`, cardano-ledger
      // f649f975: Allegra has no reference scripts to price
      override def getMinFeeTx[L <: TxLevel](
          pp: PParams[Allegra],
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Allegra],
          refScriptsSize: Long
      )(using l: TopOnly[L]): Coin =
        ShelleyTxFunctions.shelleyMinFeeTx[Allegra, L](pp, tx)(using this, l)
