// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.babbage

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
  AlonzoTx,
  EraTxAuxData,
  EraTxBody,
  EraTxError,
  EraTxWits,
  IsPhase2Valid,
  PParams,
  TopOnly,
  TxLevel
}
import xyz.kd5ujc.scarab.ledger.state.{Babbage, Coin}

/** A Babbage transaction: `AlonzoTx TopTx BabbageEra` (`newtype Tx l BabbageEra = MkBabbageTx
  * (AlonzoTx l BabbageEra)`, cardano-ledger f649f975
  * `eras/babbage/impl/src/Cardano/Ledger/Babbage/Tx.hs:40`, over `data AlonzoTx l era`,
  * `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:205-212`): its body, witness set, phase-two
  * flag and auxiliary data, each Babbage's. Made only by [[BabbageTx.decode]] and
  * [[BabbageTx.fromEnvelope]].
  */
final class BabbageTx private (
    val body: BabbageTxBody,
    val wits: BabbageTxWits,
    val isValid: IsPhase2Valid,
    val auxData: Option[BabbageTxAuxData]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (body, wits, isValid, auxData)
  override def equals(that: Any): Boolean = that match
    case o: BabbageTx => fields == o.fields
    case _            => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"BabbageTx($fields)"

  /** The transaction with the phase-two flag `valid` (`isValidTxL`), its parts as they are. */
  def withIsValid(valid: IsPhase2Valid): BabbageTx = new BabbageTx(body, wits, valid, auxData)

  /** `sizeTxForFeeCalculation`: a list header of one byte and the parts' bytes, one for no
    * auxiliary data.
    */
  def sizeTxForFeeCalculation: Long =
    1L + body.raw.size + wits.raw.size + auxData.fold(1L)(_.raw.size.toLong)

object BabbageTx:
  given CanEqual[BabbageTx, BabbageTx] = CanEqual.derived

  /** A transaction of a Babbage block, its parts read by Babbage's decoders, a pool's parameters in
    * `layout` ([[BabbageTxBody.decode]], [[BabbageTxWits.decode]], [[BabbageTxAuxData.decode]]):
    * the body, the witness set and the auxiliary data in that order, the first refusal the
    * transaction's (`DecCBOR (Annotator (Tx l BabbageEra))`, `Babbage/Tx.hs:78-79`, through
    * `DecCBOR (Annotator (AlonzoTx l era))`, `Alonzo/Tx.hs:526-554`, cardano-ledger f649f975).
    */
  def decode(t: Block.Transaction, layout: StateLayout): Either[EraTxError, BabbageTx] =
    decodeAt(t, layout, DecoderVersion.of(Era.Babbage))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      t: Block.Transaction,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, BabbageTx] =
    (
      BabbageTxBody.decodeAt(t.body, layout, version),
      BabbageTxWits.decodeAt(t.witnesses, version),
      t.auxiliaryData.traverse(BabbageTxAuxData.decodeAt(_, version))
    ).mapN((body, wits, aux) => BabbageTx(body, wits, IsPhase2Valid.of(t.isValid), aux))

  /** A whole Babbage transaction as a client or a peer submits it (`decodeRecordNamed "AlonzoTx"`,
    * `Alonzo/Tx.hs:526-554`, cardano-ledger f649f975), read as the reference reads it
    * ([[TxEnvelope.decodeRecordWithBodyId]]). Bytes that hold no empty indefinite list hold no
    * detached record ([[DetachedRecords.mayHold]]), and each part is then read from its item in the
    * transaction's tree; otherwise each part is parsed again from its bytes, with the records its
    * own walk finds, as the flat decoder reads it ([[TxEnvelope.parts]]).
    */
  def fromEnvelope(bytes: Bytes, layout: StateLayout): Either[EraTxError, BabbageTx] =
    fromEnvelopeAt(bytes, layout, DecoderVersion.of(Era.Babbage))

  /** [[fromEnvelope]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def fromEnvelopeAt(
      bytes: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, BabbageTx] =
    def syntax(e: Cbor.Error) = EraTxError.Decode(LedgerDecodeError.Syntax(e))
    if DetachedRecords.mayHold(bytes) then
      DetachedRecords
        .read(
          bytes,
          Cbor.Limits.Unbounded,
          DetachedRecords.Shapes.transaction(Era.Babbage, version)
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
  ): Either[(Option[Bytes], EraTxError), (Block.Transaction, BabbageTx)] =
    TxEnvelope.decodeRecordWithBodyId(node, Era.Babbage)(
      if detached then n => BabbageTxBody.decodeAt(n.original, layout, version)
      else BabbageTxBody.fromItemAt(_, layout, version),
      if detached then n => BabbageTxWits.decodeAt(n.original, version)
      else BabbageTxWits.fromItemAt(_, version),
      if detached then n => BabbageTxAuxData.decodeAt(n.original, version)
      else BabbageTxAuxData.fromItemAt(_, version)
    )((parts, b, w, valid, a) => (parts, BabbageTx(b, w, IsPhase2Valid.of(valid), a)))

  /** `TranslateEra BabbageEra (Tx TopTx)` (`eras/babbage/impl/src/Cardano/Ledger/Babbage/
    * Translation.hs:61-78`, cardano-ledger f649f975): the body, the witness set and the auxiliary
    * data of an Alonzo transaction, in that order, each written as Alonzo memoized it (`toCBOR` of
    * a memoized part is the bytes it was read from) and read by Babbage's decoder of the part at
    * Babbage's lowest version, 7 (`translateEraThroughCBOR`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Core/Translation.hs:115-123`, through
    * `translateViaCBORAnnotator`, `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary.hs:60-70`,
    * cardano-ledger f649f975), the phase-two flag kept. The first part refused is named, as the
    * label each read is given names it. Each part keeps its bytes, so the id is Alonzo's; the bytes
    * of the whole transaction are not kept (`Translation.hs:65-67`), so its list is written anew. A
    * pool's parameters are read in `layout` ([[BabbageTxBody.decode]]).
    *
    * Its consumer, as the reference's, is the mempool's injection of an earlier era's transaction
    * (`hardForkInjectTxs`, ouroboros-consensus 82ecba329 `Cardano/CanHardFork.hs:182-224`).
    */
  def translate(
      alonzo: xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx,
      layout: StateLayout
  ): Either[BabbageTxTranslationError, BabbageTx] =
    def throughCbor[A](part: BabbageTxPart)(
        read: Either[EraTxError, A]
    ): Either[BabbageTxTranslationError, A] =
      read.leftMap(BabbageTxTranslationError.Undecodable(part, _))
    for
      body <- throughCbor(BabbageTxPart.TxBody)(BabbageTxBody.decode(alonzo.body.raw, layout))
      wits <- throughCbor(BabbageTxPart.TxWitness)(BabbageTxWits.decode(alonzo.wits.raw))
      aux <- alonzo.auxData.traverse(a =>
        throughCbor(BabbageTxPart.AuxData)(BabbageTxAuxData.decode(a.raw))
      )
    yield BabbageTx(body, wits, alonzo.isValid, aux)

  /** `EraTx BabbageEra` and `AlonzoEraTx BabbageEra` (`Babbage/Tx.hs:36-76`, cardano-ledger
    * f649f975): Alonzo's transaction, of the top level only.
    */
  val instance: AlonzoEraTx[Babbage] { val bodyOf: EraTxBody.babbage.type } =
    new AlonzoEraTx[Babbage]:
      override val bodyOf: EraTxBody.babbage.type = EraTxBody.babbage
      override def witsOf: AlonzoEraTxWits[Babbage] = EraTxWits.babbage
      override def auxDataOf: AlonzoEraTxAuxData[Babbage] = EraTxAuxData.babbage
      override def body[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage])(using
          l: TopOnly[L]
      ): xyz.kd5ujc.scarab.ledger.era.TxBody[L, Babbage] =
        l match
          case TopOnly.Top => tx.body
      override def wits[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage])(using
          l: TopOnly[L]
      ): BabbageTxWits =
        l match
          case TopOnly.Top => tx.wits
      override def auxData[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage])(using
          l: TopOnly[L]
      ): Option[BabbageTxAuxData] =
        l match
          case TopOnly.Top => tx.auxData
      // `txStAnnTxG` and `cacheStAnnTxG`, `Babbage/Tx.hs:48-50`, cardano-ledger f649f975
      override def txStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Babbage]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage] =
        l match
          case TopOnly.Top => stAnnTx.asatTx
      override def cacheStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Babbage]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.StAnnTxCache[Babbage] =
        l match
          case TopOnly.Top => stAnnTx.asatPlutusRunnableCache
      override def sizeTxForFeeCalculation[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage]
      )(using l: TopOnly[L]): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `sizeTxF = babbageTxL . sizeAlonzoTxF`, `Babbage/Tx.hs:63`, cardano-ledger f649f975: a list
      // header of one byte and the parts' bytes
      override def sizeTxF[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage])(using
          l: TopOnly[L]
      ): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `validateNativeScript = validateTimelock`, `Babbage/Tx.hs:66`, cardano-ledger f649f975
      override def validateNativeScript[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage],
          native: BabbageTimelock
      )(using l: TopOnly[L]): Boolean =
        AllegraTx.validateTimelock[Babbage, L](tx, native.rep)(using this, l)
      // `getMinFeeTx pp tx _ = alonzoMinFeeTx pp tx`, `Babbage/Tx.hs:69`, cardano-ledger f649f975:
      // the reference scripts' size is not priced in Babbage
      override def getMinFeeTx[L <: TxLevel](
          pp: PParams[Babbage],
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Babbage],
          refScriptsSize: Long
      )(using l: TopOnly[L]): Coin =
        AlonzoTx.alonzoMinFeeTx[Babbage, L](pp, tx)(using this, l)
      // `isPhase2ValidTxL`, `Babbage/Tx.hs:75`, cardano-ledger f649f975
      override def isValid(tx: BabbageTx): IsPhase2Valid = tx.isValid
