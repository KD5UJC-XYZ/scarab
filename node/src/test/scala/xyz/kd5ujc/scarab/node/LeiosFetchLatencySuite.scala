// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  EbBounds,
  ElId,
  LeiosAcquisition,
  OfferedHalves,
  PeerOffer,
  VersionWord16
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.TxOffsets
import xyz.kd5ujc.scarab.ledger.era.Version
import xyz.kd5ujc.scarab.network.{
  FailsOnUncaught,
  LeiosFetchRequestHandler,
  LeiosFetchServer,
  NetworkError,
  Protocols
}
import xyz.kd5ujc.scarab.network.Peers.{linked, typed}
import xyz.kd5ujc.scarab.network.selection.PeerPopulation
import xyz.kd5ujc.scarab.node.mempool.LeiosTxIndex
import xyz.kd5ujc.scarab.protocol.{EbPoint, TxBitmaps}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{
  LeiosEb,
  LeiosStore,
  LeiosStoreLocks,
  LeiosStoreSuite,
  RocksLeiosStore
}

/** How long an offered endorser block's closure takes to be acquired, on the clock of the decision
  * loop (`leiosFetchDecisionLoop`, ouroboros-consensus ee9649b0
  * `MiniProtocol/LeiosFetch/Kernel.hs:685-713`): the loop decides whenever it is woken, with no
  * pace of its own, so between a peer that answers at once and a store that writes at once no time
  * passes. A body is asked for as it is offered, and what the mempool does not hold of its closure
  * once the body is written; a closure the mempool holds is written with its body, and no
  * transaction is asked for.
  */
class LeiosFetchLatencySuite extends FailsOnUncaught:
  import LeiosStoreSuite.{allowing, slot, tx, word32}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val connection = LeiosPeer(1L, None)
  private val issuer = Bytes(Vector.fill(28)(5.toByte))
  private val txs = Vector.tabulate(40)(tx)
  private val eb: LeiosEb =
    LeiosStoreSuite.eb(
      NonEmptyVector.fromVectorUnsafe(txs.map(t => LeiosEb.hashTx(t) -> word32(t.size.toLong)))
    )
  private val point = EbPoint(slot(10), LeiosEb.hashOf(eb.transactions.toVector))
  private val bodySize = BytesSize.wrap(eb.encoded.size.toLong)
  private val bound = BytesSize.wrap(eb.transactions.toVector.map(_._2.toLong).sum)

  /** What one offer led to: when the peer was asked for the body, when for each transaction, by
    * offset, and when the closure's acquisition was published.
    */
  private final case class Run(
      bodies: Vector[FiniteDuration],
      txs: Vector[(Int, FiniteDuration)],
      acquiredAt: FiniteDuration
  )

  private def stored(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** The node's fetch over `store`, with `held` in its mempool, and a peer that answers each
    * request as it comes and offers the body and the closure at the start, as LeiosNotify offers
    * them; the run ends as the closure's acquisition is published.
    */
  private def offered(store: LeiosStore[IO], held: Vector[Bytes]): IO[Run] =
    for
      acquisitions <- LeiosAcquisitions.create[IO]
      published <- acquisitions.subscribed
      node <- LeiosFetchRig.node(
        store,
        acquisitions,
        mempool = LeiosTxIndex(
          held.map(t => LeiosEb.hashTx(t) -> t).toMap,
          Some(VersionWord16.toVersionWord16(Version.lit(12)))
        )
      )
      asked <- Ref.of[IO, Run](Run(Vector.empty, Vector.empty, Duration.Zero))
      start <- IO.monotonic
      since = IO.monotonic.map(_ - start)
      serving = new LeiosFetchRequestHandler[IO]:
        def block(at: EbPoint)(using Raise[IO, NetworkError]) =
          since.flatMap(t => asked.update(r => r.copy(bodies = r.bodies :+ t))).as(eb.encoded)
        def blockTxs(at: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
          val offsets = TxOffsets.bitmapOffsets(
            bitmaps.windows.map((w, m) => (w.toInt, m.toBigInt.longValue))
          )
          since
            .flatMap(t => asked.update(r => r.copy(txs = r.txs ++ offsets.map(_ -> t))))
            .as(offsets.map(txs))
      result <- typed(
        linked(protocols = Set(Protocols.LeiosFetch)).use((ours, theirs) =>
          for
            client <- ours.channel(Protocols.LeiosFetch)
            server <- theirs.channel(Protocols.LeiosFetch)
            unmeasured <- LeiosFetchRig.unmeasured
            run <- (
              LeiosFetchServer.run(server, serving).background,
              LeiosFetchRig.running(
                node,
                Some(point.slot),
                LeiosFetchRig.bounded(EbBounds(bodySize, bound, Word64.fromUnsigned(-1L)))
              ),
              typed(
                node
                  .initiator(connection, PeerPopulation.Ordinary, unmeasured)
                  .client
                  .use(_.run(client))
              ).background
            ).tupled.surround(
              LeiosFetchRig.tracked(
                node,
                AnnouncementFields(ElId(point.slot, issuer), point.hash, bodySize)
              ) *> LeiosFetchRig.offering(node, connection)(
                Vector(
                  point -> PeerOffer(None, OfferedHalves.Body(bodySize)),
                  point -> PeerOffer(None, OfferedHalves.Closure)
                )
              )(
                published.take.iterateUntil(_ == LeiosAcquisition.EbTxs(point)) *>
                  (asked.get, since).mapN((r, at) => r.copy(txs = r.txs.sorted, acquiredAt = at))
              )
            )
          yield run
        )
      )
      run <- result.leftMap(e => new AssertionError(e.message)).liftTo[IO]
    yield run

  private def acquired(dir: Path, held: Vector[Bytes])(fetched: Vector[Int]): IO[Unit] =
    TestControl
      .executeEmbed(stored(dir / "leios").use(offered(_, held)))
      .map(
        assertEquals(
          _,
          Run(Vector(Duration.Zero), fetched.map(_ -> Duration.Zero), Duration.Zero)
        )
      )

  dirs.test("a closure the mempool holds is acquired with its body, and none is fetched")(dir =>
    acquired(dir, txs)(Vector.empty)
  )

  dirs.test("a closure is fetched from the peer as soon as its body is written")(dir =>
    acquired(dir, Vector.empty)(txs.indices.toVector)
  )

  dirs.test("of a closure the mempool holds in part only the rest is fetched, as soon")(dir =>
    val (inPool, missed) = txs.indices.toVector.partition(_ % 2 == 0)
    acquired(dir, inPool.map(txs))(missed)
  )
