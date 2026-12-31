// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.Temporal
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.protocol.{NetworkError, ProtocolError, TxSubmission2, TxSubmission2Engine}
import xyz.kd5ujc.scarab.protocol.ChainSync.Role

/** Shared TxSubmission2 client/server drivers. Production multi-era and upstream `Any` adapters use
  * the same request, acknowledgement, and body-fetch loops; wire profiles remain independent.
  */
private[network] object TxSubmission2Runtime:
  type State = TxSubmission2Engine.State
  val State = TxSubmission2Engine.State
  type Message[I, B] = TxSubmission2Engine.Message[I, B]
  type Codec[I, B] = TxSubmission2Engine.Codec[I, B]
  type RuleError = NetworkError.Violation | TxSubmissionPolicy.Violation

  final case class Held[I](id: I, bytes: Int, ticket: Long)

  trait Source[F[_], I, B]:
    def after(ticket: Long, max: Int): F[Vector[Held[I]]]
    def awaitAfter(ticket: Long): F[Unit]

    /** Resolve an ordered batch of `(id, ticket)` offers atomically against one captured snapshot,
      * omitting any ticket that is no longer held (`mempoolLookupTx`,
      * `TxSubmission/Outbound.hs:175-187`, ouroboros-network c45735a5).
      */
    def bodies(requests: Vector[(I, Long)]): F[Vector[B]]

  /** Lookup adapter for immutable inventories whose entries never leave or change era. */
  def immutableBodies[F[_]: cats.Applicative, I, B](
      lookup: I => F[Option[B]]
  )(requests: Vector[(I, Long)]): F[Vector[B]] =
    requests.flatTraverse((id, _) => lookup(id).map(_.toVector))

  /** One `MsgReplyTxs` as the mempool takes it: `ready`, the bodies it submits, one an id in the
    * order the ids were advertised, and `received`, how many bodies the reply held, a body sent
    * twice counted twice, as the reference's `TraceTxSubmissionCollected` lists the reply's ids
    * (ouroboros-network c45735a5 `TxSubmission/Inbound/V1.hs` 310-311).
    */
  final case class Reply[B](ready: Vector[B], received: Int)

  trait Sink[F[_], I, B]:
    def known(id: I): F[Boolean]
    def submit(reply: Reply[B])(using Raise[F, NetworkError]): F[Unit]

  type Advertised[I] = TxSubmissionPolicy.Advertised[I]

  trait Rules[I]:
    def acknowledge[A](
        unacked: Vector[A],
        blocking: Boolean,
        ack: Int,
        request: Int,
        version: TxSubmissionPolicy.OutboundVersion
    ): Either[RuleError, Vector[A]]

    /** The window after `ids` are asked for under the build's `rule`, with those advertisements
      * marked.
      */
    def bodies(rule: TxSubmissionPolicy.BodiesRule)(
        unacked: Vector[Advertised[I]],
        ids: Vector[I]
    ): Either[RuleError, Vector[Advertised[I]]]
    def offers(ids: Vector[I], requested: Int): Either[RuleError, Unit]

    /** Whether a received transaction's id `id` is one of the ids `wanted` of the request it
      * answers: by equality of the ids.
      */
    def requested(wanted: Vector[I], id: I): Boolean = wanted.contains(id)

  /** The reference's credit and request rules ([[TxSubmissionPolicy]]) over the hard-fork
    * combinator's ids, which compare by their hash alone, whatever their era (`OneEraGenTxId`'s
    * order, `HardFork/Combinator/AcrossEras.hs:167-181`, ouroboros-consensus 82ecba32).
    */
  val eraRules: Rules[TxSubmission2.EraTxId] = new Rules[TxSubmission2.EraTxId]:
    def acknowledge[A](
        unacked: Vector[A],
        blocking: Boolean,
        ack: Int,
        request: Int,
        version: TxSubmissionPolicy.OutboundVersion
    ) =
      TxSubmissionPolicy.acknowledge(unacked, blocking, ack, request, version)
    def bodies(rule: TxSubmissionPolicy.BodiesRule)(
        unacked: Vector[Advertised[TxSubmission2.EraTxId]],
        ids: Vector[TxSubmission2.EraTxId]
    ) =
      TxSubmissionPolicy
        .bodies(rule)(
          unacked.map(a => TxSubmissionPolicy.Advertised(a.id.id, a.requested)),
          ids.map(_.id)
        )
        .map(marked => unacked.zip(marked).map((a, m) => a.copy(requested = m.requested)))
    def offers(ids: Vector[TxSubmission2.EraTxId], requested: Int) =
      TxSubmissionPolicy.offers(ids.map(_.id), requested)
    // a peer that crossed a hard fork since it offered the id sends the transaction as it holds it
    // now, under the new era's index
    override def requested(wanted: Vector[TxSubmission2.EraTxId], id: TxSubmission2.EraTxId) =
      wanted.exists(_.id == id.id)

  /** @param initDelay
    *   How long the server waits between the peer's `MsgInit` and its first request
    *   (`TxSubmissionInitDelay`, `TxSubmission/Inbound/V1.hs:209-211` and
    *   `Protocol/TxSubmission2/Server.hs:101-106`, ouroboros-network e1d9cb90).
    */
  final case class ServerSettings(
      idsPerRequest: Int = 3,
      maxTxToRequest: Int = 2,
      maxUnacked: Int = TxSubmissionPolicy.MaxUnacknowledged,
      initDelay: DiffTime = DiffTime.Zero
  )

  def validateServerSettings(settings: ServerSettings): Either[ProtocolError, Unit] =
    if settings.idsPerRequest <= 0 || settings.idsPerRequest > 65535 ||
      settings.maxTxToRequest <= 0 || settings.maxTxToRequest > 65535 ||
      settings.maxUnacked <= 0 || settings.maxUnacked > 65535
    then Left(ProtocolError.InvalidTxSubmission2Limits)
    else Right(())

  private final case class Offered[I](advertised: Advertised[I], ticket: Long)
  private final case class Window[I](unacked: Vector[Offered[I]], cursor: Long)

  /** The side that offers transactions and serves their bodies.
    * @param outbound
    *   How a request for more ids than the window holds is answered
    *   ([[TxSubmissionPolicy.OutboundVersion]]), by the connection's build and version.
    * @param bodiesRule
    *   How a request for bodies is checked ([[TxSubmissionPolicy.BodiesRule]]), by the build.
    * @param served
    *   Told the bodies of each `MsgReplyTxs` once it is sent.
    */
  def client[F[_]: Temporal, I, B](
      channel: MuxChannel[F],
      source: Source[F, I, B],
      codec: Codec[I, B],
      rules: Rules[I],
      finish: Option[TxSubmissionClient.Stop[F]],
      unexpected: Message[I, B] => NetworkError.Violation,
      outbound: TxSubmissionPolicy.OutboundVersion,
      bodiesRule: TxSubmissionPolicy.BodiesRule,
      served: Option[Vector[B] => F[Unit]] = None
  )(using Raise[F, NetworkError]): F[Unit] =
    val F = Temporal[F]
    val protocol = Protocols.TxSubmission2
    def illegal[A](detail: RuleError): F[A] = detail match
      case violation: TxSubmissionPolicy.Violation =>
        NetworkError.TxSubmission(violation).raise[F, A]
      case violation: NetworkError.Violation =>
        NetworkError.IllegalTransition(protocol, violation).raise[F, A]
    def send(state: State, message: Message[I, B]): F[Unit] =
      codec
        .encode(state, Role.Client, message)
        .fold(
          error => illegal(error),
          channel.send
        )
    def receive(state: State): F[Message[I, B]] =
      TxSubmissionPolicy
        .timeLimit(state)
        .fold(
          channel.recv(codec.maxMessageBytes(state))(codec.muxIncremental(state, Role.Server))
        )(duration =>
          Timed.within(duration, protocol, state.toString)(
            channel.recv(codec.maxMessageBytes(state))(codec.muxIncremental(state, Role.Server))
          )
        )
    def offers(held: Vector[Held[I]]): F[Vector[TxSubmission2Engine.Offer[I]]] =
      held.traverse(h =>
        codec
          .advertisedSize(h.bytes)
          .fold(
            illegal,
            size =>
              F.pure(
                TxSubmission2Engine.Offer(h.id, size)
              )
          )
      )
    def answerIds(
        window: Window[I],
        blocking: Boolean,
        ack: Int,
        request: Int
    ): F[Option[Window[I]]] =
      rules
        .acknowledge(window.unacked, blocking, ack, request, outbound)
        .fold(error => illegal(error), F.pure)
        .flatMap { retained =>
          // at most the ids the request is answered with, however many
          // (`take (fromIntegral reqNo) txs`, `TxSubmission/Outbound.hs:198, 226`,
          // ouroboros-network 7732e7ec)
          val limit = TxSubmissionPolicy.answered(outbound, retained.size, request)
          val fresh: F[Option[Vector[Held[I]]]] =
            if blocking then
              finish
                .fold(source.awaitAfter(window.cursor).as(false))(stop =>
                  // the stop wins over transactions that are there too, as the first alternative of
                  // `timeoutWithControlMessage` (`ControlMessage.hs:43-55`, ouroboros-network b658ab88):
                  // the race only waits, and does not decide
                  F.race(stop.awaited, source.awaitAfter(window.cursor)) *> stop.asked
                )
                .ifM(F.pure(None), source.after(window.cursor, limit).map(Some(_)))
            else source.after(window.cursor, limit).map(Some(_))
          fresh.flatMap {
            case None =>
              send(State.Ids(true), TxSubmission2Engine.Message.Done).as(None)
            case Some(held) if blocking && held.isEmpty =>
              answerIds(window, blocking, ack, request)
            case Some(held) =>
              offers(held).flatMap { encoded =>
                send(State.Ids(blocking), TxSubmission2Engine.Message.ReplyIds(encoded)).as(
                  Some(
                    Window(
                      retained ++ held
                        .map(h => Offered(TxSubmissionPolicy.Advertised(h.id), h.ticket)),
                      held.lastOption.fold(window.cursor)(_.ticket)
                    )
                  )
                )
              }
          }
        }
    def answerTxs(window: Window[I], ids: Vector[I]): F[Window[I]] =
      rules
        .bodies(bodiesRule)(window.unacked.map(_.advertised), ids)
        .fold(illegal, F.pure)
        .flatMap { marked =>
          val updated = window.unacked.zip(marked).map((o, m) => o.copy(advertised = m))
          val requests = ids.flatMap { id =>
            window.unacked.iterator
              .zip(marked.iterator)
              .collectFirst {
                case (before, after)
                    if !before.advertised.requested && after.requested &&
                      rules.requested(Vector(id), after.id) =>
                  (id, before.ticket)
              }
          }
          source
            .bodies(requests)
            .flatMap(found =>
              found.traverse(body => codec.bodySize(body).fold(illegal, F.pure)).flatMap { sizes =>
                val bodies = found.take(TxSubmissionPolicy.replyWithin(sizes))
                send(State.Txs, TxSubmission2Engine.Message.ReplyTxs(bodies)) *>
                  served.traverse_(_(bodies))
              }
            )
            .as(window.copy(unacked = updated))
        }
    def loop(window: Window[I]): F[Unit] =
      receive(State.Idle).flatMap {
        case TxSubmission2Engine.Message.RequestIds(blocking, ack, request) =>
          answerIds(window, blocking, ack, request).flatMap(_.fold(F.unit)(loop))
        case TxSubmission2Engine.Message.RequestTxs(ids) => answerTxs(window, ids).flatMap(loop)
        case other                                       => illegal(unexpected(other))
      }
    send(State.Init, TxSubmission2Engine.Message.Init) *> loop(Window(Vector.empty, 0L))

  def server[F[_]: Temporal, I, B](
      channel: MuxChannel[F],
      sink: Sink[F, I, B],
      codec: Codec[I, B],
      rules: Rules[I],
      settings: ServerSettings,
      unexpected: Message[I, B] => NetworkError.Violation
  )(using Raise[F, NetworkError]): F[Unit] =
    val F = Temporal[F]
    val protocol = Protocols.TxSubmission2
    def illegal[A](detail: RuleError): F[A] = detail match
      case violation: TxSubmissionPolicy.Violation =>
        NetworkError.TxSubmission(violation).raise[F, A]
      case violation: NetworkError.Violation =>
        NetworkError.IllegalTransition(protocol, violation).raise[F, A]
    def send(state: State, message: Message[I, B]): F[Unit] =
      codec.encode(state, Role.Server, message).fold(error => illegal(error), channel.send)
    def receive(state: State): F[Message[I, B]] =
      val read =
        channel.recv(codec.maxMessageBytes(state))(codec.muxIncremental(state, Role.Client))
      TxSubmissionPolicy
        .timeLimit(state)
        .fold(read)(duration => Timed.within(duration, protocol, state.toString)(read))
    // the bodies of a reply in the order their ids were requested, which is the order the peer advertised
    // them, the last body of an id standing for it: the reference's V1 inbound keys a reply by id
    // (`Map.fromList`, `TxSubmission/Inbound/V1.hs:333`) and submits the acknowledged ids' bodies in the order
    // of the unacknowledged ids (`txsReady`, `:361-366`, ouroboros-network 7732e7ec), so a body sent twice is
    // taken once, its peer kept, and no transaction goes to the mempool ahead of one advertised before it
    def ordered(group: Vector[I], received: Vector[(I, B)]): Vector[B] =
      group.flatMap(wanted =>
        received.reverseIterator.collectFirst {
          case (id, body) if rules.requested(Vector(wanted), id) => body
        }
      )
    def fetch(wanted: Vector[I]): F[Unit] =
      if wanted.isEmpty then F.unit
      else
        wanted.grouped(settings.maxTxToRequest).toVector.traverse_ { group =>
          send(State.Idle, TxSubmission2Engine.Message.RequestTxs(group)) *>
            receive(State.Txs).flatMap {
              case TxSubmission2Engine.Message.ReplyTxs(originals) =>
                originals
                  .traverse(original =>
                    codec
                      .bodyId(original)
                      .fold(
                        error => illegal(error),
                        id =>
                          if rules.requested(group, id) then F.pure((id, original))
                          else illegal(NetworkError.RuntimeViolation.TransactionNotRequested)
                      )
                  )
                  .flatMap(received => sink.submit(Reply(ordered(group, received), received.size)))
              case other => illegal(unexpected(other))
            }
        }
    def loop(ack: Int): F[Unit] =
      // Request counts are UInt16 and independent of reply-list batch ceilings.
      val request = settings.idsPerRequest.min(settings.maxUnacked)
      send(State.Idle, TxSubmission2Engine.Message.RequestIds(true, ack, request)) *>
        receive(State.Ids(true)).flatMap {
          case TxSubmission2Engine.Message.ReplyIds(offers) =>
            rules.offers(offers.map(_.transactionId), request).fold(illegal, F.pure) *>
              offers
                .filter(_.advertisedSize <= codec.maxAdvertisedSize)
                .traverseFilter(offer =>
                  sink
                    .known(offer.transactionId)
                    .map(known => Option.unless(known)(offer.transactionId))
                )
                .flatMap(fetch) *> loop(offers.size)
          case TxSubmission2Engine.Message.Done => F.unit
          case other                            => illegal(unexpected(other))
        }
    validateServerSettings(settings).fold(
      error => illegal(error),
      _ =>
        receive(State.Init).flatMap {
          case TxSubmission2Engine.Message.Init =>
            AcceptedConnectionsLimit.threadDelay(settings.initDelay) *> loop(0)
          case other => illegal(unexpected(other))
        }
    )
