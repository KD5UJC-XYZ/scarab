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
    Handshake.nodeToClientOffers(offer, Handshake.Data(magic))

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
          Handshake.proposed(suite)
        )
      )
      answer <- Handshake
        .responder(suite, supported, proposal.message)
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
          noCommonVersion(suite, proposal, supported.map(_._1)).raise[F, HandshakeClient.Agreed]
        case Handshake.Result.Rejected(Handshake.Reason.DecodeError(v, text)) =>
          refuse(NetworkError.HandshakeFailure.Remote(Handshake.Reason.DecodeError(v, text)))
        case Handshake.Result.Rejected(Handshake.Reason.Refused(v, text)) =>
          refuse(NetworkError.HandshakeFailure.Remote(Handshake.Reason.Refused(v, text)))
        case Handshake.Result.QueryResult(_) => refuse(NetworkError.HandshakeFailure.QueryAnswered)
    yield agreed

  /** What is reported of a peer refused for its versions, the build's own by `suite`. The reference
    * of every build, 12.0.0 included, reports its own versions and none of the peer's
    * (`VersionMismatch`, `Handshake/Server.hs:46-48` and `Client.hs:203-205`, the same files at
    * ouroboros-network c45735a5, f4bf3dd0, b658ab88 and e1d9cb90). The 12.0 build adds the versions
    * the peer offered, those it does not know included (#1979); the others name the known ones.
    */
  private def noCommonVersion(
      suite: Handshake.Suite,
      proposal: Handshake.Proposed,
      supported: Vector[Int]
  ): NetworkError = suite match
    case Handshake.Suite.Node12NodeToNode | Handshake.Suite.Node12NodeToClient =>
      NetworkError.HandshakeRefused(
        NetworkError.HandshakeFailure.NoCommonVersion(proposal.offered, supported)
      )
    case Handshake.Suite.NodeToNode | Handshake.Suite.LeiosNodeToNode |
        Handshake.Suite.NodeToClient | Handshake.Suite.LeiosNodeToClient =>
      NetworkError.VersionMismatch(proposal.known, supported)
