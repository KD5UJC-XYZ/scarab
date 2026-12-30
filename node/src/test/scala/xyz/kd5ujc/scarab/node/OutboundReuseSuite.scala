// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.node.EraDefaultNode.*
import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.std.Supervisor
import cats.mtl.{Handle, Raise, Stateful}
import cats.syntax.all.*
import com.comcast.ip4s.*
import fs2.Chunk
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{NodeError, PeerError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.network.selection.*
import xyz.kd5ujc.scarab.node.leiosfetch.MemoryLeiosWriter
import xyz.kd5ujc.scarab.protocol.{
  ChainSync,
  ConnectionState,
  Mux as WireMux,
  NtNHeader,
  ReferenceBuild
}
import xyz.kd5ujc.scarab.protocol.ConnectionState.{DataFlow, Provenance}

/** The outbound side over a duplex connection the peer opened (ouroboros-network `c45735a5`,
  * `ConnectionManager/Core.hs` 1335-1370, `PeerStateActions.hs` 777-905, 1094-1105): our clients
  * run only where the outbound governor promotes the peer, and then over the peer's own connection,
  * with no dial and no second handshake. The inbound governor runs none of its own (issue 854).
  */
class OutboundReuseSuite extends FailsOnUncaught:
  override def munitIOTimeout: FiniteDuration = 60.seconds

  private val magic = 42L
  private val peer: PeerNetwork.Addr = SocketAddress[Host](ip"10.1.2.3", port"3001")
  private val remote: SocketAddress[IpAddress] = SocketAddress(ip"10.1.2.3", port"3001")
  private val limits = ConnectionManager.Limits(timeWait = Duration.Zero)

  /** What a side serves: an empty chain, which rolls back to its origin once `moved` returns. Its
    * intersections are counted, and `intersecting` says of each, from 1, whether it is found, once
    * it returns.
    */
  private def handlers(
      intersections: Ref[IO, Int],
      intersecting: Int => IO[Boolean] = _ => IO.pure(true),
      moved: IO[Unit] = IO.never
  ): ServerHandlers[IO, NtNHeader] =
    val cursor = new ChainSyncServer.Source[IO, NtNHeader]:
      def intersect(points: Vector[ChainSync.Point]) =
        intersections
          .updateAndGet(_ + 1)
          .flatMap(intersecting)
          .map(found =>
            if found then Right((ChainSync.Point.Origin, ChainSync.Tip.Origin))
            else Left(ChainSync.Tip.Origin)
          )
      def poll = IO.pure(None)
      def await = moved.as(
        ChainSyncServer.Update.RollBackward(ChainSync.Point.Origin, ChainSync.Tip.Origin)
      )
    ServerHandlers(
      NtNHeader.codec,
      Resource.pure(cursor),
      new BlockFetchServer.Blocks[IO]:
        def range(from: ChainSync.Point, to: ChainSync.Point)(using
            cats.mtl.Raise[IO, xyz.kd5ujc.scarab.network.NetworkError]
        ) =
          IO.pure(Peers.unknown)
      ,
      new TxSubmissionServer.Sink[IO]:
        def reader = EraDefaultNode.relayed
        def known(id: Bytes) = IO.pure(false)
        def submit(originals: Vector[xyz.kd5ujc.scarab.protocol.TxSubmission2.EraTx])(using
            Raise[IO, NetworkError]
        ) = IO.pure(0)
    )

  /** A transport that dials nothing: reuse must not need it. */
  private final class NoDial(dials: Ref[IO, Int]) extends Transport[IO, PeerNetwork.Addr]:
    def resolve(at: PeerNetwork.Addr) = IO.pure(Right(remote))
    def bearer(at: PeerNetwork.Addr, to: SocketAddress[IpAddress], mode: DiffusionMode)(using
        raise: Raise[IO, NetworkError]
    ) = Resource.eval(
      dials.update(_ + 1) *> raise.raise[NetworkError, Bearer[IO]](
        ConnectFailures.connect(to)
      )
    )

  private final case class World(
      manager: ConnectionManager[IO],
      governor: InboundGovernor[IO],
      outbound: OutboundPeers[IO, PeerNetwork.Addr],
      dials: Ref[IO, Int],
      intersected: Deferred[IO, Unit],
      changes: Ref[IO, Vector[(ConnectionState, ConnectionState)]],
      reports: Ref[IO, Vector[Event[PeerNetwork.Addr]]]
  ):
    def state: IO[Option[ConnectionState]] = manager.lookup(remote).map(_.map(_.state))

  /** A mempool with nothing to offer: a blocking request for ids waits until it is asked to end. */
  private val nothingToOffer: TxSubmissionClient.Source[IO] = new TxSubmissionClient.Source[IO]:
    def reader = EraDefaultNode.relayed
    def after(ticket: Long, max: Int) = IO.pure(Vector.empty)
    def awaitAfter(ticket: Long) = IO.never
    def bodies(requests: Vector[(Bytes, Long)]) =
      TxSubmissionClient.immutableBodies[IO](_ => IO.pure(None))(requests)

  private def world: Resource[IO, World] = worldWith()

  /** What the node offers on the connections it accepts and dials, and what its hot sessions run of
    * the Leios mini-protocols.
    */
  private final case class Offering(
      accepting: NodeToNodeServer.Settings = NodeToNodeServer.Settings(),
      dialling: NodeToNode.Settings = NodeToNode.Settings(),
      leios: Option[LeiosFetchNode[IO]] = None,
      leiosNotify: Option[LeiosNotifyContext[IO]] = None
  )

  /** @param supervising
    *   What the outer supervisor becomes: the test can see and steer the fibers it starts.
    */
  private def worldWith(
      transactions: Option[TxSubmissionClient.Source[IO]] = None,
      deactivateTimeout: FiniteDuration = 2.seconds,
      supervising: Supervisor[IO] => IO[Supervisor[IO]] = IO.pure,
      offering: Offering = Offering(),
      headers: Option[HeaderCheck[IO]] = None
  ): Resource[IO, World] =
    for
      node <- NodeScope.resource
      supervisor <- Supervisor[IO](await = false).evalMap(supervising)
      monitors <- Supervisor[IO](await = false)
      built <- Resource.eval {
        given Handle[IO, NodeError] = node
        for
          pool <- BlockPool.ofDefaultBuild[IO]
          changes <- Ref.of[IO, Vector[(ConnectionState, ConnectionState)]](Vector.empty)
          manager <- ConnectionManager.create[IO](
            limits,
            Some {
              case ConnectionEvent.Changed(_, from, to) => changes.update(_ :+ (from -> to))
              case _                                    => IO.unit
            }
          )
          ours <- Ref.of[IO, Int](0)
          governor <- InboundGovernor.create[IO](
            manager,
            InboundGovernor.Config(magic, offering.accepting),
            handlers(ours)
          )
          dials <- Ref.of[IO, Int](0)
          intersected <- Deferred[IO, Unit]
          reports <- Ref.of[IO, Vector[Event[PeerNetwork.Addr]]](Vector.empty)
          metrics <- Ref.of[IO, PeerMetrics[PeerNetwork.Addr]](PeerMetrics.empty())
          given Stateful[IO, PeerMetrics[PeerNetwork.Addr]] = RefStateful(metrics)
          // follow: the follower's own rule: no intersection ends the session
          // (`Follower.intersect`)
          hot = OutboundPeers.Hot[IO](
            magic,
            offering.dialling,
            Peer
              .Settings(SocketAddress(host"10.1.2.3", port"3001"), magic, byronEpochSlots = 21600),
            (over, _) =>
              over.intersect(Vector(ChainSync.Point.Origin)).flatMap {
                case None => Raise[IO, NodeError].raise[NodeError, Unit](PeerError.NoIntersection)
                case Some(_) => intersected.complete(()) *> over.next.foreverM
              },
            ChainSyncHeights.origin,
            headers,
            transactions,
            None,
            pool,
            _ => IO.pure(Gsm.Candidate.DoesNotIntersect),
            _ => IO.unit,
            _ => IO.unit,
            leios = offering.leios,
            leiosNotify = offering.leiosNotify
          )
          outbound <- OutboundPeers.create(
            NoDial(dials),
            manager,
            OutboundPeers.Config(closeTimeout = 2.seconds, deactivateTimeout = deactivateTimeout),
            hot,
            supervisor,
            monitors,
            event => reports.update(_ :+ event),
            summon[Stateful[IO, PeerMetrics[PeerNetwork.Addr]]]
          )
        yield World(manager, governor, outbound, dials, intersected, changes, reports)
      }
    yield built

  /** `underlying`, with `wrote` told of each write before it is made. */
  private final class Telling(underlying: Bearer[IO], wrote: Chunk[Byte] => IO[Unit])
      extends Bearer[IO]:
    def reads = underlying.reads
    def write(bytes: Chunk[Byte]) = wrote(bytes) *> underlying.write(bytes)
    def close = underlying.close

  /** The peer dials us offering duplex and stays connected until `during` is done (or it closes the
    * connection itself with `close`). It offers what `offering` says, its chain moves once `moved`
    * returns, and `wrote` is told what our side writes. `intersecting` answers for its
    * intersections, as in [[handlers]].
    */
  private def peerConnects[A](
      w: World,
      served: Ref[IO, Int],
      intersecting: Int => IO[Boolean] = _ => IO.pure(true),
      offering: NodeToNode.Settings = NodeToNode.Settings(),
      moved: IO[Unit] = IO.never,
      wrote: Chunk[Byte] => IO[Unit] = _ => IO.unit
  )(
      during: IO[Unit] => IO[A]
  ): IO[A] =
    Bearer.inMemory[IO](256).flatMap { (theirs, ours) =>
      w.governor.serve(Telling(ours, wrote), remote).start.flatMap { _ =>
        Handle
          .allow[NetworkError] {
            NodeToNode
              .warmOver[IO, NtNHeader](
                theirs,
                magic,
                NtNHeader.codec,
                offering,
                Some(handlers(served, intersecting, moved))
              )
              .use(_ => during(theirs.close))
          }
          .rescue(e => IO(fail(e.message)))
      }
    }

  private def allValid(changes: Vector[(ConnectionState, ConnectionState)]): Unit =
    changes.foreach((from, to) =>
      assert(ConnectionState.valid(Some(from), Some(to)), s"invalid $from -> $to")
    )

  private def accepted(state: Option[ConnectionState]): Boolean = state.exists {
    case ConnectionState.InboundIdle(DataFlow.Duplex) | ConnectionState.Inbound(DataFlow.Duplex) =>
      true
    case _ => false
  }

  test("a duplex peer that connected to us is followed once promoted, over its own connection") {
    Settled.timed { settle =>
      world.use { w =>
        Ref.of[IO, Int](0).flatMap { served =>
          peerConnects(w, served) { _ =>
            for
              // the inbound governor alone runs no client on it: once every fiber has done all it can,
              // the peer's chain was asked nothing
              before <- Settled.observed(settle, "the peer's connection is negotiated")(w.state)(
                accepted
              )
              idle <- served.get
              established <- w.outbound.establish(
                peer,
                DiffusionMode.InitiatorAndResponder,
                Provenance.Outbound
              )
              used <- w.state
              activated <- w.outbound.activate(peer)
              _ <- w.intersected.get.timeout(5.seconds)
              asked <- served.get
              dials <- w.dials.get
              snapshot <- w.manager.snapshot
              changes <- w.changes.get
              reports <- Settled.observed(settle, "the session's intersection is reported")(
                w.outbound.sessionReports
              )(_.exists(_._2.active.exists(_.intersection.isDefined)))
            yield
              assert(accepted(before))
              assertEquals(idle, 0)
              assert(established.isRight, established.toString)
              assert(
                used.contains(ConnectionState.Duplex) ||
                  used
                    .contains(ConnectionState.OutboundDup(ConnectionState.TimeoutExpired.Ticking)),
                used.toString
              )
              assertEquals(activated, Right(()))
              assertEquals(asked, 1)
              // no dial: one connection, no second handshake
              assertEquals(dials, 0)
              assertEquals(snapshot.connections.size, 1)
              allValid(changes)
              // the session's report names the connection it runs over, the peer's own
              assertEquals(
                reports.flatMap(_._2.active.map(_.connection)),
                snapshot.listed.map(_.id)
              )
              assertEquals(reports.map(_._2.lifetime.activations), Vector(1L))
          }
        }
      }
    }
  }

  test("closing the outbound use leaves the peer's connection serving it; the peer goes cold") {
    Settled.timed { settle =>
      world.use { w =>
        Ref.of[IO, Int](0).flatMap { served =>
          peerConnects(w, served) { _ =>
            for
              _ <- Settled.observed(settle, "the peer's connection is negotiated")(w.state)(
                accepted
              )
              established <- w.outbound.establish(
                peer,
                DiffusionMode.InitiatorAndResponder,
                Provenance.Outbound
              )
              handle <- IO.fromEither(established.leftMap(e => new AssertionError(e.toString)))
              closed <- handle.close
              _ <- handle.awaitCold.timeout(10.seconds)
              after <- w.state
              changes <- w.changes.get
            yield
              assert(closed.isRight, closed.toString)
              assert(accepted(after), after.toString)
              allValid(changes)
          }
        }
      }
    }
  }

  test("the peer closing its connection ends our use of it: the peer goes cold") {
    Settled.timed { settle =>
      world.use { w =>
        Ref.of[IO, Int](0).flatMap { served =>
          peerConnects(w, served) { close =>
            for
              _ <- Settled.observed(settle, "the peer's connection is negotiated")(w.state)(
                accepted
              )
              established <- w.outbound.establish(
                peer,
                DiffusionMode.InitiatorAndResponder,
                Provenance.Outbound
              )
              handle <- IO.fromEither(established.leftMap(e => new AssertionError(e.toString)))
              _ <- close
              _ <- handle.awaitCold.timeout(10.seconds)
              gone <- Settled.observed(settle, "the connection is gone")(w.state)(_.isEmpty)
              dials <- w.dials.get
            yield
              assertEquals(gone, None)
              assertEquals(dials, 0)
          }
        }
      }
    }
  }

  /** A supervisor whose `n` th fiber, once started, is joined, and whose starter then cancels
    * itself: the cancellation takes effect at the starter's next cancelable point. `done` completes
    * then.
    */
  private final class CancelAfterNth(
      underlying: Supervisor[IO],
      n: Int,
      started: Ref[IO, Int],
      done: Deferred[IO, Unit]
  ) extends Supervisor[IO]:
    def supervise[A](fa: IO[A]): IO[cats.effect.Fiber[IO, Throwable, A]] =
      started.updateAndGet(_ + 1).flatMap { count =>
        underlying.supervise(fa).flatTap { fiber =>
          (fiber.join *> done.complete(()) *> IO.canceled).whenA(count == n)
        }
      }

  // The waiter's compensation in `OutboundPeers.outboundUse`: a reused connection handed over to a
  // waiter that is cancelled before it takes it over is given back through the reference's
  // release (`Duplex` to `Inbound Duplex`, `Core.hs` 1889-2033), and the peer's connection stays.
  // The schedule: the dial (the outer supervisor's second fiber, after the establishment's own)
  // hands the reused connection over and ends; the waiter, still in the uncancelable start of its
  // acquisition, cancels itself, which takes effect as it begins to wait for the handover.
  test(
    "a reuse handed over to a waiter cancelled before taking it over is released; the peer stays"
  ) {
    Settled.timed { settle =>
      (Ref.of[IO, Int](0), Deferred[IO, Unit]).tupled.flatMap { (started, handedOver) =>
        worldWith(supervising = s => IO.pure(CancelAfterNth(s, 2, started, handedOver))).use { w =>
          Ref.of[IO, Int](0).flatMap { served =>
            peerConnects(w, served) { _ =>
              for
                // The first KeepAlive promotes the inbound side; settling holds its idle timer.
                before <- Settled.observed(settle, "the peer's inbound side is warm")(w.state)(
                  _.contains(ConnectionState.Inbound(DataFlow.Duplex))
                )
                _ <- Resource
                  .make(
                    w.outbound
                      .establish(peer, DiffusionMode.InitiatorAndResponder, Provenance.Outbound)
                      .start
                  )(_.cancel)
                  .use { establishing =>
                    for
                      _ <- handedOver.get
                      // Cancellation returns once the connection's compensation has finished.
                      _ <- establishing.cancel
                      after <- w.state
                      changes <- w.changes.get
                      dials <- w.dials.get
                    yield
                      assertEquals(before, Some(ConnectionState.Inbound(DataFlow.Duplex)))
                      assertEquals(after, before)
                      assertEquals(
                        changes.takeRight(2),
                        Vector(
                          ConnectionState.Inbound(DataFlow.Duplex) -> ConnectionState.Duplex,
                          ConnectionState.Duplex -> ConnectionState.Inbound(DataFlow.Duplex)
                        )
                      )
                      allValid(changes)
                      assertEquals(dials, 0)
                  }
              yield ()
            }
          }
        }
      }
    }
  }

  // ---- the Leios mini-protocols over a reused connection are those of the version it agreed on, not
  // of the highest we offer (`versionHasLeios`, ouroboros-consensus ee9649b0
  // `Ouroboros/Consensus/Network/NodeToNode.hs:1693-1714`)

  /** The mini-protocols of the SDUs in `bytes`, all that one side wrote. */
  private def protocolsOf(bytes: Chunk[Byte]): Set[Int] = sdusOf(bytes).map(_.protocol).toSet

  /** The SDUs in `bytes`, all that one side wrote. */
  private def sdusOf(bytes: Chunk[Byte]): Vector[WireMux.Sdu] =
    @scala.annotation.tailrec
    def loop(rest: Bytes, seen: Vector[WireMux.Sdu]): Vector[WireMux.Sdu] =
      if rest.size == 0 then seen
      else
        WireMux.decodeHeader(rest.take(WireMux.HeaderBytes)) match
          case Left(e) => fail(e.message)
          case Right(header) =>
            loop(
              rest.drop(WireMux.HeaderBytes + header.payloadLength),
              seen :+ WireMux.Sdu(
                header.timestamp,
                header.protocol,
                header.direction,
                rest.drop(WireMux.HeaderBytes).take(header.payloadLength)
              )
            )
    loop(Bytes.wrap(bytes.toArray), Vector.empty)

  /** How often our clients sent `message`, alone in its SDU, on `protocol`. */
  private def sent(bytes: Chunk[Byte], protocol: Int, message: Bytes): Int =
    sdusOf(bytes).count(sdu =>
      sdu.protocol == protocol && sdu.direction == WireMux.Direction.Initiator &&
        sdu.payload == message
    )

  // the CDDL of the network specification: `[7]` and `[1]`
  private val chainSyncDone = Bytes.wrap(Array(0x81, 0x07).map(_.toByte))
  private val blockFetchDone = Bytes.wrap(Array(0x81, 0x01).map(_.toByte))

  private val leiosProtocols = Set(Protocols.LeiosNotify, Protocols.LeiosFetch)

  /** A Leios node that offers version 16 uses the connection of a peer that offers `offering`, hot.
    * `use` is given the node's outbound side and its connection, the demotion of it to warm, what
    * reads the registrations with the endorser-block fetch, and what reads the Leios mini-protocols
    * our side has sent on; both read once every fiber has done all it can.
    */
  private def leiosReuse[A](offering: NodeToNode.Settings)(
      use: (
          World,
          PeerStateActions.Connection[IO],
          IO[PeerStateActions.Result[PeerStateActions.Deactivation]],
          IO[Int],
          IO[Set[Int]]
      ) => IO[A]
  ): IO[A] =
    Settled.timed { settle =>
      for
        writer <- MemoryLeiosWriter.create()
        fetch <- LeiosAcquisitions.create[IO].flatMap(LeiosFetchRig.node(writer, _))
        votes <- LeiosVotesSuite.over(IO.pure(Right(None)), IO.pure(_ => true))
        notify = LeiosNotifyContext[IO](
          votes,
          LeiosAdmissionSuite.AtOrigin,
          SlotClock.system(IO.raiseError(new AssertionError("the history is not read"))),
          _ => IO.unit,
          AnnouncedHeaders(BigInt(21600), ReferenceBuild.Leios)
        )
        written <- Ref.of[IO, Chunk[Byte]](Chunk.empty)
        served <- Ref.of[IO, Int](0)
        moves <- Deferred[IO, Unit]
        result <- worldWith(
          transactions = Some(nothingToOffer),
          deactivateTimeout = 60.seconds,
          offering = Offering(
            LeiosFetchRig.accepting,
            LeiosFetchRig.dialling,
            Some(fetch),
            Some(notify)
          )
        ).use { w =>
          peerConnects(
            w,
            served,
            offering = offering,
            moved = moves.get,
            wrote = bytes => written.update(_ ++ bytes)
          ) { _ =>
            for
              _ <- Settled.observed(settle, "the peer's connection is negotiated")(w.state)(
                accepted
              )
              established <- w.outbound.establish(
                peer,
                DiffusionMode.InitiatorAndResponder,
                Provenance.Outbound
              )
              handle <- IO.fromEither(established.leftMap(e => new AssertionError(e.toString)))
              activated <- handle.activate(
                ChainSyncTimeouts.PeerTrust.Untrustable,
                PeerPopulation.Ordinary
              )
              _ = assertEquals(activated, Right(()))
              _ <- w.intersected.get
              // the ChainSync client ends once the peer has answered its outstanding request; the
              // demotion is over once the connection's monitor has seen it too
              demote =
                w.outbound
                  .deactivate(peer)
                  .background
                  .use(demoted =>
                    settle *> moves.complete(()) *> demoted.flatMap(_.embedNever)
                  ) <* settle
              seen <- use(
                w,
                handle,
                demote,
                settle *> fetch.shared.facts.peers.map(_.registered.size),
                settle *> written.get.map(protocolsOf(_).intersect(leiosProtocols))
              )
            yield seen
          }
        }
      yield result
    }

  test("a Leios node uses the connection of a peer that agreed on version 15 without Leios") {
    leiosReuse(NodeToNode.Settings()) { (w, handle, demote, registrations, sent) =>
      for
        registered <- registrations
        hot <- handle.read
        demoted <- demote
        warm <- handle.read
        used <- w.state
        closed <- handle.close
        _ <- handle.awaitCold
        after <- w.state
        ever <- sent
        dials <- w.dials.get
        snapshot <- w.manager.snapshot
        changes <- w.changes.get
      yield
        assertEquals(registered, 0)
        assertEquals(hot.status, PeerStateActions.Status.Hot)
        // the clients end on the wire, and the peer's connection stays
        assertEquals(demoted, Right(PeerStateActions.Deactivation.Warm))
        assertEquals(warm.status, PeerStateActions.Status.Warm)
        assert(used.exists(_.isLive), used.toString)
        assertEquals(
          closed.map(_.completion),
          Right(PeerStateActions.CloseCompletion.Clean)
        )
        assert(accepted(after), after.toString)
        assertEquals(ever, Set.empty[Int])
        // no dial: one connection, no second handshake
        assertEquals(dials, 0)
        assertEquals(snapshot.connections.size, 1)
        allValid(changes)
    }
  }

  test("a Leios node runs its Leios clients over the connection of a peer that agreed on 16") {
    leiosReuse(LeiosFetchRig.dialling)((w, _, _, registrations, sent) =>
      (registrations, sent, w.dials.get).tupled.map(seen =>
        // an idle LeiosFetch client sends nothing
        assertEquals(seen, (1, Set(Protocols.LeiosNotify), 0))
      )
    )
  }

  // `InboundConnectionNotFound` (`Core.hs` 1390-1399)
  test("a peer of inbound provenance that is not connected is not dialled") {
    world.use { w =>
      for
        established <- w.outbound.establish(
          peer,
          DiffusionMode.InitiatorAndResponder,
          Provenance.Inbound
        )
        dials <- w.dials.get
      yield
        established match
          case Left(
                EstablishmentError.Failed(
                  PeerError.Unavailable(
                    PeerError.Unavailability.Connection(
                      ConnectionError.InboundConnectionNotFound(_)
                    )
                  )
                )
              ) =>
            ()
          case other => fail(s"unexpected $other")
        assertEquals(dials, 0)
    }
  }

  // a hot session over the peer's own connection that finds no intersection returns normally
  // (`NoMoreIntersection`): its hot protocols end on the wire, TxSubmission2 with `MsgDone` at the
  // peer's next blocking request, and the peer is warm again on the same connection
  // (`PeerStateActions.hs` 990-1035), well within the deactivation timeout
  test(
    "a hot session that finds no intersection over the peer's own connection goes back to warm"
  ) {
    Settled.timed { settle =>
      worldWith(transactions = Some(nothingToOffer), deactivateTimeout = 60.seconds).use { w =>
        Ref.of[IO, Int](0).flatMap { served =>
          peerConnects(w, served, intersecting = _ => IO.pure(false)) { _ =>
            for
              _ <- Settled.observed(settle, "the peer's connection is negotiated")(w.state)(
                accepted
              )
              established <- w.outbound.establish(
                peer,
                DiffusionMode.InitiatorAndResponder,
                Provenance.Outbound
              )
              handle <- IO.fromEither(established.leftMap(e => new AssertionError(e.toString)))
              _ <- handle.activate(ChainSyncTimeouts.PeerTrust.Untrustable, PeerPopulation.Ordinary)
              _ <- Settled.observed(settle, "the hot session ended")(w.reports.get)(_.exists {
                case Event.Observed(_, Observation.HotEnded(_, _), _, _) => true
                case _                                                   => false
              })
              status <- handle.read
              after <- w.state
              reports <- w.outbound.sessionReports
            yield
              assertEquals(status.status, PeerStateActions.Status.Warm)
              assert(after.exists(_.isLive), after.toString)
              // the ended session is not reported as running
              assertEquals(reports.map(_._2.active), Vector(None))
              assertEquals(reports.map(_._2.lifetime.activations), Vector(1L))
          }
        }
      }
    }
  }

  /** How a demotion ended, how the peer was lost, if it was, and how often our side ended ChainSync
    * and BlockFetch on the wire.
    */
  private final case class Demoted(
      result: PeerStateActions.Result[PeerStateActions.Deactivation],
      lost: Vector[String],
      chainSyncDone: Int,
      blockFetchDone: Int
  )

  /** Demote the peer while it still owes the answer about the intersection `nth`, then let it
    * answer whether it is `found`. Its chain moves only if `moved` returns: a request for a header
    * would otherwise never be answered.
    */
  private def demotedWhileIntersecting(
      transactions: TxSubmissionClient.Source[IO],
      nth: Int = 1,
      found: Boolean = true,
      moved: IO[Unit] = IO.never,
      headers: Option[HeaderCheck[IO]] = None
  ): IO[Demoted] =
    Settled.timed { settle =>
      worldWith(transactions = Some(transactions), headers = headers).use { w =>
        (Ref.of[IO, Int](0), Deferred[IO, Unit], Ref.of[IO, Chunk[Byte]](Chunk.empty)).flatMapN {
          (served, answer, written) =>
            peerConnects(
              w,
              served,
              intersecting = n => if n == nth then answer.get.as(found) else IO.pure(true),
              moved = moved,
              wrote = bytes => written.update(_ ++ bytes)
            ) { _ =>
              for
                _ <- Settled.observed(settle, "the peer's connection is negotiated")(w.state)(
                  accepted
                )
                _ <- w.outbound.establish(
                  peer,
                  DiffusionMode.InitiatorAndResponder,
                  Provenance.Outbound
                )
                _ <- w.outbound.activate(peer)
                _ <- Settled.observed(settle, "the intersection is asked for")(served.get)(_ == nth)
                ended <- w.outbound
                  .deactivate(peer)
                  .background
                  .use(demoted => settle *> answer.complete(()) *> demoted.flatMap(_.embedNever))
                _ <- settle
                reports <- w.reports.get
                bytes <- written.get
              yield Demoted(
                ended,
                reports.collect {
                  case Event.Observed(_, Observation.Lost(_, _, false, why), _, _) =>
                    why
                },
                sent(bytes, Protocols.ChainSync, chainSyncDone),
                sent(bytes, Protocols.BlockFetch, blockFetchDone)
              )
            }
        }
      }
    }

  test("a stop told while the intersection is sought sends no request for a header") {
    // over several schedules: a session that raced the stop with the next request sent it in some
    demotedWhileIntersecting(nothingToOffer)
      .map(
        assertEquals(_, Demoted(Right(PeerStateActions.Deactivation.Warm), Vector.empty, 1, 1))
      )
      .replicateA_(20)
  }

  test("a stop told while a new intersection is sought that is not found ends ChainSync once") {
    // the client's own end, `NoMoreIntersection`, is its result also after the stop
    // (`MiniProtocol/ChainSync/Client.hs` 1073-1082, ouroboros-consensus 88ae3dbc)
    Ref
      .of[IO, Int](0)
      .flatMap { gates =>
        // the first update finds the candidate detached from our chain
        def gate(point: ChainSync.Point): IO[HeaderGate[IO]] = gates.getAndUpdate(_ + 1).map { n =>
          new HeaderGate[IO]:
            def counts = IO.pure(HeaderGate.Counts(0, 0, 0))
            def accept(batch: Vector[SyncEvent])(using Raise[IO, PeerError]) = IO.unit
            override def acceptOrRestart(batch: Vector[SyncEvent])(using
                Raise[IO, PeerError],
                cats.Functor[IO]
            ) = IO.pure(
              if n == 0 then HeaderGate.Acceptance.Restart(point)
              else HeaderGate.Acceptance.Accepted
            )
        }
        val check = new HeaderCheck[IO]:
          def withLeios(leios: LeiosChainSync[IO]): HeaderCheck[IO] = this
          def start(point: ChainSync.Point) = gate(point)
          override def capture(using cats.Applicative[IO]) = IO.pure(
            Some(
              HeaderCheck
                .Captured(Vector(ChainSync.Point.Origin), gate, Map(ChainSync.Point.Origin -> None))
            )
          )
        demotedWhileIntersecting(
          nothingToOffer,
          nth = 2,
          found = false,
          moved = IO.unit,
          headers = Some(check)
        )
      }
      .map(
        assertEquals(_, Demoted(Right(PeerStateActions.Deactivation.Warm), Vector.empty, 1, 1))
      )
      .replicateA_(20)
  }

  test("a demotion cut at its time limit is reported as that, and names no protocol") {
    // the transaction client never gets the ids it was told are there, so it does not end
    val stuck = new TxSubmissionClient.Source[IO]:
      def reader = nothingToOffer.reader
      def after(ticket: Long, max: Int) = IO.never
      def awaitAfter(ticket: Long) = IO.unit
      def bodies(requests: Vector[(Bytes, Long)]) = nothingToOffer.bodies(requests)
    // over several schedules: the connection's monitor demotes the peer too once BlockFetch has
    // returned, and where its limit passes first our call ends with the failures it recorded
    demotedWhileIntersecting(stuck)
      .map { demoted =>
        demoted.result.leftMap(_.cause) match
          case Left(
                PeerActionError.TimedOut(PeerOperation.Deactivate) |
                PeerActionError.ApplicationFailures(_)
              ) =>
          case other => fail(other.toString)
        // the transaction client alone is stuck: the two others have ended on the wire
        assertEquals((demoted.chainSyncDone, demoted.blockFetchDone), (1, 1))
        assertEquals(
          demoted.lost,
          Vector("unavailable: the hot mini-protocols did not end within the demotion's time limit")
        )
      }
      .replicateA_(20)
  }

  // a replacement's report is its own: what an earlier session saw, or reports late, is never
  // read as the running one's (`PeerStateActions.hs` 815-850: each activation has its own threads)
  test("a session that replaced another reports only what it saw itself") {
    val point = ChainSync.Point.Origin
    val headers = Peer.Observation.HeadersArrived(Vector(1L, 2L), 2.seconds)
    val first = OutboundPeers
      .SessionReport()
      .began(connection = 1L, activation = BigInt(1))
      .observed(BigInt(1), Peer.Observation.Intersected(point))
      .observed(BigInt(1), headers)
      .ended(BigInt(1))
    val replaced = first.began(connection = 2L, activation = BigInt(2))
    // the first session's last batch, delivered after the replacement began
    val late = replaced.observed(BigInt(1), headers).ended(BigInt(1))
    assertEquals(late.active, Some(OutboundPeers.ActiveSession(2L, BigInt(2))))
    assertEquals(late.lifetime, OutboundPeers.SessionTotals(activations = 2, headers = 4))
    assertEquals(
      late.observed(BigInt(2), headers).active.map(a => (a.connection, a.headers)),
      Some((2L, 2L))
    )
  }

  test("the transaction bytes served are the running session's and the peer's, and are listed") {
    val first = OutboundPeers
      .SessionReport()
      .began(connection = 1L, activation = BigInt(1))
      .served(BigInt(1), 300L)
      .ended(BigInt(1))
    val second = first
      .began(connection = 2L, activation = BigInt(2))
      .served(BigInt(1), 7L)
      .served(BigInt(2), 40L)
    assertEquals(second.active.map(a => (a.connection, a.txBytesServed)), Some((2L, 40L)))
    assertEquals(second.lifetime.txBytesServed, 347L)
    val listed = OutboundPeers.json(Vector("peer" -> second))
    assertEquals(
      listed.hcursor.downN(0).downField("active").get[Long]("txBytesServed"),
      Right(40L),
      listed.spaces2
    )
    assertEquals(
      listed.hcursor.downN(0).downField("lifetime").get[Long]("txBytesServed"),
      Right(347L),
      listed.spaces2
    )
  }
