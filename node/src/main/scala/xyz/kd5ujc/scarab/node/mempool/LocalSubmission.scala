// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import xyz.kd5ujc.scarab.ledger.{TransactionDecodeProblem, MempoolProblem, MempoolLedgerProblem}
import cats.effect.Async
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, DomainError, Node, Value}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild}
import cats.data.{NonEmptyChain, NonEmptyList}
import xyz.kd5ujc.scarab.ledger.era.rules.{ConwayLedgerPredFailure, DijkstraMempoolPredFailure}
import xyz.kd5ujc.scarab.ledger.state.{Conway, Dijkstra}
import xyz.kd5ujc.scarab.ledger.LedgerFailure
import xyz.kd5ujc.scarab.node.ntc.{
  ContextErrorTags,
  ConwayFailureCbor,
  DijkstraFailureCbor,
  FailureCbor,
  LedgerFailureCbor,
  RefusalPresentationError
}
import xyz.kd5ujc.scarab.node.{Fatal, StorageBoundary}
import xyz.kd5ujc.scarab.network.LocalTxSubmissionServer

/** Transactions submitted by local clients (`cardano-cli transaction submit` over the
  * node-to-client socket). The client sends the hard-fork-combinator wrapped transaction
  * `[era, tx]`, where `era` is the index of the transaction's era (Conway is 6) and `tx` is the
  * transaction in CBOR-in-CBOR (tag 24 around its bytes), as on node-to-node ([[unwrap]]).
  */
object LocalSubmission:
  /** What has no rejection bytes to send: a transaction its decoder refuses (the reference's codec
    * ends the connection), an implementation limit, a crypto provider that failed on a witness, a
    * decoder or the rules that threw on the transaction, a validation the hard time limit cut off
    * in an era with no error for it, no verdict on a transaction of an era from Shelley to Babbage,
    * of Conway or of Dijkstra, a refusal of the node's own under a Dijkstra ledger, or a failure
    * this build has no encoding for.
    */
  type NoReply = Rejection.Malformed | LedgerFailure.Unavailable | LedgerFailure.Unverifiable |
    Rejection.InputDefect | Rejection.RulesDefect | Rejection.TimedOut | RefusalPresentationError |
    DijkstraNoEncoding | DijkstraFailureCbor.NoReferenceEncoding | Rejection.DijkstraUnjudged |
    Rejection.ConwayUnjudged | ConwayFailureCbor.NoReferenceEncoding | Rejection.EarlierUnjudged |
    LedgerFailureCbor.NoReferenceEncoding

  /** A refusal of the node's own under a Dijkstra ledger, which the reference sends as free text in
    * Conway: Dijkstra has no such text (`mkEraMkMempoolApplyTxError _prx = Nothing`,
    * ouroboros-consensus ee9649b0 `Shelley/Eras.hs:325`), so there is no reply. A refusal of
    * Dijkstra's rules is written by [[DijkstraFailureCbor]].
    */
  enum DijkstraNoEncoding extends DomainError:
    case Text(problem: MempoolProblem)

    def message: String = this match
      case Text(problem) => s"no Dijkstra text of the refusal: ${problem.message}"

  extension (reason: NoReply)
    def message: String = reason match
      case m: Rejection.Malformed                     => m.message
      case f: LedgerFailure.Unavailable               => f.message
      case f: LedgerFailure.Unverifiable              => f.message
      case d: Rejection.InputDefect                   => d.message
      case d: Rejection.RulesDefect                   => d.message
      case d: Rejection.TimedOut                      => d.message
      case d: RefusalPresentationError                => d.message
      case d: DijkstraNoEncoding                      => d.message
      case d: DijkstraFailureCbor.NoReferenceEncoding => d.message
      case d: Rejection.DijkstraUnjudged              => d.message
      case d: Rejection.ConwayUnjudged                => d.message
      case d: ConwayFailureCbor.NoReferenceEncoding   => d.message
      case d: Rejection.EarlierUnjudged               => d.message
      case d: LedgerFailureCbor.NoReferenceEncoding   => d.message

  /** The transaction inside a wrapped one, with the era it names, read as far as the reference's
    * decoder of a `GenTx` decides before the transaction of an era (`dispatchDecoder`,
    * `HardFork/Combinator/Serialisation/SerialiseNodeToClient.hs:258-276, 362-367`,
    * ouroboros-consensus 82ecba32): `decodeNS` 's `enforceSize "decodeNS" 2`, `decodeWord8` and an
    * index of one of the eight eras (`Common.hs:420-425`), each at any width of its head; in a
    * Shelley-based era, Dijkstra included, `unwrapCBORinCBOR`
    * (`Shelley/Ledger/Mempool.hs:261-266`), tag 24 around a definite byte string (`decodeTag`,
    * `decodeBytes`, `ouroboros-network/api/lib/Ouroboros/Network/Block.hs:501-504`,
    * ouroboros-network c45735a5); in Byron, `MempoolPayload` 's `enforceSize "MempoolPayload" 2`
    * and a constructor from 0 to 3
    * (`eras/byron/ledger/impl/src/Cardano/Chain/MempoolPayload.hs:85-93`, cardano-ledger f649f975).
    * These are the steps [[GenTx.prefix]] takes. A transaction of an era from Shelley to Conway is
    * then read in its era, and Byron's payload whole by the decoder of its kind
    * ([[MempoolState.read]]), and one of Dijkstra in the Leios build; in the release builds one of
    * Dijkstra is not read further, and gets the era mismatch.
    */
  def unwrap(item: Bytes): Either[Rejection, Submission] =
    def malformed(problem: TransactionDecodeProblem): Rejection = Rejection.Malformed(problem)
    for
      root <- Cbor
        .decode(item, Cbor.Limits.Unbounded)
        .leftMap(e => malformed(TransactionDecodeProblem.Syntax(e)))
      pair <- pairOf(root).leftMap(e => malformed(TransactionDecodeProblem.EraEnvelope(e)))
      (era, payload) = pair
      index <- era.value match
        case Value.UInt(e) if e <= 0xff => Right(e.toInt)
        case Value.UInt(e) => Left(malformed(TransactionDecodeProblem.EraOutOfRange(e)))
        case other         => Left(malformed(TransactionDecodeProblem.EraExpected(other)))
      raw <- Era.fromIndex(BigInt(index)) match
        case Some(
              Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage | Era.Conway |
              Era.Dijkstra
            ) =>
          cborInCbor(payload).leftMap(malformed)
        case Some(Era.Byron) => byron(payload).leftMap(malformed)
        case None            => Left(malformed(TransactionDecodeProblem.UnknownEra(index)))
    yield Submission(index, raw)

  /** The two items of a definite list of two (`enforceSize _ 2`). */
  private def pairOf(n: Node): Either[Node.NotSized, (Node, Node)] =
    n.enforceSize(2).flatMap {
      case Vector(first, second) => Right((first, second))
      case items                 => Left(Node.NotSized.Length(items.size))
    }

  /** `unwrapCBORinCBOR`'s tag 24 around a definite byte string: the bytes. */
  private def cborInCbor(payload: Node): Either[TransactionDecodeProblem, Bytes] =
    payload.value match
      case Value.Tag(t, inner) if t == 24 =>
        inner.value match
          case Value.ByteString(b) if !inner.isIndefinite => Right(b)
          case Value.ByteString(_) => Left(TransactionDecodeProblem.ChunkedPayload)
          case other               => Left(TransactionDecodeProblem.TaggedPayload(other))
      case other => Left(TransactionDecodeProblem.NotCborInCbor(other))

  /** Byron's `MempoolPayload` as far as its constructor: the payload itself, which the decoder of
    * its kind reads ([[MempoolState.read]]).
    */
  private def byron(payload: Node): Either[TransactionDecodeProblem, Bytes] =
    pairOf(payload)
      .leftMap(TransactionDecodeProblem.ByronEnvelope(_))
      .flatMap((constructor, _) =>
        constructor.value match
          case Value.UInt(c) if c <= 3 => Right(payload.original)
          case other                   => Left(TransactionDecodeProblem.ByronConstructor(other))
      )

  /** The rejection as sent to the client, the pool's ledger being of `era` (none while it has no
    * ledger): the ledger's `ApplyTxErr` of that era for a refused transaction (the predicate
    * failures `cardano-cli` renders), the hard-fork combinator's era mismatch for a transaction of
    * another era that does not reach the ledger's. What the ledger does not report as a predicate
    * failure (a full mempool) is sent as Conway's free-text `ConwayMempoolFailure`. A transaction
    * its decoder refuses gets no reply: the reference's codec decodes the transaction
    * (`decodeWithByteSpan decodeTx`, ouroboros-network c45735a5
    * `ouroboros-network/protocols/lib/Ouroboros/Network/Protocol/LocalTxSubmission/Codec.hs:148-154`)
    * and ends the connection where it fails. An implementation limit, a crypto provider that failed
    * on a witness, and a refusal of an earlier era with no encoding here remain typed values and
    * have no rejection bytes either: there is no verdict to send.
    */
  def reasonItem(
      rejection: Rejection,
      era: Option[Era]
  ): Either[NoReply, Bytes] =
    rejection match
      case Rejection.Ledger(error: LedgerFailure.Unavailable)  => Left(error)
      case Rejection.Ledger(error: LedgerFailure.Unverifiable) => Left(error)
      case defect: Rejection.InputDefect                       => Left(defect)
      case defect: Rejection.RulesDefect                       => Left(defect)
      case cutOff: Rejection.TimedOut                          => Left(cutOff)
      case unjudged: Rejection.DijkstraUnjudged                => Left(unjudged)
      case unjudged: Rejection.ConwayUnjudged                  => Left(unjudged)
      case unjudged: Rejection.EarlierUnjudged                 => Left(unjudged)
      case Rejection.EarlierRefused(_, refusal)                => earlierRefusal(refusal)
      case Rejection.DijkstraRefused(_, failures, build)       => dijkstraRefusal(failures, build)
      case Rejection.ConwayRefused(_, failures) => conwayRefusal(failures.toNonEmptyList)
      // Conway's `ConwayMempoolFailure` with the reference's text (`Mempool/Update.hs` 278-283),
      // and under a Dijkstra ledger its `MempoolFailure`, which only the 12.0 build refuses with
      // ([[Mempool.tooSlow]]; ouroboros-consensus ea09ca5b `Shelley/Eras.hs:322-323`)
      case Rejection.TooSlow(id, submitted, took) =>
        val problem = MempoolProblem.TooSlow(took, submitted, id)
        era match
          case Some(Era.Dijkstra) =>
            dijkstraRefusal(
              NonEmptyChain.one(DijkstraMempoolPredFailure.MempoolFailure[Dijkstra](problem)),
              ReferenceBuild.Release12_0
            )
          case Some(
                Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage |
                Era.Conway
              ) | None =>
            text(era, problem)
      case Rejection.WrongEra(transaction, ledger) =>
        Right(
          FailureCbor.eraMismatch(
            transaction,
            Era.fromIndex(BigInt(transaction)).fold("Unknown")(_.toString),
            ledger
          )
        )
      case Rejection.Ledger(error) => text(era, MempoolProblem.Ledger(error))
      case Rejection.AlreadyHeld(_) =>
        text(era, MempoolProblem.AllInputsSpent)
      case malformed: Rejection.Malformed => Left(malformed)
      case full: Rejection.Full           => text(era, full.problem)
      case Rejection.NoLedger(why) =>
        val cause = why match
          case xyz.kd5ujc.scarab.node.read.ConwayView.Unavailable.InByron =>
            MempoolLedgerProblem.InByron
          case xyz.kd5ujc.scarab.node.read.ConwayView.Unavailable.InEarlier(era) =>
            MempoolLedgerProblem.Earlier(era)
          case xyz.kd5ujc.scarab.node.read.ConwayView.Unavailable.Refused(error) =>
            MempoolLedgerProblem.Refused(error)
          case xyz.kd5ujc.scarab.node.read.ConwayView.Unavailable.Params(error) =>
            MempoolLedgerProblem.Params(error)
        text(era, MempoolProblem.NoLedger(cause))

  /** The refusal of a transaction of an era from Shelley to Babbage in the era's types, by the
    * era's encoder (`EncCBOR (ApplyTxError era)`, [[LedgerFailureCbor]]). A failure the reference
    * has no constructor for has no reply: before Conway there is no free-text failure to send
    * instead ([[LedgerFailureCbor.NoReferenceEncoding]]).
    */
  private def earlierRefusal[E <: xyz.kd5ujc.scarab.ledger.state.EraTag](
      refusal: EarlierRefusal[E]
  ): Either[NoReply, Bytes] =
    LedgerFailureCbor.applyTxError(refusal.era, refusal.failures).leftMap[NoReply](identity)

  /** Dijkstra's refusal in the era's types, by its own encoder (`EncCBOR (ApplyTxError
    * DijkstraEra)`, [[DijkstraFailureCbor]]) with the tags of `build`: MEMPOOL's failures, its own
    * among them. A failure the reference has no constructor for
    * ([[DijkstraFailureCbor.NoReferenceEncoding]]) has no reply.
    */
  private def dijkstraRefusal(
      failures: NonEmptyChain[DijkstraMempoolPredFailure[Dijkstra]],
      build: ReferenceBuild
  ): Either[NoReply, Bytes] =
    DijkstraFailureCbor
      .applyTxError(failures)(using ContextErrorTags.of(build))
      .leftMap[NoReply](identity)

  /** Conway's refusal in the era's types, by its own encoder (`EncCBOR (ApplyTxError ConwayEra)`,
    * `Conway.hs:50-53`, cardano-ledger f649f975). A failure the reference has no constructor for
    * ([[ConwayFailureCbor.NoReferenceEncoding]]: a context error of the node's own, a pool
    * registration that does not read as the reference's) is sent in its place as Conway's free-text
    * `ConwayMempoolFailure` of it ([[MempoolProblem.ConwayRule]]), as the flat rules' encoder, gone
    * since, sent such a failure (#85).
    */
  private def conwayRefusal(
      failures: NonEmptyList[ConwayLedgerPredFailure[Conway]]
  ): Either[NoReply, Bytes] =
    ConwayFailureCbor.applyTxError(failures) match
      case Left(_: ConwayFailureCbor.NoReferenceEncoding) =>
        ConwayFailureCbor
          .applyTxError(
            failures.map(f =>
              ConwayFailureCbor.applyTxError(NonEmptyList.one(f)) match
                case Left(_: ConwayFailureCbor.NoReferenceEncoding) =>
                  ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](MempoolProblem.ConwayRule(f))
                case Left(_: RefusalPresentationError) | Right(_) => f
            )
          )
          .leftMap[NoReply](identity)
      case other => other.leftMap[NoReply](identity)

  /** Conway's free-text `ConwayMempoolFailure` of `message` ([[ConwayFailureCbor]]); under a
    * Dijkstra ledger, none ([[DijkstraNoEncoding.Text]]).
    */
  private def text(era: Option[Era], message: MempoolProblem): Either[NoReply, Bytes] =
    era match
      case Some(Era.Dijkstra) => Left(DijkstraNoEncoding.Text(message))
      case Some(
            Era.Byron | Era.Shelley | Era.Allegra | Era.Mary | Era.Alonzo | Era.Babbage | Era.Conway
          ) | None =>
        ConwayFailureCbor
          .applyTxError(
            NonEmptyList.one(ConwayLedgerPredFailure.ConwayMempoolFailure[Conway](message))
          )
          .leftMap[NoReply](identity)

  /** Service unavailability has no ledger rejection bytes. The transport closes this connection;
    * admitting an external transaction does not require stopping the node.
    */
  private[mempool] def response(refused: Refused): LocalTxSubmissionServer.Response =
    reasonItem(refused.rejection, refused.era).fold(
      {
        case error: LedgerFailure.Unavailable =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.ScriptEvaluation(error)
          )
        case error: LedgerFailure.Unverifiable =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Verification(error)
          )
        case error: RefusalPresentationError =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(error)
          )
        case error: DijkstraNoEncoding =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(error)
          )
        case error: DijkstraFailureCbor.NoReferenceEncoding =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(error)
          )
        case error: ConwayFailureCbor.NoReferenceEncoding =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(error)
          )
        case error: LedgerFailureCbor.NoReferenceEncoding =>
          LocalTxSubmissionServer.Response.ServiceUnavailable(
            LocalTxSubmissionServer.Unavailable.Presentation(error)
          )
        // no verdict on a transaction of an era from Shelley to Babbage, answered as a Conway one
        case unjudged: Rejection.EarlierUnjudged =>
          unjudged.cause match
            case cause: EarlierUnjudged.Unavailable =>
              LocalTxSubmissionServer.Response.ServiceUnavailable(
                LocalTxSubmissionServer.Unavailable.ScriptEvaluation(cause)
              )
            case cause @ (EarlierUnjudged.UtxoState(_) | EarlierUnjudged.GovStateRead(_) |
                EarlierUnjudged.Projection(_)) =>
              LocalTxSubmissionServer.Response.Aborted(cause)
        // no verdict on a Conway transaction: a script the evaluator cannot judge is answered as
        // the flat rules' unavailable script is; the node's other limits and defects give no
        // reply, the client's connection ending, as for a Dijkstra transaction
        case unjudged: Rejection.ConwayUnjudged =>
          unjudged.cause match
            case cause: ConwayUnjudged.Unavailable =>
              LocalTxSubmissionServer.Response.ServiceUnavailable(
                LocalTxSubmissionServer.Unavailable.ScriptEvaluation(cause)
              )
            case cause @ (ConwayUnjudged.UtxoState(_) | ConwayUnjudged.Gov(_) |
                ConwayUnjudged.ProposalsRead(_) | ConwayUnjudged.Projection(_)) =>
              LocalTxSubmissionServer.Response.Aborted(cause)
        // no verdict on a Dijkstra transaction: no reply, the client's connection ends, as a
        // provider's failure ends it for the other eras
        case unjudged: Rejection.DijkstraUnjudged =>
          LocalTxSubmissionServer.Response.Aborted(unjudged.cause)
        // the transaction's decoder refuses it: no reply, the client's connection ends as the
        // reference's codec ends it, and as a prefix of it ends it ([[GenTx.prefix]])
        case Rejection.Malformed(cause) => LocalTxSubmissionServer.Response.Undecodable(cause)
        // the decoder threw on the client's bytes: no reply, the client's connection is closed
        case Rejection.InputDefect(cause) => LocalTxSubmissionServer.Response.InputDefect(cause)
        // the rules threw on the transaction: no reply, the client's connection is closed and the
        // node goes on (issue 564)
        case Rejection.RulesDefect(cause) => LocalTxSubmissionServer.Response.ServingDefect(cause)
        // the hard time limit cut the validation off where the era has no error for it: no reply,
        // the client's connection ends, as `ExnMempoolTimeout` ends the reference's
        // (`Mempool/Update.hs` 285-291)
        case Rejection.TimedOut(timeout) => LocalTxSubmissionServer.Response.Aborted(timeout)
      },
      LocalTxSubmissionServer.Response.Rejected(_)
    )

  /** The node's answer to a submission: the transaction is read in its era first ([[unwrap]],
    * [[MempoolState.read]]), as the reference's codec reads it before the mempool sees it, so a
    * transaction its decoder refuses, or that a decoder throws on, ends the connection at once,
    * never behind a submission that waits for room; one that reads takes its place in line.
    */
  def handler[F[_]: Async](
      mempool: Mempool[F],
      build: ReferenceBuild
  )(fatal: Fatal => F[Unit]): Bytes => F[LocalTxSubmissionServer.Response] = item =>
    Async[F].delay(unwrap(item).flatMap(MempoolState.read(_, build))).flatMap {
      case Left(rejection) => Async[F].pure(response(Refused(rejection, None)))
      case Right(read) =>
        StorageBoundary.run(fatal) {
          mempool
            .submitRead(read, Source.Local)
            .map(_.fold(response, _ => LocalTxSubmissionServer.Response.Accepted))
        }
    }
