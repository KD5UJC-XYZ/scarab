// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.{
  Block,
  DecoderVersion,
  DetachedRecords,
  LedgerDecodeError,
  TxEnvelope
}
import xyz.kd5ujc.scarab.ledger.era.EraTxError
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx as EraDijkstraTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.protocol.{Era, ProtocolError, ReferenceBuild, StateLayout, TxSubmission2}

/** The transactions of each Shelley-based era as the node-to-node transaction submission reads
  * them, in the replies it takes and the ones it sends (#702, #934).
  *
  * The reference reads a `GenTx` of the reply with the ledger's decoder of the era
  * ([[TxSubmission2.TransactionReader]]), from a stream of tokens: a transaction holding a `RecD`
  * record written as an empty indefinite list `9f ff` with its fields after it is read as one, its
  * body spanning those fields (`decodeCount (RecD cn) n`,
  * `libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:482`, cardano-ledger
  * f649f975), and its id is the hash of that span (`txIdTx`, `Shelley/Ledger/Mempool.hs:204-206`,
  * ouroboros-consensus 82ecba32). This reads the transaction as the mempool does
  * ([[DetachedRecords]] and [[TxEnvelope]]: three parts, or four with the validity flag, #699) and,
  * for an id ([[body]]), checks them as far as it must, a body that is a map; a reply's transaction
  * is read whole ([[read]]).
  */
object RelayedTransactions extends TxSubmission2.TransactionReader:
  // every item is at least a byte, so the size of the transaction bounds the items and the
  // nesting, as in the reference, which has no bound of its own
  private val limits = Cbor.Limits(
    maxInputBytes = TxSubmission2.MaxOriginalBytes,
    maxItems = TxSubmission2.MaxOriginalBytes,
    maxStringBytes = TxSubmission2.MaxOriginalBytes
  )

  def body(original: Bytes): Either[ProtocolError, Bytes] = body(original, Era.Conway)

  /** The body of a transaction of `era`, read as [[read]] reads it, as far as its id needs. */
  override def body(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
    bodyFor(ReferenceBuild.Release11_1)(original, era)

  private def bodyFor(
      build: ReferenceBuild
  )(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
    if era == Era.Dijkstra then readDijkstra(build, original)
    else
      DetachedRecords.read(original, limits, DetachedRecords.Shapes.transaction(era))(
        ProtocolError.Codec(_)
      ) { root =>
        TxEnvelope
          .parts(root, era, build)
          .leftMap(_ => ProtocolError.ExpectedConwayTransactionMembers)
          .flatMap(parts =>
            Either.cond(
              parts.body.headOption.exists(b => (b & 0xe0) == 0xa0),
              parts.body,
              ProtocolError.TransactionBodyIsNotAMap
            )
          )
      }

  def read(original: Bytes): Either[ProtocolError, Bytes] = read(original, Era.Conway)

  /** The transaction of `era` read whole, as the mempool reads one of that era
    * ([[MempoolState.read]]: the parts by [[TxEnvelope]], each by the era's decoders), so that the
    * codec and the mempool give one verdict. A refusal is the codec's, as in the reference (#708),
    * whose codec reads a `GenTx` with the decoder of the era it names (`dispatchDecoder`); a
    * decoder that throws is not caught here, and the channel that runs the codec ends the
    * connection with a decoder defect, not as the peer's fault.
    */
  override def read(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
    readFor(ReferenceBuild.Release11_1)(original, era)

  private def readFor(
      build: ReferenceBuild
  )(original: Bytes, era: Era): Either[ProtocolError, Bytes] =
    if era == Era.Dijkstra then readDijkstra(build, original)
    else
      val detached = DetachedRecords.mayHold(original)
      DetachedRecords.read(original, limits, DetachedRecords.Shapes.transaction(era))(
        ProtocolError.Codec(_)
      ) { root =>
        decodeNode(root, era, detached, build) match
          case Right(parts) => Right(parts.body)
          case Left((_, EraTxError.Decode(cause))) =>
            Left(ProtocolError.UndecodableTransaction(cause))
          case Left(
                (
                  _,
                  EraTxError.NotInEra(_) | EraTxError.NoDelegatee | EraTxError.Vocab(_) |
                  EraTxError.PParams(_) | EraTxError.ScriptsReadAgain | EraTxError.OtherLevel |
                  EraTxError.WitnessDataReadAgain | EraTxError.StoredOutputDiffers |
                  EraTxError.TranslationReadBack(_)
                )
              ) =>
            bodyOf(root)
      }

  private def decodeNode(
      root: Node,
      era: Era,
      detached: Boolean,
      build: ReferenceBuild
  ): Either[(Option[Bytes], EraTxError), Block.Transaction] =
    val layout = StateLayout.of(build)
    era match
      case Era.Shelley =>
        ShelleyTx.fromEnvelopeNode(root, layout, DecoderVersion.of(Era.Shelley), detached).map(_._1)
      case Era.Allegra =>
        AllegraTx.fromEnvelopeNode(root, layout, DecoderVersion.of(Era.Allegra), detached).map(_._1)
      case Era.Mary =>
        MaryTx.fromEnvelopeNode(root, layout, DecoderVersion.of(Era.Mary), detached).map(_._1)
      case Era.Alonzo =>
        AlonzoTx.fromEnvelopeNode(root, layout, DecoderVersion.of(Era.Alonzo), detached).map(_._1)
      case Era.Babbage =>
        BabbageTx.fromEnvelopeNode(root, layout, DecoderVersion.of(Era.Babbage), detached).map(_._1)
      case Era.Conway =>
        ConwayTx.fromEnvelopeNode(root, layout, DecoderVersion.of(Era.Conway), detached).map(_._1)
      case Era.Byron | Era.Dijkstra =>
        LedgerDecodeError
          .implemented(era)
          .fold(
            e => Left((None, EraTxError.Decode(e))),
            _ => TxEnvelope.parts(root, era, build).leftMap(e => (None, EraTxError.Decode(e)))
          )

  /** The reference reads a Dijkstra GenTx with the selected ledger's mempool decoder even when the
    * build cannot enter Dijkstra on chain. Its id hashes the original body.
    */
  private def readDijkstra(build: ReferenceBuild, original: Bytes): Either[ProtocolError, Bytes] =
    val root = Cbor.decodePrefix(original, limits) match
      case verdict @ Left(Cbor.Error.InvalidStringChunk) =>
        build match
          case ReferenceBuild.Release11_1 => DijkstraMetadata11.prefix(original, limits)
          case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
            verdict
      case verdict => verdict
    root
      .leftMap(ProtocolError.Codec(_))
      .flatMap(n =>
        EraDijkstraTx.submittedFrame(build)(n) match
          case Left(EraTxError.Decode(cause)) =>
            Left(ProtocolError.UndecodableTransaction(cause))
          case _ if n.original.size != original.size =>
            Left(ProtocolError.Codec(Cbor.Error.TrailingBytes))
          case frame =>
            frame.flatten match
              case Right(tx) => Right(tx.body.raw)
              case Left(EraTxError.Decode(cause)) =>
                Left(ProtocolError.UndecodableTransaction(cause))
              case Left(
                    EraTxError.NotInEra(_) | EraTxError.NoDelegatee | EraTxError.Vocab(_) |
                    EraTxError.PParams(_) | EraTxError.ScriptsReadAgain | EraTxError.OtherLevel |
                    EraTxError.WitnessDataReadAgain | EraTxError.StoredOutputDiffers |
                    EraTxError.TranslationReadBack(_)
                  ) =>
                bodyOf(n)
      )

  // The body's item of a transaction the decoder read past its shape: the first of its list,
  // which the decoder read as a body before the value its bounds rule out.
  private def bodyOf(n: Node): Either[ProtocolError, Bytes] = n.value match
    case Value.Arr(xs) =>
      xs.headOption.map(_.original).toRight(ProtocolError.ExpectedConwayTransactionMembers)
    case Value.UInt(_) | Value.NInt(_) | Value.ByteString(_) | Value.Text(_) | Value.Map(_) |
        Value.Tag(_, _) | Value.Bool(_) | Value.Null | Value.Simple(_) | Value.Float(_, _) =>
      Left(ProtocolError.ExpectedConwayTransactionMembers)

  /** Read the transaction with the ledger decoder selected by the node's reference build. */
  def of(build: ReferenceBuild): TxSubmission2.TransactionReader =
    TxSubmission2.TransactionReader.of(bodyFor(build), readFor(build), build)
