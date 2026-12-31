// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.byron

import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Node}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.ledger.{CborRead, DecodeField, LedgerDecodeError}

/** What a client submits to a Byron node: `AMempoolPayload`
  * (`eras/byron/ledger/impl/src/Cardano/Chain/MempoolPayload.hs:42-93`, cardano-ledger f649f975).
  */
enum ByronPayload:
  case Payment(tx: ByronTxAux)
  case Certificate(certificate: ByronCert)
  case Proposal(proposal: ByronProposal)
  case Vote(vote: ByronVote, voteId: Bytes)

  /** The hash the reference names it by: a payment's of the transaction without its witnesses, any
    * other's of the whole value.
    */
  def id: Bytes = this match
    case Payment(tx)     => tx.tx.id
    case Certificate(c)  => Blake2b.hash256.hash(c.raw)
    case Proposal(p)     => p.id
    case Vote(_, voteId) => voteId

object ByronPayload:
  /** Why there is no payload. */
  enum Unread:
    /** The reference's decoder refuses the bytes too. */
    case Refused(cause: LedgerDecodeError)

    /** The bytes are a payload of the reference's grammar ([[ByronTransport]]) and this build has
      * no value for them: a defect of its own.
      */
    case Admitted(cause: LedgerDecodeError)

  /** A submission as the reference's mempool holds it: the payload, read from `canonical`, which is
    * `[kind, value]` encoded again and not the bytes received.
    */
  final case class Submitted(canonical: Bytes, payload: ByronPayload)

  /** `decodeByronGenTx` (`Ouroboros/Consensus/Byron/Ledger/Mempool.hs:338-360`, ouroboros-consensus
    * 82ecba32): the payload is read, encoded again and read from that encoding, so its id, its size
    * and the bytes under its signatures are the encoding's.
    */
  def submitted(raw: Bytes): Either[Unread, Submitted] =
    ByronTransport
      .mempoolPayload(raw)
      .leftMap(Unread.Refused(_))
      .flatMap(_ => readAgain(raw).leftMap(Unread.Admitted(_)))

  private def readAgain(raw: Bytes): Either[LedgerDecodeError, Submitted] =
    for
      canonical <- parts(raw).flatMap(canonicalised.tupled)
      payload <- parts(canonical).flatMap(value.tupled)
    yield Submitted(canonical, payload)

  /** A payment of a block's body, `[transaction, witnesses]`, which keeps the block's bytes. */
  def inBlock(raw: Bytes): Either[Unread, ByronTxAux] =
    for
      _ <- ByronTransport.payment(raw).leftMap(Unread.Refused(_))
      tx <- CborRead
        .decode(raw, ByronCbor.BodyLimits)
        .flatMap(ByronTx.decodeAux)
        .leftMap(Unread.Admitted(_))
    yield tx

  /** The kind and the value of a payload that [[ByronTransport.mempoolPayload]] admits. */
  private def parts(raw: Bytes): Either[LedgerDecodeError, (BigInt, Node)] =
    for
      node <- CborRead.decode(raw, ByronCbor.BodyLimits)
      fields <- ByronTransport.tuple(node, 2, DecodeField.ByronMempoolPayload)
      kind <- ByronTransport.word(fields(0), 8, DecodeField.ByronMempoolPayloadTag)
    yield kind -> fields(1)

  private def value(kind: BigInt, node: Node): Either[LedgerDecodeError, ByronPayload] =
    kind.toInt match
      case 0 => ByronTx.decodeAux(node).map(Payment(_))
      case 1 => ByronCert.decode(node).map(Certificate(_))
      case 2 => UpdatePayload.proposal(node).map(Proposal(_))
      case 3 => UpdatePayload.vote(node).map(Vote(_, Blake2b.hash256.hash(node.original)))
      case _ => Left(LedgerDecodeError.UnknownTag(DecodeField.ByronMempoolPayload, kind))

  private def canonicalised(kind: BigInt, node: Node): Either[LedgerDecodeError, Bytes] =
    value(kind, node)
      .flatMap {
        case Payment(tx)    => payment(tx)
        case Certificate(c) => Right(ByronCanonical.certificate(c))
        case Proposal(p)    => Right(ByronCanonical.proposal(p))
        case Vote(v, _)     => Right(ByronCanonical.vote(v))
      }
      .map(ByronCbor.of(0x82) ++ ByronCbor.uint(kind) ++ _)

  /** A payment written again, its addresses too. */
  private def payment(aux: ByronTxAux): Either[LedgerDecodeError, Bytes] =
    aux.tx.outputs
      .traverse(o => ByronAddress.decode(o.address).map(ByronCanonical.output(_, o.value)))
      .map(outputs =>
        ByronCanonical.payment(
          ByronCanonical.transaction(aux.tx.inputs, outputs, aux.tx.attributes),
          aux.witnesses
        )
      )
