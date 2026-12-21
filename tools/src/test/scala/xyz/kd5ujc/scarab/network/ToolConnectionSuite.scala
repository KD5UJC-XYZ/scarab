// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.IO
import fs2.Chunk
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Handshake, Mux as WireMux, ReferenceBuild}

import Peers.typed

/** The connection the hand-run tools dial ([[ToolConnection]]), under the Leios build's limits: the
  * handshake is bounded by its codec alone, and the mini-protocols after it by the build.
  */
class ToolConnectionSuite extends FailsOnUncaught:
  private val suite = Handshake.Suite.LeiosNodeToNode
  // the first version with the Leios mini-protocols (`versionHasLeios`)
  private val offers = Vector(16 -> Handshake.Data(42L, initiatorOnly = true))
  private val config = Mux.Config(ingress = IngressLimits.nodeToNode(ReferenceBuild.Leios))

  private def encoded(message: Handshake.Message): Bytes =
    Handshake.encode(suite, message).fold(e => fail(e.message), identity)

  private def refusal(text: String): Handshake.Message =
    Handshake.Message.Refuse(Handshake.Reason.Refused(16, text))

  /** A tool's connection offering `offered` under `muxConfig` to a peer that sends `sdus`, each a
    * protocol, the side of it that sends, and its payload.
    */
  private def dialling[A](offered: Vector[(Int, Handshake.Data)], muxConfig: Mux.Config = config)(
      sdus: (Int, WireMux.Direction, Bytes)*
  )(use: Mux[IO] => IO[A]): IO[Either[NetworkError, A]] =
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val written = sdus.map((protocol, direction, payload) =>
          WireMux
            .encode(WireMux.Sdu(0, protocol, direction, payload))
            .fold(error => fail(error.message), b => Chunk.array(b.toArray))
        )
        raw.write(Chunk.concat(written)) *>
          ToolConnection
            .resource(ours, Set(Protocols.LeiosNotify), offered, muxConfig, suite)
            .use(connection => use(connection.mux))
      }
    }

  /** A tool's connection to a peer that sends `sdus`, each a protocol and its payload, as the
    * responder.
    */
  private def dialled[A](sdus: (Int, Bytes)*)(use: Mux[IO] => IO[A]): IO[Either[NetworkError, A]] =
    dialling(offers)(
      sdus.map((protocol, payload) => (protocol, WireMux.Direction.Responder, payload))*
    )(use)

  test("a refusal of the handshake's 5,760 bytes in one SDU gives the peer's reason") {
    val around = encoded(refusal("a" * 1000)).size - 1000
    val text = "a" * (Handshake.MaxMessageBytes - around)
    val message = encoded(refusal(text))
    assertEquals(message.size, Handshake.MaxMessageBytes)
    dialled(Protocols.Handshake -> message)(_.closed).map(ended =>
      assertEquals(
        ended,
        Left(
          NetworkError.HandshakeRefused(
            NetworkError.HandshakeFailure.Remote(Handshake.Reason.Refused(16, text))
          )
        )
      )
    )
  }

  test("the mini-protocols after the handshake have the limits of the tool's build") {
    // a reply to a LeiosNotify client that is not running, which only the Leios build and 11.2
    // refuse
    val accepted = Handshake
      .clientStart(suite, offers)
      .flatMap((_, proposal) => Handshake.responder(suite, offers, proposal))
      .fold(e => fail(e.message), (answer, _) => encoded(answer))
    dialled(
      Protocols.Handshake -> accepted,
      Protocols.LeiosNotify -> Bytes(Vector(0.toByte))
    )(_.closed).map(ended =>
      assertEquals(ended, Right(NetworkError.UnexpectedIngress(Protocols.LeiosNotify)))
    )
  }

  test(
    "a connection the peer agreed initiator-only has no responder, so its client's SDU ends it"
  ) {
    // offered duplex, agreed initiator-only: the lesser mode (`acceptableVersion`, ouroboros-network
    // b658ab88 `cardano-diffusion/api/lib/Cardano/Network/NodeToNode/Version.hs:134-149`), where no
    // responder direction is registered (`ouroboros-network/framework/lib/Ouroboros/Network/Mux.hs:319-327`)
    val duplex = Vector(16 -> Handshake.Data(42L, initiatorOnly = false))
    val accepted = Handshake
      .clientStart(suite, duplex)
      .flatMap((_, proposal) => Handshake.responder(suite, offers, proposal))
      .fold(e => fail(e.message), (answer, _) => encoded(answer))
    // a LeiosNotify client's request, which only a responder takes
    val request =
      (Protocols.LeiosNotify, WireMux.Direction.Initiator, Bytes(Vector(0x81.toByte, 0.toByte)))
    // asked for a duplex multiplexer too, as `LeiosProbe listen` asked
    dialling(duplex, config.copy(duplex = true))(
      (Protocols.Handshake, WireMux.Direction.Responder, accepted),
      request
    )(mux =>
      typed(mux.channel(Protocols.LeiosNotify, Mux.Role.Responder)).flatMap(responder =>
        responder
          .fold(_ => mux.closed.map(Some(_)), _ => IO.pure(None))
          .map(ended => (responder.isRight, ended))
      )
    ).map(result =>
      assertEquals(
        result,
        Right(
          (
            false,
            Some(
              NetworkError.IllegalTransition(
                Protocols.LeiosNotify,
                NetworkError.RuntimeViolation.WrongModeBit
              )
            )
          )
        )
      )
    )
  }
