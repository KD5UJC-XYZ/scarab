// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.ProtocolError
import cats.effect.Temporal
import cats.mtl.Raise
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import xyz.kd5ujc.scarab.protocol.{Handshake, NtcVersionOffer, NtnVersion}

/** Node-to-node handshake, responder side: reads the client's proposal, answers through the pure
  * [[Handshake.responder]] and reports what was agreed. `Agreed.data.initiatorOnly` is false
  * exactly when both sides allow a duplex connection (we then also run our clients on it).
  */
object HandshakeServer:
  /** The versions this node accepts, up to `maxVersion`, all with the same magic and no query;
    * `peerSharing` says whether we take part in peer sharing (the connection does if the peer does
    * too). The Peras flag is never set: the node has no Peras mini-protocols.
    */
  def offers(
      magic: Long,
      duplex: Boolean,
      peerSharing: Boolean = false,
      maxVersion: NtnVersion = NtnVersion.LatestReleased
  ): Vector[(Int, Handshake.Data)] =
    Handshake.nodeToNodeOffers(
      maxVersion,
      Handshake.Data(magic, initiatorOnly = !duplex, peerSharing = peerSharing)
    )

  /** The node-to-client versions this node accepts (no query): those of `offer`. */
  def localOffers(
      magic: Long,
      offer: NtcVersionOffer = NtcVersionOffer.Release
  ): Vector[(Int, Handshake.Data)] =
    Handshake.nodeToClientOffers(offer.max, Handshake.Data(magic))

  /** @param timeout
    *   The time the client has to propose: `shortWait`, 10 s, in node-to-node
    *   (`timeLimitsHandshake`, `Ouroboros/Network/Protocol/Handshake/Codec.hs:80-88`,
    *   ouroboros-network c45735a5); none in node-to-client (`noTimeLimitsHandshake`,
    *   `Codec.hs:91-99`, used by `Cardano/Network/NodeToClient.hs` for its
    *   `ctaHandshakeTimeLimits`).
    * @param accepting
    *   Run once a version is agreed, before the acceptance is sent: what the connection starts from
    *   its agreement (its counting, [[Mux.applicationStarted]]) is in place before the peer can act
    *   on it, as the reference starts its mux only after the handshake.
    */
  def run[F[_]: Temporal](
      channel: MuxChannel[F],
      supported: Vector[(Int, Handshake.Data)],
      timeout: ProtocolDeadline = ProtocolDeadline.After(Handshake.DefaultPhaseTimeout),
      suite: Handshake.Suite = Handshake.Suite.NodeToNode,
      accepting: Option[F[Unit]] = None
  )(using Raise[F, NetworkError]): F[HandshakeClient.Agreed] =
    def refuse[A](reason: ProtocolError | NetworkError.HandshakeFailure): F[A] = NetworkError
      .HandshakeRefused(reason match
        case error: ProtocolError                 => NetworkError.HandshakeFailure.Local(error)
        case error: NetworkError.HandshakeFailure => error)
      .raise[F, A]
    for
      proposal <- Timed.within(timeout, Protocols.Handshake, "propose")(
        channel.recv(Handshake.MaxMessageBytes)(
          Handshake.incremental(suite, Handshake.State.Propose)
        )
      )
      answer <- Handshake
        .responder(suite, supported, proposal)
        .fold(refuse, Temporal[F].pure)
      bytes <- Handshake
        .encode(suite, answer._1)
        .fold(refuse, Temporal[F].pure)
      // what follows an acceptance runs before the peer can read it, so before any data it sends
      // after it
      _ <- accepting.sequence_.whenA(answer._2 match
        case Handshake.Result.Negotiated(_, _)                              => true
        case Handshake.Result.Rejected(_) | Handshake.Result.QueryResult(_) => false)
      _ <- channel.send(bytes) *> channel.flush
      agreed <- answer._2 match
        case Handshake.Result.Negotiated(version, data) =>
          Temporal[F].pure(HandshakeClient.Agreed(version, data))
        case Handshake.Result.Rejected(Handshake.Reason.VersionMismatch(_, _)) =>
          proposal match
            case Handshake.Message.Propose(vs) =>
              NetworkError
                .VersionMismatch(vs.map(_._1), supported.map(_._1))
                .raise[F, HandshakeClient.Agreed]
            case _ => refuse(NetworkError.HandshakeFailure.VersionMismatch)
        case Handshake.Result.Rejected(Handshake.Reason.DecodeError(v, text)) =>
          refuse(NetworkError.HandshakeFailure.Remote(Handshake.Reason.DecodeError(v, text)))
        case Handshake.Result.Rejected(Handshake.Reason.Refused(v, text)) =>
          refuse(NetworkError.HandshakeFailure.Remote(Handshake.Reason.Refused(v, text)))
        case Handshake.Result.QueryResult(_) => refuse(NetworkError.HandshakeFailure.QueryAnswered)
    yield agreed
