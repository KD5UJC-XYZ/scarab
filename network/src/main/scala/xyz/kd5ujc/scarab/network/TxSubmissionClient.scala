// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.Temporal
import cats.mtl.Raise
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Era, TxSubmission2}
import xyz.kd5ujc.scarab.protocol.TxSubmission2.{EraTx, EraTxId}
import scala.concurrent.duration.*

import NetworkError.RuntimeViolation

/** TxSubmission2 as the side that owns transactions (the protocol's client, which is the initiator
  * of the outbound connection): it offers the transactions of a [[Source]] and hands out bodies on
  * request. The server drives; this side only answers.
  *
  * Each transaction is offered to a peer once. `ticket` numbers increase with arrival, so the
  * per-peer cursor is the highest ticket already offered.
  */
object TxSubmissionClient:
  /** A held transaction as it is offered: its id, its size, its ticket and the era it is held in,
    * which its id and its body are tagged with ([[TxSubmission2.eraCodec]]).
    */
  final case class Held(id: Bytes, bytes: Int, ticket: Long, era: Era)

  trait Source[F[_]]:
    /** Up to `max` transactions with a ticket above `ticket`, oldest first. */
    def after(ticket: Long, max: Int): F[Vector[Held]]

    /** Completes once a transaction with a ticket above `ticket` exists. */
    def awaitAfter(ticket: Long): F[Unit]

    /** Immutable batch lookup by transaction hash, for static inventories whose entries never leave
      * or cross eras. Mutable pools implement [[TicketedSource]] instead.
      */
    def body(id: Bytes): F[Option[EraTx]]

    /** How the transactions it holds are read, which the codec checks each one it sends with. */
    def reader: TxSubmission2.TransactionReader

  /** A mutable [[Source]] whose offered tickets can leave or cross eras, resolving an entire
    * `MsgRequestTxs` batch atomically against one captured snapshot (`mempoolLookupTx`,
    * `TxSubmission/Outbound.hs:175-187`, ouroboros-network c45735a5).
    */
  trait TicketedSource[F[_]] extends Source[F]:
    /** Resolve an ordered batch of `(id, ticket)` offers against one captured snapshot. */
    def bodies(requests: Vector[(Bytes, Long)]): F[Vector[EraTx]]

  /** `run` ends when the peer closes the protocol or, with `finish`, once that completes and the
    * peer next asks for transactions and waits: a blocking request is the only moment this side may
    * end the protocol, with `MsgDone`. A new conversation may then start with a fresh `MsgInit`.
    * @param served
    *   Told the bytes of the transactions of each `MsgReplyTxs` once it is sent.
    */
  def run[F[_]: Temporal](
      channel: MuxChannel[F],
      source: Source[F],
      finish: Option[F[Unit]] = None,
      served: Option[Long => F[Unit]] = None
  )(using Raise[F, NetworkError]): F[Unit] =
    val typedSource = new TxSubmission2Runtime.Source[F, EraTxId, EraTx]:
      def after(ticket: Long, max: Int) =
        source
          .after(ticket, max)
          .map(_.map(h => TxSubmission2Runtime.Held(EraTxId(h.era, h.id), h.bytes, h.ticket)))
      def awaitAfter(ticket: Long) = source.awaitAfter(ticket)
      def bodies(requests: Vector[(EraTxId, Long)]) = source match
        case ticketed: TicketedSource[F] =>
          ticketed.bodies(requests.map((tid, ticket) => (tid.id, ticket)))
        case _ =>
          TxSubmission2Runtime.immutableBodies[F, EraTxId, EraTx](tid => source.body(tid.id))(
            requests
          )
    TxSubmission2Runtime.client(
      channel,
      typedSource,
      TxSubmission2.eraCodec(source.reader),
      TxSubmission2Runtime.eraRules,
      finish,
      message => RuntimeViolation.TxSubmissionUnexpected(TxSubmission2.fromEraEngine(message)),
      served.map(told => (bodies: Vector[EraTx]) => told(bodies.foldLeft(0L)(_ + _.original.size)))
    )

  /** A TxSubmission2 client running in the background that can be asked to end. */
  trait Running[F[_]]:
    /** Ask the client to end the protocol and wait up to `within` for it to have. It ends at the
      * peer's next blocking request (the only moment the protocol allows it), which a peer that
      * does not ask may never send: `false` then, and the connection must not carry a new
      * conversation.
      */
    def finish(within: FiniteDuration): F[Boolean]

    /** Request protocol termination and retain its exact result. The connection action owns the
      * deadline; cancelling this wait does not cancel the resource-owned protocol fiber.
      */
    def terminate: F[Either[NetworkError, Unit]]

  /** Offer `source` to the peer for the life of the resource. A failure ends the connection.
    * @param role
    *   The side of the protocol to run: the multiplexer's own by default.
    */
  def background[F[_]: cats.effect.Async](
      mux: Mux[F],
      source: Source[F],
      role: Option[Mux.Role] = None
  ): cats.effect.Resource[F, Unit] =
    backgroundFinishing(mux, source, role).void

  /** As [[background]], and the client can be asked to end ([[Running.finish]]).
    * @param served
    *   Told the bytes of the transactions of each reply once it is sent ([[run]]).
    */
  def backgroundFinishing[F[_]: cats.effect.Async](
      mux: Mux[F],
      source: Source[F],
      role: Option[Mux.Role] = None,
      completed: Option[Either[NetworkError, Unit] => F[Unit]] = None,
      termination: Option[F[Unit]] = None,
      served: Option[Long => F[Unit]] = None
  ): cats.effect.Resource[F, Running[F]] =
    import cats.effect.syntax.all.*
    val F = cats.effect.Async[F]
    cats.effect.Resource
      .eval((F.deferred[Unit], F.deferred[Either[NetworkError, Unit]]).tupled)
      .flatMap { case (asked, ended) =>
        // The fiber's own error scope. Mux already typed transport failures; an uncaught
        // exception here comes from the local source/interpreter, even if it is an IOException.
        val program = Fibers
          .scoped[F, NetworkError, Unit](NetworkError.Defect(_))(
            role
              .fold(mux.channel(Protocols.TxSubmission2))(mux.channel(Protocols.TxSubmission2, _))
              .flatMap(
                run(
                  _,
                  source,
                  Some(termination.fold(asked.get)(external => F.race(asked.get, external).void)),
                  served
                )
              )
          )
          .flatTap(result => completed.traverse_(_(result)))
          .flatTap(result => ended.complete(result))
          .flatMap(_.fold(mux.abort, _ => F.unit))
          .void
        program.background.as(
          new Running[F]:
            def finish(within: FiniteDuration) =
              F.timeoutTo(terminate.map(_.isRight), within, F.pure(false))
            def terminate = asked.complete(()) *> ended.get
        )
      }
