// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.IO
import cats.mtl.Handle
import fs2.Chunk
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.ChainSync.DecodeResult
import xyz.kd5ujc.scarab.protocol.Mux as WireMux
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

import Peers.*

/** The node-wide counters of the muxes ([[MuxCounters]]): what each end counts as, once per mux, as
  * the reference's monitor counts it (`Network/Mux.hs` 540-665 at f4bf3dd0), and only once it is
  * counted is the end seen.
  */
class MuxCountersSuite extends FailsOnUncaught:
  import MuxCounters.{End, Failure, Failures}

  private val closedByPeer = NetworkError.BearerClosed(NetworkError.Closure.PeerClosed)
  private val transport =
    NetworkError.BearerClosed(NetworkError.Closure.Transport("read", new java.io.IOException()))

  test("a reader's end counts by its cause, a peer's close only while a mini-protocol runs"):
    val cases = List(
      (closedByPeer, true) -> Some(Failure.PeerClosed),
      (closedByPeer, false) -> None,
      (NetworkError.Framing(WireMux.Error.TruncatedHeader(3)), true) -> Some(Failure.PeerClosed),
      (NetworkError.Framing(WireMux.Error.TruncatedPayload(10, 4)), false) -> None,
      (transport, false) -> Some(Failure.ReadError),
      (NetworkError.SduTimeout(NetworkError.SduOperation.Read), false) -> Some(Failure.ReadTimeout),
      (NetworkError.IngressLimit(2, 100L), false) -> Some(Failure.Overrun),
      (NetworkError.UnexpectedIngress(2), false) -> Some(Failure.ProtocolError),
      (NetworkError.BearerClosed(NetworkError.Closure.Aborted), true) -> None
    )
    cases.foreach { case ((error, running), expected) =>
      assertEquals(MuxCounters.classify(End.Reader(error), running), expected, error)
    }

  test("a writer's end counts by its cause, whether or not a mini-protocol runs"):
    List(true, false).foreach { running =>
      assertEquals(
        MuxCounters.classify(End.Writer(closedByPeer), running),
        Some(Failure.PeerClosed)
      )
      assertEquals(MuxCounters.classify(End.Writer(transport), running), Some(Failure.WriteError))
      assertEquals(
        MuxCounters.classify(
          End.Writer(NetworkError.SduTimeout(NetworkError.SduOperation.Write)),
          running
        ),
        Some(Failure.WriteTimeout)
      )
    }

  test("a mini-protocol's own failure counts under it, the mux's own and an unexpected SDU not"):
    val own = NetworkError.Timeout(Protocols.ChainSync, "StIdle")
    assertEquals(
      MuxCounters.classify(End.MiniProtocol(Protocols.ChainSync, Mux.Role.Initiator, own), false),
      Some(Failure.MiniProtocol(Protocols.ChainSync, Mux.Role.Initiator))
    )
    assertEquals(
      MuxCounters
        .classify(End.MiniProtocol(2, Mux.Role.Responder, NetworkError.UnexpectedIngress(2)), true),
      Some(Failure.ProtocolError)
    )
    assertEquals(
      MuxCounters.classify(End.MiniProtocol(2, Mux.Role.Initiator, closedByPeer), true),
      None
    )

  test("an end the owner chose, or a refused installation, counts nothing"):
    List(true, false).foreach { running =>
      assertEquals(MuxCounters.classify(End.Released(transport), running), None)
      assertEquals(
        MuxCounters.classify(End.Refused(NetworkError.UnexpectedIngress(2)), running),
        None
      )
    }

  private def exactly(n: Int)(bytes: Bytes): DecodeResult[Bytes] =
    if bytes.size >= n then DecodeResult.Decoded(Bytes(bytes.value.take(n)), n)
    else DecodeResult.NeedMore

  private val input = Bytes(Vector.fill(5)(1.toByte))

  private def sdu(
      protocol: Int,
      direction: WireMux.Direction,
      payload: Bytes = input
  ): Chunk[Byte] =
    WireMux
      .encode(WireMux.Sdu(0, protocol, direction, payload))
      .fold(error => fail(error.message), bytes => Chunk.array(bytes.toArray))

  private val release11_2 = IngressLimits.nodeToNode(ReferenceBuild.Release11_2)

  /** A mux of `role` on protocol 2 that counts, its peer's raw end, and what it counted once it
    * ended.
    */
  private def counting(role: Mux.Role, config: Mux.Config = Mux.Config(ingress = release11_2))(
      body: (Mux[IO], Bearer[IO]) => Handle[IO, NetworkError] ?=> IO[Unit]
  ): IO[Failures] =
    MuxCounters.make[IO].flatMap { counters =>
      typed {
        Bearer.inMemory[IO]().flatMap { (ours, raw) =>
          Mux
            .resource(ours, Set(2), config.copy(role = role), counters = Some(counters))
            .use(mux => body(mux, raw) *> mux.closed.void)
        }
      }.flatMap(result => IO(assertEquals(result, Right(())))) *> counters.failures
    }

  test("a peer that closes while our responder runs is counted, once"):
    counting(Mux.Role.Responder) { (mux, raw) =>
      for
        channel <- mux.channel(2)
        _ <- raw.write(sdu(2, WireMux.Direction.Initiator))
        _ <- channel.recvPrefix(5)(exactly(5))
        _ <- raw.close
        _ <- mux.closed
        _ <- mux.abort(transport)
      yield ()
    }.map(assertEquals(_, Failures.none.counted(Failure.PeerClosed)))

  test("a peer that closes with nothing running is not counted"):
    counting(Mux.Role.Responder)((_, raw) => raw.close).map(assertEquals(_, Failures.none))

  test("a peer that closes while our initiator runs is counted"):
    counting(Mux.Role.Initiator) { (mux, raw) =>
      mux.channel(2) *> raw.close
    }.map(assertEquals(_, Failures.none.counted(Failure.PeerClosed)))

  test("an SDU cut short while a mini-protocol runs is the peer's close"):
    counting(Mux.Role.Responder) { (mux, raw) =>
      for
        channel <- mux.channel(2)
        _ <- raw.write(sdu(2, WireMux.Direction.Initiator))
        _ <- channel.recvPrefix(5)(exactly(5))
        _ <- raw.write(sdu(2, WireMux.Direction.Initiator).take(WireMux.HeaderBytes + 2))
        _ <- raw.close
      yield ()
    }.map(assertEquals(_, Failures.none.counted(Failure.PeerClosed)))

  test("an SDU over the ingress limit is an overrun"):
    val small = Mux.Config(ingress =
      IngressLimits.Ingress(
        (_, _) => 3L,
        IngressLimits.Accounting.Payload,
        IngressLimits.IdleInitiator.Refused
      )
    )
    counting(Mux.Role.Responder, small) { (_, raw) =>
      raw.write(sdu(2, WireMux.Direction.Initiator))
    }.map(assertEquals(_, Failures.none.counted(Failure.Overrun)))

  test("a mini-protocol's failure is counted under it, and the mux's later end is not"):
    val own = NetworkError.Timeout(2, "StIdle")
    counting(Mux.Role.Initiator) { (mux, raw) =>
      mux.channel(2) *> mux.miniProtocolFailed(2, Mux.Role.Initiator, own) *> raw.close
    }.map(assertEquals(_, Failures.none.counted(Failure.MiniProtocol(2, Mux.Role.Initiator))))

  test("a connection its owner lets go is not counted"):
    counting(Mux.Role.Initiator) { (mux, raw) =>
      mux.channel(2) *> mux.abort(transport) *> raw.close
    }.map(assertEquals(_, Failures.none))

  test("a handshake mux counts nothing until its application is installed"):
    MuxCounters
      .make[IO]
      .flatMap { counters =>
        typed {
          Bearer.inMemory[IO]().flatMap { (ours, raw) =>
            Mux
              .handshakeResource(
                ours,
                Set(Protocols.Handshake, 2),
                Mux.Config(ingress = release11_2),
                counters = Some(counters)
              )
              .use(mux =>
                mux.miniProtocolFailed(
                  2,
                  Mux.Role.Initiator,
                  NetworkError.Timeout(2, "StIdle")
                ) *> raw.close *>
                  mux.closed.void
              )
          }
        }.flatMap(result => IO(assertEquals(result, Right(())))) *> counters.failures
      }
      .map(assertEquals(_, Failures.none))
