// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.syntax.all.*
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import scala.concurrent.duration.{Duration, FiniteDuration}
import fs2.{Chunk, Stream}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.egress.{EgressGrants, EgressLane}
import xyz.kd5ujc.scarab.protocol.ChainSync.DecodeResult
import xyz.kd5ujc.scarab.protocol.Mux as WireMux
import xyz.kd5ujc.scarab.protocol.{Handshake, LocalTxSubmission, ReferenceBuild}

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

  /** A mux of `role` on protocol 2 that counts, its handshake agreed unless `started` is false, its
    * peer's raw end, and what it counted once it ended; in virtual time, as a peer's close waits a
    * second for the mini-protocols to finish.
    */
  private def counting(
      role: Mux.Role,
      config: Mux.Config = Mux.Config(ingress = release11_2),
      started: Boolean = true
  )(
      body: (Mux[IO], Bearer[IO]) => Handle[IO, NetworkError] ?=> IO[Unit]
  ): IO[Failures] =
    counted(role, config, started)(body).map(_.failures)

  /** What [[counting]] counted, the bytes with the failures; the mux writes as `scheduling` has it,
    * to a bearer that holds `capacity` writes the peer has not read.
    */
  private def counted(
      role: Mux.Role,
      config: Mux.Config = Mux.Config(ingress = release11_2),
      started: Boolean = true,
      scheduling: Option[Mux.BatchPolicy[IO]] = None,
      capacity: Int = 64
  )(
      body: (Mux[IO], Bearer[IO]) => Handle[IO, NetworkError] ?=> IO[Unit]
  ): IO[MuxCounters.Counts] =
    TestControl.executeEmbed(MuxCounters.make[IO].flatMap { counters =>
      typed {
        Bearer.inMemory[IO](capacity).flatMap { (ours, raw) =>
          Mux
            .resource(
              ours,
              Set(2),
              config.copy(role = role),
              scheduling = scheduling,
              counters = Some(counters)
            )
            .use(mux => mux.applicationStarted.whenA(started) *> body(mux, raw) *> mux.closed.void)
        }
      }.flatMap(result => IO(assertEquals(result, Right(())))) *> counters.snapshot
    })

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

  test(
    "a client that sends its last message and closes is not counted once its responder finishes"
  ):
    counting(Mux.Role.Responder) { (mux, raw) =>
      for
        channel <- mux.channel(2)
        _ <- raw.write(sdu(2, WireMux.Direction.Initiator))
        _ <- raw.close
        _ <- channel.recvPrefix(5)(exactly(5))
        _ <- mux.finishResponder(2)
      yield ()
    }.map(assertEquals(_, Failures.none))

  test("a responder started by another's byte runs, so a close then is counted"):
    counting(Mux.Role.Responder) { (mux, raw) =>
      mux.channel(2) *> mux.responderStarted(2) *> raw.close
    }.map(assertEquals(_, Failures.none.counted(Failure.PeerClosed)))

  test("a mux whose own handshake has not agreed counts nothing"):
    counting(Mux.Role.Responder, started = false) { (_, raw) =>
      raw.write(sdu(9, WireMux.Direction.Initiator))
    }.map(assertEquals(_, Failures.none))

  test("a later end waits for the first to be counted and published"):
    Deferred[IO, Unit].flatMap { gate =>
      Deferred[IO, Unit].flatMap { entered =>
        val held = new MuxCounters[IO]:
          def count(failure: Failure) = entered.complete(()) *> gate.get
          def failures = IO.pure(Failures.none)
          def snapshot = IO.pure(MuxCounters.Counts(Failures.none, Map.empty, Map.empty))
          def cells = Resource.pure(new MuxCounters.Cells[IO]:
            def sent(key: MuxCounters.Key, bytes: Long) = IO.unit
            def received(key: MuxCounters.Key, bytes: Long) = IO.unit)
        val own = NetworkError.Timeout(2, "StIdle")
        val program = typed {
          Bearer.inMemory[IO]().flatMap { (ours, _) =>
            Mux
              .resource(ours, Set(2), Mux.Config(ingress = release11_2), counters = Some(held))
              .use { mux =>
                for
                  _ <- mux.applicationStarted
                  _ <- mux.miniProtocolFailed(2, Mux.Role.Initiator, own).start
                  _ <- entered.get
                  _ <- mux.abort(transport)
                  seen <- mux.failure
                yield seen
              }
          }
        }
        for
          control <- TestControl.execute(program)
          _ <- control.tick
          before <- control.results
          _ <- gate.complete(())
          _ <- control.tick
          after <- control.results
        yield
          assertEquals(before, None)
          after match
            case Some(Outcome.Succeeded(seen)) => assertEquals(seen, Right(Some(own)))
            case other => fail(s"the program did not end with a value: $other")
      }
    }

  /** A responder on protocol 2, counting in `counters`, that has taken a byte, and its peer gone;
    * then, once `go` is completed, `after`; the connection's failure, read after the use.
    */
  private def inGrace(counters: MuxCounters[IO], go: Deferred[IO, Unit])(
      after: Mux[IO] => IO[Unit]
  ): IO[Either[NetworkError, Option[NetworkError]]] =
    typed {
      Bearer.inMemory[IO]().flatMap { (ours, raw) =>
        val config = Mux.Config(ingress = release11_2, role = Mux.Role.Responder)
        Mux.resource(ours, Set(2), config, counters = Some(counters)).use { mux =>
          for
            _ <- mux.applicationStarted
            channel <- mux.channel(2)
            _ <- raw.write(sdu(2, WireMux.Direction.Initiator))
            _ <- channel.recvPrefix(5)(exactly(5))
            _ <- raw.close
            _ <- go.get
            _ <- after(mux)
            seen <- mux.failure
          yield seen
        }
      }
    }

  test("a responder's failure within the second a peer's close waits is counted, not the close"):
    val own = NetworkError.Timeout(2, "StIdle")
    for
      counters <- MuxCounters.make[IO]
      go <- Deferred[IO, Unit]
      control <- TestControl.execute(
        inGrace(counters, go)(_.miniProtocolFailed(2, Mux.Role.Responder, own))
      )
      // the reader has read the close and waits for the responder, which runs
      _ <- control.tick
      _ <- go.complete(())
      _ <- control.tick
      ended <- control.results
      counted <- counters.failures
    yield
      ended match
        case Some(Outcome.Succeeded(seen)) => assertEquals(seen, Right(Some(own)))
        case other                         => fail(s"the program did not end with a value: $other")
      assertEquals(counted, Failures.none.counted(Failure.MiniProtocol(2, Mux.Role.Responder)))

  test("a connection released while a peer's close waits is released at once, counting nothing"):
    for
      counters <- MuxCounters.make[IO]
      go <- Deferred[IO, Unit]
      control <- TestControl.execute(inGrace(counters, go)(_ => IO.unit))
      _ <- control.tick
      _ <- go.complete(())
      _ <- control.tick
      ended <- control.results
      counted <- counters.failures
    yield
      assert(ended.isDefined, "the release waited for the second to pass")
      assertEquals(counted, Failures.none)

  test("a local client's first data after the handshake is counted, the handshake agreed first"):
    val magic = 42L
    for
      counters <- MuxCounters.make[IO]
      ended <- typed {
        Bearer.inMemory[IO]().flatMap { (clientEnd, serverEnd) =>
          val server = Handle
            .allow[NetworkError](
              NodeToClientServer
                .acceptBackend[IO, Nothing](
                  serverEnd,
                  magic,
                  _ => IO.pure(LocalTxSubmissionServer.Response.Accepted),
                  LocalTxSubmission.TxReader.whole,
                  stateQuery = None,
                  openMux = NodeToClientServer.MuxFactory.counted[IO](counters)
                )
                .void
            )
            .rescue(_ => IO.unit)
          server.background.use { joined =>
            Mux.resource(clientEnd, Set(Protocols.Handshake, 99), Mux.Config()).use { mux =>
              for
                hs <- mux.channel(Protocols.Handshake)
                _ <- HandshakeClient.run(
                  hs,
                  Vector(23 -> Handshake.Data(magic)),
                  suite = Handshake.Suite.NodeToClient
                )
                unknown <- mux.channel(99)
                _ <- unknown.send(input) *> unknown.flush
                _ <- joined
              yield ()
            }
          }
        }
      }
      counted <- counters.snapshot
    yield
      assertEquals(ended, Right(()))
      assertEquals(counted.failures, Failures.none.counted(Failure.ProtocolError))
      // the handshake's bytes, sent and read once the connection counts, are not among them
      assertEquals(counted.sent.keySet ++ counted.received.keySet, Set.empty[MuxCounters.Key])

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

  /** A responder that reads the peer's SDU and answers with three bytes, which the peer reads,
    * before the peer closes.
    */
  private def answered(mux: Mux[IO], raw: Bearer[IO])(using Handle[IO, NetworkError]): IO[Unit] =
    for
      channel <- mux.channel(2)
      _ <- raw.write(sdu(2, WireMux.Direction.Initiator))
      _ <- channel.recvPrefix(5)(exactly(5))
      _ <- channel.send(Bytes(Vector[Byte](1, 2, 3))) *> channel.flush
      _ <- raw.reads.take(WireMux.HeaderBytes.toLong + 3).compile.drain
      _ <- raw.close
    yield ()

  private val responder2 = (2, Mux.Role.Responder)

  /** `counters` whose cells, when they count sent bytes, first say so (`holding`) and then wait for
    * `gate`.
    */
  private def gated(
      counters: MuxCounters[IO],
      holding: Deferred[IO, Unit],
      gate: Deferred[IO, Unit]
  ): MuxCounters[IO] =
    new MuxCounters[IO]:
      def count(failure: Failure) = counters.count(failure)
      def failures = counters.failures
      def snapshot = counters.snapshot
      def cells = counters.cells.map(cell =>
        new MuxCounters.Cells[IO]:
          def sent(key: MuxCounters.Key, bytes: Long) =
            holding.complete(()) *> gate.get *> cell.sent(key, bytes)
          def received(key: MuxCounters.Key, bytes: Long) = cell.received(key, bytes)
      )

  List(
    "one SDU at a time" -> None,
    "in batches" -> Some(Mux.Unscheduled[IO](Duration.Zero))
  ).foreach { (writing, scheduling) =>
    test(
      s"a mux's bytes are counted by mini-protocol and side, headers included, writing $writing"
    ):
      counted(Mux.Role.Responder, scheduling = scheduling)(answered).map { counts =>
        assertEquals(counts.sent, Map(responder2 -> (WireMux.HeaderBytes + 3L)))
        assertEquals(counts.received, Map(responder2 -> (WireMux.HeaderBytes + 5L)))
      }

    test(s"a write that times out is not counted, the one before it is, writing $writing"):
      // the peer reads nothing: the first write fills the bearer, the second waits out its timeout
      counted(Mux.Role.Responder, scheduling = scheduling, capacity = 1) { (mux, _) =>
        for
          channel <- mux.channel(2)
          _ <- channel.send(Bytes(Vector[Byte](1, 2, 3))) *> channel.flush
          _ <- channel.send(Bytes(Vector[Byte](4, 5, 6, 7)))
        yield ()
      }.map { counts =>
        assertEquals(counts.sent, Map(responder2 -> (WireMux.HeaderBytes + 3L)))
        assertEquals(counts.failures, Failures.none.counted(Failure.WriteTimeout))
      }

    test(s"a write's bytes are counted though its mux is released as they are, writing $writing"):
      Settled
        .timed { settle =>
          for
            counters <- MuxCounters.make[IO]
            holding <- Deferred[IO, Unit]
            gate <- Deferred[IO, Unit]
            released <- typed {
              Bearer.inMemory[IO]().flatMap { (ours, _) =>
                Mux
                  .resource(
                    ours,
                    Set(2),
                    Mux.Config(ingress = release11_2, role = Mux.Role.Responder),
                    scheduling = scheduling,
                    counters = Some(gated(counters, holding, gate))
                  )
                  .allocated
                  .flatMap { (mux, unreleased) =>
                    // released once whatever happens, the gate opened first so that a write held
                    // under the mask can end
                    unreleased.memoize.flatMap(release =>
                      (for
                        _ <- mux.applicationStarted
                        channel <- mux.channel(2)
                        _ <- channel.send(Bytes(Vector[Byte](1, 2, 3)))
                        _ <- holding.get
                        releasing <- release.start
                        // the release has done all it can while the write's count is held
                        _ <- settle
                        _ <- gate.complete(())
                        _ <- releasing.joinWithNever
                      yield ()).guarantee(gate.complete(()).void *> release)
                    )
                  }
              }
            }
            counts <- counters.snapshot
          yield (released, counts)
        }
        .map { (released, counts) =>
          assertEquals(released, Right(()))
          assertEquals(counts.sent, Map(responder2 -> (WireMux.HeaderBytes + 3L)))
        }
  }

  test("a connection's bytes are not counted before its handshake agrees"):
    counted(Mux.Role.Responder, started = false)(answered).map { counts =>
      assertEquals(counts.sent, Map.empty)
      assertEquals(counts.received, Map.empty)
    }

  test("an SDU over the ingress limit is not counted as read"):
    val small = Mux.Config(ingress =
      IngressLimits.Ingress(
        (_, _) => 3L,
        IngressLimits.Accounting.Payload,
        IngressLimits.IdleInitiator.Refused
      )
    )
    counted(Mux.Role.Responder, small) { (_, raw) =>
      raw.write(sdu(2, WireMux.Direction.Initiator))
    }.map(counts => assertEquals(counts.received, Map.empty))

  test("the scheduled writer counts a batch by mini-protocol, and not its raw handshake"):
    def bytes(n: Int) = Bytes(Vector.fill(n)(1.toByte))
    for
      counters <- MuxCounters.make[IO]
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      writes <- Ref.of[IO, Vector[Int]](Vector.empty)
      // the application's first write is held, so that what both mini-protocols then send is one batch
      grants = new EgressGrants[IO]:
        def beforeWrite(
            lane: EgressLane,
            size: Int,
            protocols: Map[Int, Int],
            waited: FiniteDuration,
            wrote: FiniteDuration
        ) = entered.complete(()) *> release.get
        def afterWrite(lane: EgressLane, size: Int, completed: FiniteDuration) = IO.unit
      bearer = new Bearer[IO]:
        def reads =
          Stream.chunk(sdu(Protocols.Handshake, WireMux.Direction.Responder)) ++ Stream.never[IO]
        def close = IO.unit
        def write(written: Chunk[Byte]) = writes.update(_ :+ written.size)
      // an SDU of 5 bytes, so that the second message of protocol 2 takes two of the batch
      ended <- TestControl.executeEmbed(typed {
        Mux
          .handshakeResource(
            bearer,
            Set(Protocols.Handshake, 2, 3),
            Mux.Config(ingress = release11_2, sduSize = 5),
            scheduling = Some(
              Mux.Scheduling(grants, (_, _) => EgressLane.Scheduled, sliceEnabled = false)
            ),
            counters = Some(counters)
          )
          .use { mux =>
            for
              handshake <- mux.channel(Protocols.Handshake)
              _ <- handshake.send(bytes(5)) *> handshake.recvPrefix(5)(exactly(5))
              _ <- mux.installApplication(Set(2, 3), Set.empty)
              two <- mux.channel(2)
              three <- mux.channel(3)
              _ <- two.send(bytes(1)) *> entered.get
              _ <- two.send(bytes(6)) *> three.send(bytes(4))
              _ <- release.complete(())
              _ <- two.flush *> three.flush
            yield ()
          }
      })
      written <- writes.get
      counts <- counters.snapshot
    yield
      val header = WireMux.HeaderBytes
      assertEquals(ended, Right(()))
      assertEquals(written, Vector(header + 5, header + 1, 3 * header + 6 + 4))
      assertEquals(
        counts.sent,
        Map(
          (2, Mux.Role.Initiator) -> (3L * header + 1 + 6),
          (3, Mux.Role.Initiator) -> (header + 4L)
        )
      )
      assertEquals(counts.received, Map.empty)

  test("a mux's bytes are counted once, while it runs and after it ends, and the sets' sum grows"):
    for
      counters <- MuxCounters.make[IO]
      read <- counters.cells.use { first =>
        counters.cells
          .use { second =>
            first.sent(responder2, 10L) *> second.sent(responder2, 5L) *>
              second.received((3, Mux.Role.Initiator), 7L) *> counters.snapshot
          }
          .flatMap(running => counters.snapshot.map(running -> _))
      }
      (running, oneEnded) = read
      ended <- counters.snapshot
    yield
      assertEquals(running.sent, Map(responder2 -> 15L))
      assertEquals(running.received, Map((3, Mux.Role.Initiator) -> 7L))
      assertEquals(oneEnded, running)
      assertEquals(ended, running)
      assertEquals((ended.bytesSent, ended.bytesReceived), (15L, 7L))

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
