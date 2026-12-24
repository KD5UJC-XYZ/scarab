// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.fetch.{EbProgress, FetchEvent}
import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Resource}
import cats.mtl.{Handle, Raise}
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{AnnouncingHeader, BytesSize, LeiosJobPool}
import xyz.kd5ujc.scarab.ledger.LeiosBlock
import xyz.kd5ujc.scarab.ledger.era.dijkstra.DijkstraTx
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, LeiosNotifyServer, NetworkError}
import xyz.kd5ujc.scarab.node.forge.{
  BlockBuilder,
  DijkstraEndorserBlockSuite,
  ForgeFixture,
  ForgedLeiosEb
}
import xyz.kd5ujc.scarab.protocol.{HfcHeader, TxBitmaps}
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word16, Word32, Word64}
import xyz.kd5ujc.scarab.storage.{
  LandingLeiosStore,
  LeiosEb,
  LeiosStore,
  LeiosStoreError,
  LeiosStoreLocks,
  LeiosStoreSuite,
  LeiosWrite,
  RocksLeiosStore
}

/** An endorser block the node forged, handed to its fetch (`onForgedEb` and `forgedEndorserBlocks`,
  * `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:638-677`
  * of ouroboros-consensus d6856cd1, [[LeiosFetchNode.onForged]]): the forge waits for none of it;
  * the store holds its point, body and closure afterwards, the closure's completion reaches chain
  * selection's set, the fetch logic holds the body and never fetches it, and the LeiosFetch server
  * answers for it from the store as it answers for one fetched from a peer
  * ([[LeiosFetchStoreHandler]]); a downstream peer's LeiosNotify server is told of its
  * announcement, then offered its body and its closure ([[LeiosNotifyRelay]]).
  *
  * The endorser block is forged of the 40 transactions of the testnet's block 64,853
  * (`fixtures/leios/testnet/blocks-rc-2026w44.tsv`), announced by that block's header; the
  * reference's own endorser block is `DijkstraEndorserBlockSuite` 's.
  */
class LeiosForgedEbSuite extends FailsOnUncaught:
  private object Signing extends ForgeFixture
  import LeiosStoreSuite.{ok, allowing, slot}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private lazy val block: LeiosBlock =
    val raw = java.nio.file.Files
      .readAllLines(java.nio.file.Path.of("fixtures", "leios", "testnet", "blocks-rc-2026w44.tsv"))
      .asScala
      .map(_.split('\t'))
      .collectFirst {
        case r if r(0) == "announcing-with-txs" =>
          Bytes.fromHex(r(5)).fold(e => fail(e.message), identity)
      }
      .getOrElse(fail("no block 64,853"))
    LeiosBlock.decode(raw).fold(e => fail(e.message), identity)

  private lazy val forged: ForgedLeiosEb =
    ForgedLeiosEb.forge(
      block.header.slot,
      xyz.kd5ujc.scarab.consensus.leios.VersionWord16
        .toVersionWord16(xyz.kd5ujc.scarab.ledger.era.Version.lit(12)),
      NonEmptyVector
        .fromVector(block.transactions)
        .getOrElse(fail("no transactions"))
    )

  private lazy val announcing: AnnouncingHeader =
    AnnouncingHeader.forged(
      block.header,
      forged.point.hash,
      BytesSize.wrap(forged.body.encodedSize)
    )

  private def bitmaps(offsets: Int*): TxBitmaps =
    TxBitmaps(
      offsets
        .groupBy(_ / 64)
        .toVector
        .sortBy(_._1)
        .map((w, offs) =>
          (
            Word16.from(BigInt(w)).fold(e => fail(e.toString), identity),
            Word64
              .from(offs.foldLeft(BigInt(0))((m, o) => m.setBit(63 - o % 64)))
              .fold(e => fail(e.toString), identity)
          )
        )
    )

  private def served[A](
      run: cats.mtl.Raise[IO, NetworkError] ?=> IO[A]
  ): IO[Either[NetworkError, A]] =
    Handle.allow[NetworkError](run.map(_.asRight[NetworkError])).rescue(e => IO.pure(e.asLeft[A]))

  /** The node's fetch over a fresh store, its completions offered to chain selection's set, each
    * slot beginning where `slotOnset` places it (by default as the clock reads).
    */
  private def rig(
      dir: Path,
      slotOnset: BigInt => IO[BigInt] = LeiosNotifyRelaySuite.justBegun,
      limits: LeiosAnnouncementAgeLimits = LeiosAnnouncementAgeLimits.Default,
      txCache: IO[LeiosTxCache[IO]] = LeiosTxCache.create[IO],
      events: FetchEvent[LeiosPeerLifetimeId[LeiosPeer]] => IO[Unit] = _ => IO.unit
  ): Resource[IO, (LeiosFetchNode[IO], RocksLeiosStore[IO], LeiosAcquired[IO])] =
    (
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks))),
      Resource.eval(LeiosAcquired.create[IO])
    ).flatMapN((store, acquired) =>
      Resource
        .eval(
          LeiosFetchRig.node(
            store,
            acquired.acquisitions,
            slotOnset,
            limits,
            txCache = txCache,
            events = events
          )
        )
        .flatTap(LeiosFetchRig.running(_, None))
        .map(node => (node, store, acquired))
    )

  test("adopting the announcing testnet header also credits its advertised endorser block") {
    val h = block.header
    val advertised = h.leios.announcement.map(_.size).getOrElse(fail("missing EB announcement"))
    for
      now <- IO.realTimeInstant
      geometry = xyz.kd5ujc.scarab.ledger.EpochGeometry(
        now.minusSeconds(h.slot.toLong),
        1000,
        xyz.kd5ujc.scarab.ledger.TestGeometry.slots(100),
        xyz.kd5ujc.scarab.ledger.TestGeometry.k(5),
        xyz.kd5ujc.scarab.ledger.TestGeometry.f("0.5")
      )
      on <- W49FreshBytes.create[IO](
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Egress.W49,
        None,
        geometry.systemStart,
        IO.pure(90112)
      )
      meter = on.getOrElse(fail("missing W49 meter"))
      _ <- meter.adopted(Vector(h.dijkstraView), geometry)
      reading <- meter.read
    yield assertEquals(reading.fresh, h.bodySize + h.raw.size + 10 + advertised)
  }

  dirs.test("the store holds a forged endorser block and its closure, and serves them by hash") {
    dir =>
      rig(dir / "leios").use { (node, store, acquired) =>
        val point = forged.point
        val txs = block.transactions.map { tx =>
          val bytes = DijkstraTx.forBlockInclusion(tx)
          LeiosEb.hashTx(bytes) -> bytes
        }
        for
          _ <- LeiosFetchRig.forge(node, announcing, forged)
          // the write that completed the closure offered the point to chain selection's set
          completed <- acquired.next
          body <- ok(store.lookupEbBody(point))
          closure <- ok(store.lookupEbClosure(point))
          points <- ok(store.scanEbPoints)
          complete <- ok(store.scanCompleteEbClosuresNotOlderThanSlot(slot(0)))
          state <- node.shared.outstanding.read
          answered <- served(LeiosFetchStoreHandler(store).block(point))
          some <- served(LeiosFetchStoreHandler(store).blockTxs(point, bitmaps(0, 7, 39)))
          all <- served(LeiosFetchStoreHandler(store).blockTxs(point, bitmaps(txs.indices*)))
        yield
          assertEquals(body, Some(forged.body.encoded))
          assertEquals(closure, Some(txs))
          assertEquals(points, Vector(point))
          assertEquals(complete, Vector(point))
          assertEquals(completed, point)
          // held with nothing to fetch, so it is never asked of a peer
          assertEquals(
            state.ebState.get(point).map(_.progress),
            Some(EbProgress.BodyAcquired(LeiosJobPool.empty))
          )
          assertEquals(answered, Right(forged.body.encoded))
          assertEquals(some, Right(Vector(0, 7, 39).map(txs(_)._2)))
          assertEquals(all, Right(txs.map(_._2)))
      }
  }

  dirs.test("a locally forged EB above the fetch limit completes its closure and survives reopen") {
    dir =>
      val path = dir / "leios"
      val split = DijkstraEndorserBlockSuite.largePartition(block.transactions, 720005)
      val endorsing =
        split.endorsing(block.header.slot, forged.txsProtVer).getOrElse(fail("no endorser block"))
      val assembly =
        BlockBuilder.Assembly.dijkstra(split.ranking.transactions, None, Some(endorsing))
      assertEquals(block.transactions.size, 40)
      assertEquals(assembly.ids, block.transactions.map(_.id))
      assertEquals(assembly.rankingBodySizeDefect(BigInt(assembly.size)), None)
      val eb = endorsing.forged
      assertEquals(eb.body.size, 20000)
      assertEquals(eb.body.encodedSize, 720003L)
      assertEquals(LeiosEb.decode(eb.body.encoded), Left(LeiosEb.Error.TooLarge(720003)))
      val recorded = block.header.body
      val credentials = Signing.pool((recorded.slot / Signing.slotsPerKes).toInt).creds
      val body = assembly.headerBody(
        recorded.blockNo,
        recorded.slot,
        recorded.prevHash,
        credentials.coldVkey,
        recorded.vrfVkey,
        recorded.vrf,
        credentials.opCert,
        (recorded.leios.versionInfo.highestSupportedMajor, recorded.leios.versionInfo.softwareTag)
      )
      val signature = credentials.kes.sign(body).fold(e => fail(e.toString), identity)
      val decoded =
        LeiosBlock.decode(assembly.block(body, signature)).fold(e => fail(e.message), identity)
      assertEquals(decoded.header.leios.announcement, Some(eb.announcement))
      val header =
        AnnouncingHeader.of(decoded.header).getOrElse(fail("no EB announcement in signed header"))
      for
        _ <- rig(path).use { (node, _, acquired) =>
          LeiosFetchRig.forge(node, header, eb) *> acquired.next.map(point =>
            assertEquals(point, eb.point)
          )
        }
        _ <- rig(path).use { (_, store, _) =>
          ok(for
            body <- store.lookupEbBody(eb.point)
            closure <- store.lookupEbClosure(eb.point)
            complete <- store.scanCompleteEbClosuresNotOlderThanSlot(slot(0))
          yield
            assertEquals(body, Some(eb.body.encoded))
            assertEquals(closure, Some(eb.closure.toVector))
            assertEquals(complete, Vector(eb.point)))
        }
      yield ()
  }

  dirs.test(
    "the forged closure's transactions are recorded in the transaction cache as applied under the forge's major version"
  ) { dir =>
    (LeiosTxCache.create[IO], IO.deferred[Unit]).flatMapN((txCache, reported) =>
      // the settlement gives the acquisition, then records the cache, then tells its events
      // (`settleForgedEb`, `Client/Replies.hs:845-937` at ouroboros-consensus ee9649b0)
      def told(event: FetchEvent[LeiosPeerLifetimeId[LeiosPeer]]): IO[Unit] = event match
        case FetchEvent.BlockTxsAcquired(_, _) => reported.complete(()).void
        case _                                 => IO.unit
      rig(dir / "leios", txCache = IO.pure(txCache), events = told).use { (node, _, _) =>
        val hashes = forged.closure.toVector.map(_._1)
        for
          before <- txCache.lookup
          _ <- LeiosFetchRig.forge(node, announcing, forged) *> reported.get
          after <- txCache.lookup
        yield
          assertEquals(hashes.map(before), hashes.map(_ => None))
          // the closure check of the node's own endorser block then reapplies every one of them
          assertEquals(
            hashes.map(after),
            hashes.map(_ =>
              Some(xyz.kd5ujc.scarab.consensus.leios.TxState.Validated(forged.txsProtVer))
            )
          )
      }
    )
  }

  dirs.test("a forged endorser block fills the egress credit with its closure, once") { dir =>
    val bytes = forged.body.transactions.foldLeft(BigInt(0))(_ + _._2.toLong)
    for
      start <- IO.realTimeInstant
      on <- W49FreshBytes.create[IO](
        xyz.kd5ujc.scarab.protocol.ReferenceBuild.Egress.W49,
        None,
        start,
        IO.pure(90112)
      )
      meter = on.getOrElse(fail("missing W49 meter"))
      _ <- rig(dir / "leios").use { (node, store, acquired) =>
        for
          subscription <- acquired.acquisitions.subscribed
          _ <- LeiosFetchRig.forge(node, announcing, forged) *> acquired.next
          closure <- ok(store.lookupEbClosure(forged.point))
          acquisitions <- subscription.tryTakeN(None)
          _ <- acquisitions.traverse_(meter.acquired)
          credit <- meter.read
        yield
          assertEquals(closure, Some(forged.closure.toVector))
          assertEquals(acquisitions.size, 2, "the body, then its closure")
          assertEquals(credit.fresh, bytes)
      }
    yield ()
  }

  dirs.test("the forge goes on while its endorser block's write waits, and cannot interrupt it") {
    dir =>
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))
        .use { rocks =>
          for
            acquired <- LeiosAcquired.create[IO]
            reached <- Deferred[IO, Unit]
            open <- Deferred[IO, Unit]
            node <- LeiosFetchRig.node(
              new Gated(rocks, reached.complete(()) *> open.get),
              acquired.acquisitions
            )
            // a forging fiber, which hands the endorser block over and is then stopped
            _ <- LeiosFetchRig.running(node, None).surround {
              LeiosFetchRig.forge(node, announcing, forged).start.flatMap(_.joinWithNever) *>
                reached.get *> open.complete(()) *> acquired.next
            }
            closure <- ok(rocks.lookupEbClosure(forged.point))
          yield assertEquals(closure, Some(forged.closure.toVector))
        }
  }

  /** A store whose writes of a body first run `gate`. */
  private final class Gated(underlying: LeiosStore[IO], gate: IO[Unit])
      extends LandingLeiosStore(underlying):
    def landing[R](write: LeiosWrite[R])(land: IO[R])(using Raise[IO, LeiosStoreError]): IO[R] =
      write match
        case LeiosWrite.EbBody(_, _, _, _) => gate *> land
        case LeiosWrite.Txs(_, _)          => land

  dirs.test("the announcement's point is recorded at the size of the forged body") { dir =>
    rig(dir / "leios").use { (node, store, acquired) =>
      for
        _ <- LeiosFetchRig.forge(node, announcing, forged) *> acquired.next
        points <- ok(store.scanEbPoints)
        body <- ok(store.lookupEbBody(forged.point))
        closure <- ok(store.lookupEbClosure(forged.point))
        counted <- node.shared.outstanding.read
      yield
        assertEquals(announcing.fields.ebBodySize, BytesSize.wrap(forged.body.encoded.size.toLong))
        assertEquals(announcing.fields.point, forged.point)
        assertEquals(points, Vector(forged.point))
        assertEquals(body, Some(forged.body.encoded))
        assertEquals(closure, Some(forged.closure.toVector))
        assert(counted.ebState.get(forged.point).exists(_.progress != EbProgress.NoBody))
    }
  }

  dirs.test(
    "a forged endorser block is announced to a downstream peer with credits, then its body and closure offered"
  ) { dir =>
    rig(dir / "leios").use { (node, _, _) =>
      // the production forge callback, with a downstream server running and holding three requests
      node.notifier(LeiosVotesSuite.noVotes).flatTap(_.pump.background).use { downstream =>
        for
          held <- downstream.requested.replicateA(3)
          _ <- LeiosFetchRig.forge(node, announcing, forged)
          replies <- downstream.next.replicateA(3)
        yield
          assertEquals(held, List.fill(3)(LeiosNotifyServer.Requested.NotExcessive))
          assertEquals(
            replies,
            List(
              LeiosNotifyServer.Reply.Announcement(HfcHeader.Dijkstra(block.header.raw)),
              LeiosNotifyServer.Reply.BlockOffer(
                forged.point,
                Word32.wrap(forged.body.encoded.size.toLong)
              ),
              LeiosNotifyServer.Reply.BlockTxsOffer(forged.point)
            )
          )
      }
    }
  }

  dirs.test(
    "a forged announcement older than maxAnnouncementAgeSend by the clock is not relayed, nor its endorser block offered"
  ) { dir =>
    // rc-2026w49 accepts a forged header's announcement as a peer's and relays it only while it is
    // at most `maxAnnouncementAgeSend` old (`onForgedEb`, ouroboros-consensus a65b396b
    // `ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:670-677`,
    // `Ouroboros/Consensus/Leios/AnnounceState.hs:117-131`): here every slot began at the Unix
    // epoch. An announcement relayed is queued before the forge's call returns, and an offer only
    // follows an announcement queued to the peer, so an empty queue then is the whole answer.
    rig(dir / "leios", _ => IO.pure(BigInt(0))).use { (node, _, _) =>
      node.notifier(LeiosVotesSuite.noVotes).flatTap(_.pump.background).use { downstream =>
        for
          _ <- downstream.requested.replicateA(3)
          _ <- LeiosFetchRig.forge(node, announcing, forged)
          queued <- downstream.poll
        yield assertEquals(queued, None)
      }
    }
  }

  dirs.test("a forged announcement is relayed by the configured age limits") { dir =>
    // every slot began eleven seconds ago
    val onset =
      (slot: BigInt) => LeiosNotifyRelaySuite.justBegun(slot).map(_ - BigInt(10).pow(12) * 11)
    def relayed(name: String, limits: LeiosAnnouncementAgeLimits): IO[Boolean] =
      rig(dir / name, onset, limits).use { (node, _, _) =>
        node.notifier(LeiosVotesSuite.noVotes).flatTap(_.pump.background).use { downstream =>
          downstream.requested *> LeiosFetchRig.forge(node, announcing, forged) *>
            downstream.poll.map(_.isDefined)
        }
      }
    (
      relayed("default", LeiosAnnouncementAgeLimits.Default),
      relayed("tight", LeiosNotifyRelaySuite.limits(10, 20))
    ).mapN((byDefault, tight) => assertEquals((byDefault, tight), (true, false)))
  }
