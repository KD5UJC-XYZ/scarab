// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, Fiber, IO, Outcome, Ref, Resource}
import cats.effect.std.Supervisor
import cats.effect.testkit.TestControl
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.concurrent.Signal
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.HeaderRules
import xyz.kd5ujc.scarab.consensus.Praos2
import xyz.kd5ujc.scarab.consensus.leios.VoteElection
import xyz.kd5ujc.scarab.ledger.{GenesisInternalProblem, LeiosHeader, NodeError, PeerError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.node.mempool.RelayedTransactions
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbPoint, NtNHeader, NtnVersion, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ConnectionState.Provenance
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosStoreError, UnexpectedLeiosStore}

/** Cancelling a connection's child supervisor right after `supervise` returns (before `hotSession`
  * runs its first step, so none of its own finalizers run) or shutting it down before `supervise`
  * runs must end `OutboundPeers.activate` with a typed `PeerActionError` instead of leaving it
  * waiting on `started.get` until shutdown (issue 1159).
  */
class OutboundActivateCancelSuite extends FailsOnUncaught:
  private val magic = 42L
  private val peer = InMemoryPeers.address(11)
  private val seeds =
    (1 to 16).toVector.map(n =>
      Base64.getEncoder.encodeToString(n.toString.getBytes(StandardCharsets.UTF_8))
    )

  private def handlers: ServerHandlers[IO, NtNHeader] =
    val cursor = new ChainSyncServer.Source[IO, NtNHeader]:
      def intersect(points: Vector[ChainSync.Point]) = IO.pure(Left(ChainSync.Tip.Origin))
      def poll = IO.pure(None)
      def await = IO.never[ChainSyncServer.Update[NtNHeader]]
    val blocks = new BlockFetchServer.Blocks[IO]:
      def range(from: ChainSync.Point, to: ChainSync.Point)(using
          Raise[IO, NetworkError]
      ) = IO.pure(Peers.unknown)
    val transactions = new TxSubmissionServer.Sink[IO]:
      def reader = RelayedTransactions
      def known(id: xyz.kd5ujc.scarab.codec.Bytes) = IO.pure(false)
      def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
          Raise[IO, NetworkError]
      ) = IO.pure(0)
    ServerHandlers(NtNHeader.codec, Resource.pure(cursor), blocks, transactions)

  private def idleTransactions: TxSubmissionClient.Source[IO] =
    new TxSubmissionClient.Source[IO]:
      def reader = RelayedTransactions
      def after(ticket: Long, max: Int) = IO.pure(Vector.empty[TxSubmissionClient.Held])
      def awaitAfter(ticket: Long) = IO.never[Unit]
      def bodies(requests: Vector[(xyz.kd5ujc.scarab.codec.Bytes, Long)]) =
        TxSubmissionClient.immutableBodies[IO](_ => IO.pure(None))(requests)

  private def emptyLeiosStore: UnexpectedLeiosStore =
    new UnexpectedLeiosStore("Leios store should not be accessed when hotSession never starts"):
      override def scanCompleteEbClosuresNotOlderThanSlot(slot: Word64)(using
          Raise[IO, LeiosStoreError]
      ): IO[Vector[EbPoint]] = IO.pure(Vector.empty)

  private def leiosDependencies: IO[(LeiosFetchNode[IO], LeiosNotifyContext[IO])] =
    for
      acquisitions <- LeiosAcquisitions.create[IO]
      fetchNode <- LeiosFetchRig.node(emptyLeiosStore, acquisitions)
      votes <- LeiosVotesSuite.over(IO.pure(Right(None)), IO.pure(_ => true))
      slotClock = new SlotClock[IO]:
        def now = IO.pure(Instant.parse("2026-11-21T12:00:00Z"))
        def geometry = IO.raiseError(new AssertionError("clock geometry unused"))
      view = new LeiosNotifyView[IO]:
        def immutable = IO.pure(new LeiosImmutableTip:
          val slot = None
          def onset(header: LeiosHeader) = HeaderRules.TimeForecast.Known(BigInt(0))
          def validate(header: LeiosHeader) =
            AnnouncementCheck.Checked(Right(Praos2.OcinStaleness.Fresh))
          def slotOnset(at: Word64) = HeaderRules.TimeForecast.Known(BigInt(0))
          def election(at: Word64) = Right(VoteElection.OutsideHorizon))
        def election(imm: LeiosImmutableTip, at: Word64) =
          IO.pure(Right(VoteElection.OutsideHorizon))
        def gate = Signal.constant[IO, Boolean](true)
      context = LeiosNotifyContext[IO](
        votes,
        view,
        slotClock,
        _ => IO.unit,
        AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
      )
    yield (fetchNode, context)

  /** A supervisor resource that blocks the supervised child on a closed `Deferred` gate before
    * entry and releases the underlying `Supervisor(await = false)` right after `supervise` returns,
    * deterministically cancelling the child before its first step regardless of fiber scheduling.
    */
  private def cancelRightAfterSupervise(
      entered: Ref[IO, Boolean],
      finalized: Ref[IO, Boolean],
      afterCancel: IO[Unit] = IO.unit
  ): Resource[IO, Supervisor[IO]] =
    Resource.eval((Deferred[IO, Unit], Supervisor[IO](await = false).allocated).tupled).flatMap {
      case (gate, (underlying, releaseUnderlying)) =>
        val wrapped = new Supervisor[IO]:
          def supervise[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] =
            underlying
              .supervise(gate.get *> entered.set(true) *> fa.onCancel(finalized.set(true)))
              .flatTap(_ => releaseUnderlying *> afterCancel)
        Resource.make(IO.pure(wrapped))(_ => releaseUnderlying)
    }

  private final case class Rig(
      outbound: OutboundPeers[IO, PeerNetwork.Addr],
      peers: InMemoryPeers,
      fatalities: Ref[IO, Vector[Fatal]],
      losses: Ref[IO, Vector[PeerError]]
  )

  private def settingsFor(
      build: ReferenceBuild
  ): (NodeToNode.Settings, NodeToNodeServer.Settings) =
    val bundle = build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => HotBundle.Release
      case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => HotBundle.Leios
    // the Leios mini-protocols are of version 16 and later ([[HotBundle.leiosAt]])
    val version = build match
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => NtnVersion.LatestReleased
      case ReferenceBuild.Leios | ReferenceBuild.Release12_0       => NtnVersion.V16
    val client =
      NodeToNode.Settings(bundle = bundle, maxVersion = version).sharing(build).offering(build)
    val server =
      client.serving(NodeToNodeServer.Settings(bundle = bundle, maxVersion = version))
    (client, server)

  private def rig(
      childSupervisor: Resource[IO, Supervisor[IO]],
      outerSupervisor: Resource[IO, Supervisor[IO]] = Supervisor[IO](await = false),
      follow: OutboundPeers.Follow[IO] = (_, _) => IO.never,
      build: ReferenceBuild = ReferenceBuild.Release11_1,
      headers: Option[HeaderCheck[IO]] = None,
      transactions: Option[TxSubmissionClient.Source[IO]] = None,
      leios: Option[LeiosFetchNode[IO]] = None,
      leiosNotify: Option[LeiosNotifyContext[IO]] = None,
      beforeObservation: Option[IO[Unit]] = None
  ): Resource[IO, Rig] =
    val (clientSettings, serverSettings) = settingsFor(build)
    for
      node <- NodeScope.resource
      supervisor <- outerSupervisor
      monitors <- Supervisor[IO](await = false)
      built <- Resource.eval {
        given Handle[IO, NodeError] = node
        for
          fatalities <- Ref.of[IO, Vector[Fatal]](Vector.empty)
          losses <- Ref.of[IO, Vector[PeerError]](Vector.empty)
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
            headers = headers,
            transactions = transactions,
            observe = None,
            pool = pool,
            versus = _ => IO.pure(Gsm.Candidate.DoesNotIntersect),
            lost = error => losses.update(_ :+ error),
            fatal = problem => fatalities.update(_ :+ problem),
            leios = leios,
            leiosNotify = leiosNotify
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
        yield Rig(outbound, peers, fatalities, losses)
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
            activated <- handle.activate(
              ChainSyncTimeouts.PeerTrust.Untrustable,
              PeerPopulation.Ordinary
            )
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
    "activating after the peer closes the connection and shuts down children returns a PeerActionError with the bearer cause"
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
          activated <- handle.activate(
            ChainSyncTimeouts.PeerTrust.Untrustable,
            PeerPopulation.Ordinary
          )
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
                    assertEquals(
                      failures.toVector.map(_.error),
                      Vector.fill(3)(NetworkError.BearerClosed(NetworkError.Closure.PeerClosed))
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

  test(
    "cancelling both the child before entry and the activation waiter does not leave close waiting until closeTimeout"
  ) {
    TestControl.executeEmbed {
      for
        entered <- Ref.of[IO, Boolean](false)
        finalized <- Ref.of[IO, Boolean](false)
        childCancelled <- Deferred[IO, Unit]
        releaseJoin <- Deferred[IO, Unit]
        holdMonitor <- Deferred[IO, Unit]
        gatedSupervisor = Resource
          .eval((Deferred[IO, Unit], Supervisor[IO](await = false).allocated).tupled)
          .flatMap { case (gate, (underlying, releaseUnderlying)) =>
            val wrapped = new Supervisor[IO]:
              def supervise[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] =
                underlying
                  .supervise(gate.get *> entered.set(true) *> fa.onCancel(finalized.set(true)))
                  .flatTap(_ => releaseUnderlying *> childCancelled.complete(()).void)
                  .map(real =>
                    new Fiber[IO, Throwable, A]:
                      def cancel = real.cancel
                      def join = releaseJoin.get *> real.join
                  )
            Resource.make(IO.pure(wrapped))(_ => releaseUnderlying)
          }
        _ <- rig(gatedSupervisor, beforeObservation = Some(holdMonitor.get)).use { current =>
          (for
            established <- current.outbound.establish(
              peer,
              DiffusionMode.InitiatorOnly,
              Provenance.Outbound
            )
            handle <- current.outbound
              .monitorPeerConnection(peer)
              .flatMap(_.liftTo[IO](new AssertionError("missing connection handle")))
            activateFiber <- handle
              .activate(ChainSyncTimeouts.PeerTrust.Untrustable, PeerPopulation.Ordinary)
              .start
            _ <- childCancelled.get
            _ <- activateFiber.cancel
            activateOutcome <- activateFiber.join
            _ <- releaseJoin.complete(())
            beforeClose <- IO.monotonic
            closedResult <- handle.close
            afterClose <- IO.monotonic
            _ <- holdMonitor.complete(())
            _ <- handle.awaitCold
            didEnter <- entered.get
            didFinalize <- finalized.get
            fatals <- current.fatalities.get
          yield
            assert(established.isRight)
            assertEquals(
              activateOutcome,
              Outcome.canceled[IO, Throwable, Either[PeerActionError, Unit]]
            )
            assertEquals(didEnter, false)
            assertEquals(didFinalize, false)
            assertEquals(afterClose - beforeClose, Duration.Zero)
            closedResult match
              case Left(PeerStateActions.Failure(PeerActionError.ApplicationFailures(errors), _)) =>
                assertEquals(
                  errors.toVector.map(_.protocol),
                  Vector(Protocols.ChainSync, Protocols.BlockFetch)
                )
              case other =>
                fail(s"expected ApplicationFailures from watcher-settled close, obtained $other")
            assertEquals(fatals, Vector.empty)
          ).guarantee(releaseJoin.complete(()).void *> holdMonitor.complete(()).void)
        }
      yield ()
    }
  }

  test(
    "a pre-start session defect reaches the fatal sink instead of being downgraded to a peer loss (Release and Leios)"
  ) {
    val defect = NetworkError.InternalFailure(
      NetworkError.Defect(new IllegalStateException("injected pre-start session defect"))
    )
    val failingHeaders = new HeaderCheck[IO]:
      def start(intersection: ChainSync.Point) =
        IO.raiseError(new AssertionError("header gate should not start"))
      override def withInvariant(invariant: GenesisInternalProblem => IO[Unit]): HeaderCheck[IO] =
        throw defect
      def withLeios(leios: LeiosChainSync[IO]): HeaderCheck[IO] = this

    Vector(false, true).traverse_ { withLeios =>
      seeds.traverse_ { seed =>
        Settled.seededTimed(seed) { _ =>
          for
            leiosDeps <-
              if withLeios then leiosDependencies.map(Some(_)) else IO.pure(None)
            _ <- rig(
              Supervisor[IO](await = false),
              build = if withLeios then ReferenceBuild.Leios else ReferenceBuild.Release11_1,
              headers = Some(failingHeaders),
              leios = leiosDeps.map(_._1),
              leiosNotify = leiosDeps.map(_._2)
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
                activated <- handle.activate(
                  ChainSyncTimeouts.PeerTrust.Untrustable,
                  PeerPopulation.Ordinary
                )
                _ <- handle.awaitCold
                fatals <- current.fatalities.get
                losses <- current.losses.get
              yield
                assert(established.isRight, s"leios=$withLeios seed=$seed")
                assert(activated.isLeft, s"leios=$withLeios seed=$seed activated=$activated")
                assertEquals(fatals, Vector(Fatal.Defect(defect)), s"leios=$withLeios seed=$seed")
                assertEquals(losses, Vector.empty, s"leios=$withLeios seed=$seed")
            }
          yield ()
        }
      }
    }
  }

  Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
    test(
      s"cancelling children right after supervise fails all hot protocols under $build with TxSubmission2"
    ) {
      TestControl.executeEmbed {
        for
          entered <- Ref.of[IO, Boolean](false)
          finalized <- Ref.of[IO, Boolean](false)
          holdMonitor <- Deferred[IO, Unit]
          _ <- rig(
            cancelRightAfterSupervise(entered, finalized),
            build = build,
            transactions = Some(idleTransactions),
            beforeObservation = Some(holdMonitor.get)
          ).use { current =>
            (for
              established <- current.outbound.establish(
                peer,
                DiffusionMode.InitiatorOnly,
                Provenance.Outbound
              )
              handle <- current.outbound
                .monitorPeerConnection(peer)
                .flatMap(_.liftTo[IO](new AssertionError("missing connection handle")))
              before <- IO.monotonic
              activated <- handle.activate(
                ChainSyncTimeouts.PeerTrust.Untrustable,
                PeerPopulation.Ordinary
              )
              after <- IO.monotonic
              _ <- holdMonitor.complete(())
              _ <- handle.awaitCold
              didEnter <- entered.get
              didFinalize <- finalized.get
              fatals <- current.fatalities.get
            yield
              assert(established.isRight)
              assertEquals(didEnter, false)
              assertEquals(didFinalize, false)
              activated match
                case Left(PeerActionError.ApplicationFailures(failures)) =>
                  assertEquals(
                    failures.toVector.map(_.protocol),
                    Vector(Protocols.ChainSync, Protocols.BlockFetch, Protocols.TxSubmission2)
                  )
                case other =>
                  fail(s"expected ApplicationFailures under $build, obtained $other")
              assertEquals(after - before, Duration.Zero)
              assertEquals(fatals, Vector.empty)
            ).guarantee(holdMonitor.complete(()).void)
          }
        yield ()
      }
    }
  }

  test(
    "cancelling children right after supervise under Leios with TxSubmission2, LeiosFetch, and LeiosNotify fails all five hot protocols"
  ) {
    TestControl.executeEmbed {
      for
        entered <- Ref.of[IO, Boolean](false)
        finalized <- Ref.of[IO, Boolean](false)
        holdMonitor <- Deferred[IO, Unit]
        (fetchNode, notifyContext) <- leiosDependencies
        _ <- rig(
          cancelRightAfterSupervise(entered, finalized),
          build = ReferenceBuild.Leios,
          transactions = Some(idleTransactions),
          leios = Some(fetchNode),
          leiosNotify = Some(notifyContext),
          beforeObservation = Some(holdMonitor.get)
        ).use { current =>
          (for
            established <- current.outbound.establish(
              peer,
              DiffusionMode.InitiatorOnly,
              Provenance.Outbound
            )
            handle <- current.outbound
              .monitorPeerConnection(peer)
              .flatMap(_.liftTo[IO](new AssertionError("missing connection handle")))
            before <- IO.monotonic
            activated <- handle.activate(
              ChainSyncTimeouts.PeerTrust.Untrustable,
              PeerPopulation.Ordinary
            )
            after <- IO.monotonic
            _ <- holdMonitor.complete(())
            _ <- handle.awaitCold
            didEnter <- entered.get
            didFinalize <- finalized.get
            fatals <- current.fatalities.get
          yield
            assert(established.isRight)
            assertEquals(didEnter, false)
            assertEquals(didFinalize, false)
            activated match
              case Left(PeerActionError.ApplicationFailures(failures)) =>
                assertEquals(
                  failures.toVector.map(_.protocol),
                  Vector(
                    Protocols.ChainSync,
                    Protocols.BlockFetch,
                    Protocols.TxSubmission2,
                    Protocols.LeiosNotify,
                    Protocols.LeiosFetch
                  )
                )
              case other =>
                fail(s"expected ApplicationFailures for all five Leios hot protocols, got $other")
            assertEquals(after - before, Duration.Zero)
            assertEquals(fatals, Vector.empty)
          ).guarantee(holdMonitor.complete(()).void)
        }
      yield ()
    }
  }

  test(
    "cancelling the outer supervisor right after supervise in establish returns an EstablishmentError instead of hanging"
  ) {
    TestControl.executeEmbed {
      for
        entered <- Ref.of[IO, Boolean](false)
        finalized <- Ref.of[IO, Boolean](false)
        _ <- rig(
          Supervisor[IO](await = false),
          outerSupervisor = cancelRightAfterSupervise(entered, finalized)
        ).use { current =>
          for
            before <- IO.monotonic
            established <- current.outbound.establish(
              peer,
              DiffusionMode.InitiatorOnly,
              Provenance.Outbound
            )
            after <- IO.monotonic
            didEnter <- entered.get
            didFinalize <- finalized.get
            fatals <- current.fatalities.get
          yield
            assertEquals(didEnter, false)
            assertEquals(didFinalize, false)
            assertEquals(
              established,
              Left(
                EstablishmentError.Failed(
                  PeerError.Unavailable(
                    PeerError.Unavailability.Network(
                      NetworkError.BearerClosed(NetworkError.Closure.Aborted)
                    )
                  )
                )
              )
            )
            assertEquals(after - before, Duration.Zero)
            assertEquals(fatals, Vector.empty)
        }
      yield ()
    }
  }

  test(
    "cancelling the dial fiber before entry in outboundUse returns an EstablishmentError instead of hanging"
  ) {
    TestControl.executeEmbed {
      for
        dialEntered <- Ref.of[IO, Boolean](false)
        dialFinalized <- Ref.of[IO, Boolean](false)
        count <- Ref.of[IO, Int](0)
        cancelSecondSupervise = Resource
          .eval((Deferred[IO, Unit], Supervisor[IO](await = false).allocated).tupled)
          .flatMap { case (gate, (underlying, releaseUnderlying)) =>
            val wrapped = new Supervisor[IO]:
              def supervise[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] =
                count.getAndUpdate(_ + 1).flatMap {
                  case 0 => underlying.supervise(fa)
                  case _ =>
                    underlying
                      .supervise(
                        gate.get *> dialEntered.set(true) *> fa.onCancel(dialFinalized.set(true))
                      )
                      .flatTap(_.cancel)
                }
            Resource.make(IO.pure(wrapped))(_ => releaseUnderlying)
          }
        _ <- rig(
          Supervisor[IO](await = false),
          outerSupervisor = cancelSecondSupervise
        ).use { current =>
          for
            before <- IO.monotonic
            established <- current.outbound.establish(
              peer,
              DiffusionMode.InitiatorOnly,
              Provenance.Outbound
            )
            after <- IO.monotonic
            didEnter <- dialEntered.get
            didFinalize <- dialFinalized.get
            fatals <- current.fatalities.get
          yield
            assertEquals(didEnter, false)
            assertEquals(didFinalize, false)
            assertEquals(
              established,
              Left(
                EstablishmentError.Failed(
                  PeerError.Unavailable(
                    PeerError.Unavailability.Network(
                      NetworkError.BearerClosed(NetworkError.Closure.Aborted)
                    )
                  )
                )
              )
            )
            assertEquals(after - before, Duration.Zero)
            assertEquals(fatals, Vector.empty)
        }
      yield ()
    }
  }

  test(
    "a hot session that completes before awaitHotStart races preserves Right(()) even when fiber.join wins"
  ) {
    val joinBeforeReturn: Resource[IO, Supervisor[IO]] =
      Supervisor[IO](await = false).map { underlying =>
        new Supervisor[IO]:
          def supervise[A](fa: IO[A]): IO[Fiber[IO, Throwable, A]] =
            underlying.supervise(fa).flatTap(_.join.void)
      }

    seeds.traverse_ { seed =>
      Settled.seededTimed(seed) { _ =>
        rig(joinBeforeReturn, follow = (_, _) => IO.unit).use { current =>
          for
            established <- current.outbound.establish(
              peer,
              DiffusionMode.InitiatorOnly,
              Provenance.Outbound
            )
            activated <- current.outbound.activate(peer)
            _ <- current.outbound.close(peer)
          yield
            assert(established.isRight, s"seed=$seed")
            assertEquals(activated, Right(()), s"seed=$seed")
        }
      }
    }
  }
