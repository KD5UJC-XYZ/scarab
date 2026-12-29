// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.mtl.Raise
import cats.syntax.all.*
import io.circe.Json
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  HotBundle,
  NetworkError,
  TxSubmissionClient,
  TxSubmissionServer
}
import xyz.kd5ujc.scarab.network.Peers.{linked, typed}
import xyz.kd5ujc.scarab.protocol.{Era, ReferenceBuild, TxSubmission2Fixtures}
import xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx

/** What the node's responder asks a peer for, by the build it mirrors (#1979). */
class TxSubmissionResponderSuite extends FailsOnUncaught:
  /** Four transactions, each the ticket's number in its body. */
  private val offers = Vector.tabulate(4) { n =>
    val body = Vector(0xa1, 0x00, n)
    val tx = Bytes((Vector(0x84) ++ body ++ Vector(0xa0, 0xf5, 0xf6)).map(_.toByte))
    TxSubmissionClient.Held(
      Blake2b.hash256.hash(Bytes(body.map(_.toByte))),
      tx.size,
      n + 1L,
      Era.Conway
    ) -> tx
  }

  /** The most ids of each request, the bodies of each request, and the transactions taken. */
  private def asked(build: ReferenceBuild): IO[(Vector[Int], Vector[Int], Vector[Bytes])] =
    val settings = NodeConfig
      .parse(build)(Json.obj().noSpaces)
      .flatMap(config =>
        Main
          .parse(List("follow", "--genesis-dir", "genesis", "--peer", "127.0.0.1:9"))
          .leftMap(e => fail(e.message))
          .map(options =>
            Main
              .responderSettings(
                options.copy(referenceBuild = build),
                config.settings,
                HotBundle.of(build)
              )
              .transactions
          )
      )
      .fold(e => fail(e.message), identity)
    TestControl.executeEmbed(
      for
        ids <- IO.ref(Vector.empty[Int])
        sizes <- IO.ref(Vector.empty[Int])
        taken <- IO.ref(Vector.empty[Bytes])
        over <- IO.deferred[Unit]
        source = new TxSubmissionClient.Source[IO]:
          def reader = TxSubmission2Fixtures.structural
          def after(ticket: Long, max: Int) =
            val next = offers.map(_._1).filter(_.ticket > ticket).take(max)
            ids.update(_ :+ max).whenA(next.nonEmpty).as(next)
          def awaitAfter(ticket: Long) =
            IO.whenA(ticket >= offers.size)(over.complete(()) *> IO.never)
          def bodies(requests: Vector[(Bytes, Long)]) =
            sizes
              .update(_ :+ requests.size)
              .as(offers.collect {
                case (held, tx) if requests.contains((held.id, held.ticket)) => EraTx(held.era, tx)
              })
        sink = new TxSubmissionServer.Sink[IO]:
          def reader = TxSubmission2Fixtures.structural
          def known(txId: Bytes) = IO.pure(false)
          def submit(originals: Vector[EraTx])(using Raise[IO, NetworkError]) =
            taken.update(_ ++ originals.map(_.original)).as(originals.size)
        ended <- typed(linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4)
            peers <- (
              typed(TxSubmissionClient.run(c, source, Some(TxSubmissionClient.Stop.on(over)))),
              typed(TxSubmissionServer.run(s, sink, settings))
            ).parTupled
          yield peers
        })
        _ = assertEquals(ended, Right((Right(()), Right(()))))
        result <- (ids.get, sizes.get, taken.get).tupled
      yield result
    )

  test("12.0 asks for three ids and at most two bodies a request, the other builds as they did") {
    ReferenceBuild.values.toVector.traverse_(build =>
      asked(build).map((ids, bodies, taken) =>
        val expected = build match
          case ReferenceBuild.Release12_0 => Vector(2, 1, 1)
          case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
            Vector(3, 1)
        assertEquals(bodies, expected, build.name)
        assertEquals(ids.toSet, Set(3), build.name)
        assertEquals(taken, offers.map(_._2), build.name)
      )
    )
  }
