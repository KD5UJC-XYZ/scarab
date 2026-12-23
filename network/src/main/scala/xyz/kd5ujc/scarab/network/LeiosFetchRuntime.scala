// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.Applicative
import cats.effect.{Async, Clock, Deferred, Ref}
import cats.effect.std.Queue
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.protocol.{EbPoint, LeiosFetch, LeiosWireError, ProtocolError, TxBitmaps}

/** The operations attached to one request (`LeiosFetchJobActions`,
  * `MiniProtocol/LeiosFetch/Client.hs:49-56` of ouroboros-consensus ee9649b0). Each raises through
  * the capability of the fiber that runs it: the client's sender for `beforeDispatch`, its receiver
  * for the others.
  */
trait LeiosFetchJobActions[F[_]]:
  /** Asked once the request has its place in the pipeline, just before it is sent: a request that
    * is no longer wanted is skipped, and takes no place.
    */
  def beforeDispatch(using Raise[F, NetworkError]): F[Boolean]

  /** Run once the reply is the next to arrive, before anything of it is read. */
  def beforeReceive(using Raise[F, NetworkError]): F[Unit]

  /** Around the handling of the reply once it is read, also of one ignored while the client drains.
    */
  def withReplyHandler(handling: F[Unit])(using Raise[F, NetworkError]): F[Unit]

object LeiosFetchJobActions:
  /** A request always sent, with nothing around its reply. */
  def none[F[_]: Applicative]: LeiosFetchJobActions[F] = new LeiosFetchJobActions[F]:
    def beforeDispatch(using Raise[F, NetworkError]): F[Boolean] = true.pure[F]
    def beforeReceive(using Raise[F, NetworkError]): F[Unit] = Applicative[F].unit
    def withReplyHandler(handling: F[Unit])(using Raise[F, NetworkError]): F[Unit] = handling

/** A request of the LeiosFetch client with what to do with its answer (`SomeLeiosFetchJob`,
  * `MiniProtocol/LeiosFetch/Client.hs:58-65` of ouroboros-consensus ee9649b0): the operations
  * attached to it, the message the client sends from Idle and the continuation the answer is handed
  * to. The client is told nothing else about it; what the request was for is the continuation's.
  * The continuation raises through the capability of the client's receiver, which runs it, so an
  * answer it refuses ends the connection as the reference's thread death does.
  */
enum LeiosFetchJob[F[_]]:
  /** `MsgLeiosBlockRequest`, answered by `MsgLeiosBlock`, the endorser block's bytes as the codec
    * read them ([[LeiosFetch.Message.Block]]).
    */
  case Block(
      point: EbPoint,
      actions: LeiosFetchJobActions[F],
      onReply: Bytes => Raise[F, NetworkError] ?=> F[Unit]
  )

  /** `MsgLeiosBlockTxsRequest`, answered by `MsgLeiosBlockTxs`, its transactions as they came. */
  case BlockTxs(
      point: EbPoint,
      bitmaps: TxBitmaps,
      actions: LeiosFetchJobActions[F],
      onReply: Vector[Bytes] => Raise[F, NetworkError] ?=> F[Unit]
  )

/** What a run of the client tells of its replies' arrival and its requests' departure, as the
  * reference's progress driver tells `runLeiosFetchClient` (`Network/NodeToNode/LeiosFetch.hs`
  * 136-212 of ouroboros-consensus ee9649b0).
  */
trait LeiosFetchObserver[F[_]]:
  /** The scope of the reply about to be read ([[MuxChannel.recvObserved]]). */
  def receiving(using Raise[F, NetworkError]): F[Progress.ReceiveScope[F]]

  /** The send of the oldest request not yet told of returned at `at`. Its reply may have arrived,
    * and been handled, before.
    */
  def sent(at: FiniteDuration): F[Unit]

/** The pipelined LeiosFetch client (`leiosFetchClientPeerPipelined`,
  * `MiniProtocol/LeiosFetch/Client.hs:81-187` of ouroboros-consensus ee9649b0), run as the
  * reference's driver runs it (`runPipelinedPeerWithDriver` over `progressDriverWithLimits`,
  * `Network/NodeToNode/LeiosFetch.hs:214-225`). `next` waits for the next instruction: the client's
  * result, which ends it once every answer outstanding has arrived, or a job. Where it could give
  * either it gives the result, so that a client that could both stop and send stops.
  *
  *   - The client collects every answer already handled and then waits for the next instruction,
  *     also while answers are outstanding: a job is sent as soon as there is one, never after an
  *     answer it does not need.
  *   - Only at the pipeline's depth does a job wait for an answer. It has been taken from `next` by
  *     then, so it is sent before a result that comes while it waits.
  *   - With the result, the remaining answers are collected and not handed on (`AlreadyDraining`):
  *     their continuations are not called at all. One already being handed on is not interrupted;
  *     then the client sends `MsgDone`.
  *
  * The client waits on `next` alone, and cancels it only where the connection ends: the receiver
  * failed, beside it, or the whole client is cancelled. So no job or result `next` has taken is
  * lost while the client runs. With no answer outstanding nothing here sees the bearer close: the
  * connection's owner cancels the client then, as it does every hot protocol's. A job is asked once
  * more, with its place in the pipeline free, whether it is still to be sent
  * ([[LeiosFetchJobActions.beforeDispatch]]).
  *
  * The answers are received by a receiver of their own, as the driver's receiver queue receives
  * them. A request is given to the receiver before it is sent (`runPipelinedPeerSender`,
  * typed-protocols 4493962e `Driver.hs` 304-307), so that an answer is awaited, and its time limit
  * runs, from then on, and an answer that comes before the send has returned is handled at once.
  * Each answer is handed to its job's continuation as it arrives, in the order sent, and counted as
  * arrived only after. Each is awaited under the Block or BlockTxs state's time limit and received
  * under its byte limit (`byteLimitsLeiosFetch`, `timeLimitsLeiosFetch`,
  * `MiniProtocol/LeiosFetch/Type.hs:245-264`).
  */
object LeiosFetchPipelined:
  /** `leiosFetchPipelineDepth` (`Ouroboros/Consensus/Network/NodeToNode.hs` 2148-2168 at 2416493b):
    * the most requests left outstanding on one connection.
    */
  val PipelineDepth: Int = 150

  /** `longWait`, the time limit of Block and BlockTxs (Idle waits forever). */
  val BusyTimeout: FiniteDuration = 60.seconds

  final case class Settings(depth: Int = PipelineDepth, busyTimeout: FiniteDuration = BusyTimeout)

  type Instruction[F[_], A] = Either[A, LeiosFetchJob[F]]

  /** The client over plain receives. */
  def run[F[_]: Async, A](
      channel: MuxChannel[F],
      next: Raise[F, NetworkError] ?=> F[Instruction[F, A]],
      settings: Settings = Settings()
  )(using Raise[F, NetworkError]): F[A] =
    drive(channel, next, settings.depth, Driver.plain(channel, settings.busyTimeout))

  /** The client over observed receives (`progressDriverWithLimits`, called in
    * `Network/NodeToNode/LeiosFetch.hs:214-225` of ouroboros-consensus ee9649b0): `observer` is
    * told of every reply and of every request's send, and no read holds more than `bound`.
    */
  def observed[F[_]: Async, A](
      channel: MuxChannel[F],
      next: Raise[F, NetworkError] ?=> F[Instruction[F, A]],
      observer: LeiosFetchObserver[F],
      bound: Progress.ChunkBound,
      settings: Settings = Settings()
  )(using Raise[F, NetworkError]): F[A] =
    Progress
      .Observer[F](bound)
      .flatMap(progress =>
        drive(
          channel,
          next,
          settings.depth,
          Driver.observed(channel, settings.busyTimeout, progress, observer)
        )
      )

  /** How the client reads a reply of `state`, and what it does once a request's send returned. */
  private trait Driver[F[_]]:
    def receive(state: LeiosFetch.State, limit: Int)(using
        Handle[F, NetworkError]
    ): F[LeiosFetch.Message]
    def sent: F[Unit]

  private object Driver:
    def plain[F[_]: Async](channel: MuxChannel[F], busy: FiniteDuration): Driver[F] =
      new Driver[F]:
        def receive(state: LeiosFetch.State, limit: Int)(using
            Handle[F, NetworkError]
        ): F[LeiosFetch.Message] =
          Timed.within(busy, Protocols.LeiosFetch, state.toString)(
            channel.recv(limit)(LeiosFetch.incremental(state))
          )
        def sent: F[Unit] = Applicative[F].unit

    def observed[F[_]: Async](
        channel: MuxChannel[F],
        busy: FiniteDuration,
        progress: Progress.Observer[F],
        observer: LeiosFetchObserver[F]
    ): Driver[F] =
      new Driver[F]:
        def receive(state: LeiosFetch.State, limit: Int)(using
            Handle[F, NetworkError]
        ): F[LeiosFetch.Message] =
          channel.recvObserved(
            Progress.MessageLimit.of(Word64.fromUnsigned(limit.toLong)),
            progress,
            observer.receiving,
            ProtocolDeadline.After(busy),
            state.toString
          )(LeiosFetch.incremental(state))
        def sent: F[Unit] = Clock[F].monotonic.flatMap(observer.sent)

  private def drive[F[_], A](
      channel: MuxChannel[F],
      next: Raise[F, NetworkError] ?=> F[Instruction[F, A]],
      depth: Int,
      driver: Driver[F]
  )(using F: Async[F], raise: Raise[F, NetworkError]): F[A] =
    val id = Protocols.LeiosFetch
    def illegal[B](cause: NetworkError.Violation)(using Raise[F, NetworkError]): F[B] =
      NetworkError.IllegalTransition(id, cause).raise[F, B]
    def send(message: LeiosFetch.Message)(using Raise[F, NetworkError]): F[Unit] =
      LeiosFetch.encode(message).fold(e => illegal(ProtocolError.Leios(e)), channel.send)
    for
      pending <- Queue.unbounded[F, Option[LeiosFetchJob[F]]]
      arrived <- Queue.unbounded[F, Unit]
      draining <- Ref.of[F, Boolean](false)
      result <- Deferred[F, A]
      sender = Fibers.scoped[F, NetworkError, Unit](NetworkError.Defect(_)) {
        // `n` answers are outstanding, the handled ones not yet collected among them
        def go1(n: Int): F[Unit] =
          arrived.tryTake.flatMap(_.fold(next.flatMap(go2(n, _)))(_ => go1(n - 1)))
        def go2(n: Int, instruction: Instruction[F, A]): F[Unit] = instruction match
          case Left(a) =>
            draining.set(true) *> arrived.take.replicateA_(n) *> send(LeiosFetch.Message.Done) *>
              pending.offer(None) *> result.complete(a).void
          case Right(job) =>
            if n == 0 then dispatch(n, job)
            else if n >= depth then arrived.take *> dispatch(n - 1, job)
            else arrived.tryTake.flatMap(_.fold(dispatch(n, job))(_ => dispatch(n - 1, job)))
        def dispatch(n: Int, job: LeiosFetchJob[F]): F[Unit] =
          val (actions, request) = job match
            case LeiosFetchJob.Block(point, actions, _) =>
              (actions, LeiosFetch.Message.BlockRequest(point))
            case LeiosFetchJob.BlockTxs(point, b, actions, _) =>
              (actions, LeiosFetch.Message.BlockTxsRequest(point, b))
          actions.beforeDispatch.ifM(
            // the receiver has the request before the peer can: as the object says
            pending.offer(Some(job)) *> send(request) *> driver.sent *> go1(n + 1),
            go1(n)
          )
        go1(0)
      }
      receiver = Fibers.scoped[F, NetworkError, Unit](NetworkError.Defect(_)) {
        // by name: while draining the continuation is not called, so nothing of it is computed
        def handed(actions: LeiosFetchJobActions[F])(action: => F[Unit]): F[Unit] =
          actions.withReplyHandler(draining.get.ifM(F.unit, action)) *> arrived.offer(())
        def loop: F[Unit] =
          pending.take.flatMap {
            case None => F.unit
            case Some(LeiosFetchJob.Block(_, actions, onReply)) =>
              actions.beforeReceive *>
                driver.receive(LeiosFetch.State.Block, LeiosFetch.BlockByteLimit).flatMap {
                  case LeiosFetch.Message.Block(eb) => handed(actions)(onReply(eb))
                  case other                        => unexpected(other)
                } *> loop
            case Some(LeiosFetchJob.BlockTxs(_, _, actions, onReply)) =>
              actions.beforeReceive *>
                driver.receive(LeiosFetch.State.BlockTxs, LeiosFetch.BlockTxsByteLimit).flatMap {
                  case LeiosFetch.Message.BlockTxs(txs) => handed(actions)(onReply(txs))
                  case other                            => unexpected(other)
                } *> loop
          }
        loop
      }
      outcome <- Fibers.failFast(List(sender, receiver))
      a <- outcome.fold(_.raise[F, A], _ => result.get)
    yield a

  /** A message the state's decoder admitted that is not the state's answer: the decoders admit
    * none, so this is the codec's defect, raised as the transition it would be.
    */
  private def unexpected[F[_], A](message: LeiosFetch.Message)(using Raise[F, NetworkError]): F[A] =
    NetworkError
      .IllegalTransition(
        Protocols.LeiosFetch,
        ProtocolError.Leios(LeiosWireError.NotAdmitted(tag(message)))
      )
      .raise[F, A]

  private[network] def tag(message: LeiosFetch.Message): Int = message match
    case LeiosFetch.Message.Done                  => 0
    case LeiosFetch.Message.BlockRequest(_)       => 1
    case LeiosFetch.Message.Block(_)              => 2
    case LeiosFetch.Message.BlockTxsRequest(_, _) => 3
    case LeiosFetch.Message.BlockTxs(_)           => 4

/** What the LeiosFetch server answers with (`LeiosFetchRequestHandler`, `LeiosDemoOnlyTestFetch.hs`
  * 538-543 at 2416493b): the bytes of a requested endorser block (`Serialised EndorserBlock`, as
  * ouroboros-consensus e22007791 serves them), and the requested transactions in the order of the
  * request's bitmaps. Either raises the refusal that ends the connection
  * ([[NetworkError.LeiosFetchRefused]]).
  */
trait LeiosFetchRequestHandler[F[_]]:
  def block(point: EbPoint)(using Raise[F, NetworkError]): F[Bytes]
  def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[F, NetworkError]): F[Vector[Bytes]]

/** The LeiosFetch server (`leiosFetchServerPeer`, `LeiosDemoOnlyTestFetch.hs` 545-568 at 2416493b):
  * each request answered in turn by the handler, until `MsgDone`. Idle waits forever, under its
  * byte limit (`smallByteLimit`).
  */
object LeiosFetchServer:
  val IdleByteLimit: Int = 65535

  def run[F[_]](channel: MuxChannel[F], handler: LeiosFetchRequestHandler[F])(using
      F: Async[F],
      raise: Raise[F, NetworkError]
  ): F[Unit] =
    val id = Protocols.LeiosFetch
    def send(message: LeiosFetch.Message): F[Unit] =
      LeiosFetch
        .encode(message)
        .fold(
          e => NetworkError.IllegalTransition(id, ProtocolError.Leios(e)).raise[F, Unit],
          channel.send
        )
    def loop: F[Unit] =
      channel.recv(IdleByteLimit)(LeiosFetch.incremental(LeiosFetch.State.Idle)).flatMap {
        case LeiosFetch.Message.Done => F.unit
        case LeiosFetch.Message.BlockRequest(point) =>
          handler.block(point).flatMap(eb => send(LeiosFetch.Message.Block(eb))) *> loop
        case LeiosFetch.Message.BlockTxsRequest(point, bitmaps) =>
          handler
            .blockTxs(point, bitmaps)
            .flatMap(txs => send(LeiosFetch.Message.BlockTxs(txs))) *> loop
        case other =>
          NetworkError
            .IllegalTransition(
              id,
              ProtocolError.Leios(LeiosWireError.NotAdmitted(LeiosFetchPipelined.tag(other)))
            )
            .raise[F, Unit]
      }
    loop
