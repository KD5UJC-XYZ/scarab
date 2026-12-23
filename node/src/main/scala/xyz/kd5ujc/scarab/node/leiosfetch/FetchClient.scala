// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.NonEmptyMap
import cats.effect.kernel.{Async, Clock}
import cats.effect.syntax.all.*
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.{LeiosFetchLogic, LeiosJob}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  AttemptKey,
  ClientRef,
  EbProgress,
  FetchConfig,
  FetchOutstanding,
  FetchRequest,
  FetchRuntime,
  InputPublication,
  MonotonicTime,
  RuntimeError,
  RuntimeState
}
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.network.{
  Fibers,
  LeiosFetchJob,
  LeiosFetchJobActions,
  LeiosFetchObserver,
  LeiosFetchPipelined,
  MuxChannel,
  NetworkError,
  Progress,
  Protocols
}
import xyz.kd5ujc.scarab.protocol.{LeiosFetchFault, LeiosWireError, ProtocolError, TxBitmaps}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word64}

import FetchClient.{bitmaps, wanted}
import FetchFacts.{Next, RoundTrips}
import FetchRuntime.given
import Replies.Handled

/** The node's LeiosFetch client of one connection (`runLeiosFetchClient`,
  * `Ouroboros/Consensus/Network/NodeToNode/LeiosFetch.hs:112-228` of ouroboros-consensus ee9649b0,
  * and `nextLeiosFetchJob`, `MiniProtocol/LeiosFetch/Client/Replies.hs:397-466`): the pipelined
  * client over the requests the coordinator queued for its session, whose progress on the wire and
  * whose sends it writes to the facts, for the requests' deadlines. Nothing in the node uses it
  * until the fetch is switched (#1809).
  */
final class FetchClient[F[_], P, A, G, E](
    facts: FetchFacts[F, P, A, G, E],
    outstanding: MVar[F, FetchOutstanding[P]],
    replies: Replies[F, P, A, G, E]
)(using F: Async[F]):

  /** The client of `client` 's session until it is told to stop ([[FetchFacts.stop]]), a reply is
    * refused, the connection fails or the session goes. However it ends, its session is closed.
    *
    * A fault that only the store's receipt of a reply shows ends it too, if it still runs (`throwTo
    * owner`, `Client/Replies.hs:1079` at ee9649b0).
    *
    * A fault found by a handler as the client is cancelled goes with the client: so it does in the
    * reference, whose receiver runs in a `race` with the sender that discards what the loser ends
    * with, and is itself cancelled with the thread that runs both (`runPipelinedPeerWithDriver`,
    * typed-protocols 4493962e `Driver.hs` 199-217). Whoever cancelled it ends the connection.
    */
  def run(
      client: ClientRef[P],
      channel: MuxChannel[F],
      settings: LeiosFetchPipelined.Settings = LeiosFetchPipelined.Settings()
  )(using Raise[F, NetworkError]): F[Unit] =
    F.deferred[LeiosFetchFault]
      .flatMap(late =>
        F.race(
          late.get,
          Fibers.scoped[F, NetworkError, Unit](NetworkError.Defect(_))(
            Progress.ChunkBound
              .from(FetchConfig.MaxIngressBytes.toBigInt.toLong)
              .fold(
                NetworkError.Unjudged(Protocols.LeiosFetch, _).raise[F, Unit],
                LeiosFetchPipelined.observed(
                  channel,
                  next(client, late.complete(_).void),
                  observer(client),
                  _,
                  settings
                )
              )
          )
        )
      )
      .guarantee(facts.closeClient(client))
      .flatMap {
        case Left(fault)  => NetworkError.LeiosFetchInvalidReply(fault).raise[F, Unit]
        case Right(ended) => Fibers.land(ended)
      }

  /** The stop, or the next request as the client's job. */
  private[leiosfetch] def next(client: ClientRef[P], late: LeiosFetchFault => F[Unit])(using
      Raise[F, NetworkError]
  ): F[LeiosFetchPipelined.Instruction[F, Unit]] =
    given Raise[F, LeiosWireError] = Raise[F, NetworkError].contramap(e =>
      NetworkError.IllegalTransition(Protocols.LeiosFetch, ProtocolError.Leios(e))
    )
    ours(facts.next(client)(job(client, late))).map {
      case Next.Stop()   => Left(())
      case Next.Job(job) => Right(job)
    }

  /** `toJob` (`Client/Replies.hs:439-457` at ee9649b0). */
  private def job(client: ClientRef[P], late: LeiosFetchFault => F[Unit])(
      key: AttemptKey[P],
      request: FetchRequest
  ): Either[LeiosWireError, LeiosFetchJob[F]] =
    val ownership = ReplyOwnership.of(facts.runtime, key, request)
    val hooks = actions(client, key, request)
    request match
      case body: FetchRequest.Body =>
        Right(
          LeiosFetchJob.Block(
            body.point,
            hooks,
            eb => handled(replies.block(ownership, client.peer, body, eb))
          )
        )
      case txs: FetchRequest.Transactions =>
        bitmaps(txs.jobs).map(
          LeiosFetchJob.BlockTxs(
            txs.point,
            _,
            hooks,
            answer => handled(replies.transactions(ownership, client.peer, txs, answer, late))
          )
        )

  /** A handler's fault as the connection's. One the failing node stopped ends the client, so that
    * it asks for nothing more.
    */
  private def handled(handling: Raise[F, LeiosFetchFault] ?=> F[Handled])(using
      raise: Raise[F, NetworkError]
  ): F[Unit] =
    handling(using raise.contramap(NetworkError.LeiosFetchInvalidReply(_))).flatMap {
      case Handled.Done => F.unit
      case Handled.Stopped =>
        NetworkError.BearerClosed(NetworkError.Closure.Aborted).raise[F, Unit]
    }

  /** The operations attached to a request (`actions`, `Client/Replies.hs:407-438` at ee9649b0). */
  private def actions(
      client: ClientRef[P],
      key: AttemptKey[P],
      request: FetchRequest
  ): LeiosFetchJobActions[F] = new LeiosFetchJobActions[F]:
    /** The request committed to the wire where it is wanted still, in the step of `outstanding`
      * that looks; else its lease goes and its jobs are free to be asked for again.
      */
    def beforeDispatch(using Raise[F, NetworkError]): F[Boolean] =
      F.uncancelable(_ =>
        outstanding.evalModify(o =>
          (if wanted(o, request) then facts.commitRequest(client, key) else F.pure(false)).ifM(
            F.pure((o, true)),
            facts
              .discardAttempt(key)
              .as(
                (
                  request match
                    case txs: FetchRequest.Transactions =>
                      o.settleTxRequest(client.peer, txs, SortedSet.empty)
                    case _: FetchRequest.Body => o
                  ,
                  false
                )
              )
          )
        )
      )

    def beforeReceive(using Raise[F, NetworkError]): F[Unit] =
      ours(facts.installReceiver(client, key))

    def withReplyHandler(handling: F[Unit])(using Raise[F, NetworkError]): F[Unit] =
      handling.guarantee(
        now.flatMap(facts.finishHandler(client, key, RuntimeState.workOf(request), _))
      )

  /** The client's progress on the wire (`scope` and `observe`, `NodeToNode/LeiosFetch.hs:158-212`
    * at ee9649b0). While input held here is being decoded no deadline of the peer's is judged: only
    * once the decoder needs more of it, or the reply has ended with the time its last byte was
    * read.
    */
  private def observer(client: ClientRef[P]): LeiosFetchObserver[F] = new LeiosFetchObserver[F]:
    private type Step[X] = FetchRuntime.Transact[RoundTrips, P, X]

    def receiving(using Raise[F, NetworkError]): F[Progress.ReceiveScope[F]] =
      ours(
        facts.attempt(
          facts.runtime.receiverAttempt[Step](client) <*
            facts.runtime.publishInput[Step](client, InputPublication.Publishing)
        )
      ).map { case (key, _) =>
        val waiting = facts.publishInput(client, InputPublication.Waiting)
        Progress.ReceiveScope(
          awaiting = waiting,
          receivedChunk = facts.publishInput(client, InputPublication.Publishing),
          complete =
            (receipt, _) => facts.completeWire(client, key, MonotonicTime.of(receipt.observedAt)),
          failed = _ => waiting
        )
      }

    def sent(at: FiniteDuration): F[Unit] = facts.observeSend(client, MonotonicTime.of(at))

  private def now: F[MonotonicTime] = Clock[F].monotonic.map(MonotonicTime.of)

  /** A fault of the runtime as the connection's. The peer's registration, or the fetch, ended while
    * the client ran: the client is only cut short, as another of the connection's clients ended for
    * a reason of its own or the node stops, so it ends as one that was cancelled does, with the
    * connection's failure if it has one ([[xyz.kd5ujc.scarab.network.NodeToNode]] 's
    * `protocolEnd`), and never in its place. The others are defects of the node's own, and blame no
    * one.
    */
  private def ours[X](action: Raise[F, RuntimeError] ?=> F[X])(using
      raise: Raise[F, NetworkError]
  ): F[X] =
    action(using
      raise.contramap {
        case RuntimeError.ClientClosed => NetworkError.BearerClosed(NetworkError.Closure.Aborted)
        case fault @ (RuntimeError.SessionExists | RuntimeError.OrdinalExhausted |
            RuntimeError.InvalidRequestGeometry) =>
          NetworkError.Unjudged(Protocols.LeiosFetch, fault)
      }
    )

object FetchClient:
  /** Whether a request taken from the queue is still to be sent (`wanted`,
    * `Client/Replies.hs:412,459-464` at ee9649b0): its point is focused, and its body not held, or
    * one of its jobs still pending.
    */
  private[leiosfetch] def wanted[P](o: FetchOutstanding[P], request: FetchRequest): Boolean =
    o.isFocused(request.point) &&
      ((request, o.ebState.get(request.point).map(_.progress)) match
        case (_: FetchRequest.Body, Some(EbProgress.NoBody)) => true
        case (txs: FetchRequest.Transactions, Some(EbProgress.BodyAcquired(pool))) =>
          pool.restrictToPending(txs.jobs.toSortedMap).nonEmpty
        case _ => false)

  /** The wire bitmaps of a transactions request, the union of its jobs' offsets. */
  def bitmaps(jobs: NonEmptyMap[Int, LeiosJob]): Either[LeiosWireError, TxBitmaps] =
    val offsets = jobs.foldLeft(SortedSet.empty[Int])((all, job) => all ++ job.offsets.toSortedSet)
    LeiosFetchLogic
      .offsetsToBitmap(offsets)
      .traverse((window, mask) =>
        (Word16.from(BigInt(window)), Word64.from(BigInt(mask) & Word64.Max)).tupled
      )
      .map(TxBitmaps(_))
