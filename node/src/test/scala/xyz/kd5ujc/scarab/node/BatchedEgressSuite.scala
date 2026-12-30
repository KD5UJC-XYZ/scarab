// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.{Chunk, Stream}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.network.{
  Bearer,
  ConnectionError,
  ConnectionManager,
  FailsOnUncaught,
  Mux,
  NetworkError,
  NodeToClientServer
}
import xyz.kd5ujc.scarab.network.Peers.typed
import xyz.kd5ujc.scarab.network.egress.NegotiatedEgress
import xyz.kd5ujc.scarab.protocol.{Mux as WireMux, ReferenceBuild}

/** What the writer of each build's node hands to the socket of a peer that has stopped reading, and
  * once it reads again (`muxer` and `buildBatch`, `network-mux/src/Network/Mux/Egress.hs:182-285`,
  * with the batch of `makeSocketBearer'`, `Network/Mux/Bearer.hs:79-88`, ouroboros-network
  * f4bf3dd0).
  */
class BatchedEgressSuite extends FailsOnUncaught:
  /** `batchSize` of a socket bearer, tested after an SDU is added, and `maxSDUsPerBatch`. */
  private val (batchBytes, batchSdus) = (131072, 100)

  private type Opened = Bearer[IO] => Raise[IO, NetworkError] ?=> Resource[IO, Mux[IO]]

  /** The multiplexer of a node-to-node connection, with the writer `build` 's node gives it where
    * the configuration states no interval.
    */
  private def nodeToNode(build: ReferenceBuild, config: Mux.Config): IO[Opened] =
    for
      manager <- ConnectionManager.create[IO](ConnectionManager.Limits())
      writer <- Handle
        .allow[ConnectionError](
          manager
            .include(SocketAddress[IpAddress](ip"127.0.0.1", port"3001"), None)
            .use(connection =>
              W49NodeEgress
                .writers[IO](build.egress, Duration.Zero, None)
                .traverse(of => NegotiatedEgress.prepare(of(connection)))
            )
        )
        .rescue(error => IO(fail(error.toString)))
    yield bearer => Mux.resource(bearer, Set(2, 3), config, writer.map(_.scheduling))

  private def frames(bytes: Bytes): Vector[WireMux.Sdu] =
    Vector.unfold(bytes)(rest =>
      Option.unless(rest.isEmpty) {
        val header = rest.take(WireMux.HeaderBytes).toArray
        val size = header.length + ((header(6) & 0xff) << 8 | (header(7) & 0xff))
        val sdu = WireMux.decode(rest.take(size)).fold(e => fail(e.message), identity)
        sdu -> rest.drop(size)
      }
    )

  /** The writes, each as its SDUs: one byte is sent on protocol 3 and the peer does not read it
    * until `sends` are queued.
    */
  private def writesToStalled(open: Opened)(sends: (Int, Bytes)*): IO[Vector[Vector[WireMux.Sdu]]] =
    TestControl.executeEmbed(
      for
        stalled <- Deferred[IO, Unit]
        reading <- Deferred[IO, Unit]
        written <- Ref.of[IO, Vector[Bytes]](Vector.empty)
        bearer = new Bearer[IO]:
          def reads = Stream.never[IO]
          def close = IO.unit
          def write(bytes: Chunk[Byte]) =
            written.update(_ :+ Bytes.wrap(bytes.toArray)) *> stalled.complete(()) *> reading.get
        ended <- typed(open(bearer).use { mux =>
          for
            two <- mux.channel(2)
            three <- mux.channel(3)
            _ <- three.send(first)
            _ <- stalled.get
            _ <- sends.toVector.traverse_((id, bytes) =>
              (if id == 2 then two else three).send(bytes)
            )
            before <- written.get
            _ <- reading.complete(())
            _ <- three.flush
          yield assertEquals(before.size, 1)
        })
        _ = assertEquals(ended, Right(()))
        writes <- written.get
      yield writes.map(frames)
    )

  private val first = Bytes(Vector(0x7f.toByte))

  private def payload(size: Int, seed: Int): Bytes =
    Bytes(Vector.tabulate(size)(i => (i * 31 + seed).toByte))

  private def batches(build: ReferenceBuild): Boolean = build match
    case ReferenceBuild.Release11_1                                                     => false
    case ReferenceBuild.Release11_2 | ReferenceBuild.Leios | ReferenceBuild.Release12_0 => true

  test(
    "a peer that stops reading gets what was queued in full batches, each lane's bytes in order"
  ) {
    val (block, header) = (payload(300000, 1), payload(30000, 2))
    ReferenceBuild.values.toVector.traverse_(build =>
      nodeToNode(build, Mux.Config())
        .flatMap(writesToStalled(_)(3 -> block, 2 -> header))
        .map { writes =>
          val sdus = writes.flatten
          def lane(id: Int) = sdus.filter(_.protocol == id).flatMap(_.payload.value)
          assertEquals(Bytes(lane(3)), Bytes(first.value ++ block.value), build.name)
          assertEquals(Bytes(lane(2)), header, build.name)
          val queued = writes.tail
          if batches(build) then
            def size(write: Vector[WireMux.Sdu]) =
              write.map(WireMux.HeaderBytes + _.payload.size).sum
            queued.foreach(write => assert(size(write.init) < batchBytes, build.name))
            queued.init.foreach(write => assert(size(write) >= batchBytes, build.name))
            assertEquals(queued.size, 3, build.name)
          else assert(queued.forall(_.sizeIs == 1), build.name)
        }
    )
  }

  test("a batch has at most 100 SDUs") {
    ReferenceBuild.values.toVector.traverse_(build =>
      nodeToNode(build, Mux.Config(sduSize = 1))
        .flatMap(writesToStalled(_)(3 -> payload(250, 3)))
        .map(writes =>
          assertEquals(
            writes.map(_.size),
            if batches(build) then Vector(1, batchSdus, batchSdus, 50) else Vector.fill(251)(1),
            build.name
          )
        )
    )
  }

  test("the local socket of 11.2 and 12.0 takes what was queued in one write") {
    ReferenceBuild.values.toVector.traverse_ { build =>
      val open: Opened = bearer =>
        NodeToClientServer.MuxFactory
          .of[IO](W49NodeEgress.localWriter(build.egress), None)
          .open(bearer, Set(2, 3))
      writesToStalled(open)(3 -> payload(5, 4), 2 -> payload(6, 5)).map(writes =>
        val expected = build match
          case ReferenceBuild.Release11_2 | ReferenceBuild.Release12_0 => Vector(1, 2)
          case ReferenceBuild.Release11_1 | ReferenceBuild.Leios       => Vector(1, 1, 1)
        assertEquals(writes.map(_.size), expected, build.name)
      )
    }
  }
