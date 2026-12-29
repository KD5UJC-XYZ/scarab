// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.effect.{IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.Stream
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  ElId,
  IsBigLedgerPeer,
  StdGen
}
import xyz.kd5ujc.scarab.ledger.{NodeError, PeerError, StorageError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.{
  DiffusionMode,
  Event,
  Gsm,
  Observation,
  PeerMetrics,
  PeerPopulation
}
import xyz.kd5ujc.scarab.node.*
import xyz.kd5ujc.scarab.node.leiosfetch.KernelFault
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.{electee, fixture, slot}
import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  EbPoint,
  NtNHeader,
  ReferenceBuild,
  TxBitmaps,
  TxSubmission2
}
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance
import xyz.kd5ujc.scarab.storage.{LeiosStore, LeiosStoreError, LeiosStoreSuite}

/** The fetch of cardano-node 12.0.0 on the connections the node opened ([[OutboundPeers]]): what
  * class the peer is registered with, and what their owner tells the governor of a peer whose
  * client ended for a reason of the node's own.
  */
class BudgetOutboundSuite extends FailsOnUncaught:
  private val magic = 42L
  private val address = InMemoryPeers.address(9)

  private type BudgetNode = LeiosNode[IO, BudgetShared[IO, LeiosPeer]]

  /** A peer with no chain, whose LeiosFetch server answers with the fixture's body. */
  private val handlers: ServerHandlers[IO, NtNHeader] =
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
        def reader = RelayedTransactions.of(ReferenceBuild.Release12_0)
        def known(id: xyz.kd5ujc.scarab.codec.Bytes) = IO.pure(false)
        def submit(originals: Vector[TxSubmission2.EraTx])(using Raise[IO, NetworkError]) =
          IO.pure(0)
      ,
      leiosFetch = Some(new LeiosFetchRequestHandler[IO]:
        def block(point: EbPoint)(using Raise[IO, NetworkError]) = IO.pure(fixture.eb.encoded)
        def blockTxs(point: EbPoint, bitmaps: TxBitmaps)(using Raise[IO, NetworkError]) =
          IO.raiseError(new AssertionError("no transactions are asked for")))
    )

  /** What the owner of the node's connections told: the governor, the node of a peer lost, and the
    * node of what stops it.
    */
  private final case class Told(
      events: Ref[IO, Vector[Event[PeerNetwork.Addr]]],
      lost: Ref[IO, Vector[PeerError]],
      fatal: Ref[IO, Vector[Fatal]]
  )

  private def outbound(
      peers: InMemoryPeers,
      leios: LeiosNode.Any[IO],
      told: Told
  ): Resource[IO, OutboundPeers[IO, PeerNetwork.Addr]] =
    for
      node <- NodeScope.resource
      supervisor <- Supervisor[IO](await = false)
      monitors <- Supervisor[IO](await = false)
      outbound <- Resource.eval {
        given Handle[IO, NodeError] = node
        for
          pool <- BlockPool.create[IO](
            BlockPool.FetchPolicy(),
            BlockPool.AttributionPolicy(),
            ReferenceBuild.Release12_0
          )
          manager <- ConnectionManager.create[IO]()
          metrics <- Ref.of[IO, PeerMetrics[PeerNetwork.Addr]](PeerMetrics.empty())
          outbound <- OutboundPeers.create(
            peers,
            manager,
            OutboundPeers.Config(),
            OutboundPeers.Hot[IO](
              magic = magic,
              network = LeiosFetchRig.dialling,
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
              lost = error => told.lost.update(_ :+ error),
              fatal = problem => told.fatal.update(_ :+ problem),
              leios = Some(leios)
            ),
            supervisor,
            monitors,
            event => told.events.update(_ :+ event),
            RefStateful(metrics): Stateful[IO, PeerMetrics[PeerNetwork.Addr]]
          )
        yield outbound
      }
    yield outbound

  /** `use` over the outbound side of a node of this policy with `store`, connected to a peer that
    * offers the fixture and serves its body, the kernel's faults added to what `told` has of them.
    */
  private def connected[A](store: LeiosStore[IO])(
      use: (OutboundPeers[IO, PeerNetwork.Addr], BudgetNode, Told) => IO[A]
  ): IO[A] =
    for
      told <- (
        Ref.of[IO, Vector[Event[PeerNetwork.Addr]]](Vector.empty),
        Ref.of[IO, Vector[PeerError]](Vector.empty),
        Ref.of[IO, Vector[Fatal]](Vector.empty)
      ).mapN(Told(_, _, _))
      cache <- LeiosTxCache.create[IO]
      acquisitions <- LeiosAcquisitions.create[IO]
      node <- LeiosStoreSuite.ok(
        LeiosNode.budgeted[IO](
          LeiosNodeContext(
            store,
            StdGen.mk(4),
            slot(0),
            IO.monotonic,
            _ => IO.pure(None),
            LeiosNotifyRelaySuite.justBegun,
            acquisitions,
            IO.pure(BudgetRig.emptyMempool),
            cache,
            LeiosAnnouncementAgeLimits.Default,
            _ => IO.unit
          )
        )
      )
      peers <- InMemoryPeers.create(magic, LeiosFetchRig.accepting)
      _ <- peers.serve(address, handlers)
      result <- (
        outbound(peers, node, told),
        node.kernel[Unit](
          IO.pure(Some(fixture.point.slot)),
          IO.pure(LeiosFetchRig.unbounded),
          Stream.empty,
          IO.never,
          {
            case KernelFault.Storage(cause) =>
              told.fatal.update(_ :+ Fatal.Storage(StorageError.LeiosStore(cause)))
            case KernelFault.Defect(cause) => IO.raiseError(cause)
          }
        )
      ).tupled.use((outbound, _) =>
        outbound
          .establish(address, DiffusionMode.InitiatorOnly, Provenance.Outbound)
          .map(established => assert(established.isRight, established.toString)) *>
          use(outbound, node, told)
      )
    yield result

  List(
    PeerPopulation.Ordinary -> IsBigLedgerPeer.NotBigLedgerPeer,
    PeerPopulation.BigLedger -> IsBigLedgerPeer.BigLedgerPeer
  ).foreach((population, expected) =>
    test(s"a peer the governor activates as $population is registered as $expected")(
      Settled(settle =>
        connected(BudgetFailingStore(LeiosStoreError.Closed))((outbound, node, _) =>
          for
            activated <-
              outbound.activate(address, ChainSyncTimeouts.PeerTrust.Untrustable, population)
            registered <- settle *> node.shared.registry.get.map(_.peers.registered.values.toVector)
          yield
            assertEquals(activated, Right(()))
            assertEquals(registered.map(_.whetherBigLedgerPeer), Vector(expected))
        )
      )
    )
  )

  test("the store's failure ends the connection as the node's: no failure of the peer is told") {
    Settled.advanced((settle, advance) =>
      connected(BudgetFailingStore(LeiosStoreError.Closed)) { (outbound, node, told) =>
        val fields =
          AnnouncementFields(
            ElId(fixture.point.slot, electee),
            fixture.point.hash,
            fixture.size
          )
        for
          activated <- outbound.activate(address)
          peers = node.shared.peers
          registered <- settle *> node.shared.registry.get.map(_.peers.registered.keys.toVector)
          _ <- node.shared.admitAnnouncement(AnnouncingHeader(LeiosFetchRig.header, fields), None)
          // the announcement wakes a decision of its own, and the offer's follows it at the loop's pace
          _ <- settle
          _ <- registered.traverse_(peers.recordOffer(_, fixture.point, BudgetRig.fullOffer))
          fatal <- advance(BudgetKernel.LoopInterval) *> told.fatal.get
          events <- told.events.get
          lost <- told.lost.get
        yield
          assertEquals(activated, Right(()))
          assertEquals(registered.size, 1)
          // the kernel's word and the connection's, of the one failure
          assertEquals(
            fatal.toSet,
            Set[Fatal](Fatal.Storage(StorageError.LeiosStore(LeiosStoreError.Closed)))
          )
          assertEquals(
            events.collect { case Event.Observed(peer, seen: Observation.Lost, _, _) =>
              (peer, seen)
            },
            Vector.empty
          )
          assertEquals(lost, Vector.empty)
      }
    )
  }
