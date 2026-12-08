// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{Block as FlatBlock, ChainError, Header, HeaderVrf, TxIn, Unsigned}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.state.{
  Allegra,
  Alonzo,
  Babbage,
  BlockIssuer,
  EraTag,
  Hash32,
  KeyHash,
  Mary,
  Shelley,
  SlotNo,
  VocabError
}
import xyz.kd5ujc.scarab.protocol.{Era as ChainEra, StateLayout}

// Alonzo's block body, which Babbage's is (`AlonzoBlockBody era`, cardano-ledger f649f975
// `eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:78-103`,
// `eras/babbage/impl/src/Cardano/Ledger/Babbage/BlockBody.hs:14-20`), the two headers that carry
// it as the ledger reads them, TPraos's `BHeader` at Alonzo and Praos's `Header` at Babbage
// (`libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:478-496` and
// `libs/cardano-protocol/src/Cardano/Protocol/Praos/BlockHeader.hs:241-269`, cardano-ledger
// f649f975; the classes split as at 9df9f98c, `TPraos/BlockHeader.hs:497`,
// `Praos/BlockHeader.hs:253`), and the reading of the two eras' blocks from their bytes. The
// header carries what BBODY checks the body against (its size and hash) and the block is counted
// for (its issuer and slot); what consensus checks of a header (the envelope, the leader check,
// the VRF, the operational certificate and the KES signature) is the node's, on the block
// decoder's reading of the same bytes, as for every era.

/** `AlonzoBlockBody era`, the block body of Alonzo and Babbage (`Internal.hs:78-92`, cardano-ledger
  * f649f975): the top-level transactions and, as the body keeps them, the hash of its four segments
  * (`abbHash`, `hashAlonzoSegWits`, `Internal.hs:188-210`) and their size. Made only by
  * [[AlonzoBlock]] 's readers, from a block's bytes, so its contents, size and hash are those of
  * one encoding.
  */
final class AlonzoBlockBody[E <: EraTag] private (
    val txs: Vector[Tx[TxLevel.Top, E]],
    val size: Long,
    val hash: Hash32
):
  override def toString: String = s"AlonzoBlockBody(${txs.size} transactions, $size, $hash)"

object AlonzoBlockBody:
  /** The body of a block the flat block decoder read from its bytes (`Block.decodeShelley`, the
    * reference's `DecCBOR (Annotator (AlonzoBlockBody era))`, `Internal.hs:212-256`, cardano-ledger
    * f649f975), each of its transactions read by `tx`, the era's decoder, in the pool parameters'
    * `layout`: the hash is the Blake2b-256 digest of its segments' digests (`hashAlonzoSegWits`)
    * and the size their bytes' length, both of which the decoder computed from the segments it
    * read, and the transactions are read here from the same block ([[DecodedBlock]]), so its
    * contents, size and hash are those of one encoding. Only [[alonzoOf]] and [[babbageOf]] give
    * the decoder.
    */
  private def ofDecoded[E <: EraTag](
      decoded: DecodedBlock,
      layout: StateLayout,
      tx: (FlatBlock.Transaction, StateLayout) => Either[EraTxError, Tx[TxLevel.Top, E]]
  ): Either[EraTxError, AlonzoBlockBody[E]] =
    for
      txs <- decoded.block.transactions.traverse(tx(_, layout))
      hash <- Hash32.fromBytes(decoded.block.bodyHash).leftMap(EraTxError.Vocab(_))
    yield new AlonzoBlockBody[E](txs, decoded.block.bodySize, hash)

  /** Alonzo's body of the block the decoder read, its transactions read by Alonzo's decoder
    * ([[AlonzoTx.decode]]).
    */
  private[era] def alonzoOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, AlonzoBlockBody[Alonzo]] =
    ofDecoded[Alonzo](decoded, layout, AlonzoTx.decode)

  /** Babbage's body of the block the decoder read, its transactions read by Babbage's decoder
    * ([[BabbageTx.decode]]).
    */
  private[era] def babbageOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[EraTxError, AlonzoBlockBody[Babbage]] =
    ofDecoded[Babbage](decoded, layout, BabbageTx.decode)

  /** `instance EraBlockBody AlonzoEra` (`Internal.hs:97-103`, cardano-ledger f649f975).
    * `blockBodySize` encodes the body's segments again at the version (`encCBORGroup`,
    * `Internal.hs:181-186`), which writes the bytes they were read from, so it is their length at
    * every version.
    */
  val alonzo: EraBlockBody[Alonzo] = new EraBlockBody[Alonzo]:
    def txOf: EraTx[Alonzo] = EraTx.alonzo
    def txSeqBlockBody(body: BlockBody[Alonzo]): Vector[Tx[TxLevel.Top, Alonzo]] = body.txs
    def hashBlockBody(body: BlockBody[Alonzo]): Hash32 = body.hash
    def blockBodySize(protVer: ProtVer, body: BlockBody[Alonzo]): Long = body.size

  /** `instance EraBlockBody BabbageEra` (`Babbage/BlockBody.hs:14-20`, cardano-ledger f649f975):
    * Alonzo's members, `alonzoBlockBodyHash` being `abbHash` (`Alonzo/BlockBody.hs:14-15`).
    */
  val babbage: EraBlockBody[Babbage] = new EraBlockBody[Babbage]:
    def txOf: EraTx[Babbage] = EraTx.babbage
    def txSeqBlockBody(body: BlockBody[Babbage]): Vector[Tx[TxLevel.Top, Babbage]] = body.txs
    def hashBlockBody(body: BlockBody[Babbage]): Hash32 = body.hash
    def blockBodySize(protVer: ProtVer, body: BlockBody[Babbage]): Long = body.size

/** The fields of a decoded Shelley-based header in the header classes' types: the issuer the
  * Blake2b-224 hash of its cold key (`hashKey`), the declared body size a `Word32`, the declared
  * body hash 32 bytes, and the protocol version a `Version` and a `Word32` (`decodeVersion`, as the
  * header decoder reads them, `Header.protocolVersion`). A field outside its type, which the header
  * decoder does not give, is a vocabulary error.
  */
private final case class HeaderFields(
    issuer: KeyHash[BlockIssuer],
    slot: SlotNo,
    bodySize: Long,
    bodyHash: Hash32,
    protVer: ProtVer
)

private object HeaderFields:
  private val Word32Max: BigInt = BigInt(0xffffffffL)

  def of(header: Header.Shelley): Either[AlonzoBlockError, HeaderFields] =
    val (major, minor) = header.protocolVersion
    (
      KeyHash.fromBytes[BlockIssuer](Blake2b.hash224.hash(header.issuerVkey)),
      SlotNo.fromBigInt(header.slot),
      Either.cond(
        header.bodySize >= 0 && header.bodySize <= Word32Max,
        header.bodySize.toLong,
        VocabError.OutOfRange(VocabError.Kind.Word32, header.bodySize)
      ),
      Hash32.fromBytes(header.bodyHash),
      (
        Version
          .mkVersion(major)
          .toRight(VocabError.OutOfRange(VocabError.Kind.ProtocolMajor, major)),
        Unsigned
          .from[Unsigned.Width.W32](minor)
          .toRight(VocabError.OutOfRange(VocabError.Kind.ProtocolMinor, minor))
      ).mapN(ProtVer(_, _))
    ).mapN(HeaderFields(_, _, _, _, _))
      .leftMap(e => AlonzoBlockError.Projection(EraTxError.Vocab(e)))

/** TPraos's header as the ledger reads it (`BHeader c`, `TPraos/BlockHeader.hs`, cardano-ledger
  * f649f975): the header the block decoder read, with two VRF certificates (`bheaderEta`,
  * `bheaderL`), and the fields the classes give in their types ([[HeaderFields]]), read once by
  * [[fromHeader]]. Its eras' instances are those of the TPraos eras: Shelley's, Allegra's, Mary's
  * and Alonzo's ([[instanceAt]]).
  */
final class TPraosBlockHeader private (val header: Header.Shelley, fields: HeaderFields):
  val issuer: KeyHash[BlockIssuer] = fields.issuer
  val slot: SlotNo = fields.slot
  val bodySize: Long = fields.bodySize
  val bodyHash: Hash32 = fields.bodyHash

  /** `bprotver`, which the envelope checks against the node's highest major version
    * (`envelopeChecks`, `Shelley/Protocol/TPraos.hs:66-76`, ouroboros-consensus 808e4005), and no
    * ledger class reads.
    */
  val protVer: ProtVer = fields.protVer

  // Not a case class: its derived `Mirror` would make one whose fields are not its header's.
  override def toString: String =
    s"TPraosBlockHeader($issuer, $slot, $bodySize, $bodyHash, $protVer)"

object TPraosBlockHeader:
  /** The decoded header `header` as TPraos's: one with a Praos VRF certificate, which the header
    * decoder reads only for a block of a Praos era, is not ([[AlonzoBlockError.OtherEra]]).
    */
  def fromHeader(header: Header.Shelley): Either[AlonzoBlockError, TPraosBlockHeader] =
    header.vrf match
      case HeaderVrf.TPraos(_, _) => HeaderFields.of(header).map(new TPraosBlockHeader(header, _))
      case HeaderVrf.Praos(_)     => Left(AlonzoBlockError.OtherEra(header.era))

  /** `instance EraBlockHeader (BHeader c) era` (`TPraos/BlockHeader.hs:478-496`, cardano-ledger
    * f649f975, the protocol version left to `TPraosEraBlockHeader` 's split at 9df9f98c, which has
    * no member, `TPraos/BlockHeader.hs:497`) at era `E`: generic in its era, as the reference's is.
    */
  private def instanceAt[E <: EraTag]
      : EraBlockHeader[TPraosBlockHeader, E] & TPraosEraBlockHeader[TPraosBlockHeader, E] =
    new EraBlockHeader[TPraosBlockHeader, E] with TPraosEraBlockHeader[TPraosBlockHeader, E]:
      def blockIssuerBlockHeader(block: Block[TPraosBlockHeader, E]): KeyHash[BlockIssuer] =
        block.blockHeader.issuer
      def blockBodySizeBlockHeader(block: Block[TPraosBlockHeader, E]): Long =
        block.blockHeader.bodySize
      def blockBodyHashBlockHeader(block: Block[TPraosBlockHeader, E]): Hash32 =
        block.blockHeader.bodyHash
      def slotNoBlockHeader(block: Block[TPraosBlockHeader, E]): SlotNo =
        block.blockHeader.slot

  /** TPraos's header classes at Alonzo ([[instanceAt]]). */
  val alonzo: EraBlockHeader[TPraosBlockHeader, Alonzo] & TPraosEraBlockHeader[
    TPraosBlockHeader,
    Alonzo
  ] = instanceAt[Alonzo]

  /** TPraos's header classes at Shelley ([[instanceAt]]), which Shelley's `ApplyBlock` asks for
    * (`Shelley/API/Validation.hs:197`, cardano-ledger 29a7d656 and 9df9f98c; `:201` at f649f975,
    * `EraBlockHeader` alone).
    */
  val shelley: EraBlockHeader[TPraosBlockHeader, Shelley] & TPraosEraBlockHeader[
    TPraosBlockHeader,
    Shelley
  ] = instanceAt[Shelley]

  /** TPraos's header classes at Allegra ([[instanceAt]]), which Allegra's `ApplyBlock` asks for
    * (`Allegra.hs:51`, cardano-ledger 29a7d656 and 9df9f98c; the same line at f649f975,
    * `EraBlockHeader` alone).
    */
  val allegra: EraBlockHeader[TPraosBlockHeader, Allegra] & TPraosEraBlockHeader[
    TPraosBlockHeader,
    Allegra
  ] = instanceAt[Allegra]

  /** TPraos's header classes at Mary ([[instanceAt]]), which Mary's `ApplyBlock` asks for
    * (`Mary.hs:57`, cardano-ledger 29a7d656 and 9df9f98c; the same line at f649f975,
    * `EraBlockHeader` alone).
    */
  val mary: EraBlockHeader[TPraosBlockHeader, Mary] & TPraosEraBlockHeader[
    TPraosBlockHeader,
    Mary
  ] = instanceAt[Mary]

/** Praos's header as the ledger reads it (`Header c`, `Praos/BlockHeader.hs`, cardano-ledger
  * f649f975): the header the block decoder read, with one VRF certificate (`hbVrfRes`), and the
  * fields the classes give in their types ([[HeaderFields]]), read once by [[fromHeader]]. Its
  * era's instances are Babbage's; Conway's Praos header is its own (`conway.ConwayBlockHeader`).
  */
final class PraosBlockHeader private (val header: Header.Shelley, fields: HeaderFields):
  val issuer: KeyHash[BlockIssuer] = fields.issuer
  val slot: SlotNo = fields.slot
  val bodySize: Long = fields.bodySize
  val bodyHash: Hash32 = fields.bodyHash
  val protVer: ProtVer = fields.protVer

  // Not a case class: its derived `Mirror` would make one whose fields are not its header's.
  override def toString: String =
    s"PraosBlockHeader($issuer, $slot, $bodySize, $bodyHash, $protVer)"

object PraosBlockHeader:
  /** The decoded header `header` as Praos's: one with TPraos's two VRF certificates, which the
    * header decoder reads only for a block of a TPraos era, is not ([[AlonzoBlockError.OtherEra]]).
    */
  def fromHeader(header: Header.Shelley): Either[AlonzoBlockError, PraosBlockHeader] =
    header.vrf match
      case HeaderVrf.Praos(_)     => HeaderFields.of(header).map(new PraosBlockHeader(header, _))
      case HeaderVrf.TPraos(_, _) => Left(AlonzoBlockError.OtherEra(header.era))

  /** `instance EraBlockHeader (Header c) era` and `instance PraosEraBlockHeader (Header c) era`
    * (`Praos/BlockHeader.hs:241-269`, cardano-ledger f649f975, where the protocol version is the
    * first class's member; `:241-255` at 9df9f98c, split) at Babbage.
    */
  val babbage
      : EraBlockHeader[PraosBlockHeader, Babbage] & PraosEraBlockHeader[PraosBlockHeader, Babbage] =
    new EraBlockHeader[PraosBlockHeader, Babbage]
      with PraosEraBlockHeader[PraosBlockHeader, Babbage]:
      def blockIssuerBlockHeader(block: Block[PraosBlockHeader, Babbage]): KeyHash[BlockIssuer] =
        block.blockHeader.issuer
      def blockBodySizeBlockHeader(block: Block[PraosBlockHeader, Babbage]): Long =
        block.blockHeader.bodySize
      def blockBodyHashBlockHeader(block: Block[PraosBlockHeader, Babbage]): Hash32 =
        block.blockHeader.bodyHash
      def slotNoBlockHeader(block: Block[PraosBlockHeader, Babbage]): SlotNo =
        block.blockHeader.slot
      def protVerBlockHeader(block: Block[PraosBlockHeader, Babbage]): ProtVer =
        block.blockHeader.protVer

/** Why a Shelley, Allegra, Mary, Alonzo or Babbage block's bytes are not a block in the era's types
  * ([[ShelleyEraBlock]], [[AlonzoBlock]]), by whose the failure is, as for Conway's
  * (`conway.ConwayBlockError`): the block decoder refused them ([[Decode]]) or read a block of
  * another era ([[OtherEra]]); the era's types refuse what it read ([[Era]]); or the node's own two
  * readings of the same bytes disagree, or a value the decoder's own bounds rule out came of them
  * ([[Projection]]), which is no fault of the bytes.
  */
enum AlonzoBlockError:
  case Decode(cause: ChainError)
  case OtherEra(era: ChainEra)
  case Era(cause: EraTxError)
  case Projection(cause: EraTxError)

object AlonzoBlockError:
  /** Whose a failure of the era's types on what the block decoder read is, as
    * `conway.ConwayBlockError.of` places it. A total match, so a new case of [[EraTxError]] must be
    * placed here.
    */
  def of(cause: EraTxError): AlonzoBlockError = cause match
    case EraTxError.Decode(_) | EraTxError.NotInEra(_) => Era(cause)
    case EraTxError.ScriptsReadAgain | EraTxError.WitnessDataReadAgain | EraTxError.OtherLevel |
        EraTxError.NoDelegatee | EraTxError.Vocab(_) | EraTxError.PParams(_) |
        EraTxError.StoredOutputDiffers | EraTxError.TranslationReadBack(_) =>
      Projection(cause)

/** The blocks of Alonzo and Babbage in the era's types, read from their bytes. */
object AlonzoBlock:
  /** A block's bytes read once: the block decoder's reading of them (`envelope`, which the node's
    * checks of the header and the body's commitment read) and, made from it, the block in the era's
    * types in the pool parameters' `layout`, or why its contents are not one.
    */
  final class Read[H, E <: EraTag] private[AlonzoBlock] (
      val envelope: FlatBlock.Shelley,
      val layout: StateLayout,
      val block: Either[AlonzoBlockError, Block[H, E]]
  )(using bb: EraBlockBody[E]):
    /** What the block's transactions read from the UTxO set ([[inputs]]); none where its contents
      * are not a block of the era.
      */
    def inputs: SortedSet[TxIn] = block.fold(_ => SortedSet.empty, AlonzoBlock.inputs)

  /** The block the decoder read ([[DecodedBlock]]): a block of `era` as [[Read]], its header read
    * by `header` and its body by `body` in the pool parameters' `layout`, the two made a block of
    * the era by `block` (the era's body is `AlonzoBlockBody` at its own type); a block of another
    * era as the decoder read it.
    */
  private def readAs[H, E <: EraTag](
      decoded: DecodedBlock,
      layout: StateLayout,
      era: ChainEra,
      header: Header.Shelley => Either[AlonzoBlockError, H],
      body: (DecodedBlock, StateLayout) => Either[EraTxError, AlonzoBlockBody[E]],
      block: (H, AlonzoBlockBody[E]) => Block[H, E]
  )(using EraBlockBody[E]): Either[FlatBlock, Read[H, E]] =
    val b = decoded.block
    if b.era == era then
      Right(
        Read[H, E](
          b,
          layout,
          for
            h <- header(b.header)
            eraBody <- body(decoded, layout).leftMap(AlonzoBlockError.of)
          yield block(h, eraBody)
        )
      )
    else Left(b)

  /** The Alonzo block the decoder read ([[readAs]]), its header TPraos's, its body Alonzo's
    * ([[AlonzoBlockBody.alonzoOf]]).
    */
  def alonzoOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[FlatBlock, Read[TPraosBlockHeader, Alonzo]] =
    readAs[TPraosBlockHeader, Alonzo](
      decoded,
      layout,
      ChainEra.Alonzo,
      TPraosBlockHeader.fromHeader,
      AlonzoBlockBody.alonzoOf,
      Block[TPraosBlockHeader, Alonzo](_, _)
    )

  /** The Babbage block the decoder read ([[readAs]]), its header Praos's, its body Babbage's
    * ([[AlonzoBlockBody.babbageOf]]).
    */
  def babbageOf(
      decoded: DecodedBlock,
      layout: StateLayout
  ): Either[FlatBlock, Read[PraosBlockHeader, Babbage]] =
    readAs[PraosBlockHeader, Babbage](
      decoded,
      layout,
      ChainEra.Babbage,
      PraosBlockHeader.fromHeader,
      AlonzoBlockBody.babbageOf,
      Block[PraosBlockHeader, Babbage](_, _)
    )

  /** An Alonzo block's bytes read by the block decoder (`Block.decodeShelley`, whose failure is the
    * `Left`) and then as [[alonzoOf]] reads them.
    */
  def readAlonzo(
      raw: Bytes,
      layout: StateLayout
  ): Either[ChainError, Either[FlatBlock, Read[TPraosBlockHeader, Alonzo]]] =
    DecodedBlock.decode(raw, Header.buildFor(layout)).map(_.flatMap(alonzoOf(_, layout)))

  /** A Babbage block's bytes read by the block decoder (`Block.decodeShelley`, whose failure is the
    * `Left`) and then as [[babbageOf]] reads them.
    */
  def readBabbage(
      raw: Bytes,
      layout: StateLayout
  ): Either[ChainError, Either[FlatBlock, Read[PraosBlockHeader, Babbage]]] =
    DecodedBlock.decode(raw, Header.buildFor(layout)).map(_.flatMap(babbageOf(_, layout)))

  private def decoded[H, E <: EraTag](
      read: Either[ChainError, Either[FlatBlock, Read[H, E]]]
  ): Either[AlonzoBlockError, Block[H, E]] =
    read.leftMap(AlonzoBlockError.Decode(_)).flatMap {
      case Right(ofEra) => ofEra.block
      case Left(other)  => Left(AlonzoBlockError.OtherEra(other.era))
    }

  /** The Alonzo block encoded as `raw`, its header and its body ([[readAlonzo]]). */
  def decodeAlonzo(
      raw: Bytes,
      layout: StateLayout
  ): Either[AlonzoBlockError, Block[TPraosBlockHeader, Alonzo]] = decoded(readAlonzo(raw, layout))

  /** The Babbage block encoded as `raw`, its header and its body ([[readBabbage]]). */
  def decodeBabbage(
      raw: Bytes,
      layout: StateLayout
  ): Either[AlonzoBlockError, Block[PraosBlockHeader, Babbage]] = decoded(readBabbage(raw, layout))

  /** What the transactions of `block` read from the UTxO set, fetched from the store before its
    * rules run: every input of each (`allInputsTxBodyF`), less those whose transaction is one of
    * the same block, whatever their index (`neededTxInsForBlock`,
    * `libs/cardano-ledger-core/src/Cardano/Ledger/Block.hs:132-142`, cardano-ledger f649f975), the
    * ordered `Set TxIn` the reference's is, so that it is not built in hash order from the inputs
    * the block names.
    */
  def inputs[H, E <: EraTag](block: Block[H, E])(using bb: EraBlockBody[E]): SortedSet[TxIn] =
    val t = bb.txOf
    val bodies =
      bb.txSeqBlockBody(block.blockBody).map(tx => t.body[TxLevel.Top](tx)(using t.bodyOf.top))
    val created = bodies.map(b => t.bodyOf.id[TxLevel.Top](b)(using t.bodyOf.top)).toSet
    bodies
      .foldLeft(SortedSet.empty[TxIn])((all, b) => all ++ t.bodyOf.allInputs(b))
      .filterNot(in => created.contains(in.id))
