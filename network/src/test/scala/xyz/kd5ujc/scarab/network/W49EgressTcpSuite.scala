// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.{Async, Deferred, IO, Ref, Resource}
import cats.effect.std.Mutex
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.Chunk
import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket, StandardSocketOptions}
import java.nio.ByteBuffer
import java.nio.channels.{SelectionKey, Selector, SocketChannel}
import scala.annotation.tailrec
import scala.concurrent.duration.*
import scala.util.Using
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.egress.{EgressGrants, EgressLane, W49EgressBudget}
import xyz.kd5ujc.scarab.network.selection.DiffusionMode
import xyz.kd5ujc.scarab.protocol.Mux as WireMux

/** Physical loopback sockets exercise the scheduled Mux's OP_WRITE gate. A peer with a full receive
  * window must yield outbound grants to a draining peer sharing its budget.
  */
class W49EgressTcpSuite extends FailsOnUncaught:
  private val protocol = 2
  private val payload = Bytes(Vector[Byte](1, 2, 3, 4))
  private val timeout = 8.seconds
  private val loopback = InetAddress.getByAddress(Array[Byte](127, 0, 0, 1))

  private def listener: Resource[IO, ServerSocket] =
    Resource.fromAutoCloseable(IO.blocking(new ServerSocket())).evalTap { server =>
      IO.blocking {
        server.setReceiveBufferSize(2048)
        server.bind(new InetSocketAddress(loopback, 0))
        server.setSoTimeout(timeout.toMillis.toInt)
      }
    }

  private def accept(server: ServerSocket): Resource[IO, Socket] =
    Resource.fromAutoCloseable(IO.blocking(server.accept())).evalTap { peer =>
      IO.blocking {
        peer.setTcpNoDelay(true)
        peer.setSoTimeout(timeout.toMillis.toInt)
      }
    }

  // Normal outbound TcpSockets entry point, for a peer that continues to read.
  private def draining: Resource[IO, (Bearer[IO], Socket)] = for
    server <- listener
    port = Port.fromInt(server.getLocalPort).getOrElse(fail("invalid bound port"))
    plan = OutboundPlan.of(
      SocketAddress[IpAddress](ip"127.0.0.1", port),
      NodeAddresses.none,
      DiffusionMode.InitiatorOnly
    )
    client <- TcpSockets
      .connect[IO](plan, timeout)
      .evalMap(r => IO(r.fold(e => fail(e.show), identity)))
    peer <- accept(server)
  yield (client.bearer, peer)

  private def writable(channel: SocketChannel): Boolean = Using.resource(Selector.open()) {
    selector =>
      val _ = channel.register(selector, SelectionKey.OP_WRITE)
      selector.selectNow() > 0
  }

  /** Fill the send/receive windows before starting the mux. After each would-block result the peer
    * sends a byte back: its packet carries the latest cumulative ACK. Stop when that round trip
    * still leaves no space to write and the kernel's OP_WRITE probe agrees.
    */
  private def fill(channel: SocketChannel, peer: Socket): IO[Int] = IO.blocking {
    val block = ByteBuffer.allocate(16384)
    @tailrec def writeAvailable(total: Int): Int =
      if total >= 8 * 1024 * 1024 then fail("test socket did not exert backpressure")
      val _ = block.clear()
      val wrote = channel.write(block)
      if wrote == 0 then total else writeAvailable(total + wrote)
    @tailrec def round(total: Int, attempts: Int): Int =
      if attempts == 0 then fail("test socket did not keep a closed receive window")
      val _ = channel.configureBlocking(false)
      val count = writeAvailable(total)
      val _ = channel.configureBlocking(true)
      peer.getOutputStream.write(7)
      assertEquals(channel.socket().getInputStream.read(), 7)
      val _ = channel.configureBlocking(false)
      if total > 0 && count == total && !writable(channel) then count
      else round(count, attempts - 1)
    val count = round(0, 64)
    val _ = channel.configureBlocking(true)
    count
  }

  /** The sender descriptor is exposed only in this fixture to set a small send buffer and probe
    * OP_WRITE independently. Both the eventual gate and frame writer are the production selectable
    * transport installed by TcpSockets.
    */
  private def congested(entered: Deferred[IO, Boolean]): Resource[IO, (Bearer[IO], Socket, Int)] =
    for
      server <- listener
      channel <- Resource.fromAutoCloseable(IO.blocking(SocketChannel.open()))
      _ <- Resource.eval(IO.blocking {
        val _ = channel.setOption(StandardSocketOptions.SO_SNDBUF, Integer.valueOf(2048))
        val _ = channel.setOption(StandardSocketOptions.TCP_NODELAY, Boolean.box(true))
        val _ = channel.connect(server.getLocalSocketAddress)
        channel.socket().setSoTimeout(timeout.toMillis.toInt)
      })
      peer <- accept(server)
      padding <- Resource.eval(fill(channel, peer))
      mutex <- Resource.eval(Mutex[IO])
    yield
      val plain = LocalSockets.stream(channel, mutex)
      val bearer = new Bearer[IO]:
        def reads = plain.reads
        def write(bytes: Chunk[Byte]) = plain.write(bytes)
        def close = plain.close
        override def writableTransport(using f: Async[IO]): Resource[IO, (Bearer[IO], IO[Unit])] =
          SelectableTcpBearer.resource(channel, mutex).map { (stream, gate) =>
            stream -> (IO.blocking(writable(channel)).flatMap(entered.complete).void *> gate)
          }
      (bearer, peer, padding)

  private def readFrame(peer: Socket): IO[WireMux.Sdu] = IO.blocking {
    val raw = peer.getInputStream.readNBytes(WireMux.HeaderBytes + payload.size)
    WireMux.decode(Bytes.fromArray(raw)).fold(e => fail(e.toString), identity)
  }

  private def policy(handle: EgressGrants[IO]): Mux.Scheduling[IO] =
    Mux.Scheduling(handle, (_, _) => EgressLane.Scheduled, sliceEnabled = false)

  test(
    "kernel backpressure leaves all grants available to a draining connection until the stalled peer reads"
  ) {
    Peers
      .typed {
        for
          budget <- W49EgressBudget.create[IO](W49EgressBudget.Config(65536, 1024, None, 0, 0))
          entered <- Deferred[IO, Boolean]
          grants <- Ref.of[IO, Vector[W49EgressBudget.GrantEvent]](Vector.empty)
          handle = budget.register(
            _ => IO.pure(1),
            (_, _, _) => IO.unit,
            e => grants.update(_ :+ e)
          )
          connections = for
            blocked <- congested(entered)
            flowing <- draining
            first <- handle
            second <- handle
            slow <- Mux.resource(blocked._1, Set(protocol), scheduling = Some(policy(first)))
            fast <- Mux.resource(flowing._1, Set(protocol), scheduling = Some(policy(second)))
          yield (blocked, flowing, slow, fast)
          _ <- connections.use { (blocked, flowing, slow, fast) =>
            for
              stalled <- slow.channel(protocol)
              healthy <- fast.channel(protocol)
              _ <- stalled.send(payload)
              available <- entered.get.timeout(timeout)
              empty <- grants.get
              _ <- healthy.send(payload) *> healthy.flush
              frame <- readFrame(flowing._2)
              during <- grants.get
              _ <- IO {
                assert(!available, "OP_WRITE was ready on the stalled sender")
                assertEquals(empty, Vector.empty)
                assertEquals((frame.protocol, frame.payload), (protocol, payload))
                assertEquals(
                  during.map(e => (e.bearer, e.bytes)),
                  Vector((1L, WireMux.HeaderBytes + payload.size))
                )
              }
              _ <- IO.blocking(blocked._2.getInputStream.skipNBytes(blocked._3.toLong))
              _ <- stalled.flush
              recovered <- readFrame(blocked._2)
              after <- grants.get
            yield
              assertEquals((recovered.protocol, recovered.payload), (protocol, payload))
              assertEquals(after.map(_.bearer), Vector(1L, 0L))
          }
        yield ()
      }
      .timeout(20.seconds)
      .map(outcome => assertEquals(outcome, Right(())))
  }

  test("the unscheduled TCP mux writes normal frames without selecting the W49 transport") {
    // one SDU a write, and batches
    List(None, Some(Mux.Unscheduled[IO](Duration.Zero))).traverse_(unselected)
  }

  private def unselected(policy: Option[Mux.BatchPolicy[IO]]): IO[Unit] =
    Peers
      .typed {
        draining.use { (tcp, peer) =>
          val legacy = new Bearer[IO]:
            def reads = tcp.reads
            def write(bytes: Chunk[Byte]) = tcp.write(bytes)
            def close = tcp.close
            override def writableTransport(using Async[IO]): Resource[IO, (Bearer[IO], IO[Unit])] =
              Resource.eval(IO(fail(s"$policy selected the W49 transport")))
          Mux.resource(legacy, Set(protocol), scheduling = policy).use { mux =>
            for
              lane <- mux.channel(protocol)
              _ <- lane.send(payload) *> lane.flush
              result <- readFrame(peer)
            yield assertEquals((result.protocol, result.payload), (protocol, payload))
          }
        }
      }
      .timeout(timeout)
      .map(outcome => assertEquals(outcome, Right(())))
