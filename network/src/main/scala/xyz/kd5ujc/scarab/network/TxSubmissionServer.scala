// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.Temporal
import cats.syntax.all.*
import cats.mtl.Raise
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, TxSubmission2}
import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}

import NetworkError.RuntimeViolation

/** TxSubmission2 as the side that collects transactions (the protocol's server, which is the
  * responder of an inbound connection): it asks the peer for transaction ids, fetches the bodies it
  * does not know and passes them to a [[Sink]].
  *
  * Every batch of offers is fully processed and acknowledged before the next request, so there is
  * never more than one batch outstanding and every id request is blocking.
  */
object TxSubmissionServer:
  trait Sink[F[_]]:
    /** Whether the transaction is already held (in the mempool or recently seen), whatever its era:
      * the reference compares ids by their hash alone.
      */
    def known(id: Bytes): F[Boolean]

    /** Offer fetched transactions, each with the era its `GenTx` names. Rejections are the sink's
      * business: a refused transaction is not a protocol error. A failure of the node's own
      * library, which gives no verdict on a transaction, ends the session through the caller's
      * `Raise`: the connection closes and the peer is tried again later, as the reference's
      * `ShutdownPeer` does for an exception in the inbound TxSubmission2 thread. Answers how many
      * of them it took.
      */
    def submit(originals: Vector[EraTx])(using Raise[F, NetworkError]): F[Int]

    /** How the transactions it takes are read: the codec refuses a reply whose transaction it
      * cannot read, and the transaction id is the hash of the body it reads.
      */
    def reader: TxSubmission2.TransactionReader

  /** @param idsPerRequest
    *   Ids asked for per request.
    * @param initDelay
    *   The wait before the first request ([[TxSubmission2Runtime.ServerSettings]]); none by
    *   default.
    * @param bodiesPerRequest
    *   The most bodies asked for in one request; the wanted ones are fetched by as many requests as
    *   that takes ([[bodiesPerRequest]]).
    */
  final case class Settings(
      idsPerRequest: Int = 3,
      initDelay: DiffTime = DiffTime.Zero,
      bodiesPerRequest: Int = 2
  )

  /** The most bodies the node asks a peer for in one request under `build`: two, as every
    * reference's first logic does. `TxSubmission/Inbound/V1.hs` of ouroboros-network: `maxTxToRequest`
    * (`:150, 418` at c5117705 and at f4bf3dd0, of 11.1.3 and 11.2.4), and
    * `defaultMaxNumTxsToRequest` (`:75-76, 218-219, 488` at b658ab88 and at e1d9cb90, of the Leios
    * build and 12.0).
    */
  def bodiesPerRequest(build: ReferenceBuild): Int = build match
    case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios |
        ReferenceBuild.Release12_0 =>
      2

  def run[F[_]: Temporal](
      channel: MuxChannel[F],
      sink: Sink[F],
      settings: Settings = Settings(),
      trace: Option[DiffusionEvent => F[Unit]] = None
  )(using Raise[F, NetworkError]): F[Unit] =
    val typedSink = new TxSubmission2Runtime.Sink[F, EraTxId, EraTx]:
      def known(id: EraTxId) = sink.known(id.id)
      def submit(reply: TxSubmission2Runtime.Reply[EraTx])(using Raise[F, NetworkError]) =
        trace.traverse_(_(DiffusionEvent.TransactionsCollected(reply.received))) *>
          sink.submit(reply.ready).flatMap { accepted =>
            trace.traverse_(
              _(DiffusionEvent.TransactionsProcessed(accepted, reply.received - accepted))
            )
          }
    // The configured UInt16 request count is independent of the reply-list batch ceiling.
    TxSubmission2Runtime.server(
      channel,
      typedSink,
      TxSubmission2.eraCodec(sink.reader),
      TxSubmission2Runtime.eraRules,
      TxSubmission2Runtime
        .ServerSettings(
          settings.idsPerRequest,
          maxTxToRequest = settings.bodiesPerRequest,
          maxUnacked = settings.idsPerRequest,
          initDelay = settings.initDelay
        ),
      message => RuntimeViolation.TxSubmissionUnexpected(TxSubmission2.fromEraEngine(message))
    )
