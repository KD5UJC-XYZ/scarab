// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.IO
import cats.effect.testkit.TestControl
import fs2.{Chunk, Stream}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Handshake, Mux as WireMux}

import Peers.typed

/** [[LeiosProbe]] 's run over a connection, under the Leios build's limits. */
class LeiosProbeSuite extends FailsOnUncaught:
  private val suite = Handshake.Suite.LeiosNodeToNode
  // the first version with the Leios mini-protocols (`versionHasLeios`)
  private val offers = Vector(16 -> Handshake.Data(42L, initiatorOnly = true))

  /** `payload` on `protocol` as the peer, the responder, sends it. */
  private def sdu(protocol: Int, payload: Bytes): Chunk[Byte] =
    WireMux
      .encode(WireMux.Sdu(0, protocol, WireMux.Direction.Responder, payload))
      .fold(error => fail(error.message), b => Chunk.array(b.toArray))

  /** The SDUs the probe writes to `raw`, as they come. */
  private def sent(raw: Bearer[IO]): Stream[IO, WireMux.Sdu] =
    val decoder = WireMux.Decoder.create().fold(error => fail(error.message), identity)
    raw.reads.chunks
      .mapAccumulate(decoder)((d, chunk) =>
        d.feed(Bytes(chunk.toVector)).fold(error => fail(error.message), identity)
      )
      .flatMap((_, sdus) => Stream.emits(sdus))

  test(
    "a ping-only run takes no Leios channel, so a reply on one ends it as an unexpected ingress"
  ) {
    val accepted = Handshake
      .clientStart(suite, offers)
      .flatMap((_, proposal) => Handshake.responder(suite, offers, proposal))
      .flatMap((answer, _) => Handshake.encode(suite, answer))
      .fold(e => fail(e.message), identity)
    val run = typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        // the peer accepts, and once the probe's first ping has come replies on LeiosNotify, whose
        // client a ping-only run never starts
        val peer = raw.write(sdu(Protocols.Handshake, accepted)) *>
          sent(raw).find(_.protocol == Protocols.KeepAlive).compile.drain *>
          raw.write(sdu(Protocols.LeiosNotify, Bytes(Vector(0.toByte))))
        peer.background.surround(
          ToolConnection
            .resource(ours, LeiosProbe.protocols, offers, LeiosProbe.leios, suite)
            .use(LeiosProbe.session(_, 1.hour, pingOnly = true, (_, _, _) => IO.unit))
        )
      }
    }
    TestControl
      .executeEmbed(run)
      .map(ended =>
        assertEquals(
          ended.map(_ => ()),
          Left(NetworkError.UnexpectedIngress(Protocols.LeiosNotify))
        )
      )
  }
