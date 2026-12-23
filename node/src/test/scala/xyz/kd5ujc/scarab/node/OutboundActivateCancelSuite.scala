// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, Fiber, IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Stateful}
import cats.syntax.all.*
import com.comcast.ip4s.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.NodeError
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import xyz.kd5ujc.scarab.protocol.{ChainSync, NtNHeader, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance

/** Cancelling a connection's child supervisor right after `supervise` returns (before `hotSession`
  * runs its first step, so none of its own finalizers run) or shutting it down before `supervise`
  * runs must end `OutboundPeers.activate` with a typed `PeerActionError` instead of leaving it
  * waiting on `started.get` until shutdown (issue 1159).
  */
class OutboundActivateCancelSuite extends FailsOnUncaught:
  private val magic = 42L
  private val peer = InMemoryPeers.address(11)

  private def handlers: ServerHandlers[IO, NtNHeader] =
    val cursor = new ChainSyncServer.Source[IO, NtNHeader]:
      def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
      def poll = IO.pure(None)
      def await = IO.never[ChainSyncServer.Update[NtNHeader]]
    val blocks = new BlockFetchServer.Blocks[IO]:
      def range(from: ChainSync.Point, to: ChainSync.Point)(using
          cats.mtl.Raise[IO, NetworkError]
      ) = IO.pure(Peers.unknown)
    val transactions = new TxSubmissionServer.Sink[IO]:
      def reader = RelayedTransactions
      def known(id: xyz.kd5ujc.scarab.codec.Bytes) = IO.pure(false)
      def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
          cats.mtl.Raise[IO, NetworkError]
      ) = IO.pure(0)
    ServerHandlers(NtNHeader.codec, Resource.pure(cursor), blocks, transactions)

  private def idleTransactions: TxSubmissionClient.Source[IO] =
    new TxSubmissionClient.Source[IO]:
      def reader = RelayedTransactions
      def after(ticket: Long, max: Int) = IO.pure(Vector.empty[TxSubmissionClient.Held])
      def awaitAfter(ticket: Long) = IO.never[Unit]
      def bodies(requests: Vector[(xyz.kd5ujc.scarab.codec.Bytes, Long)]) =
        TxSubmissionClient.immutableBodies[IO](_ => IO.pure(None))(requests)

  /** A child supervisor resource that releases its underlying `Supervisor(await = false)` right
    * after `supervise` returns, and records whether the supervised fiber ever executed a step or
    * ran a cancellation finalizer.
    */
  private def cancelRightAfterSupervise(
      entered: Ref[IO, Boolean],
      finalized: Ref[IO, Boolean]
  ): Resource[IO, Supervisor[IO]] =
    Resource.eval(Supervisor[IO](await = false).allocated).flatMap {
      (underlying, releaseUnderlying) =>
        val wrapped = new Supervisor[IO]:
          def supervise[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] =
            underlying
              .supervise((entered.set(true) *> fa).onCancel(finalized.set(true)))
              .flatTap(_ => releaseUnderlying)
        Resource.make(IO.pure(wrapped))(_ => releaseUnderlying)
    }

  private final case class Rig(
      outbound: OutboundPeers[IO, PeerNetwork.Addr],
      peers: InMemoryPeers,
      fatalities: Ref[IO, Vector[Fatal]]
  )

  private def settingsFor(
      build: ReferenceBuild
  ): (NodeToNode.Settings, NodeToNodeServer.Settings) =
    val bundle = build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => HotBundle.Release
      case ReferenceBuild.Leios                                    => HotBundle.Leios
    val client = NodeToNode.Settings(bundle = bundle).sharing(build).offering(build)
    val server = client.serving(NodeToNodeServer.Settings(bundle = bundle))
    (client, server)

  private def rig(
      childSupervisor: Resource[IO, Supervisor[IO]],
      follow: OutboundPeers.Follow[IO] = (_, _) => IO.never,
      build: ReferenceBuild = ReferenceBuild.Release11_1,
      transactions: Option[TxSubmissionClient.Source[IO]] = None,
      beforeObservation: Option[IO[Unit]] = None
  ): Resource[IO, Rig] =
    val (clientSettings, serverSettings) = settingsFor(build)
    for
      node <- NodeScope.resource
      supervisor <- Supervisor[IO](await = false)
      monitors <- Supervisor[IO](await = false)
      built <- Resource.eval {
        given Handle[IO, NodeError] = node
        for
          fatalities <- Ref.of[IO, Vector[Fatal]](Vector.empty)
          pool <- BlockPool.create[IO]
          peers <- InMemoryPeers.create(magic, serverSettings)
          _ <- peers.serve(peer, handlers)
          manager <- ConnectionManager.create[IO](
            ConnectionManager.Limits(
              outbound = OutboundLimit.AtMost(OutboundLimit.Connections.from(4).toOption.get),
              timeWait = Duration.Zero,
              outboundIdle = Duration.Zero
            )
          )
          metrics <- Ref.of[IO, PeerMetrics[PeerNetwork.Addr]](PeerMetrics.empty())
          hot = OutboundPeers.Hot[IO](
            magic = magic,
            network = clientSettings,
            peer = Peer.Settings(
              SocketAddress(host"127.0.0.1", port"3001"),
              magic,
              byronEpochSlots = 21600
            ),
            follow = follow,
            heightSnapshot = ChainSyncHeights.origin,
            headers = None,
            transactions = transactions,
            observe = None,
            pool = pool,
            versus = _ => IO.pure(Gsm.Candidate.DoesNotIntersect),
            lost = _ => IO.unit,
            fatal = problem => fatalities.update(_ :+ problem)
          )
          outbound <- OutboundPeers.create(
            peers,
            manager,
            OutboundPeers.Config(),
            hot,
            supervisor,
            monitors,
            _ => IO.unit,
            RefStateful(metrics): Stateful[IO, PeerMetrics[PeerNetwork.Addr]],
            beforeObservation = beforeObservation,
            childSupervisor = Some(childSupervisor)
          )
        yield Rig(outbound, peers, fatalities)
      }
    yield built

  private def assertAbortedActivation(
      result: Either[PeerActionError, Unit],
      hotProtocols: Vector[Int]
  ): Unit =
    val expectedError = NetworkError.BearerClosed(NetworkError.Closure.Aborted)
    result match
      case Left(PeerActionError.ConnectionFailure(error)) =>
        assertEquals(error, expectedError)
      case Left(PeerActionError.ApplicationFailures(failures)) =>
        val protocols = failures.toVector.map(_.protocol)
        assert(
          protocols == hotProtocols || protocols == (hotProtocols :+ Protocols.KeepAlive),
          s"unexpected failed protocols: $protocols"
        )
        assertEquals(failures.toVector.map(_.error), Vector.fill(protocols.size)(expectedError))
      case other =>
        fail(s"expected aborted PeerActionError, obtained $other")

  test(
    "cancelling the children supervisor right after supervise returns makes activate return a PeerActionError"
  ) {
    TestControl.executeEmbed {
      for
        entered <- Ref.of[IO, Boolean](false)
        finalized <- Ref.of[IO, Boolean](false)
        _ <- rig(cancelRightAfterSupervise(entered, finalized)).use { current =>
          for
            established <- current.outbound.establish(
              peer,
              DiffusionMode.InitiatorOnly,
              Provenance.Outbound
            )
            handle <- current.outbound
              .monitorPeerConnection(peer)
              .flatMap(_.liftTo[IO](new AssertionError("missing connection handle")))
            before <- IO.monotonic
            activated <- current.outbound.activate(peer)
            after <- IO.monotonic
            _ <- handle.awaitCold
            didEnter <- entered.get
            didFinalize <- finalized.get
            reports <- current.outbound.sessionReports
            closed <- current.peers.closedConnections
            fatals <- current.fatalities.get
          yield
            assert(established.isRight)
            assertEquals(didEnter, false)
            assertEquals(didFinalize, false)
            assertAbortedActivation(activated, Vector(Protocols.ChainSync, Protocols.BlockFetch))
            assertEquals(after - before, Duration.Zero)
            assertEquals(reports, Vector.empty)
            assertEquals(closed.getOrElse(peer, 0), 1)
            assertEquals(fatals, Vector.empty)
        }
      yield ()
    }
  }

  test(
    "activating after the peer closes the connection and shuts down children returns a PeerActionError"
  ) {
    for
      childrenReleased <- Deferred[IO, Unit]
      holdMonitor <- Deferred[IO, Unit]
      watchedChildren = Supervisor[IO](await = false).onFinalize(childrenReleased.complete(()).void)
      resultRef <- Ref.of[
        IO,
        Option[
          (
              Boolean,
              PeerStatus,
              Either[PeerActionError, Unit],
              FiniteDuration,
              Vector[Fatal],
              Map[PeerNetwork.Addr, Int]
          )
        ]
      ](None)
      program = rig(watchedChildren, beforeObservation = Some(holdMonitor.get)).use { current =>
        (for
          established <- current.outbound.establish(
            peer,
            DiffusionMode.InitiatorOnly,
            Provenance.Outbound
          )
          handle <- current.outbound
            .monitorPeerConnection(peer)
            .flatMap(_.liftTo[IO](new AssertionError("missing connection handle")))
          _ <- current.peers.kill(peer)
          _ <- childrenReleased.get
          statusBeforeActivate <- handle.read.map(_.status)
          before <- IO.monotonic
          activated <- current.outbound.activate(peer)
          after <- IO.monotonic
          _ <- holdMonitor.complete(())
          _ <- handle.awaitCold
          fatals <- current.fatalities.get
          closed <- current.peers.closedConnections
          _ <- resultRef.set(
            Some(
              (established.isRight, statusBeforeActivate, activated, after - before, fatals, closed)
            )
          )
        yield ()).guarantee(holdMonitor.complete(()).void)
      }
      control <- TestControl.execute(program)
      _ <- Resource
        .make(IO.pure(control))(_ => holdMonitor.complete(()).void *> control.tickAll)
        .use { clock =>
          for
            _ <- clock.tick
            outcome <- clock.results
            recorded <- resultRef.get
          yield
            assertEquals(
              outcome,
              Some(cats.effect.kernel.Outcome.Succeeded[cats.Id, Throwable, Unit](()))
            )
            recorded match
              case Some(
                    (isEstablished, statusBeforeActivate, activated, elapsed, fatals, closed)
                  ) =>
                assert(isEstablished)
                assertEquals(statusBeforeActivate, PeerStatus.Warm)
                activated match
                  case Left(PeerActionError.ApplicationFailures(failures)) =>
                    assertEquals(
                      failures.toVector.map(_.protocol),
                      Vector(Protocols.ChainSync, Protocols.BlockFetch, Protocols.KeepAlive)
                    )
                  case other =>
                    fail(s"expected ApplicationFailures from shut-down children, obtained $other")
                assertEquals(elapsed, Duration.Zero)
                assertEquals(fatals, Vector.empty)
                assertEquals(closed.getOrElse(peer, 0), 1)
              case None =>
                fail("program completed without recording activation outcome")
        }
    yield ()
  }

  ReferenceBuild.values.foreach { build =>
    test(
      s"cancelling children right after supervise returns a PeerActionError under $build with TxSubmission2"
    ) {
      TestControl.executeEmbed {
        for
          entered <- Ref.of[IO, Boolean](false)
          finalized <- Ref.of[IO, Boolean](false)
          _ <- rig(
            cancelRightAfterSupervise(entered, finalized),
            build = build,
            transactions = Some(idleTransactions)
          ).use { current =>
            for
              established <- current.outbound.establish(
                peer,
                DiffusionMode.InitiatorOnly,
                Provenance.Outbound
              )
              handle <- current.outbound
                .monitorPeerConnection(peer)
                .flatMap(_.liftTo[IO](new AssertionError("missing connection handle")))
              before <- IO.monotonic
              activated <- current.outbound.activate(peer)
              after <- IO.monotonic
              _ <- handle.awaitCold
              didEnter <- entered.get
              didFinalize <- finalized.get
              fatals <- current.fatalities.get
            yield
              assert(established.isRight)
              assertEquals(didEnter, false)
              assertEquals(didFinalize, false)
              assertAbortedActivation(
                activated,
                Vector(Protocols.ChainSync, Protocols.BlockFetch, Protocols.TxSubmission2)
              )
              assertEquals(after - before, Duration.Zero)
              assertEquals(fatals, Vector.empty)
          }
        yield ()
      }
    }
  }

  test("a hot session that starts and returns immediately still makes activate return Right(())") {
    TestControl.executeEmbed {
      rig(Supervisor[IO](await = false), follow = (_, _) => IO.unit).use { current =>
        for
          established <- current.outbound.establish(
            peer,
            DiffusionMode.InitiatorOnly,
            Provenance.Outbound
          )
          activated <- current.outbound.activate(peer)
          _ <- current.outbound.close(peer)
        yield
          assert(established.isRight)
          assertEquals(activated, Right(()))
      }
    }
  }
