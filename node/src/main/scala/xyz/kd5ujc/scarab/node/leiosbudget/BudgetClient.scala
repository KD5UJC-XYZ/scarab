// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.effect.kernel.Async
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import scala.concurrent.duration.FiniteDuration
import xyz.kd5ujc.scarab.consensus.leios.fetch.FetchRequest
import xyz.kd5ujc.scarab.ledger.StorageError
import xyz.kd5ujc.scarab.ledger.rules.contramap
import xyz.kd5ujc.scarab.network.{
  LeiosFetchJob,
  LeiosFetchJobActions,
  LeiosFetchObserver,
  LeiosFetchPipelined,
  MuxChannel,
  NetworkError,
  Progress,
  Protocols
}
import xyz.kd5ujc.scarab.node.Fatal
import xyz.kd5ujc.scarab.node.leiosfetch.FetchClient
import xyz.kd5ujc.scarab.protocol.{LeiosFetchFault, LeiosWireError, ProtocolError}

import BudgetReplies.Handled

/** The node's LeiosFetch client of one connection (`leiosFetchClient`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosFetch.hs:79-93`
  * of ouroboros-consensus ea09ca5b): the pipelined client over the requests the decision assigned
  * the peer, each answer handled as it arrives. A request assigned is always sent, and nothing
  * watches an answer's progress on the wire but its time limit.
  */
final class BudgetClient[F[_], P](replies: BudgetReplies[F, P])(using F: Async[F]):
  /** The client of the peer registered as `id`, over its `requests`, until it is told to stop
    * ([[RequestsToSend.terminate]]), an answer is refused or the connection fails.
    *
    * 12.0.0's driver does not bound what one read of the channel returns, so the bound the client
    * takes is the largest there is, past anything the ingress queue holds: it refuses nothing.
    */
  def run(
      id: P,
      requests: RequestsToSend[F],
      channel: MuxChannel[F],
      settings: LeiosFetchPipelined.Settings = LeiosFetchPipelined.Settings()
  )(using Raise[F, NetworkError]): F[Unit] =
    Progress.ChunkBound
      .from(Progress.ChunkBound.Max - 1)
      .fold(
        NetworkError.Unjudged(Protocols.LeiosFetch, _).raise[F, Unit],
        LeiosFetchPipelined.run(channel, next(id, requests), BudgetClient.unwatched, _, settings)
      )

  /** The stop, or the next request as the client's job (`nextLeiosFetchJob`,
    * `MiniProtocol/LeiosFetch/Client/Replies.hs:256-292` at ea09ca5b).
    */
  def next(id: P, requests: RequestsToSend[F])(using
      Raise[F, NetworkError]
  ): F[LeiosFetchPipelined.Instruction[F, Unit]] =
    requests.take.flatMap {
      case RequestsToSend.Taken.Stop => F.pure(Left(()))
      case RequestsToSend.Taken.Request(request) =>
        job(id, request).fold(
          e => NetworkError.IllegalTransition(Protocols.LeiosFetch, ProtocolError.Leios(e)).raise,
          job => F.pure(Right(job))
        )
    }

  /** `toJob`: a transactions request goes on the wire as the union of its jobs' offsets. */
  private def job(id: P, request: FetchRequest): Either[LeiosWireError, LeiosFetchJob[F]] =
    request match
      case body: FetchRequest.Body =>
        Right(
          LeiosFetchJob.Block(
            body.point,
            LeiosFetchJobActions.none,
            eb => handled(replies.block(id, body, eb))
          )
        )
      case txs: FetchRequest.Transactions =>
        FetchClient
          .bitmaps(txs.jobs)
          .map(
            LeiosFetchJob.BlockTxs(
              txs.point,
              _,
              LeiosFetchJobActions.none,
              answer => handled(replies.transactions(id, txs, answer))
            )
          )

  /** A handler's fault as the connection's. The store's failure ends the client as what stops the
    * node, its cause with it, so that whoever owns the connection does not take the end for the
    * peer's.
    */
  private def handled(handling: Raise[F, LeiosFetchFault] ?=> F[Handled])(using
      raise: Raise[F, NetworkError]
  ): F[Unit] =
    handling(using raise.contramap(NetworkError.LeiosFetchInvalidReply(_))).flatMap {
      case Handled.Done => F.unit
      case Handled.Stopped(error) =>
        NetworkError
          .BearerClosed(
            NetworkError.Closure.AbortedBy(Fatal.Storage(StorageError.LeiosStore(error)))
          )
          .raise[F, Unit]
    }

object BudgetClient:
  /** Told of every answer and of every send, and does nothing with either. */
  private def unwatched[F[_]](using F: Async[F]): LeiosFetchObserver[F] =
    new LeiosFetchObserver[F]:
      def receiving(using Raise[F, NetworkError]): F[Progress.ReceiveScope[F]] =
        F.pure(Progress.ReceiveScope(F.unit, F.unit, (_, _) => F.unit, _ => F.unit))
      def sent(at: FiniteDuration): F[Unit] = F.unit
