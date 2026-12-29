// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Block as FlatBlock, Header, TxIn}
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
import xyz.kd5ujc.scarab.protocol.{Era as ChainEra, StateLayout}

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

  /** The body of a block read up to its segments (`FlatBlock.Segments`), read as `DecCBOR
    * (Annotator (ShelleyBlockBody era))` reads it (`Internal.hs:246-290`, cardano-ledger f649f975;
    * the same at 29a7d656 and 9df9f98c), in its order, the first refusal the block's:
    *   - every body, read by `body` (`:258`), then every witness set, by `wits` (`:259`);
    *   - the auxiliary data, a map whose entries are read in their order, each key as `decodeInt`
    *     reads it, then its value by `aux` (`decodeIntMap`, `Decoding/Decoder.hs:858-878`): below
    *     decoder version 9 the last entry of an index is kept (`IntMap.fromList`), every value read
    *     all the same; from 9 an index named twice is refused once the map is read;
    *   - the indices kept within the bodies (`auxDataSeqDecoder`, `Internal.hs:231-244`);
    *   - the counts of bodies and witness sets equal (`:266-274`);
    *   - and, the body read, the block's list of its header and three segments, as
    *     `decodeRecordNamed "Block"` checks its length after the header's and the body's decoders
    *     (`Block.hs:99-111`, `Decoding/Decoder.hs:691-709`; a segment the list does not hold is
    *     refused where it is read);
    *
    * and then the transactions put together from their parts by `tx` (`segWitAnnTx`), with the
    * block's size and hash, of the bytes the segments were read from, which the block decoder reads
    * them into (`FlatBlock.Segments.block`). The block decoder's own reading
    * (`FlatBlock.decodeShelley`) checks the list's length, the counts and the indices before any
    * part is read ([[ofDecoded]]); this reading does not. An auxiliary key `decodeInt` does not
    * read is refused as such, where its entry is read, apart from an index the bodies do not have.
    * The CBOR of the whole block is parsed before any of it is read, as for every era: a block
    * whose bytes are not CBOR is refused for that, wherever the fault is.
    */
  private def ofSegments[E <: EraTag, B, W, A](
      segments: FlatBlock.Segments,
      body: Bytes => Either[EraTxError, B],
      wits: Bytes => Either[EraTxError, W],
      aux: Bytes => Either[EraTxError, A]
  )(
      tx: (B, W, Option[A]) => Tx[TxLevel.Top, E]
  ): Either[AlonzoBlockError, (FlatBlock.Shelley, ShelleyBlockBody[E])] =
    def decoder[X](r: Either[xyz.kd5ujc.scarab.ledger.ChainError, X]) =
      r.leftMap(AlonzoBlockError.Decode(_))
    def era[X](r: Either[EraTxError, X]) = r.leftMap(AlonzoBlockError.of)
    for
      bodyNodes <- decoder(segments.bodies.flatMap(FlatBlock.Segments.list))
      bodies <- era(bodyNodes.traverse(n => body(n.original)))
      witNodes <- decoder(segments.witnesses.flatMap(FlatBlock.Segments.list))
      witnesses <- era(witNodes.traverse(n => wits(n.original)))
      entries <- decoder(segments.auxiliary.flatMap(FlatBlock.Segments.auxiliaryMap))
      read <- entries.traverse { (k, v) =>
        for
          key <- decoder(FlatBlock.Segments.key(k))
          value <- era(aux(v.original))
        yield (key, (k, value))
      }
      _ <- decoder(
        Either.cond(
          !segments.version.atLeast(9) || read.map(_._1).distinct.sizeIs == read.size,
          (),
          FlatBlock.Segments.duplicate
        )
      )
      // the last entry of an index kept, in the order of the indices
      kept = SortedMap.from(read)
      auxData <- decoder(kept.toVector.traverse { case (key, (k, value)) =>
        FlatBlock.Segments.index(k, key, bodies.size).map(_ -> value)
      }).map(_.toMap)
      _ <- decoder(FlatBlock.Segments.counts(bodies.size, witnesses.size))
      // the block's list of four items, checked after its header and body are read
      _ <- decoder(segments.length)
      envelope <- decoder(FlatBlock.Segments.block(segments))
      hash <- Hash32
        .fromBytes(envelope.bodyHash)
        .leftMap(e => AlonzoBlockError.Projection(EraTxError.Vocab(e)))
    yield (
      envelope,
      new ShelleyBlockBody[E](
        bodies
          .lazyZip(witnesses)
          .lazyZip(bodies.indices)
          .map((b, w, i) => tx(b, w, auxData.get(i))),
        envelope.bodySize,
        hash
      )
    )

  /** Shelley's body of a Shelley block read up to its segments, in the reference's order
    * ([[ofSegments]]), its parts read by Shelley's decoders in the pool parameters' `layout`.
    */
  private[era] def shelleyOfSegments(
      segments: FlatBlock.Segments,
      layout: StateLayout
  ): Either[AlonzoBlockError, (FlatBlock.Shelley, ShelleyBlockBody[Shelley])] =
    ofSegments[Shelley, ShelleyTxBody, ShelleyTxWits, ShelleyTxAuxData](
      segments,
      ShelleyTxBody.decode(_, layout),
      ShelleyTxWits.decode,
      ShelleyTxAuxData.decode
    )(ShelleyTx.of)

  /** Allegra's body of an Allegra block read up to its segments, in the reference's order
    * ([[ofSegments]]), its parts read by Allegra's decoders in the pool parameters' `layout`.
    */
  private[era] def allegraOfSegments(
      segments: FlatBlock.Segments,
      layout: StateLayout
  ): Either[AlonzoBlockError, (FlatBlock.Shelley, ShelleyBlockBody[Allegra])] =
    ofSegments[Allegra, AllegraTxBody, AllegraTxWits, AllegraTxAuxData](
      segments,
      AllegraTxBody.decode(_, layout),
      AllegraTxWits.decode,
      AllegraTxAuxData.decode
    )(AllegraTx.of)

  /** Mary's body of a Mary block read up to its segments, in the reference's order
    * ([[ofSegments]]), its parts read by Mary's decoders in the pool parameters' `layout`.
    */
  private[era] def maryOfSegments(
      segments: FlatBlock.Segments,
      layout: StateLayout
  ): Either[AlonzoBlockError, (FlatBlock.Shelley, ShelleyBlockBody[Mary])] =
    ofSegments[Mary, MaryTxBody, MaryTxWits, MaryTxAuxData](
      segments,
      MaryTxBody.decode(_, layout),
      MaryTxWits.decode,
      MaryTxAuxData.decode
    )(MaryTx.of)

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

/** The blocks of Shelley, Allegra and Mary in the era's types, read from their bytes: the header
  * TPraos's ([[TPraosBlockHeader]]), the body Shelley's, its segments read in the reference's order
  * from the start ([[ShelleyBlockBody.ofSegments]]), so that a body the reference refuses is
  * refused for the cause the reference gives (#85; Alonzo's and Babbage's readers read through the
  * block decoder's reading first, [[AlonzoBlock]]). A refusal is typed by whose it is, as for
  * Alonzo's and Babbage's blocks ([[AlonzoBlockError]]).
  */
object ShelleyEraBlock:
  /** A block's bytes read once: the block decoder's reading of them (`envelope`, which the node's
    * checks of the header and the body's commitment read, made once the segments are read) and the
    * block in the era's types in the pool parameters' `layout`.
    */
  final class Read[E <: EraTag] private[ShelleyEraBlock] (
      val envelope: FlatBlock.Shelley,
      val layout: StateLayout,
      val block: Block[TPraosBlockHeader, E]
  )(using bb: EraBlockBody[E]):
    /** What the block's transactions read from the UTxO set ([[AlonzoBlock.inputs]]). */
    def inputs: SortedSet[TxIn] = AlonzoBlock.inputs(block)

  /** The block encoded as `raw` as a block of `era`: read up to its segments
    * (`FlatBlock.decodeSegments`), then as [[ofSegmentsAs]] reads them, as the reference reads a
    * block (`decodeRecordNamed "Block"`, `Block.hs:106`, cardano-ledger f649f975, the header before
    * the body). A block of another era is [[AlonzoBlockError.OtherEra]].
    */
  private def readAs[E <: EraTag](
      raw: Bytes,
      layout: StateLayout,
      era: ChainEra,
      body: (
          FlatBlock.Segments,
          StateLayout
      ) => Either[AlonzoBlockError, (FlatBlock.Shelley, ShelleyBlockBody[E])],
      block: (TPraosBlockHeader, ShelleyBlockBody[E]) => Block[TPraosBlockHeader, E]
  )(using EraBlockBody[E]): Either[AlonzoBlockError, Read[E]] =
    FlatBlock
      .decodeSegments(raw, Header.buildFor(layout))
      .leftMap(AlonzoBlockError.Decode(_))
      .flatMap(_.leftMap(AlonzoBlockError.OtherEra(_)))
      .flatMap(ofSegmentsAs(_, layout, era, body, block))

  /** A block read up to its segments (`segments`) as a block of `era`: its header as TPraos's and
    * its body by `body`, in that order, the two made a block of the era by `block` (the era's body
    * is `ShelleyBlockBody` at its own type), as the reference reads a block (`decodeRecordNamed
    * "Block"`, `Block.hs:106`, cardano-ledger f649f975, the header before the body). A block of
    * another era is [[AlonzoBlockError.OtherEra]].
    */
  private def ofSegmentsAs[E <: EraTag](
      segments: FlatBlock.Segments,
      layout: StateLayout,
      era: ChainEra,
      body: (
          FlatBlock.Segments,
          StateLayout
      ) => Either[AlonzoBlockError, (FlatBlock.Shelley, ShelleyBlockBody[E])],
      block: (TPraosBlockHeader, ShelleyBlockBody[E]) => Block[TPraosBlockHeader, E]
  )(using EraBlockBody[E]): Either[AlonzoBlockError, Read[E]] =
    for
      _ <- Either.cond(segments.era == era, (), AlonzoBlockError.OtherEra(segments.era))
      header <- TPraosBlockHeader.fromHeader(segments.header)
      (envelope, eraBody) <- body(segments, layout)
    yield Read[E](envelope, layout, block(header, eraBody))

  /** A Shelley block read up to its segments (`FlatBlock.decodeByEra`), read as [[readShelley]]
    * reads it after them.
    */
  private[ledger] def shelleyOf(
      segments: FlatBlock.Segments,
      layout: StateLayout
  ): Either[AlonzoBlockError, Read[Shelley]] =
    ofSegmentsAs[Shelley](
      segments,
      layout,
      ChainEra.Shelley,
      ShelleyBlockBody.shelleyOfSegments,
      Block[TPraosBlockHeader, Shelley](_, _)
    )

  /** An Allegra block read up to its segments, read as [[readAllegra]] reads it after them. */
  private[ledger] def allegraOf(
      segments: FlatBlock.Segments,
      layout: StateLayout
  ): Either[AlonzoBlockError, Read[Allegra]] =
    ofSegmentsAs[Allegra](
      segments,
      layout,
      ChainEra.Allegra,
      ShelleyBlockBody.allegraOfSegments,
      Block[TPraosBlockHeader, Allegra](_, _)
    )

  /** A Mary block read up to its segments, read as [[readMary]] reads it after them. */
  private[ledger] def maryOf(
      segments: FlatBlock.Segments,
      layout: StateLayout
  ): Either[AlonzoBlockError, Read[Mary]] =
    ofSegmentsAs[Mary](
      segments,
      layout,
      ChainEra.Mary,
      ShelleyBlockBody.maryOfSegments,
      Block[TPraosBlockHeader, Mary](_, _)
    )

  /** A Shelley block's bytes read as [[readAs]] reads them, its body Shelley's. */
  def readShelley(raw: Bytes, layout: StateLayout): Either[AlonzoBlockError, Read[Shelley]] =
    readAs[Shelley](
      raw,
      layout,
      ChainEra.Shelley,
      ShelleyBlockBody.shelleyOfSegments,
      Block[TPraosBlockHeader, Shelley](_, _)
    )

  /** An Allegra block's bytes read as [[readAs]] reads them, its body Allegra's. */
  def readAllegra(raw: Bytes, layout: StateLayout): Either[AlonzoBlockError, Read[Allegra]] =
    readAs[Allegra](
      raw,
      layout,
      ChainEra.Allegra,
      ShelleyBlockBody.allegraOfSegments,
      Block[TPraosBlockHeader, Allegra](_, _)
    )

  /** A Mary block's bytes read as [[readAs]] reads them, its body Mary's. */
  def readMary(raw: Bytes, layout: StateLayout): Either[AlonzoBlockError, Read[Mary]] =
    readAs[Mary](
      raw,
      layout,
      ChainEra.Mary,
      ShelleyBlockBody.maryOfSegments,
      Block[TPraosBlockHeader, Mary](_, _)
    )
