// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import xyz.kd5ujc.scarab.protocol.TxSubmission2Fixtures
import xyz.kd5ujc.scarab.protocol.TxSubmission2Fixtures.given
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.Stream
import fs2.concurrent.SignallingRef
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{
  BlockFetch,
  CardanoBlockFetch,
  ChainSync,
  ChainSyncFixtures,
  Handshake,
  KeepAlive,
  TxSubmission2
}
import xyz.kd5ujc.scarab.protocol.ChainSync.{Point, Tip}
import munit.CatsEffectSuite
import scala.concurrent.duration.*
import cats.mtl.syntax.all.*

import Peers.*

/** Our servers against our own clients over in-memory bearers, in both directions. */
class ServerSuite extends FailsOnUncaught:
  private val magic = 42L

  /** A chain of blocks numbered 1..n, mutable so tests can extend and fork it. */
  private final class Chain(initial: Vector[Int]):
    private val blocks: Ref[IO, Vector[Int]] = Ref.unsafe(initial)
    // completed, and replaced, by every change: a source at the tip waits on it
    private val changed: Ref[IO, Deferred[IO, Unit]] = Ref.unsafe(Deferred.unsafe[IO, Unit])

    def update(f: Vector[Int] => Vector[Int]): IO[Unit] =
      Deferred[IO, Unit].flatMap(next =>
        blocks.update(f) *> changed.getAndSet(next).flatMap(_.complete(())).void
      )

    def tip: IO[Tip] = blocks.get.map(b => b.lastOption.fold(Tip.Origin)(n => Peers.tip(n)))

    def source: Resource[IO, ChainSyncServer.Source[IO, Bytes]] =
      Resource.eval(Ref.of[IO, Int](0)).map { cursor =>
        new ChainSyncServer.Source[IO, Bytes]:
          def intersect(points: Vector[Point]) =
            for
              chain <- blocks.get
              t <- tip
              found = points.find {
                case Point.Origin => true
                case p            => chain.exists(n => Peers.point(n) == p)
              }
              _ <- found.traverse_ {
                case Point.Origin => cursor.set(0)
                case p            => cursor.set(chain.indexWhere(n => Peers.point(n) == p) + 1)
              }
            yield found.map(_ -> t).toRight(t)
          def poll =
            for
              chain <- blocks.get
              at <- cursor.get
              t <- tip
              next <-
                if at > chain.size then
                  // forked below the cursor: roll back to the new tip
                  cursor
                    .set(chain.size)
                    .as(
                      Some(
                        ChainSyncServer.Update
                          .RollBackward(
                            chain.lastOption.fold(Point.Origin: Point)(Peers.point),
                            t
                          )
                      )
                    )
                else if at < chain.size then
                  cursor
                    .set(at + 1)
                    .as(
                      Some(
                        ChainSyncServer.Update
                          .RollForward(Peers.point(chain(at)), header(chain(at)), t)
                      )
                    )
                else IO.pure(None)
            yield next
          // the change signal is read before the chain, so a change after the read wakes it
          def await: IO[ChainSyncServer.Update[Bytes]] =
            changed.get.flatMap(change => poll.flatMap(_.fold(change.get *> await)(IO.pure)))
      }

    def blockSource: BlockFetchServer.Blocks[IO] = Peers.blocksOf((from, to) =>
      blocks.get.map { chain =>
        val i = chain.indexWhere(n => Peers.point(n) == from)
        val j = chain.indexWhere(n => Peers.point(n) == to)
        Peers.answer(
          Option.when(i >= 0 && j >= i)(
            Stream.emits(chain.slice(i, j + 1).map(Peers.block).toList).covary[IO]
          )
        )
      }
    )

  private val noTxs: TxSubmissionServer.Sink[IO] = new TxSubmissionServer.Sink[IO]:
    def reader = TxSubmission2Fixtures.structural
    def known(id: Bytes) = IO.pure(false)
    def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
        cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
    ) = IO.pure(0)

  private def handlers(chain: Chain, sink: TxSubmissionServer.Sink[IO] = noTxs) =
    ServerHandlers[IO, Bytes](ChainSyncFixtures.rawItem, chain.source, chain.blockSource, sink)

  private val txBytes: Int => Bytes = n =>
    // A Conway-shaped transaction: [body map, witnesses map, true, null]
    Bytes(Vector(0x84, 0xa1, n, 0x01, 0xa0, 0xf5, 0xf6).map(_.toByte))

  test("handshake: duplex needs both sides, and the highest common version wins"):
    def negotiate(clientOnly: Boolean, serverDuplex: Boolean, clientVersions: Vector[Int]) =
      typed {
        linked(protocols = Set(0)).use { (client, server) =>
          for
            c <- client.channel(0)
            s <- server.channel(0)
            serving <- typed(
              HandshakeServer.run(s, HandshakeServer.offers(magic, serverDuplex))
            ).start
            offers = clientVersions.map(_ -> Handshake.Data(magic, initiatorOnly = clientOnly))
            agreed <- HandshakeClient.run(c, offers)
            theirs <- serving.joinWithNever
          yield (
            agreed.version,
            agreed.data.initiatorOnly,
            theirs.map(a => (a.version, a.data.initiatorOnly))
          )
        }
      }
    for
      a <- negotiate(clientOnly = true, serverDuplex = true, Vector(14))
      b <- negotiate(clientOnly = false, serverDuplex = true, Vector(14, 15))
      c <- negotiate(clientOnly = false, serverDuplex = false, Vector(14))
    yield
      assertEquals(a, Right((14, true, Right((14, true)))))
      assertEquals(b, Right((15, false, Right((15, false)))))
      assertEquals(c, Right((14, true, Right((14, true)))))

  test("handshake: a magic mismatch is refused on both sides"):
    typed {
      linked(protocols = Set(0)).use { (client, server) =>
        for
          c <- client.channel(0)
          s <- server.channel(0)
          serving <- typed(HandshakeServer.run(s, HandshakeServer.offers(magic, true))).start
          theirs <- typed(HandshakeClient.run(c, Vector(14 -> Handshake.Data(magic + 1))))
          mine <- serving.joinWithNever
        yield (theirs.left.map(_.getClass.getSimpleName), mine.left.map(_.getClass.getSimpleName))
      }
    }.map(r => assertEquals(r, Right((Left("HandshakeRefused"), Left("HandshakeRefused")))))

  test("ChainSync server: intersection, roll forward, await at the tip, then a new block"):
    Settled { settle =>
      val chain = Chain(Vector(1, 2, 3))
      typed {
        linked(protocols = Set(2)).use { (client, server) =>
          for
            c <- client.channel(2)
            s <- server.channel(2, Mux.Role.Responder)
            _ <- typed(
              chain.source.use(src => ChainSyncServer.run(s, ChainSyncFixtures.rawItem, src))
            ).start
            api <- ChainSyncClient(c, ChainSyncFixtures.rawItem)
            missing <- api.findIntersect(Vector(Peers.point(9)))
            found <- api.findIntersect(Vector(Peers.point(9), Peers.point(2), Point.Origin))
            first <- api.requestNext
            waiting <- typed(api.requestNext).start
            // the server has answered that it awaits, and waits at the tip
            _ <- settle
            _ <- chain.update(_ :+ 4)
            later <- waiting.joinWithNever.flatMap(Fibers.land(_))
            _ <- IO.pure(()) // no pipelining at the tip
          yield (missing, found, first, later)
        }
      }
    }.map { r =>
      assertEquals(
        r,
        Right(
          (
            None,
            Some(Peers.point(2) -> Peers.tip(3)),
            ChainSyncClient.Update.RollForward(header(3), Peers.tip(3)),
            ChainSyncClient.Update.RollForward(header(4), Peers.tip(4))
          )
        )
      )
    }

  test("ChainSync server: each update is reported before it goes, and whether the peer waited"):
    Settled { settle =>
      val chain = Chain(Vector(1, 2))
      Ref.of[IO, Vector[DiffusionEvent]](Vector.empty).flatMap { events =>
        typed {
          linked(protocols = Set(2)).use { (client, server) =>
            for
              c <- client.channel(2)
              s <- server.channel(2, Mux.Role.Responder)
              _ <- typed(
                chain.source.use(src =>
                  ChainSyncServer.run(
                    s,
                    ChainSyncFixtures.rawItem,
                    src,
                    trace = Some(e => events.update(_ :+ e))
                  )
                )
              ).start
              api <- ChainSyncClient(c, ChainSyncFixtures.rawItem)
              _ <- api.findIntersect(Vector(Peers.point(1)))
              _ <- api.requestNext
              waiting <- typed(api.requestNext).start
              // the server has answered that it awaits, and waits at the tip
              _ <- settle
              awaiting <- events.get
              _ <- chain.update(_ :+ 3)
              _ <- waiting.joinWithNever.flatMap(Fibers.land(_))
              _ <- chain.update(_ => Vector(1))
              _ <- api.requestNext
              all <- events.get
            yield (awaiting, all)
          }
        }
      }
    }.map { r =>
      def added(n: Int, tip: Int, blocking: Boolean) =
        DiffusionEvent
          .ServerUpdate(Peers.tip(tip), ServedChange.AddBlock(Peers.point(n)), blocking)
      val first = added(2, 2, blocking = false)
      assertEquals(
        r,
        Right(
          (
            Vector(first),
            Vector(
              first,
              added(3, 3, blocking = true),
              DiffusionEvent.ServerUpdate(
                Peers.tip(1),
                ServedChange.RollBack(Peers.point(1)),
                blocking = false
              )
            )
          )
        )
      )
    }

  test("ChainSync server: a next block that is not kept ends the server with its typed error"):
    // a node with no chain database cannot serve a block that left its volatile chain (#924)
    val notKept = new ChainSyncServer.Source[IO, Bytes]:
      def intersect(points: Vector[Point]) = IO.pure(Left(Tip.Origin))
      def poll = IO.pure(Some(ChainSyncServer.Update.NotKept(Point.Origin)))
      def await = IO.pure(ChainSyncServer.Update.NotKept(Point.Origin))
    typed {
      linked(protocols = Set(2)).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2, Mux.Role.Responder)
          served <- typed(ChainSyncServer.run(s, ChainSyncFixtures.rawItem, notKept)).start
          // MsgRequestNext, `[0]`
          _ <- c.send(Bytes(Vector(0x81.toByte, 0x00)))
          ended <- served.joinWithNever
        yield ended
      }
    }.map(ended =>
      assertEquals(ended, Right(Left(NetworkError.NotKept(Protocols.ChainSync, Point.Origin))))
    )

  test("ChainSync server: pipelined requests are answered in order, then a fork rolls back"):
    val chain = Chain(Vector(1, 2, 3, 4, 5))
    typed {
      linked(protocols = Set(2)).use { (client, server) =>
        for
          c <- client.channel(2)
          s <- server.channel(2, Mux.Role.Responder)
          _ <- typed(
            chain.source.use(src => ChainSyncServer.run(s, ChainSyncFixtures.rawItem, src))
          ).start
          api <- ChainSyncClient(c, ChainSyncFixtures.rawItem)
          _ <- api.findIntersect(Vector(Point.Origin))
          batch <- api.requestNextBatch(4)
          // the chain forks back to block 2 and grows a different branch
          _ <- chain.update(_ => Vector(1, 2))
          rolled <- api.requestNext
        yield (
          batch.map {
            case ChainSyncClient.Update.RollForward(h, _) => h.value.head.toInt; case _ => -1
          },
          rolled
        )
      }
    }.map {
      case Right((forwards, rolled)) =>
        assertEquals(forwards, Vector(1, 2, 3, 4))
        assertEquals(rolled, ChainSyncClient.Update.RollBackward(Peers.point(2), Peers.tip(2)))
      case other => fail(other.toString)
    }

  test("BlockFetch server: a range of any length streams in order, an unknown one gets NoBlocks"):
    val chain = Chain(Vector(1, 2, 3, 4))
    typed {
      linked(protocols = Set(3)).use { (client, server) =>
        for
          c <- client.channel(3)
          s <- server.channel(3, Mux.Role.Responder)
          _ <- typed(BlockFetchServer.run(s, chain.blockSource)).start
          api <- BlockFetchClient(c)
          some <- api.requestRange(Peers.point(2), Peers.point(4))
          unknown <- api.requestRange(Peers.point(2), Peers.point(9))
          whole <- api.requestRange(Peers.point(1), Peers.point(4))
          single <- api.requestRange(Peers.point(1), Peers.point(1))
        yield (some, unknown, whole, single)
      }
    }.map(r =>
      assertEquals(
        r,
        Right(
          (
            Some(Vector(2, 3, 4).map(Peers.block)),
            None,
            Some(Vector(1, 2, 3, 4).map(Peers.block)),
            Some(Vector(Peers.block(1)))
          )
        )
      )
    )

  test("BlockFetch server: each block of a range is reported, and a range it lacks is not"):
    val chain = Chain(Vector(1, 2, 3, 4))
    Ref
      .of[IO, Vector[DiffusionEvent]](Vector.empty)
      .flatMap { events =>
        typed {
          linked(protocols = Set(3)).use { (client, server) =>
            for
              c <- client.channel(3)
              s <- server.channel(3, Mux.Role.Responder)
              _ <- typed(
                BlockFetchServer.run(s, chain.blockSource, trace = Some(e => events.update(_ :+ e)))
              ).start
              api <- BlockFetchClient(c)
              _ <- api.requestRange(Peers.point(2), Peers.point(9))
              _ <- api.requestRange(Peers.point(2), Peers.point(3))
              sent <- events.get
            yield sent
          }
        }
      }
      .map(r =>
        assertEquals(
          r,
          Right(
            Vector(2, 3).map(n => DiffusionEvent.SendBlock(Peers.served(Peers.block(n)).hash))
          )
        )
      )

  test("BlockFetch server: a refused range ends the server, before the batch or in it"):
    // `MiniProtocol/BlockFetch/Server.hs` 107-146 (ouroboros-consensus 82ecba32): an Origin end
    // throws `NoGenesisBlock` before the ChainDB is asked, `InvalidIteratorRange` comes from
    // opening the iterator, before `StartBatch`, and `BlockGCed` from the batch, with no `BatchDone`
    val collected = NetworkError.RangeRefusal.BlockGCed(Peers.point(2))
    val invalid = NetworkError.RangeRefusal.InvalidIteratorRange(Peers.point(3), Peers.point(1))
    def exchange(from: Point, to: Point) =
      for
        asked <- Ref.of[IO, Vector[(Point, Point)]](Vector.empty)
        source = new BlockFetchServer.Blocks[IO]:
          def range(from: Point, to: Point)(using
              Net
          ): IO[
            Either[BlockFetchServer.UnknownRange, Stream[IO, BlockFetchServer.IteratorResult]]
          ] =
            asked.update(_ :+ (from -> to)) *> {
              if from == Peers.point(3) then NetworkError.RangeRefused(invalid).raise
              else
                IO.pure(
                  Right(
                    Stream
                      .emits(
                        Vector(
                          BlockFetchServer.IteratorResult
                            .Block(Peers.served(Peers.block(1)), Peers.block(1)),
                          BlockFetchServer.IteratorResult.BlockGCed(Peers.point(2))
                        )
                      )
                      .covary[IO]
                  )
                )
            }
        outcome <- typed {
          linked(protocols = Set(3)).use { (client, server) =>
            for
              c <- client.channel(3)
              s <- server.channel(3, Mux.Role.Responder)
              serving <- typed(BlockFetchServer.run(s, source)).start
              request <- BlockFetch
                .encode(
                  BlockFetch.State.Idle,
                  BlockFetch.Role.Client,
                  BlockFetch.Message.RequestRange(from, to),
                  CardanoBlockFetch.payloadCodec()
                )
                .fold(e => IO.raiseError(RuntimeException(e.message)), IO.pure)
              _ <- c.send(request)
              ended <- serving.joinWithNever
            yield ended
          }
        }
        seen <- asked.get
      yield (outcome, seen)
    for
      origin <- exchange(Point.Origin, Peers.point(2))
      refused <- exchange(Peers.point(3), Peers.point(1))
      inBatch <- exchange(Peers.point(1), Peers.point(2))
    yield
      assertEquals(
        origin,
        (Right(Left(NetworkError.RangeRefused(NetworkError.RangeRefusal.NoGenesisBlock))), Vector())
      )
      assertEquals(
        refused,
        (
          Right(Left(NetworkError.RangeRefused(invalid))),
          Vector(Peers.point(3) -> Peers.point(1))
        )
      )
      assertEquals(
        inBatch,
        (
          Right(Left(NetworkError.RangeRefused(collected))),
          Vector(Peers.point(1) -> Peers.point(2))
        )
      )

  test("KeepAlive server echoes cookies and stops on Done"):
    typed {
      linked(protocols = Set(8)).use { (client, server) =>
        for
          c <- client.channel(8)
          s <- server.channel(8, Mux.Role.Responder)
          serving <- typed(KeepAliveServer.run(s)).start
          api <- KeepAliveClient(c)
          a <- api.ping
          b <- api.ping
          done <- KeepAlive
            .encode(
              KeepAlive.State.Client,
              KeepAlive.Role.Client,
              KeepAlive.Message.Done
            )
            .fold(e => IO.raiseError(RuntimeException(e.toString)), IO.pure)
          _ <- c.send(done)
          ended <- serving.joinWithNever
        yield (a >= Duration.Zero, b >= Duration.Zero, ended)
      }
    }.map(r => assertEquals(r, Right((true, true, Right(())))))

  test("KeepAlive server: a silent client times out"):
    typed {
      linked(protocols = Set(8)).use { (_, server) =>
        server
          .channel(8, Mux.Role.Responder)
          .flatMap(KeepAliveServer.run(_, KeepAliveServer.Settings(idleTimeout = 50.millis)))
      }
    }.map(r => assert(r.left.exists(_.isInstanceOf[NetworkError.Timeout]), r.toString))

  test("TxSubmission2: the server collects what the client offers, skipping known transactions"):
    val txs = (1 to 6).map(txBytes).toVector
    val ids = txs.map(t => TxSubmission2.bodyId(t).toOption.get)
    for
      received <- SignallingRef[IO, Vector[Bytes]](Vector.empty)
      held <- SignallingRef[IO, Vector[TxSubmissionClient.Held]](Vector.empty)
      emptied <- Deferred[IO, Unit]
      txBodies = txs.map(t => TxSubmission2.bodyId(t).toOption.get -> t).toMap
      source = new TxSubmissionClient.Source[IO]:
        def reader = TxSubmission2Fixtures.structural
        def after(ticket: Long, max: Int) =
          held.get.map(_.filter(_.ticket > ticket).take(max))
        def awaitAfter(ticket: Long) =
          held.get.flatMap(h =>
            if h.exists(_.ticket > ticket) then IO.unit
            else emptied.complete(()) *> held.waitUntil(_.exists(_.ticket > ticket))
          )
        def bodies(requests: Vector[(Bytes, Long)]) =
          TxSubmissionClient.immutableBodies[IO](id =>
            IO.pure(
              txBodies
                .get(id)
                .map(
                  xyz.kd5ujc.scarab.protocol.TxSubmission2
                    .EraTx(xyz.kd5ujc.scarab.protocol.Era.Conway, _)
                )
            )
          )(requests)
      sink = new TxSubmissionServer.Sink[IO]:
        def reader = TxSubmission2Fixtures.structural
        def known(id: Bytes) = IO.pure(id == ids(1))
        def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
            cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
        ) = received.update(_ ++ originals.map(_.original)).as(originals.size)
      outcome <- typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4, Mux.Role.Responder)
            _ <- typed(TxSubmissionClient.run(c, source)).start
            _ <- typed(TxSubmissionServer.run(s, sink)).start
            // the server's first request blocks on an empty source
            _ <- emptied.get.timeout(5.seconds)
            _ <- held.set(
              ids.zipWithIndex
                .take(5)
                .map((id, i) =>
                  TxSubmissionClient
                    .Held(id, txs(i).size, i + 1L, xyz.kd5ujc.scarab.protocol.Era.Conway)
                )
            )
            _ <- received.waitUntil(_.size >= 4).timeout(5.seconds)
            // later arrivals are offered too
            _ <- held.update(
              _ :+ TxSubmissionClient.Held(
                ids(5),
                txs(5).size,
                6L,
                xyz.kd5ujc.scarab.protocol.Era.Conway
              )
            )
            _ <- received.waitUntil(_.size >= 5).timeout(5.seconds)
          yield ()
        }
      }
      got <- received.get
    yield
      assertEquals(outcome, Right(()))
      assertEquals(got, txs.patch(1, Nil, 1))

  test("TxSubmission2: client and server relay transactions across every Shelley-based era"):
    import xyz.kd5ujc.scarab.protocol.Era
    import xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx
    val shelleyBased = Vector(
      Era.Shelley,
      Era.Allegra,
      Era.Mary,
      Era.Alonzo,
      Era.Babbage,
      Era.Conway,
      Era.Dijkstra
    )
    val txForEra: (Era, Int) => Bytes = (era, n) =>
      era match
        case Era.Shelley | Era.Allegra | Era.Mary | Era.Dijkstra =>
          Bytes(Vector(0x83, 0xa1, n, 0x01, 0xa0, 0xf6).map(_.toByte))
        case Era.Byron | Era.Alonzo | Era.Babbage | Era.Conway =>
          Bytes(Vector(0x84, 0xa1, n, 0x01, 0xa0, 0xf5, 0xf6).map(_.toByte))
    val eraTxs = shelleyBased.zipWithIndex.map((e, i) => EraTx(e, txForEra(e, i + 1)))
    val eraIds = eraTxs.map(t =>
      TxSubmission2
        .eraBodyId(t)(using TxSubmission2Fixtures.structural)
        .fold(e => fail(e.message), identity)
    )
    val knownId = eraIds(2).id // Mary tx known by hash
    val byId = eraIds.map(_.id).zip(eraTxs).toMap
    for
      received <- SignallingRef[IO, Vector[EraTx]](Vector.empty)
      traced <- Ref.of[IO, Vector[DiffusionEvent]](Vector.empty)
      held <- SignallingRef[IO, Vector[TxSubmissionClient.Held]](
        eraIds.zip(eraTxs).zipWithIndex.map { case ((tid, etx), i) =>
          TxSubmissionClient.Held(tid.id, etx.original.size, i + 1L, tid.era)
        }
      )
      source = new TxSubmissionClient.Source[IO]:
        def reader = TxSubmission2Fixtures.structural
        def after(ticket: Long, max: Int) =
          held.get.map(_.filter(_.ticket > ticket).take(max))
        def awaitAfter(ticket: Long) =
          held.waitUntil(_.exists(_.ticket > ticket))
        def bodies(requests: Vector[(Bytes, Long)]) =
          TxSubmissionClient.immutableBodies[IO](id => IO.pure(byId.get(id)))(requests)
      sink = new TxSubmissionServer.Sink[IO]:
        def reader = TxSubmission2Fixtures.structural
        def known(id: Bytes) = IO.pure(id == knownId)
        def submit(originals: Vector[EraTx])(using
            cats.mtl.Raise[IO, NetworkError]
        ) = received.update(_ ++ originals).as(originals.size - 1)
      outcome <- typed {
        linked(protocols = Set(4)).use { (client, server) =>
          for
            c <- client.channel(4)
            s <- server.channel(4, Mux.Role.Responder)
            _ <- (
              Resource.make(typed(TxSubmissionClient.run(c, source)).start)(_.cancel),
              Resource.make(
                typed(
                  TxSubmissionServer
                    .run(s, sink, trace = Some(event => traced.update(_ :+ event)))
                ).start
              )(_.cancel)
            ).tupled.use { (cFiber, sFiber) =>
              val earlyExit = IO
                .race(
                  cFiber.joinWithNever.map("client" -> _),
                  sFiber.joinWithNever.map("server" -> _)
                )
                .flatMap {
                  case Left((who, Left(err)))  => IO.raiseError(RuntimeException(s"$who: $err"))
                  case Right((who, Left(err))) => IO.raiseError(RuntimeException(s"$who: $err"))
                  case Left((who, Right(()))) =>
                    IO.raiseError(RuntimeException(s"$who exited early"))
                  case Right((who, Right(()))) =>
                    IO.raiseError(RuntimeException(s"$who exited early"))
                }
              IO.race(earlyExit, received.waitUntil(_.size >= eraTxs.size - 1).timeout(5.seconds))
                .void
            }
          yield ()
        }
      }
      got <- received.get
      events <- traced.get
    yield
      assertEquals(outcome, Right(()))
      assertEquals(got, eraTxs.patch(2, Nil, 1))
      // each reply's transactions are told of before the mempool has them; the last reply's outcome
      // may still be to come when the wait ends
      val counts = events.collect { case DiffusionEvent.TransactionsCollected(n) => n }
      assertEquals(counts.sum, eraTxs.size - 1)
      assertEquals(
        events.take(2 * counts.size - 1),
        counts
          .flatMap(n =>
            Vector(
              DiffusionEvent.TransactionsCollected(n),
              DiffusionEvent.TransactionsProcessed(n - 1, 1)
            )
          )
          .take(2 * counts.size - 1)
      )

  test("an idle duplex TxSubmission2 responder keeps the bearer usable and cancels with its owner"):
    val chain = new Chain(Vector(1, 2, 3))
    val duplexClient = Mux.Config(role = Mux.Role.Initiator, duplex = true)
    val duplexServer = Mux.Config(role = Mux.Role.Responder, duplex = true)
    for unbounded <- Settled { settle =>
        typed {
          linked(
            protocols = NodeToNodeServer.Protocol,
            client = duplexClient,
            server = duplexServer
          ).use { (local, remote) =>
            for
              during <- NodeToNodeServer.start(local, handlers(chain)).use { _ =>
                for
                  // the server's responders are installed and idle
                  _ <- settle
                  channel <- remote.channel(Protocols.ChainSync, Mux.Role.Initiator)
                  api <- ChainSyncClient(channel, ChainSyncFixtures.rawItem)
                  intersection <- api.findIntersect(Vector(Point.Origin))
                  stillOpen <- IO.race(local.closed, settle)
                yield (intersection, stillOpen.isRight)
              }
              channel <- remote.channel(Protocols.TxSubmission2, Mux.Role.Initiator)
              init = TxSubmission2
                .encode(
                  TxSubmission2.State.Init,
                  ChainSync.Role.Client,
                  TxSubmission2.Message.Init
                )
                .fold(e => fail(e.message), identity)
              // The settle branch: every fiber has done all it can, and the responder has not
              // replied
              reply <- channel.send(init) *> IO
                .race(
                  channel
                    .recvPrefix(TxSubmission2.maxMessageBytes(TxSubmission2.State.Idle))(
                      TxSubmission2.decodePrefix(TxSubmission2.State.Idle, ChainSync.Role.Server, _)
                    )
                    .map(Some(_)),
                  settle.as(Option.empty[TxSubmission2.Message])
                )
                .map(_.merge)
            yield (during, reply)
          }
        }
      }
    yield assert(
      unbounded.exists { case ((intersection, stillOpen), reply) =>
        intersection.nonEmpty && stillOpen && reply.isEmpty
      }
    )

  test("duplex: one bearer carries a client and a server of the same protocol both ways"):
    val mine = Chain(Vector(1, 2, 3))
    val theirs = Chain(Vector(7, 8))
    typed {
      Resource
        .eval(Bearer.inMemory[IO]())
        .flatMap { (a, b) =>
          (
            Mux.resource(a, Set(0, 2), Mux.Config(role = Mux.Role.Initiator, duplex = true)),
            Mux.resource(b, Set(0, 2), Mux.Config(role = Mux.Role.Responder, duplex = true))
          ).tupled
        }
        .use { (left, right) =>
          for
            lServer <- left.channel(2, Mux.Role.Responder)
            lClient <- left.channel(2, Mux.Role.Initiator)
            rServer <- right.channel(2, Mux.Role.Responder)
            rClient <- right.channel(2, Mux.Role.Initiator)
            _ <- typed(
              mine.source.use(ChainSyncServer.run(lServer, ChainSyncFixtures.rawItem, _))
            ).start
            _ <- typed(
              theirs.source.use(ChainSyncServer.run(rServer, ChainSyncFixtures.rawItem, _))
            ).start
            leftApi <- ChainSyncClient(lClient, ChainSyncFixtures.rawItem)
            rightApi <- ChainSyncClient(rClient, ChainSyncFixtures.rawItem)
            _ <- leftApi.findIntersect(Vector(Point.Origin))
            _ <- rightApi.findIntersect(Vector(Point.Origin))
            // both directions at once
            pair <- (leftApi.requestNext, rightApi.requestNext).parTupled
          yield pair
        }
    }.map(r =>
      assertEquals(
        r,
        Right(
          (
            ChainSyncClient.Update.RollForward(header(7), Peers.tip(8)),
            ChainSyncClient.Update.RollForward(header(1), Peers.tip(3))
          )
        )
      )
    )

  test("a connection that is not duplex closes on the other side's mode bit"):
    typed {
      linked(
        protocols = Set(2),
        client = Mux.Config(role = Mux.Role.Responder),
        server = Mux.Config(role = Mux.Role.Responder)
      ).use { (client, server) =>
        for
          c <- client.channel(2)
          _ <- c.send(Bytes(Vector(0x81.toByte, 0x00)))
          reason <- server.closed.timeout(2.seconds)
        yield reason
      }
    }.map {
      case Right(reason) =>
        assertEquals(
          reason,
          NetworkError.IllegalTransition(
            Protocols.ChainSync,
            NetworkError.RuntimeViolation.WrongModeBit
          )
        )
      case other => fail(other.toString)
    }

  test("a client that breaks the protocol ends the connection with a typed error, nothing escapes"):
    // each server fiber runs in an error scope of its own and ends the connection with a value;
    // the suite runs on a runtime that fails the test on any fiber that dies unobserved
    typed {
      linked(
        protocols = Set(0, 2, 3, 4, 8),
        server = Mux.Config(role = Mux.Role.Responder)
      ).use { (client, server) =>
        NodeToNodeServer
          .start(server, handlers(Chain(Vector(1, 2, 3))))
          .use { _ =>
            for
              c <- client.channel(2)
              // not a ChainSync message in the idle state
              _ <- c.send(Bytes(Vector(0x82.toByte, 0x09, 0x00)))
              reason <- server.closed.timeout(2.seconds)
            yield reason
          }
      }
    }.map {
      case Right(NetworkError.Decode(protocol, _)) => assertEquals(protocol, Protocols.ChainSync)
      case other                                   => fail(s"unexpected $other")
    }

  test("TCP: a node-to-node client connects to the accepting server and syncs"):
    val chain = Chain(Vector(1, 2, 3))
    typed {
      Listeners
        .loopback[NetworkError]()((_, error) => IO(fail(error.toString))) { (bearer, _) =>
          typed(Served.accept(bearer, magic, handlers(chain))).void
        }
        .flatMap(bound =>
          NodeToNode.connect[IO, Bytes](
            SocketAddress(bound.host, bound.port),
            magic,
            ChainSyncFixtures.rawItem
          )
        )
        .use { connection =>
          for
            found <- connection.chainSync.findIntersect(Vector(Point.Origin))
            first <- connection.chainSync.requestNext
            blocks <- connection.blockFetch.requestRange(Peers.point(1), Peers.point(3))
          yield (connection.version, found, first, blocks)
        }
    }.map(r =>
      assertEquals(
        r,
        Right(
          (
            15,
            Some(Point.Origin -> Peers.tip(3)),
            ChainSyncClient.Update.RollForward(header(1), Peers.tip(3)),
            Some(Vector(1, 2, 3).map(Peers.block))
          )
        )
      )
    )

  test("TCP: a wrong network magic is refused by the server"):
    val chain = Chain(Vector(1))
    typed {
      Listeners
        .loopback[NetworkError]()((_, error) => IO(fail(error.toString))) { (bearer, _) =>
          typed(Served.accept(bearer, magic, handlers(chain))).void
        }
        .flatMap(bound =>
          NodeToNode.connect[IO, Bytes](
            SocketAddress(bound.host, bound.port),
            magic + 1,
            ChainSyncFixtures.rawItem
          )
        )
        .use(c => IO.pure(c.version))
    }.map(r => assert(r.left.exists(_.isInstanceOf[NetworkError.HandshakeRefused]), r.toString))
