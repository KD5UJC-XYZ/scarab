// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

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
import xyz.kd5ujc.scarab.ledger.state.{Coin, Shelley}

/** A Shelley transaction: `ShelleyTx TopTx ShelleyEra` (`newtype Tx l ShelleyEra = MkShelleyTx
  * (ShelleyTx l ShelleyEra)`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/Tx.hs:199-202`, over `data ShelleyTx l era`,
  * `:75-81`): its body, witness set and auxiliary data, each Shelley's, kept with the bytes they
  * arrived as; the transaction itself keeps none (it is no `MemoBytes`). Made only by
  * [[ShelleyTx.decode]] and [[ShelleyTx.fromEnvelope]].
  */
final class ShelleyTx private (
    val body: ShelleyTxBody,
    val wits: ShelleyTxWits,
    val auxData: Option[ShelleyTxAuxData]
):
  // Not a case class: its derived `Mirror` would make one from any fields, whatever its bytes.
  private def fields: Any = (body, wits, auxData)
  override def equals(that: Any): Boolean = that match
    case o: ShelleyTx => fields == o.fields
    case _            => false
  override def hashCode(): Int = fields.hashCode
  override def toString: String = s"ShelleyTx($fields)"

  /** `sizeShelleyTxF` (`Shelley/Tx.hs:151-173`, cardano-ledger f649f975): the length of
    * `toCBORForSizeComputation`, a list header of one byte and the parts' bytes as they arrived,
    * one for no auxiliary data.
    */
  def sizeTxForFeeCalculation: Long =
    1L + body.raw.size + wits.raw.size + auxData.fold(1L)(_.raw.size.toLong)

  /** `EncCBOR (ShelleyTx l era)` (`Shelley/Tx.hs:247-256`, cardano-ledger f649f975) of this
    * transaction: a definite list of three, its parts as the bytes they were read from
    * (`era.ShelleyTx.encCBOR`, which the three eras share).
    */
  def encCBOR: Encoding =
    ShelleyTxFunctions.encCBOR(body.raw, wits.raw, auxData.map(_.raw))

object ShelleyTx:
  given CanEqual[ShelleyTx, ShelleyTx] = CanEqual.derived

  /** A transaction of a Shelley block, its parts read by Shelley's decoders, a pool's parameters in
    * `layout` ([[ShelleyTxBody.decode]], [[ShelleyTxWits.decode]], [[ShelleyTxAuxData.decode]]):
    * the body, the witness set and the auxiliary data in that order, the first refusal the
    * transaction's (`segWitAnnTx` of the block body's decoder,
    * `eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:277-284`, cardano-ledger
    * f649f975). A block's body reads each segment whole before the next
    * ([[xyz.kd5ujc.scarab.ledger.era.ShelleyBlockBody]]).
    */
  def decode(t: Block.Transaction, layout: StateLayout): Either[EraTxError, ShelleyTx] =
    decodeAt(t, layout, DecoderVersion.of(Era.Shelley))

  /** [[decode]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[scarab] def decodeAt(
      t: Block.Transaction,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTx] =
    for
      body <- ShelleyTxBody.decodeAt(t.body, layout, version)
      wits <- ShelleyTxWits.decodeAt(t.witnesses, version)
      aux <- t.auxiliaryData.traverse(ShelleyTxAuxData.decodeAt(_, version))
    yield ShelleyTx(body, wits, aux)

  /** The transaction of parts each its era's decoder read, as a block's body assembles them
    * (`segWitAnnTx`, `Shelley/BlockBody/Internal.hs:277-284`, cardano-ledger f649f975).
    */
  private[era] def of(
      body: ShelleyTxBody,
      wits: ShelleyTxWits,
      auxData: Option[ShelleyTxAuxData]
  ): ShelleyTx = ShelleyTx(body, wits, auxData)

  /** A whole Shelley transaction as a client or a peer submits it (`DecCBOR (Annotator (ShelleyTx l
    * era))`, the `RecD` record of the body, the witness set and the auxiliary data or null,
    * `Shelley/Tx.hs:175-194`, cardano-ledger f649f975), read as the reference reads it
    * ([[TxEnvelope.decodeRecordWithBodyId]]). Bytes that hold no empty indefinite list hold no
    * detached record ([[DetachedRecords.mayHold]]), and each part is then read from its item in the
    * transaction's tree; otherwise each part is parsed again from its bytes, with the records its
    * own walk finds, as the flat decoder reads it ([[TxEnvelope.parts]]).
    */
  def fromEnvelope(bytes: Bytes, layout: StateLayout): Either[EraTxError, ShelleyTx] =
    fromEnvelopeAt(bytes, layout, DecoderVersion.of(Era.Shelley))

  /** [[fromEnvelope]] at `version`, as `decodeFull'` reads at an explicit decoder version. */
  private[ledger] def fromEnvelopeAt(
      bytes: Bytes,
      layout: StateLayout,
      version: DecoderVersion
  ): Either[EraTxError, ShelleyTx] =
    def syntax(e: Cbor.Error) = EraTxError.Decode(LedgerDecodeError.Syntax(e))
    if DetachedRecords.mayHold(bytes) then
      DetachedRecords
        .read(
          bytes,
          Cbor.Limits.Unbounded,
          DetachedRecords.Shapes.transaction(Era.Shelley, version)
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
  ): Either[(Option[Bytes], EraTxError), (Block.Transaction, ShelleyTx)] =
    TxEnvelope.decodeRecordWithBodyId(node, Era.Shelley)(
      if detached then n => ShelleyTxBody.decodeAt(n.original, layout, version)
      else ShelleyTxBody.fromItemAt(_, layout, version),
      if detached then n => ShelleyTxWits.decodeAt(n.original, version)
      else ShelleyTxWits.fromItemAt(_, version),
      if detached then n => ShelleyTxAuxData.decodeAt(n.original, version)
      else ShelleyTxAuxData.fromItemAt(_, version)
    )((parts, b, w, _, a) => (parts, ShelleyTx(b, w, a)))

  /** `EraTx ShelleyEra` (`Shelley/Tx.hs:199-229`, cardano-ledger f649f975): Shelley's transaction,
    * of the top level only, its annotated form the transaction itself with no cache.
    */
  val instance: EraTx[Shelley] { val bodyOf: EraTxBody.shelley.type } =
    new EraTx[Shelley]:
      override val bodyOf: EraTxBody.shelley.type = EraTxBody.shelley
      override def witsOf: EraTxWits[Shelley] = EraTxWits.shelley
      override def auxDataOf: EraTxAuxData[Shelley] = EraTxAuxData.shelley
      override def body[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley])(using
          l: TopOnly[L]
      ): xyz.kd5ujc.scarab.ledger.era.TxBody[L, Shelley] =
        l match
          case TopOnly.Top => tx.body
      override def wits[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley])(using
          l: TopOnly[L]
      ): ShelleyTxWits =
        l match
          case TopOnly.Top => tx.wits
      override def auxData[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley])(using
          l: TopOnly[L]
      ): Option[ShelleyTxAuxData] =
        l match
          case TopOnly.Top => tx.auxData
      // `txStAnnTxG = id`, `Shelley/Tx.hs:208`, cardano-ledger f649f975
      override def txStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Shelley]
      )(using l: TopOnly[L]): xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley] =
        l match
          case TopOnly.Top => stAnnTx
      // `cacheStAnnTxG = to (const ())`, `Shelley/Tx.hs:210`, cardano-ledger f649f975
      override def cacheStAnnTx[L <: TxLevel](
          stAnnTx: xyz.kd5ujc.scarab.ledger.era.StAnnTx[L, Shelley]
      )(using l: TopOnly[L]): Unit = ()
      override def sizeTxForFeeCalculation[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley]
      )(using l: TopOnly[L]): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `sizeTxF = shelleyTxL . sizeShelleyTxF`, `Shelley/Tx.hs:223`, cardano-ledger f649f975
      override def sizeTxF[L <: TxLevel](tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley])(using
          l: TopOnly[L]
      ): Long =
        l match
          case TopOnly.Top => tx.sizeTxForFeeCalculation
      // `validateNativeScript = validateMultiSig`, `Shelley/Tx.hs:226`, cardano-ledger f649f975
      override def validateNativeScript[L <: TxLevel](
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley],
          native: ShelleyMultiSig
      )(using l: TopOnly[L]): Boolean =
        ShelleyTxFunctions.validateMultiSig[Shelley, L](tx, native)(using
          summon[ShelleyMultiSig =:= ShelleyMultiSig]
        )(using this, l)
      // `getMinFeeTx pp tx _ = shelleyMinFeeTx pp tx`, `Shelley/Tx.hs:229`, cardano-ledger
      // f649f975: Shelley has no reference scripts to price
      override def getMinFeeTx[L <: TxLevel](
          pp: PParams[Shelley],
          tx: xyz.kd5ujc.scarab.ledger.era.Tx[L, Shelley],
          refScriptsSize: Long
      )(using l: TopOnly[L]): Coin =
        ShelleyTxFunctions.shelleyMinFeeTx[Shelley, L](pp, tx)(using this, l)
