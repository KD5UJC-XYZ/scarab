// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.mtl.{Handle, Raise, Stateful}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.io.file.{Files, Path}
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Base64
import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  EbBounds,
  ElId,
  OfferedHalves,
  PeerOffer
}
import xyz.kd5ujc.scarab.ledger.{
  HeaderError,
  HeaderStructureProblem,
  InvalidOffer,
  LeiosNotifyFault,
  NodeError,
  PeerError
}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.node.leiosfetch.MemoryLeiosWriter
import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import xyz.kd5ujc.scarab.protocol.{
  ReferenceBuild,
  ChainSync,
  EbPoint,
  LeiosFetchFault,
  NtNHeader,
  ReferenceBuild,
  TxBitmaps,
  TxSubmission2
}
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance
import xyz.kd5ujc.scarab.protocol.LeiosWord.{Word32, Word64}
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

/** The LeiosFetch client of a connection the node opened ([[OutboundPeers]], the one owner of the
  * client) when the connection ends. An idle client waits for the node's next request and not for
  * the peer, as the reference's does, so nothing in it sees the bearer close: the connection's
  * owner does, and cancels the connection's hot protocols. And it shares the peer's registration
  * with the connection's ChainSync and LeiosNotify clients, so that where one of the three ends at
  * a fault the others end with it: what the node is told then is the fault, never the ends it
  * caused.
  */
class LeiosFetchConnectionSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{allowing, slot}

  private val magic = 42L
  private val address = InMemoryPeers.address(9)
  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private val eb: LeiosEb = LeiosFetchRig.endorsing(NonEmptyVector.one(LeiosStoreSuite.tx(1)))
  private val point = EbPoint(slot(10), LeiosEb.hashOf(eb.transactions.toVector))

  private val size: BytesSize = BytesSize.wrap(eb.encoded.size.toLong)
  private val announced: AnnouncementFields =
    AnnouncementFields(ElId(point.slot, Bytes(Vector.fill(28)(5.toByte))), point.hash, size)

  /** An offer of the endorser block's body. */
  private val offer: PeerOffer = PeerOffer(
    Some(EbBounds(size, BytesSize.wrap(1000), Word64.fromUnsigned(1000L))),
    OfferedHalves.Body(size)
  )

  /** A peer with no chain, whose LeiosFetch server answers with the endorser block and records the
    * points it is asked for.
    */
  private def handlers(
      asked: Ref[IO, Vector[EbPoint]],
      body: Bytes = eb.encoded,
      notifying: Option[LeiosNotifyServer.Replies[IO]] = None
  ): ServerHandlers[IO, NtNHeader] =
    ServerHandlers(
      NtNHeader.codec,
      Resource.pure(new ChainSyncServer.Source[IO, NtNHeader]:
        def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
        def poll = IO.pure(None)
        def await = IO.never[ChainSyncServer.Update[NtNHeader]]),
      new BlockFetchServer.Blocks[IO]:
        def range(from: ChainSync.Point, to: ChainSync.Point)(using Raise[IO, NetworkError]) =
          IO.pure(Peers.unknown)
      ,
      new TxSubmissionServer.Sink[IO]:
        def reader = RelayedTransactions
        def known(id: Bytes) = IO.pure(false)
        def submit(originals: Vector[TxSubmission2.EraTx])(using Raise[IO, NetworkError]) =
          IO.pure(0)
      ,
      leiosFetch = Some(new LeiosFetchRequestHandler[IO]:
        def block(point: EbPoint)(using Raise[IO, NetworkError]) =
          asked.update(_ :+ point).as(body)
        def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
          IO.raiseError(new AssertionError("no transactions are asked for"))),
      leiosNotify = notifying.map(IO.pure)
    )

  /** The node's outbound side over `peers`, its network `network` (the Leios build's), with the
    * fetch `leios` , the LeiosNotify client of `notify` if it is given, and `lost` told why a
    * connection was lost. The session over a connection ends as `session` does: by default never on
    * its own, so that only the connection's owner can end its hot protocols.
    */
  private def outbound(
      peers: InMemoryPeers,
      leios: LeiosFetchNode[IO],
      session: IO[Option[PeerError]] = IO.never,
      notify: Option[LeiosNotifyContext[IO]] = None,
      lost: PeerError => IO[Unit] = _ => IO.unit,
      network: NodeToNode.Settings = LeiosFetchRig.dialling
  ): Resource[IO, OutboundPeers[IO, PeerNetwork.Addr]] =
    for
      node <- NodeScope.resource
      supervisor <- Supervisor[IO](await = false)
      monitors <- Supervisor[IO](await = false)
      outbound <- Resource.eval {
        given Handle[IO, NodeError] = node
        for
          pool <- BlockPool.ofDefaultBuild[IO]
          manager <- ConnectionManager.create[IO]()
          metrics <- Ref.of[IO, PeerMetrics[PeerNetwork.Addr]](PeerMetrics.empty())
          outbound <- OutboundPeers.create(
            peers,
            manager,
            OutboundPeers.Config(),
            OutboundPeers.Hot[IO](
              magic = magic,
              network = network,
              peer = Peer.Settings(
                SocketAddress(host"127.0.0.1", port"3001"),
                magic,
                byronEpochSlots = 21600
              ),
              follow = (_, _) => session.flatMap(_.traverse_(_.raise[IO, Unit])),
              heightSnapshot = ChainSyncHeights.origin,
              headers = None,
              transactions = None,
              observe = None,
              pool = pool,
              versus = _ => IO.pure(Gsm.Candidate.DoesNotIntersect),
              lost = lost,
              fatal = problem => IO.raiseError(new AssertionError(problem.toString)),
              leios = Some(leios),
              leiosNotify = notify
            ),
            supervisor,
            monitors,
            _ => IO.unit,
            RefStateful(metrics): Stateful[IO, PeerMetrics[PeerNetwork.Addr]]
          )
        yield outbound
      }
    yield outbound

  private def fetching(dir: Path): Resource[IO, LeiosFetchNode[IO]] =
    for
      locks <- LeiosStoreLocks.resource[IO]
      store <- allowing(RocksLeiosStore.resource[IO](dir, locks))
      acquired <- Resource.eval(LeiosAcquired.create[IO])
      node <- Resource.eval(LeiosFetchRig.node(store, acquired.acquisitions))
    yield node

  dirs.test("an idle LeiosFetch client ends with its connection when the peer closes the bearer") {
    dir =>
      Settled(settle =>
        fetching(dir / "leios").use { node =>
          for
            asked <- Ref.of[IO, Vector[EbPoint]](Vector.empty)
            peers <- InMemoryPeers.create(
              magic,
              LeiosFetchRig.accepting
            )
            _ <- peers.serve(address, handlers(asked))
            seen <- (
              outbound(peers, node),
              LeiosFetchRig.running(node, Some(point.slot))
            ).tupled.use { (outbound, _) =>
              for
                established <- outbound.establish(
                  address,
                  DiffusionMode.InitiatorOnly,
                  Provenance.Outbound
                )
                activated <- outbound.activate(address)
                registered <- settle *> node.shared.facts.peers.map(_.registered.keys.toVector)
                // the client is live: it sends a request and, its reply handled, is idle again
                _ <- LeiosFetchRig.tracked(node, announced)
                _ <- registered.traverse_(node.shared.peers.recordOffer(_, point, offer))
                live <- settle *> asked.get
                idle <- peers.closedConnections
                sessions <- node.shared.facts.facts.map(_.sessions.keySet.toVector)
                _ <- peers.kill(address)
                // nothing of the fixture is released yet
                left <- settle *> node.shared.facts.peers.map(_.registered.keySet)
                closed <- peers.closedConnections
                after <- node.shared.facts.facts.map(_.sessions.keySet)
              yield
                assert(established.isRight, established.toString)
                assertEquals(activated, Right(()))
                assertEquals(registered.size, 1)
                assertEquals(live, Vector(point))
                assertEquals(idle.getOrElse(address, 0), 0)
                assertEquals(sessions, registered)
                assert(left.isEmpty, left.toString)
                assertEquals(closed.getOrElse(address, 0), 1)
                // the client's session went with it, so nothing is asked of it any more
                assert(after.isEmpty, after.toString)
            }
          yield seen
        }
      )
  }

  // ---- the negotiated version decides which peers have the Leios mini-protocols (`versionHasLeios`,
  // ouroboros-consensus ee9649b0 `Ouroboros/Consensus/Network/NodeToNode.hs:1693-1714`)

  /** What a node of `build` that dials with `dialling` does with a peer whose server is `server`:
    * how many registrations it has with the endorser-block fetch, what it was asked for once an
    * endorser block it may hold is wanted, whether it was asked for a notification, and its
    * connection's closes and losses.
    */
  private def negotiating(
      dir: Path,
      build: ReferenceBuild,
      dialling: NodeToNode.Settings,
      server: NodeToNodeServer.Settings
  ): IO[(Int, Vector[EbPoint], Boolean, Int, Vector[PeerError])] =
    Settled(settle =>
      fetching(dir / "leios").use { node =>
        for
          votes <- LeiosVotesSuite.over(IO.pure(Right(None)), IO.pure(_ => true))
          context = LeiosNotifyContext[IO](
            votes,
            LeiosAdmissionSuite.AtOrigin,
            SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
            _ => IO.unit,
            AnnouncedHeaders(BigInt(21600), build)
          )
          asked <- Ref.of[IO, Vector[EbPoint]](Vector.empty)
          notified <- Ref.of[IO, Boolean](false)
          told <- Ref.of[IO, Vector[PeerError]](Vector.empty)
          notifying = new LeiosNotifyServer.Replies[IO]:
            def requested = notified.set(true).as(LeiosNotifyServer.Requested.NotExcessive)
            def next = IO.never[LeiosNotifyServer.Reply]
            def poll = IO.pure(None)
          peers <- InMemoryPeers.create(magic, server)
          _ <- peers.serve(address, handlers(asked, notifying = Some(notifying)))
          seen <- (
            outbound(
              peers,
              node,
              notify = Some(context),
              lost = error => told.update(_ :+ error),
              network = dialling
            ),
            LeiosFetchRig.running(node, Some(point.slot))
          ).tupled.use { (outbound, _) =>
            for
              established <- outbound.establish(
                address,
                DiffusionMode.InitiatorOnly,
                Provenance.Outbound
              )
              _ = assert(established.isRight, established.toString)
              activated <- outbound.activate(address)
              _ = assertEquals(activated, Right(()))
              registered <- settle *> node.shared.facts.peers.map(_.registered.keys.toVector)
              _ <- LeiosFetchRig.tracked(node, announced)
              _ <- registered.traverse_(node.shared.peers.recordOffer(_, point, offer))
              fetched <- settle *> asked.get
              heard <- notified.get
              closed <- peers.closedConnections.map(_.getOrElse(address, 0))
              losses <- told.get
            yield (registered.size, fetched, heard, closed, losses)
          }
        yield seen
      }
    )

  /** The two builds that run Leios, with what a node of each dials with and a peer of it accepts.
    */
  private val running: List[(ReferenceBuild, NodeToNode.Settings, NodeToNodeServer.Settings)] =
    List(ReferenceBuild.Leios, ReferenceBuild.Release12_0).map(build =>
      val bundle = HotBundle.of(build)
      (
        build,
        LeiosFetchRig.dialling.copy(bundle = bundle),
        LeiosFetchRig.accepting.copy(bundle = bundle)
      )
    )

  running.foreach((build, dialling, accepting) =>
    dirs.test(s"the $build build starts no Leios client with a peer that agreed on version 15")(
      dir =>
        // an 11.x node: its multiplexer ends the connection at the first message of protocol 18
        negotiating(dir, build, dialling, NodeToNodeServer.Settings()).map(seen =>
          assertEquals(seen, (0, Vector.empty, false, 0, Vector.empty))
        )
    )

    dirs.test(s"the $build build runs both Leios clients with a peer that agreed on version 16")(
      dir =>
        negotiating(dir, build, dialling, accepting).map(seen =>
          assertEquals(seen, (1, Vector(point), true, 0, Vector.empty))
        )
    )
  )

  /** A way a connection's hot protocols end at a fault of the peer's, with the client it is found
    * in, and what the node is to be told.
    *
    * @param session
    *   how the ChainSync client's session ends, once the peer is asked for the body
    * @param body
    *   the body the peer answers with
    * @param offered
    *   what the peer's LeiosNotify server says, once the peer is asked for the body
    */
  private final case class Faulty(client: String, told: PeerError)(
      val session: Option[PeerError] = None,
      val body: Bytes = eb.encoded,
      val offered: Option[LeiosNotifyServer.Reply] = None
  )

  private val unannounced: EbPoint = point.copy(slot = slot(11))
  private val invalid: PeerError = PeerError.InvalidHeader(
    ChainSync.Point.Origin,
    HeaderError.Structure(HeaderStructureProblem.MissingByronLedger)
  )
  private val other: LeiosEb =
    LeiosFetchRig.endorsing(NonEmptyVector.one(LeiosStoreSuite.tx(2)))

  private val faults: List[Faulty] = List(
    Faulty("ChainSync", invalid)(session = Some(invalid)),
    Faulty(
      "LeiosNotify",
      PeerError.LeiosNotify(
        LeiosNotifyFault.Offer(
          InvalidOffer.BlockOfferWithoutAnnouncement(unannounced, Word32.wrap(2000))
        )
      )
    )(offered = Some(LeiosNotifyServer.Reply.BlockOffer(unannounced, Word32.wrap(2000)))),
    Faulty(
      "LeiosFetch",
      PeerError.LeiosFetchInvalidReply(
        NetworkError.LeiosFetchInvalidReply(
          LeiosFetchFault.BodyHashMismatch(point, LeiosEb.hashOf(other.transactions.toVector))
        )
      )
    )(body = other.encoded)
  )

  /** What the node is told of the loss of a connection whose three Leios clients run, that ends at
    * `fault` , with the runnable fibers in the order of `seed`.
    */
  private def losses(fault: Faulty, seed: Int): IO[Vector[PeerError]] =
    Settled.everyStep(Base64.getEncoder.encodeToString(s"$seed".getBytes(US_ASCII)))(settle =>
      for
        writer <- MemoryLeiosWriter.create()
        node <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(writer, _))
        votes <- LeiosVotesSuite.over(IO.pure(Right(None)), IO.pure(_ => true))
        context = LeiosNotifyContext[IO](
          votes,
          LeiosAdmissionSuite.AtOrigin,
          SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
          _ => IO.unit,
          AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
        )
        ending <- IO.deferred[Unit]
        asked <- Ref.of[IO, Vector[EbPoint]](Vector.empty)
        told <- Ref.of[IO, Vector[PeerError]](Vector.empty)
        said = ending.get *> fault.offered.fold(IO.never[LeiosNotifyServer.Reply])(IO.pure)
        notifying = new LeiosNotifyServer.Replies[IO]:
          def requested = IO.pure(LeiosNotifyServer.Requested.NotExcessive)
          def next = said
          def poll = ending.tryGet.map(_ *> fault.offered)
        peers <- InMemoryPeers.create(magic, LeiosFetchRig.accepting)
        _ <- peers.serve(address, handlers(asked, fault.body, Some(notifying)))
        _ <- (
          outbound(
            peers,
            node,
            ending.get *> fault.session.fold(IO.never[Option[PeerError]])(e => IO.pure(Some(e))),
            Some(context),
            error => told.update(_ :+ error)
          ),
          LeiosFetchRig.running(node, Some(point.slot))
        ).tupled.use { (outbound, _) =>
          for
            _ <- outbound.establish(address, DiffusionMode.InitiatorOnly, Provenance.Outbound)
            _ <- outbound.activate(address) *> settle
            registered <- node.shared.facts.peers.map(_.registered.keys.toVector)
            sessions <- node.shared.facts.facts.map(_.sessions.size)
            _ = assertEquals((registered.size, sessions), (1, 1))
            _ <- ending.complete(())
            _ <- LeiosFetchRig.tracked(node, announced)
            // one that is ended already takes no offer
            _ <- registered.traverse_(node.shared.peers.recordOffer(_, point, offer)) *> settle
          yield ()
        }
        losses <- told.get
      yield losses
    )

  faults.foreach(fault =>
    test(s"a fault the ${fault.client} client finds is what the node is told, in any order")(
      (1 to 10).toList.traverse_(seed =>
        losses(fault, seed).map(told => assertEquals(told, Vector(fault.told), s"seed $seed"))
      )
    )
  )
