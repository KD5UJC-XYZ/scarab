// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{IO, Resource}
import cats.mtl.Raise
import xyz.kd5ujc.scarab.protocol.{Handshake, NtnVersion}

/** A connection a hand-run tool dials with the mini-protocols it chooses, negotiated as the node
  * negotiates its own ([[NodeToNode.warmOver]]): the handshake is read from the bearer before the
  * mux's mini-protocols start, so its SDUs count their payload only and no limit of `config` 's
  * refuses one the codec allows, and `protocols` are installed once a version is agreed.
  */
final case class ToolConnection(mux: Mux[IO], agreed: HandshakeClient.Agreed):
  /** Whether the version agreed has the Leios mini-protocols. */
  def leios: ToolConnection.Leios = ToolConnection.Leios.at(agreed.version)

object ToolConnection:
  /** Whether a node-to-node version has the Leios mini-protocols, LeiosNotify and LeiosFetch: the
    * Leios build adds them to a connection's bundle from version 16 only (`versionHasLeios` and
    * `leiosProtocols`, ouroboros-consensus ee9649b0
    * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1693-1714`).
    */
  enum Leios derives CanEqual:
    case Absent, Present

  object Leios:
    def at(version: Int): Leios =
      if NtnVersion.known(version).exists(_.ordinal >= NtnVersion.V16.ordinal) then Present
      else Absent

  /** @param protocols
    *   the mini-protocols besides the handshake: their initiators, and their responders too when
    *   the connection is agreed duplex
    * @param leios
    *   the Leios mini-protocols, whether `protocols` names them or not: installed only when the
    *   version agreed has them ([[Leios]]). It has no default, nor has `suite`, so that a tool that
    *   runs them cannot leave them out unnoticed; one that runs none passes the empty set
    * @param config
    *   the multiplexer's settings but its `duplex`, which is the offers': an offer that is not
    *   initiator-only may be agreed duplex
    */
  def resource(
      bearer: Bearer[IO],
      protocols: Set[Int],
      offers: Vector[(Int, Handshake.Data)],
      config: Mux.Config,
      suite: Handshake.Suite,
      leios: Set[Int]
  )(using Raise[IO, NetworkError]): Resource[IO, ToolConnection] =
    for
      mux <- Mux.handshakeResource(
        bearer,
        protocols ++ leios + Protocols.Handshake,
        config.copy(duplex = offers.exists((_, data) => !data.initiatorOnly))
      )
      agreed <- Resource.eval(
        mux.channel(Protocols.Handshake).flatMap(HandshakeClient.run(_, offers, suite = suite))
      )
      connection = ToolConnection(mux, agreed)
      installed = connection.leios match
        case Leios.Present => protocols ++ leios
        case Leios.Absent  => protocols -- leios
      // the agreed mode is the lesser of the two sides' (`acceptableVersion`, ouroboros-network
      // b658ab88 `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:134-149`), and an
      // outbound connection agreed unidirectional registers no responder direction
      // (`ouroboros-network/framework/lib/Ouroboros/Network/Mux.hs:319-327`)
      _ <- Resource.eval(
        mux.installApplication(
          installed,
          if agreed.data.initiatorOnly then Set.empty else installed
        )
      )
    yield connection
