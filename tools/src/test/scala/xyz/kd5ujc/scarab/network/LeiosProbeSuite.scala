// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.{Chunk, Stream}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Handshake, LeiosNotify, Mux as WireMux}

import Peers.typed

/** [[LeiosProbe]] 's run over a connection, under the Leios build's limits. */
class LeiosProbeSuite extends FailsOnUncaught:
  private val suite = Handshake.Suite.LeiosNodeToNode
  // the first version with the Leios mini-protocols (`versionHasLeios`)
  private val offers = Vector(16 -> Handshake.Data(42L, initiatorOnly = true))

  /** `payload` on `protocol` as the peer sends it, by default from its responder side. */
  private def sdu(
      protocol: Int,
      payload: Bytes,
      direction: WireMux.Direction = WireMux.Direction.Responder
  ): Chunk[Byte] =
    WireMux
      .encode(WireMux.Sdu(0, protocol, direction, payload))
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
          LeiosProbe
            .connect(ours, offers)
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

  test("a listening run reports at once that the peer agreed initiator-only") {
    val duplex = Vector(16 -> Handshake.Data(42L, initiatorOnly = false))
    val accepted = Handshake
      .clientStart(suite, duplex)
      .flatMap((_, proposal) => Handshake.responder(suite, offers, proposal))
      .flatMap((answer, _) => Handshake.encode(suite, answer))
      .fold(e => fail(e.message), identity)
    val run = typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        raw.write(sdu(Protocols.Handshake, accepted)) *>
          LeiosProbe
            .connect(ours, duplex)
            .use(connection =>
              (IO.monotonic, LeiosProbe.listening(connection, 1.hour), IO.monotonic)
                .mapN((start, heard, end) => (heard, end - start))
            )
      }
    }
    TestControl
      .executeEmbed(run)
      .map(result => assertEquals(result, Right((LeiosProbe.Heard.Declined, Duration.Zero))))
  }

  test("a listening run on a connection agreed duplex hears the peer's LeiosNotify client") {
    val duplex = Vector(16 -> Handshake.Data(42L, initiatorOnly = false))
    val accepted = Handshake
      .clientStart(suite, duplex)
      .flatMap((_, proposal) => Handshake.responder(suite, duplex, proposal))
      .flatMap((answer, _) => Handshake.encode(suite, answer))
      .fold(e => fail(e.message), identity)
    val request =
      LeiosNotify.encode(LeiosNotify.Message.RequestNext).fold(e => fail(e.toString), identity)
    val run = typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val asked = WireMux
          .encode(WireMux.Sdu(0, Protocols.LeiosNotify, WireMux.Direction.Initiator, request))
          .fold(error => fail(error.message), b => Chunk.array(b.toArray))
        raw.write(sdu(Protocols.Handshake, accepted) ++ asked) *>
          LeiosProbe
            .connect(ours, duplex)
            .use(LeiosProbe.listening(_, 1.hour))
      }
    }
    TestControl
      .executeEmbed(run)
      .map(heard =>
        assertEquals(
          heard,
          Right(LeiosProbe.Heard.Received(Observed(LeiosNotify.Message.RequestNext, request)))
        )
      )
  }

  // a peer without experimental protocols agrees 15 at most (`latestReleasedNodeVersion`,
  // ouroboros-consensus ee9649b0
  // `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:357`),
  // a version without the Leios mini-protocols (`versionHasLeios`,
  // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToNode.hs:1693-1695`)
  private val probing = Vector(14, 15, 16, 17)
  private def released(initiatorOnly: Boolean): Bytes =
    val ours = probing.map(_ -> Handshake.Data(42L, initiatorOnly))
    val theirs = Vector(14, 15).map(_ -> Handshake.Data(42L, initiatorOnly))
    Handshake
      .clientStart(suite, ours)
      .flatMap((_, proposal) => Handshake.responder(suite, theirs, proposal))
      .flatMap((answer, _) => Handshake.encode(suite, answer))
      .fold(e => fail(e.message), identity)

  test("only from version 16 has a connection the Leios mini-protocols") {
    assertEquals(
      Vector(14, 15, 16, 17).map(ToolConnection.Leios.at),
      Vector(
        ToolConnection.Leios.Absent,
        ToolConnection.Leios.Absent,
        ToolConnection.Leios.Present,
        ToolConnection.Leios.Present
      )
    )
  }

  test("a run that pulls reports at once that version 15 has no Leios mini-protocols") {
    val run = typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        raw.write(sdu(Protocols.Handshake, released(initiatorOnly = true))) *>
          LeiosProbe
            .connect(ours, probing.map(_ -> Handshake.Data(42L, initiatorOnly = true)))
            .use(connection =>
              (
                IO.monotonic,
                LeiosProbe.session(connection, 1.hour, pingOnly = false, (_, _, _) => IO.unit),
                IO.monotonic
              ).mapN((start, ran, end) => (connection.agreed.version, ran, end - start))
            )
      }
    }
    TestControl
      .executeEmbed(run)
      .map(result => assertEquals(result, Right((15, LeiosProbe.Ran.NoLeios(15), Duration.Zero))))
  }

  // the reference's demultiplexer looks an SDU's protocol up in the negotiated bundle before its
  // direction: a number the bundle lacks is an unknown mini-protocol whichever side sent it, and
  // only a number it has, sent to a side this end does not run, is refused for that side
  // (`demuxer`, ouroboros-network b658ab88 `network-mux/src/Network/Mux/Ingress.hs:126-132`)
  private val strays = Vector(
    (
      Protocols.LeiosNotify,
      WireMux.Direction.Responder,
      NetworkError.RuntimeViolation.UnexpectedProtocol(Protocols.LeiosNotify)
    ),
    (
      Protocols.LeiosNotify,
      WireMux.Direction.Initiator,
      NetworkError.RuntimeViolation.UnexpectedProtocol(Protocols.LeiosNotify)
    ),
    (Protocols.KeepAlive, WireMux.Direction.Initiator, NetworkError.RuntimeViolation.WrongModeBit)
  )

  strays.foreach { (protocol, direction, violation) =>
    test(
      s"a ping-only run at version 15 refuses an SDU on $protocol from the peer's $direction " +
        s"side as $violation"
    ) {
      val run = typed {
        Bearer.inMemory[IO]().flatMap { (ours, raw) =>
          // the peer agrees 15, initiator-only, and once the probe's first ping has come sends
          // on the protocol from that side
          val peer = raw.write(sdu(Protocols.Handshake, released(initiatorOnly = true))) *>
            sent(raw).find(_.protocol == Protocols.KeepAlive).compile.drain *>
            raw.write(sdu(protocol, Bytes(Vector(0.toByte)), direction))
          peer.background.surround(
            LeiosProbe
              .connect(ours, probing.map(_ -> Handshake.Data(42L, initiatorOnly = true)))
              .use(LeiosProbe.session(_, 1.hour, pingOnly = true, (_, _, _) => IO.unit))
          )
        }
      }
      TestControl
        .executeEmbed(run)
        .map(ended =>
          assertEquals(
            ended.map(_ => ()),
            Left(NetworkError.IllegalTransition(protocol, violation))
          )
        )
    }
  }

  test("a listening run reports at once that version 15 has no Leios mini-protocols") {
    val run = typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        raw.write(sdu(Protocols.Handshake, released(initiatorOnly = false))) *>
          LeiosProbe
            .connect(ours, probing.map(_ -> Handshake.Data(42L, initiatorOnly = false)))
            .use(LeiosProbe.listening(_, 1.hour))
      }
    }
    TestControl
      .executeEmbed(run)
      .map(heard => assertEquals(heard, Right(LeiosProbe.Heard.NoLeios(15))))
  }
