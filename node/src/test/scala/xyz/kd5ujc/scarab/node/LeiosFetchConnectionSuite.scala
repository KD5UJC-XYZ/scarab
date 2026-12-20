// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.io.file.{Files, Path}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{BytesSize, EbBounds, LeiosFetchRequest}
import xyz.kd5ujc.scarab.ledger.NodeError
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbPoint, NtNHeader, TxBitmaps, TxSubmission2}
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

/** The LeiosFetch client of a connection the node opened ([[OutboundPeers]], the one owner of the
  * client) when the bearer closes under it. An idle client waits for the node's next request and
  * not for the peer, as the reference's does, so nothing in it sees the bearer close: the
  * connection's owner does, and cancels the connection's hot protocols.
  */
class LeiosFetchConnectionSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{allowing, slot}

  private val magic = 42L
  private val address = InMemoryPeers.address(9)
  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  private val eb: LeiosEb = LeiosFetchRig.endorsing(NonEmptyVector.one(LeiosStoreSuite.tx(1)))
  private val point = EbPoint(slot(10), LeiosEb.hashOf(eb.transactions.toVector))

  /** A request for the endorser block, as the decision queues one. */
  private val request: LeiosFetchRequest.Block =
    val size = BytesSize.wrap(eb.encoded.size.toLong)
    LeiosFetchRequest.Block(
      point,
      size,
      EbBounds(size, BytesSize.wrap(1000), Word64.fromUnsigned(1000L))
    )

  /** A peer with no chain, whose LeiosFetch server answers with the endorser block and records the
    * points it is asked for.
    */
  private def handlers(asked: Ref[IO, Vector[EbPoint]]): ServerHandlers[IO, NtNHeader] =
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
          asked.update(_ :+ point).as(eb.encoded)
        def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
          IO.raiseError(new AssertionError("no transactions are asked for")))
    )

  /** The node's outbound side over `peers`, under the Leios build, with the fetch `leios`. The
    * session over a connection never ends on its own, so that only the connection's owner can end
    * its hot protocols.
    */
  private def outbound(
      peers: InMemoryPeers,
      leios: LeiosFetchNode[IO]
  ): Resource[IO, OutboundPeers[IO, PeerNetwork.Addr]] =
    for
      node <- NodeScope.resource
      supervisor <- Supervisor[IO](await = false)
      monitors <- Supervisor[IO](await = false)
      outbound <- Resource.eval {
        given Handle[IO, NodeError] = node
        for
          pool <- BlockPool.create[IO]
          manager <- ConnectionManager.create[IO]()
          metrics <- Ref.of[IO, PeerMetrics[PeerNetwork.Addr]](PeerMetrics.empty())
          outbound <- OutboundPeers.create(
            peers,
            manager,
            OutboundPeers.Config(),
            OutboundPeers.Hot[IO](
              magic = magic,
              network = NodeToNode.Settings(bundle = HotBundle.Leios),
              peer = Peer.Settings(
                SocketAddress(host"127.0.0.1", port"3001"),
                magic,
                byronEpochSlots = 21600
              ),
              follow = (_, _) => IO.never,
              heightSnapshot = ChainSyncHeights.origin,
              headers = None,
              transactions = None,
              observe = None,
              pool = pool,
              versus = _ => IO.pure(Gsm.Candidate.DoesNotIntersect),
              lost = _ => IO.unit,
              fatal = problem => IO.raiseError(new AssertionError(problem.toString)),
              leios = Some(leios)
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
              NodeToNodeServer.Settings(bundle = HotBundle.Leios)
            )
            _ <- peers.serve(address, handlers(asked))
            seen <- outbound(peers, node).use { outbound =>
              for
                established <- outbound.establish(
                  address,
                  DiffusionMode.InitiatorOnly,
                  Provenance.Outbound
                )
                activated <- outbound.activate(address)
                registered <- settle *> node.shared.peers.map(_.values.toVector)
                queues = registered.map(_.requestsToSend)
                // the client is live: it sends a request and, its reply handled, is idle again
                _ <- queues.traverse_(_.offer(NonEmptyVector.one(request)))
                live <- settle *> asked.get
                idle <- peers.closedConnections
                _ <- peers.kill(address)
                // nothing of the fixture is released yet
                left <- settle *> node.shared.peers
                closed <- peers.closedConnections
                // a client still waiting on its queue would take this
                _ <- queues.traverse_(_.offer(NonEmptyVector.one(request)))
                untaken <- settle *> queues.traverse(_.tryTake)
                after <- asked.get
              yield
                assert(established.isRight, established.toString)
                assertEquals(activated, Right(()))
                assertEquals(registered.size, 1)
                assertEquals(live, Vector(point))
                assertEquals(idle.getOrElse(address, 0), 0)
                assert(left.isEmpty, left.keySet.toString)
                assertEquals(closed.getOrElse(address, 0), 1)
                assertEquals(untaken, Vector(Some(LeiosRequestsToSend.Taken.Request(request))))
                assertEquals(after, live)
            }
          yield seen
        }
      )
  }
