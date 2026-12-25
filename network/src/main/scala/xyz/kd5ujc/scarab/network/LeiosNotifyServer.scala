// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.data.NonEmptyVector
import cats.effect.{Async, Concurrent, Deferred, Ref}
import cats.effect.std.Queue
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.protocol.{EbPoint, HfcHeader, LeiosNotify, LeiosWireError, ProtocolError}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word32
import xyz.kd5ujc.scarab.crypto.bls.Vote

/** The Leios build's LeiosNotify server (`leiosNotifyServerPeerLookahead`,
  * `LeiosDemoOnlyTestNotify.hs` 636-722 of ouroboros-consensus 2416493b, run by
  * `aLeiosNotifyServer`, `Ouroboros/Consensus/Network/NodeToNode.hs` 1891-1909): each
  * `MsgLeiosNotificationRequestNext` is counted ([[Replies.requested]], `incr`) and held, and the
  * client's next message read ahead, while a sender answers the held requests in order, each with
  * the next reply the connection has ([[Replies.next]], `next`). `MsgQuit` makes every reply not
  * yet sent a `MsgCanceled` (`responder`'s `orElse`, the quit first), and once all the held
  * requests are answered (`drain`) the server sends `MsgDone`, which ends the conversation, so the
  * peer can demote the connection and start the protocol again on the same bearer. A request the
  * connection counts as excessive ends it ([[NetworkError.LeiosNotifyExcessiveRequests]]), as
  * `incr` refuses it (`NodeToNode.hs` 821-827). Idle waits forever, under its byte limit
  * (`smallByteLimit`, `byteLimitsLeiosNotify` and `timeLimitsLeiosNotify`, `:241-255`).
  */
object LeiosNotifyServer:
  /** `leiosNotifyPipelineDepth` (`NodeToNode.hs` 2146 at 2416493b): the most credits a connection
    * may hold.
    */
  val PipelineDepth: Int = 1000

  /** `WhetherExcessiveRequests` (`LeiosDemoOnlyTestNotify.hs` 525-527 at ouroboros-consensus
    * 2416493b): whether counting a request found the connection already at `depth` credits.
    */
  enum Requested derives CanEqual:
    case Excessive(depth: Int)
    case NotExcessive

  /** A reply to a held request (`Message ... StBusy StIdle` but `MsgCanceled`, which only the
    * server's quit makes): an endorser block's announcement, by the header that announces it, an
    * offer of its body at its size, an offer of its closure, or votes, as many in one
    * `MsgLeiosVotes` as the node has for the peer, and no more than a peer takes
    * ([[LeiosNotify.MaxVotesPerMessage]]; `leiosNotifyServer`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:214-216`).
    */
  enum Reply:
    case Announcement(header: HfcHeader)
    case BlockOffer(point: EbPoint, ebSize: Word32)
    case BlockTxsOffer(point: EbPoint)
    case Votes(votes: NonEmptyVector[Vote])

  /** One run's replies (`leiosNotifyServer`, `NodeToNode/LeiosNotify.hs:189-225` at
    * ouroboros-consensus ee9649b0): `requested` counts a request (`increment`), `next` takes the
    * next reply, waiting for one (`serveNext`), and `poll` takes it only where there is one. One
    * reader, the sender, takes them, one after the other.
    */
  trait Replies[F[_]]:
    def requested: F[Requested]
    def next: F[Reply]
    def poll: F[Option[Reply]]

  /** What `responder` answers a held request with (`LeiosDemoOnlyTestNotify.hs` 647-655 at
    * ouroboros-consensus 2416493b): `MsgCanceled`, or a reply.
    */
  private[network] enum Answer derives CanEqual:
    case Canceled
    case Replied(reply: Reply)

  /** `responder` 's choice: once the client quit, `MsgCanceled`; else a reply there already, or the
    * next one, or `MsgCanceled` if the quit comes first. A reply taken is answered only if the quit
    * has not come by then, so the quit wins as `orElse` 's first branch does at its commit; the
    * reply it displaces is dropped, as no request is answered with one after the quit.
    */
  private[network] def answer[F[_]](quit: Deferred[F, Unit], replies: Replies[F])(using
      F: Concurrent[F]
  ): F[Answer] =
    def unlessQuit(taken: Reply): F[Answer] =
      quit.tryGet.map(_.fold(Answer.Replied(taken))(_ => Answer.Canceled))
    quit.tryGet.flatMap {
      case Some(_) => F.pure(Answer.Canceled)
      case None =>
        replies.poll.flatMap {
          case Some(ready) => unlessQuit(ready)
          case None =>
            F.race(quit.get, replies.next).flatMap(_.fold(_ => F.pure(Answer.Canceled), unlessQuit))
        }
    }

  /** Replies with nothing to notify: the requests are counted and none is answered. */
  def silent[F[_]](depth: Int = PipelineDepth)(using F: Concurrent[F]): F[Replies[F]] =
    Ref.of[F, Int](0).map { credits =>
      new Replies[F]:
        def requested: F[Requested] =
          credits.modify(n =>
            if n == depth then (n, Requested.Excessive(depth)) else (n + 1, Requested.NotExcessive)
          )
        def next: F[Reply] = F.never
        def poll: F[Option[Reply]] = F.pure(None)
    }

  def run[F[_]](channel: MuxChannel[F], replies: Replies[F])(using
      F: Async[F],
      raise: Raise[F, NetworkError]
  ): F[Unit] =
    val id = Protocols.LeiosNotify
    def illegal[A](detail: NetworkError.Violation): F[A] =
      NetworkError.IllegalTransition(id, detail).raise[F, A]
    def send(message: LeiosNotify.Message): F[Unit] =
      LeiosNotify.encode(message).fold(e => illegal(ProtocolError.Leios(e)), channel.send)
    def message(reply: Reply): F[LeiosNotify.Message] = reply match
      case Reply.Announcement(header) =>
        HfcHeader
          .encode(header)
          .fold(illegal, h => F.pure(LeiosNotify.Message.BlockAnnouncement(h)))
      case Reply.BlockOffer(point, size) => F.pure(LeiosNotify.Message.BlockOffer(point, size))
      case Reply.BlockTxsOffer(point)    => F.pure(LeiosNotify.Message.BlockTxsOffer(point))
      case Reply.Votes(votes) =>
        F.pure(LeiosNotify.Message.Votes(votes.toVector, votes.toVector.map(_.encode)))
    (Deferred[F, Unit], Queue.unbounded[F, Unit], SignallingRef.of[F, Long](0L)).flatMapN {
      (quit, held, answered) =>
        val reply: F[LeiosNotify.Message] = answer(quit, replies).flatMap {
          case Answer.Canceled       => F.pure(LeiosNotify.Message.Canceled)
          case Answer.Replied(taken) => message(taken)
        }
        // the sender thread: one reply per held request, in the order they arrived
        val sender: F[Unit] =
          (held.take *> reply.flatMap(send) *> answered.update(_ + 1)).foreverM[Unit]
        // `start` and `busy`, with `requests` read so far; `drain` after the quit
        def loop(requests: Long): F[Unit] =
          channel.recv(LeiosNotify.SmallByteLimit)(LeiosNotify.idleIncremental).flatMap {
            case LeiosNotify.Message.RequestNext =>
              replies.requested.flatMap {
                case Requested.Excessive(depth) =>
                  NetworkError.LeiosNotifyExcessiveRequests(depth).raise[F, Unit]
                case Requested.NotExcessive => held.offer(()) *> loop(requests + 1)
              }
            case LeiosNotify.Message.Quit =>
              quit.complete(()) *> answered.waitUntil(_ >= requests) *>
                send(LeiosNotify.Message.Done)
            // the Idle decoder admits no other message: the codec's defect, raised as the transition
            case other => illegal(ProtocolError.Leios(LeiosWireError.NotAdmitted(tag(other))))
          }
        F.race(sender, loop(0L)).void
    }

  /** A message's key on the wire ([[LeiosNotifyPipelined.tag]]). */
  private def tag(message: LeiosNotify.Message): Int = LeiosNotifyPipelined.tag(message)
