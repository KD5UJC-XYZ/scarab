// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.era.allegra.{
  AllegraTx,
  AllegraTxAuxData,
  AllegraTxBody,
  AllegraTxWits
}
import xyz.kd5ujc.scarab.ledger.era.mary.{MaryTx, MaryTxAuxData, MaryTxBody, MaryTxWits}
import xyz.kd5ujc.scarab.ledger.era.shelley.{
  ShelleyTx,
  ShelleyTxAuxData,
  ShelleyTxBody,
  ShelleyTxWits
}
import xyz.kd5ujc.scarab.ledger.state.{Allegra, EraTag, Hash32, Mary, Shelley}
import xyz.kd5ujc.scarab.protocol.StateLayout

/** `ShelleyBlockBody era`, the block body of Shelley, Allegra and Mary (cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:90-101`): the top-level
  * transactions and, as the body keeps them, the hash of its three segments (`sbbHash`,
  * `hashShelleySegWits`, `Internal.hs:211-229`) and their size. Its segments are the bodies, the
  * witness sets and the auxiliary data by index; it has no segment of invalid transactions. Made
  * only by [[ShelleyBlockBody]] 's readers, from a block's bytes, so its contents, size and hash
  * are those of one encoding.
  */
final class ShelleyBlockBody[E <: EraTag] private (
    val txs: Vector[Tx[TxLevel.Top, E]],
    val size: Long,
    val hash: Hash32
):
  override def toString: String = s"ShelleyBlockBody(${txs.size} transactions, $size, $hash)"

object ShelleyBlockBody:
  /** The body of a block the flat block decoder read from its bytes, as `DecCBOR (Annotator
    * (ShelleyBlockBody era))` reads it (`Internal.hs:246-290`, cardano-ledger f649f975): every body
    * read by `body`, then every witness set by `wits`, then the auxiliary data of each index by
    * `aux`, each segment whole before the next, the first refusal the block's; and then the
    * transactions are put together from their parts by `tx` (`segWitAnnTx`). The hash is the
    * Blake2b-256 digest of its segments' digests (`hashShelleySegWits`) and the size their bytes'
    * length, both of which the decoder computed from the segments it read, so its contents, size
    * and hash are those of one encoding ([[DecodedBlock]]).
    *
    * The flat block decoder has read the segments' items and refused a body whose counts of bodies
    * and witness sets differ, or whose auxiliary data names an index out of range, before any part
    * is read here; the reference refuses those after the parts of the segments before them.
    */
  private def ofDecoded[E <: EraTag, B, W, A](
      decoded: DecodedBlock,
      body: Bytes => Either[EraTxError, B],
      wits: Bytes => Either[EraTxError, W],
      aux: Bytes => Either[EraTxError, A]
  )(tx: (B, W, Option[A]) => Tx[TxLevel.Top, E]): Either[EraTxError, ShelleyBlockBody[E]] =
    val parts = decoded.block.transactions
    for
      bodies <- parts.traverse(t => body(t.body))
      witnesses <- parts.traverse(t => wits(t.witnesses))
      auxData <- parts.traverse(_.auxiliaryData.traverse(aux))
      hash <- Hash32.fromBytes(decoded.block.bodyHash).leftMap(EraTxError.Vocab(_))
    yield new ShelleyBlockBody[E](
      bodies.lazyZip(witnesses).lazyZip(auxData).map(tx),
      decoded.block.bodySize,
      hash
    )

  /** Shelley's body of a Shelley block the decoder read, its parts read by Shelley's decoders in
    * the pool parameters' `layout` ([[ShelleyTxBody.decode]], [[ShelleyTxWits.decode]],
    * [[ShelleyTxAuxData.decode]]). Its caller has the block's era from its envelope.
    */
  private[era] def shelleyOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Shelley]] =
    ofDecoded[Shelley, ShelleyTxBody, ShelleyTxWits, ShelleyTxAuxData](
      decoded,
      ShelleyTxBody.decode(_, layout),
      ShelleyTxWits.decode,
      ShelleyTxAuxData.decode
    )(ShelleyTx.of)

  /** Allegra's body of an Allegra block the decoder read, its parts read by Allegra's decoders in
    * the pool parameters' `layout` ([[AllegraTxBody.decode]], [[AllegraTxWits.decode]],
    * [[AllegraTxAuxData.decode]]). Its caller has the block's era from its envelope.
    */
  private[era] def allegraOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Allegra]] =
    ofDecoded[Allegra, AllegraTxBody, AllegraTxWits, AllegraTxAuxData](
      decoded,
      AllegraTxBody.decode(_, layout),
      AllegraTxWits.decode,
      AllegraTxAuxData.decode
    )(AllegraTx.of)

  /** Mary's body of a Mary block the decoder read, its parts read by Mary's decoders in the pool
    * parameters' `layout` ([[MaryTxBody.decode]], [[MaryTxWits.decode]], [[MaryTxAuxData.decode]]).
    * Its caller has the block's era from its envelope.
    */
  private[era] def maryOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, ShelleyBlockBody[Mary]] =
    ofDecoded[Mary, MaryTxBody, MaryTxWits, MaryTxAuxData](
      decoded,
      MaryTxBody.decode(_, layout),
      MaryTxWits.decode,
      MaryTxAuxData.decode
    )(MaryTx.of)

  /** `instance EraBlockBody ShelleyEra` (`Internal.hs:106-112`, cardano-ledger f649f975).
    * `blockBodySize` encodes the body's segments again at the version (`encCBORGroup`,
    * `Internal.hs:204-209`), which writes the bytes they were read from, so it is their length at
    * every version.
    */
  val shelley: EraBlockBody[Shelley] = new EraBlockBody[Shelley]:
    def txOf: EraTx[Shelley] = EraTx.shelley
    def txSeqBlockBody(body: BlockBody[Shelley]): Vector[Tx[TxLevel.Top, Shelley]] = body.txs
    def hashBlockBody(body: BlockBody[Shelley]): Hash32 = body.hash
    def blockBodySize(protVer: ProtVer, body: BlockBody[Shelley]): Long = body.size

  /** `instance EraBlockBody AllegraEra` (`type BlockBody AllegraEra = ShelleyBlockBody AllegraEra`,
    * `eras/allegra/impl/src/Cardano/Ledger/Allegra/BlockBody.hs:25-29`, cardano-ledger f649f975):
    * Shelley's body and its functions, its size the bytes' length as Shelley's is.
    */
  val allegra: EraBlockBody[Allegra] = new EraBlockBody[Allegra]:
    def txOf: EraTx[Allegra] = EraTx.allegra
    def txSeqBlockBody(body: BlockBody[Allegra]): Vector[Tx[TxLevel.Top, Allegra]] = body.txs
    def hashBlockBody(body: BlockBody[Allegra]): Hash32 = body.hash
    def blockBodySize(protVer: ProtVer, body: BlockBody[Allegra]): Long = body.size

  /** `instance EraBlockBody MaryEra` (`type BlockBody MaryEra = ShelleyBlockBody MaryEra`,
    * `eras/mary/impl/src/Cardano/Ledger/Mary/BlockBody.hs:25-29`, cardano-ledger f649f975):
    * Shelley's body and its functions, its size the bytes' length as Shelley's is.
    */
  val mary: EraBlockBody[Mary] = new EraBlockBody[Mary]:
    def txOf: EraTx[Mary] = EraTx.mary
    def txSeqBlockBody(body: BlockBody[Mary]): Vector[Tx[TxLevel.Top, Mary]] = body.txs
    def hashBlockBody(body: BlockBody[Mary]): Hash32 = body.hash
    def blockBodySize(protVer: ProtVer, body: BlockBody[Mary]): Long = body.size
