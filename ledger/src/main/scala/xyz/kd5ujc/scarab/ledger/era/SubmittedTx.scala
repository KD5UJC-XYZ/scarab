// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, DomainError, Node}
import xyz.kd5ujc.scarab.ledger.{Block, DecoderVersion, DetachedRecords}
import xyz.kd5ujc.scarab.ledger.era.allegra.AllegraTx
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoTx
import xyz.kd5ujc.scarab.ledger.era.babbage.BabbageTx
import xyz.kd5ujc.scarab.ledger.era.conway.ConwayTx
import xyz.kd5ujc.scarab.ledger.era.mary.MaryTx
import xyz.kd5ujc.scarab.ledger.era.rules.LedgerMempoolEra
import xyz.kd5ujc.scarab.ledger.era.shelley.ShelleyTx
import xyz.kd5ujc.scarab.ledger.state.{Conway, EraTag}
import xyz.kd5ujc.scarab.protocol.{Era, StateLayout}

/** The eras whose submitted transactions [[SubmittedTx.read]] reads, a witness each: those whose
  * mempool rule is LEDGER, and Conway.
  */
enum SubmittedEra[E <: EraTag] derives CanEqual:
  case Earlier[A <: EraTag](era: LedgerMempoolEra[A]) extends SubmittedEra[A]
  case InConway extends SubmittedEra[Conway]

  /** The era as the hard-fork combinator names it. */
  def protocolEra: Era = this match
    case Earlier(LedgerMempoolEra.SShelley) => Era.Shelley
    case Earlier(LedgerMempoolEra.SAllegra) => Era.Allegra
    case Earlier(LedgerMempoolEra.SMary)    => Era.Mary
    case Earlier(LedgerMempoolEra.SAlonzo)  => Era.Alonzo
    case Earlier(LedgerMempoolEra.SBabbage) => Era.Babbage
    case InConway                           => Era.Conway

/** The one reader of a submitted transaction's bytes, which the node's mempool and the ledger
  * engine share, so that both accept the same bytes.
  */
object SubmittedTx:
  /** Why the bytes were not read. */
  enum Unread extends DomainError:
    /** They are not one CBOR item. */
    case Syntax(cause: Cbor.Error)

    /** The era's decoders do not read the item, with the id of the body where it was read. */
    case InEra(id: Option[Bytes], cause: EraTxError)

    def message: String = this match
      case Syntax(cause)   => cause.message
      case InEra(_, cause) => s"the era's decoders do not read the transaction: $cause"

  /** `raw`, a transaction's own CBOR, read by the decoders of `era` at the era's lowest decoder
    * version and in `layout`, with the detached records it may hold ([[DetachedRecords.read]]): its
    * parts as they were received, and the transaction in the era's types.
    *
    * It is read as the reference's mempool reads it, with no budget but its size (`unwrapCBORinCBOR
    * (eraDecoder @era decCBOR)`, `Shelley/Ledger/Mempool.hs:261-266`, ouroboros-consensus
    * 82ecba32): its channel bounds the bytes and the rules its size (`maxTxSize`, #749).
    */
  def read[E <: EraTag](
      era: SubmittedEra[E],
      raw: Bytes,
      layout: StateLayout
  ): Either[Unread, (Block.Transaction, Tx[TxLevel.Top, E])] =
    val detached = DetachedRecords.mayHold(raw)
    DetachedRecords.read(
      raw,
      Cbor.Limits.Unbounded,
      DetachedRecords.Shapes.transaction(era.protocolEra)
    )(Unread.Syntax(_))(
      fromNode(era, _, layout, detached).leftMap(Unread.InEra(_, _))
    )

  private def fromNode[E <: EraTag](
      era: SubmittedEra[E],
      node: Node,
      layout: StateLayout,
      detached: Boolean
  ): Either[(Option[Bytes], EraTxError), (Block.Transaction, Tx[TxLevel.Top, E])] =
    val version = DecoderVersion.of(era.protocolEra)
    era match
      case SubmittedEra.Earlier(LedgerMempoolEra.SShelley) =>
        ShelleyTx.fromEnvelopeNode(node, layout, version, detached)
      case SubmittedEra.Earlier(LedgerMempoolEra.SAllegra) =>
        AllegraTx.fromEnvelopeNode(node, layout, version, detached)
      case SubmittedEra.Earlier(LedgerMempoolEra.SMary) =>
        MaryTx.fromEnvelopeNode(node, layout, version, detached)
      case SubmittedEra.Earlier(LedgerMempoolEra.SAlonzo) =>
        AlonzoTx.fromEnvelopeNode(node, layout, version, detached)
      case SubmittedEra.Earlier(LedgerMempoolEra.SBabbage) =>
        BabbageTx.fromEnvelopeNode(node, layout, version, detached)
      case SubmittedEra.InConway =>
        ConwayTx.fromEnvelopeNode(node, layout, version, detached)
