// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchRuntime,
  MonotonicTime,
  RttObservation,
  TimeSpan
}
import xyz.kd5ujc.scarab.node.leiosfetch.{FetchFacts, MemoryLeiosWriter}
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.needed
import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.mtl.Raise
import cats.syntax.all.*
import fs2.io.file.{Files, Path}
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import xyz.kd5ujc.scarab.codec.{Bytes, DomainError}
import xyz.kd5ujc.scarab.ledger.LeiosHeader
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  BytesSize,
  ElId,
  OfferedHalves,
  PeerOffer
}
import xyz.kd5ujc.scarab.network.{
  Bearer,
  ChainSyncServer,
  ChainSyncTimeouts,
  ConnectionEnd,
  FailsOnUncaught,
  HotBundle,
  LeiosFetchInitiator,
  LeiosFetchRequestHandler,
  LeiosInitiator,
  KeepAliveRtt,
  LeiosNotifyInitiator,
  LeiosNotifyServer,
  Mux,
  MuxChannel,
  NetworkError,
  NodeToNode,
  NodeToNodeConnection,
  NodeToNodeServer,
  Peers,
  Protocols,
  Served,
  ProtocolResults,
  ServerHandlers,
  Settled,
  TxSubmissionServer
}
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  ChainSyncFixtures,
  EbPoint,
  HfcHeader,
  IncrementalDecoder,
  LeiosFetch,
  LeiosNotify,
  LeiosWireError,
  ProtocolError,
  TxBitmaps,
  TxSubmission2Fixtures
}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

import Peers.*

/** LeiosFetch and LeiosNotify on the Leios build's node-to-node connections (`withHot`,
  * ouroboros-consensus 2416493b `Ouroboros/Consensus/Network/NodeToNode.hs` 2000-2020 and
  * 2079-2100): one node's client, run by its hot activation, fetches an endorser block and its
  * closure from another's store server through the registered protocols, so the first node's store
  * completes the closure; the LeiosNotify server, with nothing to notify it, holds a peer's
  * requests and answers its quit, so the peer can demote the connection and promote it again; and a
  * release build's connection carries no Leios protocol.
  */
class LeiosFetchRegistrationSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{ok, allowing, word32, slot, tx}

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)
  private val magic = 42L
  private val connection = LeiosPeer(7L, None)
  private val issuer = Bytes(Vector.fill(28)(5.toByte))

  /** The public Leios testnet's announcing header 64849
    * (`fixtures/leios/testnet/headers-notable.tsv`, provenance in its README), the header a relay
    * announces with.
    */
  private val announcingHeader: LeiosHeader =
    java.nio.file.Files
      .readAllLines(java.nio.file.Path.of("fixtures/leios/testnet/headers-notable.tsv"))
      .asScala
      .map(_.split('\t'))
      .collectFirst { case cols if cols(0) == "announcing" => cols(5) }
      .flatMap(hex => Bytes.fromHex(hex).toOption)
      .flatMap(envelope => HfcHeader.decode(envelope).toOption)
      .collect { case HfcHeader.Dijkstra(raw) => raw }
      .flatMap(raw => LeiosHeader.decode(raw).toOption)
      .getOrElse(fail("the fixture's announcing header does not decode"))

  private val source = new ChainSyncServer.Source[IO, Bytes]:
    def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
    def poll = IO.pure(None)
    def await = IO.never[ChainSyncServer.Update[Bytes]]

  private def handlers(leios: Option[xyz.kd5ujc.scarab.network.LeiosFetchRequestHandler[IO]]) =
    ServerHandlers[IO, Bytes](
      ChainSyncFixtures.rawItem,
      Resource.pure(source),
      Peers.blocksOf((_, _) => IO.pure(Peers.unknown)),
      new TxSubmissionServer.Sink[IO]:
        def reader = TxSubmission2Fixtures.structural
        def known(id: Bytes) = IO.pure(false)
        def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
            Raise[IO, NetworkError]
        ) = IO.pure(0)
      ,
      leiosFetch = leios
    )

  private def store(dir: Path): Resource[IO, RocksLeiosStore[IO]] =
    LeiosStoreLocks
      .resource[IO]
      .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir, locks)))

  /** Our side of the connection over `bearer`, initiator only, its hot protocols activated with
    * `leios` 's LeiosFetch client, until `use` ends.
    */
  private def activated[A](
      bearer: Bearer[IO],
      leios: KeepAliveRtt.Reader[IO] => LeiosFetchInitiator[IO]
  )(
      use: IO[A]
  )(using Net): IO[A] = activatedWith(bearer, leios)(_ => use)

  /** The same, `use` given the connection's protocol results. */
  private def activatedWith[A](
      bearer: Bearer[IO],
      leios: KeepAliveRtt.Reader[IO] => LeiosFetchInitiator[IO]
  )(use: ProtocolResults[IO, Unit] => IO[A])(using Net): IO[A] =
    NodeToNode
      .warmOverWithResults[IO, Bytes, Unit](
        bearer,
        magic,
        ChainSyncFixtures.rawItem,
        (),
        LeiosFetchRig.dialling
      )
      .flatMap(warm =>
        Resource
          .eval(
            warm.applications.activateHot *> warm.applications.startHot(false, leiosFetch = true)
          )
          .flatMap(results =>
            warm
              .startHotProtocols(
                results,
                None,
                None,
                ChainSyncTimeouts.PeerTrust.Untrustable,
                None,
                leiosFetch = Some(leios(warm.keepAliveRtt))
              )
              .as(warm.applications)
          )
      )
      .use(use)

  dirs.test(
    "a node fetches an endorser block and its closure from a peer's store over its hot protocols"
  ) { dir =>
    val txs = Vector.tabulate(40)(tx)
    val eb = LeiosStoreSuite.eb(
      NonEmptyVector.fromVectorUnsafe(txs.map(t => LeiosEb.hashTx(t) -> word32(t.size.toLong)))
    )
    val p = EbPoint(slot(10), LeiosEb.hashOf(eb.transactions.toVector))
    val size = BytesSize.wrap(eb.encoded.size.toLong)
    val closure = BytesSize.wrap(txs.map(_.size.toLong).sum)
    (store(dir / "a"), store(dir / "b")).tupled.use { (ours, theirs) =>
      for
        _ <- ok(
          LeiosFetchRig.write(theirs, p, eb, txs.zipWithIndex.map((t, i) => i -> t))
        )
        acquired <- LeiosAcquired.create[IO]
        node <- LeiosFetchRig.node(ours, acquired.acquisitions)
        // the endorser block is focused, and the peer offers its body and its closure
        _ <- LeiosFetchRig.tracked(node, AnnouncementFields(ElId(p.slot, issuer), p.hash, size))
        (a, b) <- Bearer.inMemory[IO](64)
        // another peer's LeiosNotify server holds three requests and is told of the endorser
        // block, whose body and closure the fetch then brings: it is offered both (the relay,
        // `hLeiosNotifyServer`'s pump at ouroboros-consensus 2416493b). The fetched-from peer's own
        // offers are recorded once its client is registered, under its registration
        announcement = AnnouncingHeader(
          announcingHeader,
          AnnouncementFields(ElId(p.slot, issuer), p.hash, size)
        )
        fetched <- node.notifier(LeiosVotesSuite.noVotes).flatTap(_.pump.background).use {
          downstream =>
            downstream.requested.replicateA_(3) *>
              LeiosFetchRig.announced(node.central, ShouldRelay.DoRelay, announcement) *>
              typed(
                Served
                  .accept(
                    b,
                    magic,
                    handlers(Some(LeiosFetchStoreHandler(theirs))),
                    LeiosFetchRig.accepting
                  )
                  .background
                  .surround(
                    activated(a, node.initiator(connection, _))(
                      LeiosFetchRig
                        .running(node, Some(p.slot))
                        .surround(
                          LeiosFetchRig.offering(node, connection)(
                            Vector(
                              p -> PeerOffer(
                                Some(
                                  EbBounds(
                                    size,
                                    closure,
                                    xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(-1L)
                                  )
                                ),
                                OfferedHalves.BodyAndClosure(size)
                              )
                            )
                          )(acquired.next)
                        )
                        .timeout(30.seconds)
                    )
                  )
              ).product(downstream.next.replicateA(3))
        }
        (completed, relayed) = fetched
        whole <- ok(ours.lookupEbClosure(p))
      yield
        assertEquals(completed, Right(p))
        assertEquals(whole.map(_.map(_._2)), Some(txs))
        assertEquals(
          relayed,
          List(
            LeiosNotifyServer.Reply.Announcement(HfcHeader.Dijkstra(announcingHeader.raw)),
            LeiosNotifyServer.Reply.BlockOffer(p, word32(size.toLong)),
            LeiosNotifyServer.Reply.BlockTxsOffer(p)
          )
        )
    }
  }

  dirs.test("the hot protocols' Terminate lets the LeiosFetch client finish before the release") {
    dir =>
      (store(dir / "a"), store(dir / "b")).tupled.use { (ours, theirs) =>
        for
          node <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(ours, _))
          (a, b) <- Bearer.inMemory[IO](64)
          // the activation is released as soon as the hot protocols are told to stop
          stoppedAtOnce = (net: Net) ?=>
            activatedWith(a, node.initiator(connection, _))(results =>
              results.terminateHot.as(results)
            ).flatMap(_.snapshot.map(_.entries.get(Protocols.LeiosFetch).map(_.result)))
          ended <- typed(
            Served
              .accept(
                b,
                magic,
                handlers(Some(LeiosFetchStoreHandler(theirs))),
                LeiosFetchRig.accepting
              )
              .background
              .surround(stoppedAtOnce)
          )
          left <- node.shared.facts.peers.map(_.registered)
        yield
          assertEquals(ended, Right(Some(ProtocolResults.Result.Returned(()))))
          // the client's bracket is released: the peer is no longer live
          assert(left.isEmpty)
      }
  }

  dirs.test(
    "a hot session that ends cleanly, the governor not yet told, ends its LeiosFetch client"
  ) { dir =>
    (store(dir / "a"), store(dir / "b")).tupled.use { (ours, theirs) =>
      for
        node <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(ours, _))
        (a, b) <- Bearer.inMemory[IO](64)
        // ChainSync returned: the session ends the hot protocols on the wire and releases the
        // activation, and only then does the governor tell them to stop and wait for them all
        program = typed(
          Served
            .accept(
              b,
              magic,
              handlers(Some(LeiosFetchStoreHandler(theirs))),
              LeiosFetchRig.accepting
            )
            .background
            .surround(
              NodeToNode
                .warmOverWithResults[IO, Bytes, Unit](
                  a,
                  magic,
                  ChainSyncFixtures.rawItem,
                  (),
                  LeiosFetchRig.dialling
                )
                .use(warm =>
                  (warm.applications.activateHot *>
                    warm.applications.startHot(false, leiosFetch = true)).flatMap(results =>
                    warm
                      .startHotProtocols(
                        results,
                        None,
                        None,
                        ChainSyncTimeouts.PeerTrust.Untrustable,
                        None,
                        leiosFetch = Some(node.initiator(connection, warm.keepAliveRtt))
                      )
                      .use(_.finishGracefully(false))
                  ) *> warm.applications.terminateHot *>
                    warm.applications.awaitAll(Set(ProtocolResults.Temperature.Hot))
                )
            )
        )
        // no time passes: every result is in at once, none waits out the deactivation's 300 s
        control <- TestControl.execute(program)
        _ <- control.tick
        outcome <- control.results
        left <- node.shared.facts.peers.map(_.registered)
      yield
        outcome match
          case Some(Outcome.Succeeded(results)) =>
            assertEquals(
              results,
              Right(
                ProtocolResults.LastToFinish.AllSucceeded(
                  Map(
                    Protocols.ChainSync -> (),
                    Protocols.BlockFetch -> (),
                    Protocols.LeiosFetch -> ()
                  )
                )
              )
            )
          case other => fail(s"the hot protocols' results are not all in: $other")
        assert(left.isEmpty)
    }
  }

  /** An endorser block a peer offers whole, with its transactions. */
  private final case class Offered(eb: LeiosEb, txs: Vector[Bytes], slotNo: Int):
    val point: EbPoint = EbPoint(slot(slotNo), LeiosEb.hashOf(eb.transactions.toVector))
    val size: BytesSize = BytesSize.wrap(eb.encoded.size.toLong)
    val announced: AnnouncementFields =
      AnnouncementFields(ElId(point.slot, issuer), point.hash, size)
    val offer: PeerOffer = PeerOffer(
      Some(
        EbBounds(
          size,
          BytesSize.wrap(txs.map(_.size.toLong).sum),
          xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(-1L)
        )
      ),
      OfferedHalves.BodyAndClosure(size)
    )

  private def offered(slotNo: Int, from: Int): Offered =
    val txs = Vector.tabulate(40)(i => tx(from + i))
    Offered(LeiosFetchRig.endorsing(NonEmptyVector.fromVectorUnsafe(txs)), txs, slotNo)

  dirs.test(
    "a reply held across a hot demotion is collected, and the next activation fetches on the bearer"
  ) { dir =>
    val blocks = Vector(offered(9, 0), offered(10, 100))
    (store(dir / "a"), store(dir / "b")).tupled.use { (ours, theirs) =>
      for
        _ <- blocks.traverse_(o =>
          ok(LeiosFetchRig.write(theirs, o.point, o.eb, o.txs.zipWithIndex.map((t, i) => i -> t)))
        )
        acquired <- LeiosAcquired.create[IO]
        node <- LeiosFetchRig.node(ours, acquired.acquisitions)
        _ <- blocks.traverse_(o => LeiosFetchRig.tracked(node, o.announced))
        (a, b) <- Bearer.inMemory[IO](64)
        demote <- Deferred[IO, Unit]
        demoted <- Deferred[IO, Unit]
        asked <- Ref.of[IO, Int](0)
        gates <- Deferred[IO, Unit].replicateA(2)
        served = LeiosFetchStoreHandler(theirs)
        // the first two body requests, one for each endorser block, wait for a gate each
        holding = new LeiosFetchRequestHandler[IO]:
          def block(point: EbPoint)(using Raise[IO, NetworkError]) =
            asked.getAndUpdate(_ + 1).flatMap(n => gates.get(n.toLong).traverse_(_.get)) *>
              served.block(point)
          def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
            served.blockTxs(point, bitmaps)
        program = typed(
          Served
            .accept(b, magic, handlers(Some(holding)), LeiosFetchRig.accepting)
            .background
            .surround(
              NodeToNode
                .warmOverWithResults[IO, Bytes, Unit](
                  a,
                  magic,
                  ChainSyncFixtures.rawItem,
                  (),
                  LeiosFetchRig.dialling
                )
                .use { warm =>
                  // an activation whose client is offered both endorser blocks, demoted after
                  // `until` as the governor demotes it, with the hot protocols' results
                  def activation[A](until: IO[A]) =
                    (warm.applications.activateHot *>
                      warm.applications.startHot(false, leiosFetch = true))
                      .flatMap(results =>
                        warm
                          .startHotProtocols(
                            results,
                            None,
                            None,
                            ChainSyncTimeouts.PeerTrust.Untrustable,
                            None,
                            leiosFetch = Some(node.initiator(connection, warm.keepAliveRtt))
                          )
                          .use(hot =>
                            LeiosFetchRig.offering(node, connection)(
                              blocks.map(o => o.point -> o.offer)
                            )(
                              until <*
                                warm.applications.terminateHot <* hot.finishGracefully(false)
                            )
                          )
                      )
                      .product(warm.applications.awaitAll(Set(ProtocolResults.Temperature.Hot)))
                  LeiosFetchRig
                    .running(node, Some(slot(10)))
                    .surround(
                      (
                        activation(demote.get) <* demoted.complete(()),
                        activation(acquired.next.replicateA(2).map(_.toSet))
                      ).tupled
                    )
                }
            )
        )
        control <- TestControl.execute(program)
        // each step runs all that can run before the next: both requests are sent, the client is
        // told to stop, and it has the first answer and the stop with the second answer to come
        _ <- control.tickFor(1.second)
        _ <- demote.complete(()) *> control.tickFor(1.second)
        _ <- gates.headOption.traverse_(_.complete(())) *> control.tickFor(1.second)
        held <- (asked.get, demoted.tryGet, control.results).tupled
        _ <- gates.traverse_(_.complete(())) *> control.tickFor(30.seconds)
        outcome <- control.results
        whole <- blocks.traverse(o => ok(ours.lookupEbClosure(o.point)))
      yield
        assertEquals(held, (2, None, None))
        val ended = ProtocolResults.LastToFinish.AllSucceeded(
          Map(Protocols.ChainSync -> (), Protocols.BlockFetch -> (), Protocols.LeiosFetch -> ())
        )
        outcome match
          case Some(Outcome.Succeeded(results)) =>
            assertEquals(results, Right((((), ended), (blocks.map(_.point).toSet, ended))))
          case other => fail(s"the second activation did not fetch: $other")
        assertEquals(whole.map(_.map(_.map(_._2))), blocks.map(o => Some(o.txs)))
    }
  }

  dirs.test("an activation released with its LeiosFetch client running ends it with the cause") {
    dir =>
      (store(dir / "a"), store(dir / "b")).tupled.use { (ours, theirs) =>
        for
          node <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(ours, _))
          (a, b) <- Bearer.inMemory[IO](64)
          // released neither ended on the wire nor told to stop
          released = (net: Net) ?=>
            activatedWith(a, node.initiator(connection, _))(IO.pure)
              .flatMap(_.snapshot.map(_.entries.get(Protocols.LeiosFetch).map(_.result)))
          ended <- typed(
            Served
              .accept(
                b,
                magic,
                handlers(Some(LeiosFetchStoreHandler(theirs))),
                LeiosFetchRig.accepting
              )
              .background
              .surround(released)
          )
          left <- node.shared.facts.peers.map(_.registered)
        yield
          assertEquals(
            ended,
            Right(
              Some(
                ProtocolResults.Result.Errored(
                  NetworkError.BearerClosed(NetworkError.Closure.Aborted)
                )
              )
            )
          )
          assert(left.isEmpty)
      }
  }

  // the connection's Leios clients share the peer's registration, which the first to end takes away
  test("a Leios client's fault ends the connection before the release that ends the others") {
    val fault = NetworkError.LeiosNotifyExcessiveRequests(1)
    for
      (a, b) <- Bearer.inMemory[IO](64)
      gone <- Deferred[IO, Unit]
      ended <- typed(
        Served
          .accept(b, magic, handlers(None), LeiosFetchRig.accepting)
          .background
          .surround(
            NodeToNode
              .warmOverWithResults[IO, Bytes, Unit](
                a,
                magic,
                ChainSyncFixtures.rawItem,
                (),
                LeiosFetchRig.dialling
              )
              .use { warm =>
                // one that fails, whose release takes from the other what it needs, and lets it end
                val failing = new LeiosNotifyInitiator[IO]:
                  def client(using Raise[IO, NetworkError]) =
                    Resource
                      .onFinalize(gone.complete(()) *> warm.mux.closed.void)
                      .as(LeiosInitiator.Client(_ => Raise[IO, NetworkError].raise(fault), IO.unit))
                val sharing = new LeiosFetchInitiator[IO]:
                  def client(using Raise[IO, NetworkError]) = Resource.pure(
                    LeiosInitiator.Client(
                      _ =>
                        gone.get *>
                          Raise[IO, NetworkError]
                            .raise(NetworkError.BearerClosed(NetworkError.Closure.Aborted)),
                      IO.unit
                    )
                  )
                // how the two ended, once both have
                def leiosEnded: IO[Vector[ProtocolResults.Result[Unit]]] =
                  warm.applications.snapshot.flatMap(s =>
                    Vector(Protocols.LeiosFetch, Protocols.LeiosNotify)
                      .traverse(s.entries.get(_).map(_.result))
                      .filterNot(_.contains(ProtocolResults.Result.Running))
                      .fold(s.changed *> leiosEnded)(IO.pure)
                  )
                (warm.applications.activateHot *>
                  warm.applications.startHot(false, leiosFetch = true, leiosNotify = true))
                  .flatMap(results =>
                    warm
                      .startHotProtocols(
                        results,
                        None,
                        None,
                        ChainSyncTimeouts.PeerTrust.Untrustable,
                        None,
                        leiosFetch = Some(sharing),
                        leiosNotify = Some(failing)
                      )
                      .surround((warm.mux.closed, leiosEnded).tupled)
                  )
              }
          )
      )
    yield
      val (closed, results) = ended.fold(e => fail(e.message), identity)
      assertEquals(closed, fault)
      assertEquals(results, Vector.fill(2)(ProtocolResults.Result.Errored[Unit](fault)))
  }

  /** `initiator` , its client's stop returning when all that follows from it has happened: the
    * client has ended, and the peer's registration it shares with the connection's other clients is
    * released.
    */
  private def endingAtOnce(initiator: LeiosNotifyInitiator[IO], settle: IO[Unit]) =
    new LeiosNotifyInitiator[IO]:
      def client(using Raise[IO, NetworkError]) =
        initiator.client.map(made => made.copy(stop = made.stop *> settle))

  /** `initiator` , its client made once `turn` returns. */
  private def startingAfter(initiator: LeiosFetchInitiator[IO], turn: IO[Unit]) =
    new LeiosFetchInitiator[IO]:
      def client(using Raise[IO, NetworkError]) = Resource.eval(turn) *> initiator.client

  /** A hot demotion as `ending` makes it, given the applications and the session's own clean end,
    * in which LeiosNotify's client ends as soon as it is told, and the next activation on the
    * bearer: both clients end well, and the next activation fetches. The reference writes one
    * `Terminate` for all the hot protocols (`PeerStateActions.hs:994-1005` at ouroboros-network
    * b658ab88), which the idle LeiosFetch client takes before anything else
    * (`MiniProtocol/LeiosFetch/Client.hs:97-103` at ouroboros-consensus ee9649b0).
    */
  private def demotedAndPromoted(
      ending: (ProtocolResults[IO, Unit], IO[Unit]) => IO[Unit]
  ): IO[Unit] =
    val block = offered(10, 0)
    Settled(settle =>
      for
        writer <- MemoryLeiosWriter.create()
        node <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(writer, _))
        votes <- LeiosVotes.create[IO](IO.pure(Right(None)), IO.pure(_ => true))
        context = LeiosNotifyContext[IO](
          votes,
          LeiosAdmissionSuite.AtOrigin,
          SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
          _ => IO.unit,
          AnnouncedHeaders(BigInt(21600))
        )
        _ <- LeiosFetchRig.tracked(node, block.announced)
        (a, b) <- Bearer.inMemory[IO](64)
        asked <- Deferred[IO, EbPoint]
        turn <- Deferred[IO, Unit]
        serving = new LeiosFetchRequestHandler[IO]:
          def block(point: EbPoint)(using Raise[IO, NetworkError]) =
            asked.complete(point) *> IO.never
          def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
            IO.raiseError(new AssertionError("no transactions are asked for"))
        outcome <- typed(
          Served
            .accept(b, magic, handlers(Some(serving)), LeiosFetchRig.accepting)
            .background
            .surround(
              NodeToNode
                .warmOverWithResults[IO, Bytes, Unit](
                  a,
                  magic,
                  ChainSyncFixtures.rawItem,
                  (),
                  LeiosFetchRig.dialling
                )
                .use { warm =>
                  def activation[A](use: NodeToNodeConnection[IO, Bytes] => IO[A]): IO[A] =
                    (warm.applications.activateHot *>
                      warm.applications.startHot(false, leiosFetch = true, leiosNotify = true))
                      .flatMap(results =>
                        warm
                          .startHotProtocols(
                            results,
                            None,
                            None,
                            ChainSyncTimeouts.PeerTrust.Untrustable,
                            None,
                            leiosFetch = Some(
                              startingAfter(
                                node.initiator(connection, warm.keepAliveRtt),
                                turn.get
                              )
                            ),
                            leiosNotify = Some(
                              endingAtOnce(node.notifyInitiator(connection, context), settle)
                            )
                          )
                          .use(use)
                      )
                  // LeiosNotify's client runs, then LeiosFetch's, and both are idle when the stop comes
                  val demoted =
                    activation(hot =>
                      settle *> turn.complete(()) *> settle *>
                        ending(warm.applications, hot.finishGracefully(false))
                    ) *> warm.applications.awaitAll(Set(ProtocolResults.Temperature.Hot))
                  val again = activation(_ =>
                    LeiosFetchRig.offering(node, connection)(
                      Vector(block.point -> block.offer)
                    )(asked.get)
                  )
                  LeiosFetchRig.running(node, Some(slot(10))).surround((demoted, again).tupled)
                }
            )
        )
      yield assertEquals(
        outcome,
        Right(
          (
            ProtocolResults.LastToFinish.AllSucceeded(
              Map(
                Protocols.ChainSync -> (),
                Protocols.BlockFetch -> (),
                Protocols.LeiosFetch -> (),
                Protocols.LeiosNotify -> ()
              )
            ),
            block.point
          )
        )
      )
    )

  test(
    "the governor's demotion leaves the bearer usable, though LeiosNotify ends before LeiosFetch has moved on"
  )(demotedAndPromoted((applications, finish) => applications.terminateHot *> finish))

  test(
    "a session's clean end leaves the bearer usable, though LeiosNotify ends before LeiosFetch has moved on"
  )(demotedAndPromoted((applications, finish) => finish *> applications.terminateHot))

  /** The client's side of LeiosNotify on `channel`: messages sent, and replies read in `state`. */
  private final class NotifyClient(channel: MuxChannel[IO])(using Net):
    // the server's replies here carry no header: nothing is read by an era's decoder
    private given LeiosNotify.AnnouncementReader = new LeiosNotify.AnnouncementReader:
      def read(header: HfcHeader): Either[DomainError, Unit] = Right(())
    def send(message: LeiosNotify.Message): IO[Unit] =
      LeiosNotify
        .encode(message)
        .fold(e => IO.raiseError(new AssertionError(e.toString)), channel.send)
    def receive(state: LeiosNotify.State): IO[LeiosNotify.Message] =
      channel.recv(LeiosNotify.SmallByteLimit)(new IncrementalDecoder[LeiosNotify.Message]:
        type Cursor = Unit
        def initial: Cursor = ()
        def resume(cursor: Cursor, input: Bytes) =
          (
            (),
            LeiosNotify.decodePrefix(state, input) match
              case Right((m, n))                   => ChainSync.DecodeResult.Decoded(m, n)
              case Left(LeiosWireError.Incomplete) => ChainSync.DecodeResult.NeedMore
              case Left(e) => ChainSync.DecodeResult.Failed(ProtocolError.Leios(e))
          ))

    /** A conversation as the reference's pipelined client has one
      * (`leiosNotifyClientPeerPipelined`, `LeiosDemoOnlyTestNotify.hs` 523-634): `requests`
      * requests, then the quit, then the replies to what it left outstanding and the server's
      * `MsgDone`.
      */
    def conversation(requests: Int): IO[(Vector[LeiosNotify.Message], LeiosNotify.Message)] =
      send(LeiosNotify.Message.RequestNext).replicateA_(requests) *>
        send(LeiosNotify.Message.Quit) *>
        (
          receive(LeiosNotify.State.Busy).replicateA(requests).map(_.toVector),
          receive(LeiosNotify.State.Quit)
        ).tupled

  /** A Leios build's server over `b`, and our side over `a`, its LeiosNotify channel given to
    * `use`, with how the server's side of the connection ended.
    */
  private def notifying[A](a: Bearer[IO], b: Bearer[IO])(
      use: (NotifyClient, IO[ConnectionEnd]) => IO[A]
  )(using Net): IO[A] =
    Served
      .accept(b, magic, handlers(None), LeiosFetchRig.accepting)
      .background
      .use(end =>
        NodeToNode
          .warmOverWithResults[IO, Bytes, Unit](
            a,
            magic,
            ChainSyncFixtures.rawItem,
            (),
            LeiosFetchRig.dialling
          )
          .use(warm =>
            warm.mux
              .channel(Protocols.LeiosNotify, Mux.Role.Initiator)
              .flatMap(c => use(NotifyClient(c), end.flatMap(_.embedNever)))
          )
      )

  test("the rig's connections agree version 16, the first with the Leios mini-protocols") {
    for
      (a, b) <- Bearer.inMemory[IO](64)
      version <- typed(
        Served
          .accept(b, magic, handlers(None), LeiosFetchRig.accepting)
          .background
          .surround(
            NodeToNode
              .warmOverWithResults[IO, Bytes, Unit](
                a,
                magic,
                ChainSyncFixtures.rawItem,
                (),
                LeiosFetchRig.dialling
              )
              .use(warm => IO.pure(warm.version))
          )
      )
    yield assertEquals(version, Right(16))
  }

  test("the LeiosNotify server holds the requests, answers the quit, and starts again after it") {
    for
      (a, b) <- Bearer.inMemory[IO](64)
      // a demotion with three requests held, a promotion on the same bearer, and a demotion with
      // none held (`start`'s `MsgQuit`)
      conversations <- typed(
        notifying(a, b)((client, _) =>
          (client.conversation(3), client.conversation(1), client.conversation(0)).tupled
        )
      )
    yield
      val canceled = LeiosNotify.Message.Canceled
      val done = LeiosNotify.Message.Done
      assertEquals(
        conversations,
        Right(((Vector.fill(3)(canceled), done), (Vector(canceled), done), (Vector.empty, done)))
      )
  }

  test("a LeiosNotify request beyond the pipelining depth ends the connection") {
    for
      (a, b) <- Bearer.inMemory[IO](64)
      ended <- typed(
        notifying(a, b)((client, end) =>
          client
            .send(LeiosNotify.Message.RequestNext)
            .replicateA_(LeiosNotifyServer.PipelineDepth) *>
            client.send(LeiosNotify.Message.RequestNext) *> end
        )
      )
    yield assertEquals(
      ended,
      Right(
        ConnectionEnd.Failed(
          NetworkError.LeiosNotifyExcessiveRequests(LeiosNotifyServer.PipelineDepth)
        )
      )
    )
  }

  // `originalRtt` (`Ouroboros/Consensus/Network/NodeToNode.hs:1525-1531` at ouroboros-consensus
  // ee9649b0)
  test("the fetch has a connection's round trip as its KeepAlive last measured it") {
    val facts = (node: LeiosFetchNode[IO]) => node.shared.facts
    def measured(node: LeiosFetchNode[IO]): IO[Vector[Option[RttObservation]]] =
      facts(node).facts.flatMap(state =>
        needed(
          facts(node).withRoundTrips(read =>
            state.sessions.values.toVector
              .map(s => read(s.roundTrips))
              .pure[[X] =>> FetchRuntime.Transact[
                FetchFacts.RoundTrips,
                LeiosPeerLifetimeId[LeiosPeer],
                X
              ]]
          )
        )
      )
    def observed(rtt: KeepAliveRtt): Vector[Option[RttObservation]] =
      Vector(Some(RttObservation(TimeSpan.of(rtt.duration), MonotonicTime.of(rtt.completedAt))))
    val first = KeepAliveRtt(100.millis, 1.second)
    val second = KeepAliveRtt(200.millis, 2.seconds)
    Settled(settle =>
      for
        writer <- MemoryLeiosWriter.create()
        node <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(writer, _))
        opened <- KeepAliveRtt.Registration.resource[IO].allocated
        (registration, retired) = opened
        _ <- registration.sampled(first, identity)
        seen <- typed(
          node
            .initiator(connection, registration.reader)
            .client
            .use(_ =>
              for
                // there before the first request
                atOnce <- measured(node)
                _ <- registration.sampled(second, identity) *> settle
                later <- measured(node)
                _ <- retired *> settle
                ended <- measured(node)
              yield (atOnce, later, ended)
            )
        )
      yield assertEquals(seen, Right((observed(first), observed(second), Vector(None))))
    )
  }

  dirs.test("a release build's connection carries no Leios protocol: a LeiosFetch SDU ends it") {
    _ =>
      val sending = new LeiosFetchInitiator[IO]:
        def client(using Raise[IO, NetworkError]) = Resource.pure(
          LeiosInitiator.Client(
            channel =>
              LeiosFetch
                .encode(LeiosFetch.Message.Done)
                .fold(e => IO.raiseError(new AssertionError(e.toString)), channel.send) *> IO.never,
            IO.unit
          )
        )
      // a release build adds nothing to the multiplexer's protocols
      assertEquals(HotBundle.Release.protocols, Set.empty[Int])
      assertEquals(NodeToNodeServer.Protocol.contains(Protocols.LeiosFetch), false)
      for
        (a, b) <- Bearer.inMemory[IO](64)
        // the release build's side accepts, and the connection ends with what ended it there
        ended <- typed(
          Served
            .accept(b, magic, handlers(None), NodeToNodeServer.Settings())
            .background
            .use(end => activated(a, _ => sending)(end.flatMap(_.embedNever)))
        )
      yield ended match
        case Right(
              ConnectionEnd.Failed(
                NetworkError.IllegalTransition(
                  protocol,
                  NetworkError.RuntimeViolation.UnexpectedProtocol(unexpected)
                )
              )
            ) =>
          assertEquals((protocol, unexpected), (Protocols.LeiosFetch, Protocols.LeiosFetch))
        case other => fail(s"not ended over the unexpected protocol: $other")
  }
