// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{IO, Resource}
import cats.mtl.Raise
import xyz.kd5ujc.scarab.protocol.Handshake

/** A connection a hand-run tool dials with the mini-protocols it chooses, negotiated as the node
  * negotiates its own ([[NodeToNode.warmOver]]): the handshake is read from the bearer before the
  * mux's mini-protocols start, so its SDUs count their payload only and no limit of `config` 's
  * refuses one the codec allows, and `protocols` are installed once a version is agreed.
  */
final case class ToolConnection(mux: Mux[IO], agreed: HandshakeClient.Agreed)

object ToolConnection:
  /** @param protocols
    *   the mini-protocols besides the handshake: their initiators, and their responders too when
    *   the connection is agreed duplex
    * @param offers
    *   the versions offered and their data: the connection's multiplexer carries both sides of each
    *   mini-protocol, whatever `config` says, exactly when one of them is not initiator-only, as
    *   the node's does when it serves its dialled peer ([[NodeToNode.warmOver]])
    */
  def resource(
      bearer: Bearer[IO],
      protocols: Set[Int],
      offers: Vector[(Int, Handshake.Data)],
      config: Mux.Config,
      suite: Handshake.Suite = Handshake.Suite.NodeToNode
  )(using Raise[IO, NetworkError]): Resource[IO, ToolConnection] =
    val duplex = offers.exists((_, data) => !data.initiatorOnly)
    for
      mux <- Mux.handshakeResource(
        bearer,
        protocols + Protocols.Handshake,
        config.copy(duplex = duplex)
      )
      agreed <- Resource.eval(
        mux.channel(Protocols.Handshake).flatMap(HandshakeClient.run(_, offers, suite = suite))
      )
      // the agreed mode is the lesser of the two sides' (`acceptableVersion`, ouroboros-network
      // b658ab88 `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:134-149`), and an
      // outbound connection agreed unidirectional registers no responder direction
      // (`ouroboros-network/framework/lib/Ouroboros/Network/Mux.hs:319-327`)
      _ <- Resource.eval(
        mux.installApplication(
          protocols,
          if agreed.data.initiatorOnly then Set.empty else protocols
        )
      )
    yield ToolConnection(mux, agreed)
