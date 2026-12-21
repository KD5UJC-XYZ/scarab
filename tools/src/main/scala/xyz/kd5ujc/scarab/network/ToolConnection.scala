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
    *   the mini-protocols besides the handshake, on both sides when `config` is duplex
    */
  def resource(
      bearer: Bearer[IO],
      protocols: Set[Int],
      offers: Vector[(Int, Handshake.Data)],
      config: Mux.Config,
      suite: Handshake.Suite = Handshake.Suite.NodeToNode
  )(using Raise[IO, NetworkError]): Resource[IO, ToolConnection] =
    for
      mux <- Mux.handshakeResource(bearer, protocols + Protocols.Handshake, config)
      agreed <- Resource.eval(
        mux.channel(Protocols.Handshake).flatMap(HandshakeClient.run(_, offers, suite = suite))
      )
      _ <- Resource.eval(
        mux.installApplication(protocols, if config.duplex then protocols else Set.empty)
      )
    yield ToolConnection(mux, agreed)
