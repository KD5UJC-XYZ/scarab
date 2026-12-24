// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.effect.testkit.TestControl
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.mtl.{Handle, Raise}
import cats.mtl.syntax.all.*
import cats.syntax.all.*
import com.comcast.ip4s.*
import xyz.kd5ujc.scarab.protocol.{ConnectionState, Handshake}
import xyz.kd5ujc.scarab.protocol.ConnectionState.{Counters, DataFlow, Provenance, TimeoutExpired}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.*
import scala.concurrent.duration.*

/** The connection manager against the reference's (ouroboros-network `c45735a5`,
  * `ConnectionManager/Core.hs`): admission, outbound acquisition and reuse, the releases of either
  * side, the waits, time-wait and pruning. Schedules are controlled: the virtual clock of
  * `TestControl`, and the order of the calls; every change the manager reports is checked against
  * the reference's `verifyAbstractTransition` ([[ConnectionState.valid]]).
  */
class ConnectionManagerSuite extends FailsOnUncaught with ScalaCheckSuite:
  private def peer(n: Int): SocketAddress[IpAddress] =
    SocketAddress(IpAddress.fromString(s"10.0.0.$n").get, Port.fromInt(3001).get)

  private def local(port: Int): ConnectionId.Endpoint =
    ConnectionId.Endpoint
      .fromSocketAddress(SocketAddress(ip"10.9.9.9", Port.fromInt(port).get))
      .toOption
      .get

  private def hard(n: Int): AcceptedConnectionsLimit =
    AcceptedConnectionsLimit.default.copy(acceptedConnectionsHardLimit = Word32.fromUnsigned(n))

  /** A mux that carries nothing: the manager only publishes it and stops it. */
  private final class Stub(done: Deferred[IO, NetworkError]) extends Mux[IO]:
    def awaitResponderActivity(using Raise[IO, NetworkError]) = IO.never
    def installApplication(initiators: Set[Int], responders: Set[Int])(using
        Raise[IO, NetworkError]
    ) = IO.unit
    def channel(protocol: Int)(using Raise[IO, NetworkError]) =
      NetworkError.Timeout(protocol, "stub").raise[IO, MuxChannel[IO]]
    def channel(protocol: Int, role: Mux.Role)(using Raise[IO, NetworkError]) = channel(protocol)
    def closed = done.get
    def failure = done.tryGet
    def abort(reason: NetworkError) = done.complete(reason).void

  private def handle(flow: DataFlow): IO[Negotiated[IO]] =
    Deferred[IO, NetworkError].map(done =>
      Negotiated(
        Stub(done),
        HandshakeClient.Agreed(
          14,
          Handshake.Data(42L, initiatorOnly = flow == DataFlow.Unidirectional)
        )
      )
    )

  /** A manager whose every reported change is kept, for [[allValid]]. */
  private final case class Managed(
      cm: ConnectionManager[IO],
      events: IO[Vector[ConnectionEvent]]
  ):
    def changes: IO[Vector[(ConnectionState, ConnectionState)]] =
      events.map(_.collect { case ConnectionEvent.Changed(_, from, to) => from -> to })

  /** Run `program` with a manager; connection errors come back as values, and every change the
    * manager reported must be one the reference accepts, or one of `runtimeOnly`: a move the
    * reference's runtime makes that its `verifyAbstractTransition` has no case for.
    */
  private def managed[A](
      limits: ConnectionManager.Limits = ConnectionManager.Limits(),
      runtimeOnly: Set[(ConnectionState, ConnectionState)] = Set.empty
  )(
      program: Handle[IO, ConnectionError] ?=> Managed => IO[A]
  ): IO[Either[ConnectionError, A]] =
    Ref.of[IO, Vector[ConnectionEvent]](Vector.empty).flatMap { seen =>
      Handle
        .allow[ConnectionError] {
          ConnectionManager
            .create[IO](limits, Some(event => seen.update(_ :+ event)))
            .flatMap(cm => program(Managed(cm, seen.get)))
            .map(_.asRight[ConnectionError])
        }
        .rescue(e => IO.pure(e.asLeft[A]))
        .flatTap(_ => seen.get.map(allValid(_, runtimeOnly)))
    }

  private def allValid(
      events: Vector[ConnectionEvent],
      runtimeOnly: Set[(ConnectionState, ConnectionState)] = Set.empty
  ): Unit =
    events.foreach {
      case ConnectionEvent.Changed(remote, from, to) =>
        assert(
          ConnectionState.valid(Some(from), Some(to)) || runtimeOnly.contains(from -> to),
          s"$remote: invalid $from -> $to"
        )
      case _ => ()
    }

  private def result[A](either: Either[ConnectionError, A]): A =
    either.fold(e => fail(e.message), identity)

  private def attempt[A](program: Handle[IO, ConnectionError] ?=> IO[A]) =
    Handle
      .allow[ConnectionError](program.map(_.asRight[ConnectionError]))
      .rescue(e => IO.pure(Left(e)))

  private def state(cm: ConnectionManager[IO], n: Int): IO[Option[ConnectionState]] =
    cm.lookup(peer(n)).map(_.map(_.state))

  /** An accepted connection from `peer(n)`, negotiated `flow`; its release ends it. */
  private def accepted(
      cm: ConnectionManager[IO],
      n: Int,
      flow: DataFlow,
      at: Option[ConnectionId.Endpoint] = None
  )(using Raise[IO, ConnectionError]): IO[(Connection[IO], Negotiated[IO], IO[Unit])] =
    cm.include(peer(n), at).allocated.flatMap { (c, release) =>
      handle(flow).flatMap(h => c.negotiated(h).as((c, h, release)))
    }

  /** The outbound acquisition of `peer(n)`, kept: what it got, and its resource's release. */
  private def acquired(
      cm: ConnectionManager[IO],
      n: Int,
      provenance: Provenance = Provenance.Outbound
  )(using
      Raise[IO, ConnectionError]
  ): IO[(Acquired[IO], IO[Unit])] =
    cm.acquire(peer(n), provenance, IO.pure(OutboundLimit.Dial.Counted)).allocated

  /** A connection we dial to `peer(n)`, negotiated `flow`; its release ends it. */
  private def dialled(cm: ConnectionManager[IO], n: Int, flow: DataFlow)(using
      Raise[IO, ConnectionError]
  ): IO[(Connection[IO], Negotiated[IO], IO[Unit])] =
    acquired(cm, n).flatMap {
      case (Acquired.Reserved(c), release) =>
        handle(flow).flatMap(h => c.connected(None) *> c.negotiated(h).as((c, h, release)))
      case (other, _) => IO.raiseError(new AssertionError(s"not a reservation: $other"))
    }

  private val refusal: NetworkError =
    NetworkError.HandshakeRefused(NetworkError.HandshakeFailure.VersionMismatch)

  /** A manager whose event stream holds at the first event `at` matches until `release` completes,
    * telling `entered` when it does: a controlled pause after a committed change.
    */
  private def gated(
      limits: ConnectionManager.Limits,
      at: ConnectionEvent => Boolean
  ): IO[
    (
        ConnectionManager[IO],
        Deferred[IO, Unit],
        Deferred[IO, Unit],
        Ref[IO, Vector[ConnectionEvent]]
    )
  ] =
    for
      entered <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      seen <- Ref.of[IO, Vector[ConnectionEvent]](Vector.empty)
      cm <- ConnectionManager.create[IO](
        limits,
        Some(event =>
          seen.update(_ :+ event) *>
            (entered.complete(()) *> release.get).whenA(at(event)).void
        )
      )
    yield (cm, entered, release, seen)

  // ------------------------------------------------------------------ admission

  test("an inbound connection is admitted, negotiated and released; the table follows") {
    managed(ConnectionManager.Limits(timeWait = Duration.Zero)) { m =>
      for
        (c, _, release) <- accepted(m.cm, 1, DataFlow.Duplex)
        live <- state(m.cm, 1)
        counted <- m.cm.snapshot.map(_.counters)
        _ <- release
        gone <- state(m.cm, 1)
        closed <- c.closed.timeout(1.second).attempt
      yield (live, counted, gone, closed.isRight)
    }.map { r =>
      val (live, counted, gone, closed) = result(r)
      assertEquals(live, Some(ConnectionState.InboundIdle(DataFlow.Duplex)))
      assertEquals(counted, Counters.zero.copy(duplex = 1, inbound = 1))
      assertEquals(gone, None)
      assert(closed)
    }
  }

  // `includeInboundConnectionImpl` (`Core.hs` 840-860): an accepted connection whose identity an
  // established one has is a `ForbiddenOperation`
  test("a second accepted connection with the same identity is refused") {
    managed() { m =>
      accepted(m.cm, 1, DataFlow.Duplex) *> attempt(m.cm.include(peer(1), None).use_)
    }.map(r =>
      assertEquals(
        result(r),
        Left(
          ConnectionError.ForbiddenOperation(
            peer(1).toString,
            ConnectionState.InboundIdle(DataFlow.Duplex)
          )
        )
      )
    )
  }

  test("the hard limit refuses an accepted connection; the per-address limit too") {
    managed(ConnectionManager.Limits(hard(2), maxInboundPerAddress = 1)) { m =>
      for
        _ <- accepted(m.cm, 1, DataFlow.Duplex, Some(local(1)))
        sameHost <- attempt(m.cm.include(peer(1), Some(local(2))).use_)
        _ <- accepted(m.cm, 2, DataFlow.Duplex)
        third <- attempt(m.cm.include(peer(3), None).use_)
      yield (sameHost, third)
    }.map { r =>
      val (sameHost, third) = result(r)
      assertEquals(sameHost, Left(ConnectionError.AddressLimit(peer(1).toString, 1)))
      assertEquals(third, Left(ConnectionError.InboundLimit(peer(3).toString, 2L)))
    }
  }

  test("a failing or cancelled owner still releases the connection") {
    managed(ConnectionManager.Limits(timeWait = Duration.Zero)) { m =>
      for
        _ <- m.cm
          .include(peer(1), None)
          .use(_ => IO.raiseError(new RuntimeException("boom")))
          .attempt
        failed <- state(m.cm, 1)
        entered <- Deferred[IO, Unit]
        _ <- Resource
          .make(
            attempt(
              m.cm.include(peer(2), None).use(_ => entered.complete(()) *> IO.never[Unit])
            ).start
          )(_.cancel)
          .use(fiber => entered.get *> fiber.cancel)
        cancelled <- state(m.cm, 2)
        last <- m.cm.snapshot
      yield (failed, cancelled, last)
    }.map { r =>
      val (failed, cancelled, last) = result(r)
      assertEquals(failed, None)
      assertEquals(cancelled, None)
      assertEquals(last.connections, Vector.empty)
    }
  }

  // ------------------------------------------------------------------ acquisition

  // inbound first: `Awake^{Duplex}_{Local}` and `PromotedToWarm^{Duplex}_{Local}` (`Core.hs`
  // 1335-1370); the handle is the one the inbound side published
  test("inbound first: the outbound side reuses the accepted duplex connection and its handle") {
    managed() { m =>
      for
        (_, published, _) <- accepted(m.cm, 1, DataFlow.Duplex)
        (got, _) <- acquired(m.cm, 1)
        idle <- state(m.cm, 1)
        _ <- accepted(m.cm, 2, DataFlow.Duplex)
        connection2 <- m.cm.lookup(peer(2))
        counters <- m.cm.snapshot.map(_.counters)
      yield (got, published, idle, connection2.map(_.state), counters)
    }.map { r =>
      val (got, published, idle, second, counters) = result(r)
      got match
        case Acquired.Reused(_, h) => assert(h eq published)
        case other                 => fail(s"not reused: $other")
      assertEquals(idle, Some(ConnectionState.OutboundDup(TimeoutExpired.Ticking)))
      assertEquals(second, Some(ConnectionState.InboundIdle(DataFlow.Duplex)))
      assertEquals(counters.outbound, 1)
    }
  }

  test("an active inbound duplex connection is promoted to duplex use") {
    managed() { m =>
      for
        (c, _, _) <- accepted(m.cm, 1, DataFlow.Duplex)
        _ <- c.promotedToWarmRemote
        _ <- acquired(m.cm, 1)
        now <- state(m.cm, 1)
        counters <- m.cm.snapshot.map(_.counters)
      yield (now, counters)
    }.map { r =>
      val (now, counters) = result(r)
      assertEquals(now, Some(ConnectionState.Duplex))
      assertEquals(counters, Counters(1, 1, 0, 1, 1, 0))
    }
  }

  test(
    "refusals: a unidirectional inbound, an existing outbound, an outbound idle, an unknown inbound peer"
  ) {
    Settled.timed { settle =>
      managed(ConnectionManager.Limits(outboundIdle = 1.hour)) { m =>
        for
          _ <- accepted(m.cm, 1, DataFlow.Unidirectional)
          uni <- attempt(acquired(m.cm, 1))
          (c2, _, _) <- dialled(m.cm, 2, DataFlow.Unidirectional)
          exists <- attempt(acquired(m.cm, 2))
          idle <- Resource.make(c2.releaseOutbound.start)(_.cancel).use { _ =>
            for
              _ <- settle
              idleState <- state(m.cm, 2)
              _ <- IO(
                assertEquals(idleState, Some(ConnectionState.OutboundIdle(DataFlow.Unidirectional)))
              )
              refusal <- attempt(acquired(m.cm, 2))
            yield refusal
          }
          unknown <- attempt(acquired(m.cm, 3, Provenance.Inbound))
          dialledUnknown <- m.cm.lookup(peer(3))
        yield (uni.void, exists.void, idle.void, unknown.void, dialledUnknown)
      }.map { r =>
        val (uni, exists, idle, unknown, dialledUnknown) = result(r)
        assertEquals(uni, Left(ConnectionError.ForbiddenConnection(peer(1).toString)))
        assertEquals(
          exists,
          Left(ConnectionError.AlreadyConnected(peer(2).toString, ConnectionState.OutboundUni))
        )
        assertEquals(
          idle,
          Left(
            ConnectionError.ForbiddenOperation(
              peer(2).toString,
              ConnectionState.OutboundIdle(DataFlow.Unidirectional)
            )
          )
        )
        assertEquals(unknown, Left(ConnectionError.InboundConnectionNotFound(peer(3).toString)))
        assertEquals(dialledUnknown, None)
      }
    }
  }

  // outbound first: a dialled duplex connection, then the peer's own connection from another
  // local address: two connections, as the reference keys them (`ConnMap.hs` 45-50)
  test(
    "outbound first, and a reservation racing an accept: both are admitted, the reservation is found first"
  ) {
    managed() { m =>
      for
        (reserved, _) <- acquired(m.cm, 1)
        // the peer's connection arrives before ours connects
        (theirs, _, _) <- accepted(m.cm, 1, DataFlow.Duplex, Some(local(4000)))
        second <- attempt(acquired(m.cm, 1))
        c = reserved match
          case Acquired.Reserved(c) => c
          case other                => fail(s"not reserved: $other")
        h <- handle(DataFlow.Duplex)
        _ <- c.connected(Some(local(5000))) *> c.negotiated(h)
        ours <- c.state
        inbound <- theirs.state
        snapshot <- m.cm.snapshot
      yield (second.void, ours, inbound, snapshot)
    }.map { r =>
      val (second, ours, inbound, snapshot) = result(r)
      assertEquals(
        second,
        Left(ConnectionError.AlreadyConnected(peer(1).toString, ConnectionState.ReservedOutbound))
      )
      assertEquals(ours, ConnectionState.OutboundDup(TimeoutExpired.Ticking))
      assertEquals(inbound, ConnectionState.InboundIdle(DataFlow.Duplex))
      assertEquals(snapshot.connections.size, 2)
      assertEquals(snapshot.counters, Counters(0, 2, 0, 1, 1, 0))
    }
  }

  // an accepted connection with the identity our connection just took: `SelfConn` (`Core.hs`
  // 845-855), then `SelfConnNegotiated` (924-930)
  test("an accepted connection with our own identity takes the entry (a self-connection)") {
    managed() { m =>
      for
        (reserved, _) <- acquired(m.cm, 1)
        c = reserved match
          case Acquired.Reserved(c) => c
          case other                => fail(s"not reserved: $other")
        _ <- c.connected(Some(local(3001)))
        theirs <- m.cm.include(peer(1), Some(local(3001))).allocated.map(_._1)
        taken <- theirs.state
        h <- handle(DataFlow.Duplex)
        _ <- theirs.negotiated(h)
        negotiated <- theirs.state
        changes <- m.changes
      yield (taken, negotiated, changes)
    }.map { r =>
      val (taken, negotiated, changes) = result(r)
      assertEquals(taken, ConnectionState.Unnegotiated(Provenance.Inbound))
      assertEquals(negotiated, ConnectionState.InboundIdle(DataFlow.Duplex))
      assert(
        changes.contains(
          ConnectionState.Unnegotiated(Provenance.Outbound) -> ConnectionState.Unnegotiated(
            Provenance.Inbound
          )
        )
      )
    }
  }

  // `There` (`Core.hs` 1663-1755): the acquisition waits, without holding the table, for the
  // accepted connection's handshake
  test("an acquisition waits for an unnegotiated accepted connection, then reuses it") {
    TestControl
      .executeEmbed(managed() { m =>
        for
          (theirs, _) <- m.cm.include(peer(1), None).allocated
          waiting <- attempt(acquired(m.cm, 1)).start
          _ <- IO.sleep(1.second)
          // the table is not held: another peer is admitted meanwhile
          _ <- accepted(m.cm, 2, DataFlow.Duplex)
          h <- handle(DataFlow.Duplex)
          _ <- theirs.negotiated(h)
          got <- waiting.joinWithNever
          now <- state(m.cm, 1)
        yield (got.map(_._1), now)
      })
      .map { r =>
        val (got, now) = result(r)
        got match
          case Right(Acquired.Reused(_, _)) => ()
          case other                        => fail(s"not reused: $other")
        assertEquals(now, Some(ConnectionState.OutboundDup(TimeoutExpired.Ticking)))
      }
  }

  test(
    "a handshake that fails while an acquisition waits settles it as Disconnected, and frees the address"
  ) {
    TestControl
      .executeEmbed(managed() { m =>
        for
          (theirs, _) <- m.cm.include(peer(1), None).allocated
          waiting <- attempt(acquired(m.cm, 1)).start
          _ <- IO.sleep(1.second)
          _ <- theirs.handshakeFailed(refusal)
          got <- waiting.joinWithNever
          // no time-wait in the table after a handshake failure (`Core.hs` 1782-1838)
          again <- attempt(acquired(m.cm, 1))
        yield (got.map(_._1), again.map(_._1))
      })
      .map { r =>
        val (got, again) = result(r)
        // the state and error the handshake ended with, after the entry left the table
        // (`computeConnStateOnError`, `Core.hs` 1080-1094; 1741-1749)
        assertEquals(
          got.void,
          Left(
            ConnectionError
              .Disconnected(peer(1).toString, ConnectionState.Terminating, Some(refusal))
          )
        )
        again match
          case Right(Acquired.Reserved(_)) => ()
          case other                       => fail(s"not reserved: $other")
      }
  }

  // the reference writes the failed handshake's state and error in the transaction that removes the
  // entry (`Core.hs` 1000-1075, 1741-1749): every waiter learns the error, however long the
  // failure's own report takes
  test("every waiter gets the handshake's error, while the failure's report is still held") {
    TestControl
      .executeEmbed(
        gated(
          ConnectionManager.Limits(),
          {
            case ConnectionEvent
                  .Changed(_, ConnectionState.Terminating, ConnectionState.Terminated) =>
              true
            case _ => false
          }
        ).flatMap { (cm, entered, release, _) =>
          Handle
            .allow[ConnectionError] {
              // the waiters are cancelled last; the held report is let go before then, and the
              // failure joined, whatever the test meets
              val running = for
                theirs <- cm.include(peer(1), None)
                waiters <- List.fill(3)(attempt(acquired(cm, 1)).background).sequence
                _ <- Resource.eval(IO.sleep(1.second))
                _ <- Resource.make(theirs.handshakeFailed(refusal).start)(failing =>
                  release.complete(()) *> failing.join.void
                )
              yield waiters
              running.use { waiters =>
                // the failure's report is held: the waiters settle meanwhile
                entered.get *> waiters.traverse(
                  _.timeout(10.seconds).flatMap(_.embedNever).map(_.map(_._1))
                )
              }
            }
            .rescue(e => IO(fail(e.message)))
        }
      )
      .map { got =>
        got.foreach(one =>
          assertEquals(
            one.void,
            Left(
              ConnectionError
                .Disconnected(peer(1).toString, ConnectionState.Terminating, Some(refusal))
            )
          )
        )
      }
  }

  // the reference writes a connection's terminal state in the transaction that removes it,
  // whatever its trace then does (`Core.hs` 605-641): a waiter for the connection's handshake
  // learns its end even when the release's log fails
  test("a waiter learns the end of a released connection even when the release's log fails") {
    val broken = new RuntimeException("the log failed")
    TestControl
      .executeEmbed(
        ConnectionManager
          .create[IO](
            ConnectionManager.Limits(),
            Some {
              case ConnectionEvent.Closed(_, _, _) => IO.raiseError(broken)
              case _                               => IO.unit
            }
          )
          .flatMap { cm =>
            Handle
              .allow[ConnectionError] {
                cm.include(peer(1), None).allocated.flatMap { (_, release) =>
                  attempt(acquired(cm, 1)).background.use { waiting =>
                    for
                      _ <- IO.sleep(1.second)
                      released <- release.attempt
                      got <- waiting.timeout(10.seconds).flatMap(_.embedNever)
                    yield (released, got.map(_._1).void)
                  }
                }
              }
              .rescue(e => IO(fail(e.message)))
          }
      )
      .map { (released, got) =>
        assertEquals(released, Left(broken))
        assertEquals(
          got,
          Left(
            ConnectionError.Disconnected(peer(1).toString, ConnectionState.Terminated, None)
          )
        )
      }
  }

  // `retry` on `TerminatingState` (`Core.hs` 1379-1388), the time-wait (666-702), and a new
  // accepted connection in place of a terminating one (859-860)
  test(
    "an acquisition waits out the time-wait; an accepted connection replaces a terminating one"
  ) {
    TestControl
      .executeEmbed(managed(ConnectionManager.Limits(outboundIdle = 1.second)) { m =>
        for
          (c, _, release) <- dialled(m.cm, 1, DataFlow.Unidirectional)
          _ <- c.releaseOutbound
          _ <- release
          terminating <- m.cm.snapshot.map(_.connections.map(_._2))
          start <- IO.monotonic
          waiting <- attempt(acquired(m.cm, 1)).start
          got <- waiting.joinWithNever
          end <- IO.monotonic
          // the time-wait of another one, replaced by an accepted connection with its identity
          (theirs, _, gone) <- accepted(m.cm, 2, DataFlow.Duplex)
          _ <- theirs.releaseInbound
          _ <- gone
          replaced <- m.cm.include(peer(2), None).allocated.map(_._1)
          fresh <- replaced.state
        yield (terminating, got.map(_._1), end - start, fresh)
      })
      .map { r =>
        val (terminating, got, waited, fresh) = result(r)
        assertEquals(terminating, Vector(ConnectionState.Terminating))
        got match
          case Right(Acquired.Reserved(_)) => ()
          case other                       => fail(s"not reserved: $other")
        assert(waited >= 59.seconds && waited <= 61.seconds, waited.toString)
        assertEquals(fresh, ConnectionState.Unnegotiated(Provenance.Inbound))
      }
  }

  // ------------------------------------------------------------------ release

  // `releaseOutboundConnection` of a reused connection (`Core.hs` 1952-2014): the accepted
  // connection stays; its owner did not let go
  test("an outbound release leaves the inbound connection alive") {
    managed() { m =>
      for
        (theirs, _, _) <- accepted(m.cm, 1, DataFlow.Duplex)
        (got, _) <- acquired(m.cm, 1)
        ours = got match
          case Acquired.Reused(c, _) => c
          case other                 => fail(s"not reused: $other")
        released <- ours.releaseOutbound
        _ <- ours.awaitOutboundDemotion
        idle <- state(m.cm, 1)
        _ <- theirs.promotedToWarmRemote
        (again, _) <- acquired(m.cm, 1)
        ours2 = again match
          case Acquired.Reused(c, _) => c
          case other                 => fail(s"not reused: $other")
        _ <- ours2.releaseOutbound
        inbound <- state(m.cm, 1)
        closed <- theirs.closed.timeout(100.millis).attempt
      yield (released, idle, inbound, closed.isLeft)
    }.map { r =>
      val (released, idle, inbound, open) = result(r)
      assertEquals(
        released,
        OperationResult.Success(ConnectionState.OutboundDup(TimeoutExpired.Ticking))
      )
      assertEquals(idle, Some(ConnectionState.InboundIdle(DataFlow.Duplex)))
      assertEquals(inbound, Some(ConnectionState.Inbound(DataFlow.Duplex)))
      assert(open)
    }
  }

  test("an inbound close ends the outbound use") {
    managed() { m =>
      for
        (_, published, release) <- accepted(m.cm, 1, DataFlow.Duplex)
        (got, _) <- acquired(m.cm, 1)
        ours = got match
          case Acquired.Reused(c, _) => c
          case other                 => fail(s"not reused: $other")
        demoted <- ours.awaitOutboundDemotion.start
        _ <- release
        _ <- demoted.joinWithNever
        now <- ours.state
        stopped <- published.mux.failure
        after <- ours.releaseOutbound
      yield (now, stopped, after)
    }.map { r =>
      val (now, stopped, after) = result(r)
      assertEquals(now, ConnectionState.Terminated)
      assertEquals(stopped, None)
      assertEquals(after, OperationResult.Success(ConnectionState.Terminated))
    }
  }

  // `Commit^{dataFlow}` ends an idle accepted connection: it is stopped, held in time-wait, and
  // counts as terminating only
  test("releaseInbound commits an idle accepted connection: it is stopped and held in time-wait") {
    TestControl
      .executeEmbed(managed() { m =>
        for
          (c, h, release) <- accepted(m.cm, 1, DataFlow.Duplex)
          committed <- c.releaseInbound
          end <- c.stopped
          cause <- h.mux.failure
          _ <- release
          held <- m.cm.snapshot
          _ <- IO.sleep(61.seconds)
          after <- m.cm.snapshot
        yield (committed, end, cause, held, after)
      })
      .map { r =>
        val (committed, end, cause, held, after) = result(r)
        assertEquals(committed, OperationResult.Success(RemoteRelease.Commit))
        assertEquals(end, ConnectionEnd.Released)
        assert(cause.isDefined)
        assertEquals(held.counters, Counters.zero.copy(terminating = 1))
        assertEquals(after.connections, Vector.empty)
      }
  }

  // `waitForOutboundDemotion` (`Core.hs` 438-457) and time-wait cleanup (666-702): without any
  // unrelated manager operation, a connection released into time-wait settles outbound demotion as
  // soon as the configured wait expires, publishing `Terminating -> Terminated`
  test(
    "awaitOutboundDemotion settles when time-wait expires without any unrelated manager operation"
  ) {
    val limits = ConnectionManager.Limits(timeWait = 60.seconds, outboundIdle = 5.seconds)
    for
      entered <- Deferred[IO, Unit]
      demoted <- Deferred[IO, Unit]
      control <- TestControl.execute(
        managed(limits) { m =>
          for
            (c, _, release) <- dialled(m.cm, 1, DataFlow.Unidirectional)
            _ <- c.releaseOutbound.background.use { releasing =>
              for
                _ <- c.stopped
                _ <- release
                _ <- entered.complete(())
                _ <- c.awaitOutboundDemotion
                _ <- demoted.complete(())
                _ <- releasing.flatMap(_.embedNever)
              yield ()
            }
            changesBeforeSnapshot <- m.changes
            after <- m.cm.snapshot
          yield (after, changesBeforeSnapshot)
        }
      )
      _ <- control.tick
      _ <- control.advanceAndTick(5.seconds)
      inTimeWait <- entered.tryGet
      beforeWait <- demoted.tryGet
      nextAtStart <- control.nextInterval
      _ <- control.advanceAndTick(59999.millis)
      justBeforeExpiry <- demoted.tryGet
      nextBeforeExpiry <- control.nextInterval
      _ <- control.advanceAndTick(1.millis)
      afterExpiry <- demoted.tryGet
      finished <- control.results
    yield
      assertEquals(inTimeWait, Some(()))
      assertEquals(beforeWait, None)
      assertEquals(nextAtStart, 60.seconds)
      assertEquals(justBeforeExpiry, None)
      assertEquals(nextBeforeExpiry, 1.millis)
      assertEquals(afterExpiry, Some(()))
      val (after, changesBeforeSnapshot) = finished match
        case Some(Outcome.Succeeded(r)) => result(r)
        case other                      => fail(s"expected completed run, got $other")
      assertEquals(after.connections, Vector.empty)
      assertEquals(after.counters, Counters.zero)
      assert(
        changesBeforeSnapshot.contains(ConnectionState.Terminating -> ConnectionState.Terminated),
        changesBeforeSnapshot.toString
      )
  }

  // `OutboundDup(Expired)` -> `OutboundIdle(Duplex)` -> `Commit` -> `Terminating`: an outbound
  // demotion waiter already running before release settles once time-wait expires without any
  // unrelated manager operation
  test(
    "an existing awaitOutboundDemotion waiter on an expired duplex connection settles when time-wait expires"
  ) {
    val limits = ConnectionManager.Limits(timeWait = 60.seconds, outboundIdle = 5.seconds)
    for
      entered <- Deferred[IO, Unit]
      demoted <- Deferred[IO, Unit]
      control <- TestControl.execute(
        managed(limits) { m =>
          for
            (c, _, release) <- dialled(m.cm, 1, DataFlow.Duplex)
            _ <- c.releaseInbound
            _ <- (c.awaitOutboundDemotion *> demoted.complete(()).void).background.use { waiter =>
              c.releaseOutbound.background.use { releasing =>
                for
                  _ <- c.stopped
                  _ <- release
                  _ <- entered.complete(())
                  _ <- waiter.flatMap(_.embedNever)
                  _ <- releasing.flatMap(_.embedNever)
                yield ()
              }
            }
            changesBeforeSnapshot <- m.changes
            after <- m.cm.snapshot
          yield (after, changesBeforeSnapshot)
        }
      )
      _ <- control.tick
      _ <- control.advanceAndTick(5.seconds)
      inTimeWait <- entered.tryGet
      beforeWait <- demoted.tryGet
      nextAtStart <- control.nextInterval
      _ <- control.advanceAndTick(60.seconds)
      afterExpiry <- demoted.tryGet
      finished <- control.results
    yield
      assertEquals(inTimeWait, Some(()))
      assertEquals(beforeWait, None)
      assertEquals(nextAtStart, 60.seconds)
      assertEquals(afterExpiry, Some(()))
      val (after, changesBeforeSnapshot) = finished match
        case Some(Outcome.Succeeded(r)) => result(r)
        case other                      => fail(s"expected completed run, got $other")
      assertEquals(after.connections, Vector.empty)
      assertEquals(after.counters, Counters.zero)
      assert(
        changesBeforeSnapshot.contains(ConnectionState.Terminating -> ConnectionState.Terminated),
        changesBeforeSnapshot.toString
      )
  }

  // a waiter started mid-way through time-wait waits only the remaining duration, not a fresh full
  // `limits.timeWait`
  test("awaitOutboundDemotion started mid-time-wait settles after only the remaining wait") {
    val limits = ConnectionManager.Limits(timeWait = 60.seconds, outboundIdle = 5.seconds)
    for
      entered <- Deferred[IO, Unit]
      startWaiter <- Deferred[IO, Unit]
      demoted <- Deferred[IO, Unit]
      control <- TestControl.execute(
        managed(limits) { m =>
          for
            (c, _, release) <- dialled(m.cm, 1, DataFlow.Unidirectional)
            _ <- c.releaseOutbound.background.use { releasing =>
              for
                _ <- c.stopped
                _ <- release
                _ <- entered.complete(())
                _ <- startWaiter.get
                _ <- c.awaitOutboundDemotion
                _ <- demoted.complete(())
                _ <- releasing.flatMap(_.embedNever)
              yield ()
            }
            changesBeforeSnapshot <- m.changes
            after <- m.cm.snapshot
          yield (after, changesBeforeSnapshot)
        }
      )
      _ <- control.tick
      _ <- control.advanceAndTick(5.seconds)
      inTimeWait <- entered.tryGet
      _ <- control.advanceAndTick(20.seconds)
      _ <- startWaiter.complete(())
      _ <- control.tick
      beforeWait <- demoted.tryGet
      remaining <- control.nextInterval
      _ <- control.advanceAndTick(39999.millis)
      justBeforeExpiry <- demoted.tryGet
      nextBeforeExpiry <- control.nextInterval
      _ <- control.advanceAndTick(1.millis)
      afterExpiry <- demoted.tryGet
      finished <- control.results
    yield
      assertEquals(inTimeWait, Some(()))
      assertEquals(beforeWait, None)
      assertEquals(remaining, 40.seconds)
      assertEquals(justBeforeExpiry, None)
      assertEquals(nextBeforeExpiry, 1.millis)
      assertEquals(afterExpiry, Some(()))
      val (after, changesBeforeSnapshot) = finished match
        case Some(Outcome.Succeeded(r)) => result(r)
        case other                      => fail(s"expected completed run, got $other")
      assertEquals(after.connections, Vector.empty)
      assertEquals(after.counters, Counters.zero)
      assert(
        changesBeforeSnapshot.contains(ConnectionState.Terminating -> ConnectionState.Terminated),
        changesBeforeSnapshot.toString
      )
  }

  // `releaseInboundConnection` on `InboundState`, which the inbound governor should have demoted
  // first: the reference writes `TerminatingState` at once and reports the state as unsupported
  // (`Core.hs` 1203-1215), a move `verifyAbstractTransition` has no case for
  test("releaseInbound on a connection the peer still uses closes it in one move") {
    val inbound = ConnectionState.Inbound(DataFlow.Duplex)
    val idle = ConnectionState.InboundIdle(DataFlow.Duplex)
    TestControl
      .executeEmbed(managed(runtimeOnly = Set(inbound -> ConnectionState.Terminating)) { m =>
        for
          (c, h, release) <- accepted(m.cm, 1, DataFlow.Duplex)
          _ <- c.promotedToWarmRemote
          released <- c.releaseInbound
          end <- c.stopped
          cause <- h.mux.failure
          trace <- m.changes
          _ <- release
        yield (released, end, cause, trace)
      })
      .map { r =>
        val (released, end, cause, trace) = result(r)
        assertEquals(released, OperationResult.Unsupported(Some(inbound)))
        assertEquals(end, ConnectionEnd.Released)
        assert(cause.isDefined)
        assertEquals(
          trace,
          Vector(
            unnegotiatedIn -> idle,
            idle -> inbound,
            inbound -> ConnectionState.Terminating
          )
        )
      }
  }

  // ------------------------------------------------------------------ pruning

  // `promotedToWarmRemote` of an outbound duplex connection past the hard limit (`Core.hs`
  // 2079-2120), with the reference's prune policy: an inbound connection goes before ours
  test(
    "remote promotion past the hard limit prunes an inbound connection, never the upstream one"
  ) {
    managed(ConnectionManager.Limits(hard(2))) { m =>
      for
        (a, ha, _) <- accepted(m.cm, 1, DataFlow.Duplex)
        (b, hb, _) <- accepted(m.cm, 2, DataFlow.Duplex)
        (ours, _, _) <- dialled(m.cm, 3, DataFlow.Duplex)
        promoted <- ours.promotedToWarmRemote
        states <- (a.state, b.state, ours.state).tupled
        stopped <- (ha.mux.failure, hb.mux.failure).tupled
        events <- m.events
      yield (promoted, states, stopped, events)
    }.map { r =>
      val (promoted, (sa, sb, ours), (fa, fb), events) = result(r)
      assertEquals(
        promoted,
        OperationResult.Success(ConnectionState.OutboundDup(TimeoutExpired.Ticking))
      )
      assertEquals(ours, ConnectionState.Duplex)
      assertEquals(Vector(sa, sb).count(_ == ConnectionState.Terminated), 1)
      assertEquals(Vector(fa, fb).count(_.isDefined), 1)
      assertEquals(
        events.collect { case ConnectionEvent.Pruned(p, n, c) => (p.size, n, c) },
        Vector((1, 1, 3))
      )
    }
  }

  // ------------------------------------------------------------------ cancellation

  // the reuse and its handoff are one step (`Core.hs` 1333-1370): a cancelled acquisition that
  // claimed the connection gives it back through the outbound release (1952-1985)
  test("an acquisition cancelled after it claimed a reuse releases its outbound use") {
    TestControl
      .executeEmbed(
        gated(
          ConnectionManager.Limits(),
          {
            case ConnectionEvent.Changed(_, ConnectionState.InboundIdle(DataFlow.Duplex), _) => true
            case _ => false
          }
        ).flatMap { (cm, entered, release, seen) =>
          Handle
            .allow[ConnectionError] {
              for
                _ <- accepted(cm, 1, DataFlow.Duplex)
                using <- cm
                  .acquire(peer(1), Provenance.Outbound, IO.pure(OutboundLimit.Dial.Counted))
                  .use(_ => IO.never[Unit])
                  .start
                _ <- entered.get
                cancelling <- using.cancel.start
                _ <- IO.sleep(1.second)
                _ <- release.complete(())
                _ <- cancelling.joinWithNever
                after <- state(cm, 1)
                again <- acquired(cm, 1)
                events <- seen.get
              yield (after, again._1, events)
            }
            .rescue(e => IO(fail(e.message)))
        }
      )
      .map { (after, again, events) =>
        allValid(events)
        assertEquals(after, Some(ConnectionState.InboundIdle(DataFlow.Duplex)))
        again match
          case Acquired.Reused(_, _) => ()
          case other                 => fail(s"not reused again: $other")
      }
  }

  // the reference masks the remote promotion, its trace and its prune action together
  // (`Core.hs` 2048-2066, 703-778): a cancelled promotion still stops what it pruned
  test("a promotion cancelled after it pruned still stops the pruned connection") {
    TestControl
      .executeEmbed(
        gated(
          ConnectionManager.Limits(hard(2)),
          {
            case ConnectionEvent.Pruned(_, _, _) => true
            case _                               => false
          }
        ).flatMap { (cm, entered, release, _) =>
          Handle
            .allow[ConnectionError] {
              for
                (a, ha, _) <- accepted(cm, 1, DataFlow.Duplex)
                (b, hb, _) <- accepted(cm, 2, DataFlow.Duplex)
                (ours, _, _) <- dialled(cm, 3, DataFlow.Duplex)
                promoting <- ours.promotedToWarmRemote.start
                _ <- entered.get
                cancelling <- promoting.cancel.start
                _ <- IO.sleep(1.second)
                _ <- release.complete(())
                _ <- cancelling.joinWithNever
                states <- (a.state, b.state).tupled
                stopped <- (ha.mux.failure, hb.mux.failure).tupled
                ended <- (
                  a.stopped.timeout(1.second).attempt,
                  b.stopped.timeout(1.second).attempt
                ).tupled
              yield (states, stopped, ended)
            }
            .rescue(e => IO(fail(e.message)))
        }
      )
      .map { case ((sa, sb), (fa, fb), (ea, eb)) =>
        val pruned =
          Vector(sa -> (fa, ea), sb -> (fb, eb)).filter(_._1 == ConnectionState.Terminated)
        assertEquals(pruned.size, 1)
        pruned.foreach { case (_, (failure, end)) =>
          assert(failure.isDefined, "the pruned connection's mux is not stopped")
          assert(end.isRight, "the pruned connection's owner is not told to let go")
        }
      }
  }

  // ------------------------------------------------------------------ self-connections

  /** A self-connection: our reservation connected from `local(3001)`, then the accepted side with
    * the same identity (`SelfConn`, `Core.hs` 845-855).
    */
  private def selfConnection(cm: ConnectionManager[IO], n: Int = 1)(using
      Raise[IO, ConnectionError]
  ): IO[(Connection[IO], Connection[IO])] =
    acquired(cm, n).flatMap {
      case (Acquired.Reserved(ours), _) =>
        ours.connected(Some(local(3001))) *>
          cm.include(peer(n), Some(local(3001))).allocated.map(theirs => (ours, theirs._1))
      case (other, _) => IO.raiseError(new AssertionError(s"not reserved: $other"))
    }

  /** The accepting side of a unidirectional self-connection whose dialling side ended its handshake
    * and lets go of it; the accepting side's own handshake has not ended.
    */
  private def letGo(cm: ConnectionManager[IO], n: Int, settle: IO[Unit])(using
      Raise[IO, ConnectionError]
  ): Resource[IO, Connection[IO]] =
    for
      (ours, theirs) <- Resource.eval(selfConnection(cm, n))
      hOut <- Resource.eval(handle(DataFlow.Unidirectional))
      _ <- Resource.eval(ours.negotiated(hOut))
      _ <- ours.releaseOutbound.background
      _ <- Resource.eval(settle)
    yield theirs

  /** The handle a reuse of `peer(1)` gets, after our side let go of the connection. */
  private def handleAfterRelease(cm: ConnectionManager[IO], ours: Connection[IO])(using
      Raise[IO, ConnectionError]
  ): IO[Negotiated[IO]] =
    ours.releaseOutbound *> acquired(cm, 1).flatMap {
      case (Acquired.Reused(_, h), _) => IO.pure(h)
      case (other, _)                 => IO.raiseError(new AssertionError(s"not reused: $other"))
    }

  private val unnegotiatedIn = ConnectionState.Unnegotiated(Provenance.Inbound)
  private val unnegotiatedOut = ConnectionState.Unnegotiated(Provenance.Outbound)
  private val dupTicking = ConnectionState.OutboundDup(TimeoutExpired.Ticking)

  /** `Connected` (`Core.hs` 1540-1549), then the accept of our own connection: `SelfConn`. */
  private val selfConnected = Vector(
    ConnectionState.ReservedOutbound -> unnegotiatedOut,
    unnegotiatedOut -> unnegotiatedIn
  )

  // a self-connection, or a simultaneous open, whose accept came before its `connect` returned:
  // the accept looks the identity up by its local address and finds nothing, since the reservation
  // waits under an unknown one (`ConnMap.hs` 167-174), so it makes an entry of its own (`Core.hs`
  // 837-842); the outbound side's `updateLocalAddr` then finds that identity taken and fails with
  // `ConnectionExists` (`ConnMap.hs` 213-245, `Core.hs` 1510-1526), and the accepted one stays
  test("a self-connection accepted before its connect returned leaves the outbound side refused") {
    managed() { m =>
      for
        reserved <- acquired(m.cm, 1)
        ours <- reserved match
          case (Acquired.Reserved(c), _) => IO.pure(c)
          case (other, _) => IO.raiseError(new AssertionError(s"not reserved: $other"))
        (theirs, _) <- m.cm.include(peer(1), Some(local(3001))).allocated
        refused <- attempt(ours.connected(Some(local(3001))))
        inbound <- theirs.state
        trace <- m.changes
      yield (refused, inbound, trace)
    }.map { r =>
      val (refused, inbound, trace) = result(r)
      assertEquals(
        refused,
        Left(ConnectionError.AlreadyConnected(peer(1).toString, unnegotiatedIn))
      )
      assertEquals(inbound, unnegotiatedIn)
      assert(!trace.contains(ConnectionState.ReservedOutbound -> unnegotiatedIn), trace.toString)
    }
  }

  // the outbound side writes its negotiated state over the accept's `UnnegotiatedState Inbound`
  // in one move (`Core.hs` 1600-1622), which `verifyAbstractTransition` has no case for, and the
  // inbound side then leaves the outbound state and its handle as they are (932-934)
  test("a self-connection whose outbound handshake ends first keeps the outbound side's handle") {
    managed(runtimeOnly = Set(unnegotiatedIn -> dupTicking)) { m =>
      for
        (ours, theirs) <- selfConnection(m.cm)
        hOut <- handle(DataFlow.Duplex)
        hIn <- handle(DataFlow.Duplex)
        dialling <- ours.negotiated(hOut)
        first <- ours.state
        accepting <- theirs.negotiated(hIn)
        second <- ours.state
        trace <- m.changes
        kept <- handleAfterRelease(m.cm, ours)
      yield (first, second, trace, kept eq hOut, (dialling, accepting))
    }.map { r =>
      val (first, second, trace, kept, announcements) = result(r)
      assertEquals(first, dupTicking)
      assertEquals(second, first)
      assertEquals(trace, selfConnected :+ (unnegotiatedIn -> dupTicking))
      assert(kept, "the outbound side's handle was overwritten")
      // the accept took the entry, so its side announces the connection and ours does not
      // (`Core.hs` 1622-1630, 982-989)
      assertEquals(announcements, (Announcement.ByAcceptingSide, Announcement.Announced))
    }
  }

  // the inbound side first (`SelfConnNegotiated`, 913-930), then `SelfConn'⁻¹`, which keeps the
  // inbound side's handle (1624-1652)
  test("a self-connection whose inbound handshake ends first keeps the inbound side's handle") {
    managed() { m =>
      for
        (ours, theirs) <- selfConnection(m.cm)
        hOut <- handle(DataFlow.Duplex)
        hIn <- handle(DataFlow.Duplex)
        accepting <- theirs.negotiated(hIn)
        first <- ours.state
        dialling <- ours.negotiated(hOut)
        second <- ours.state
        trace <- m.changes
        kept <- handleAfterRelease(m.cm, ours)
      yield (first, second, trace, kept eq hIn, (dialling, accepting))
    }.map { r =>
      val (first, second, trace, kept, announcements) = result(r)
      val idle = ConnectionState.InboundIdle(DataFlow.Duplex)
      assertEquals(first, idle)
      assertEquals(second, dupTicking)
      assertEquals(trace, selfConnected ++ Vector(unnegotiatedIn -> idle, idle -> dupTicking))
      assert(kept, "the inbound side's handle was overwritten")
      // `SelfConn'⁻¹` announces nothing; the accepting side did (`Core.hs` 1632-1648, 982-989)
      assertEquals(announcements, (Announcement.ByAcceptingSide, Announcement.Announced))
    }
  }

  test("an accepted connection and a dialled one each announce themselves") {
    managed() { m =>
      for
        (theirs, _) <- m.cm.include(peer(1), None).allocated
        hIn <- handle(DataFlow.Duplex)
        accepting <- theirs.negotiated(hIn)
        reserved <- acquired(m.cm, 2)
        ours <- reserved match
          case (Acquired.Reserved(c), _) => IO.pure(c)
          case (other, _) => IO.raiseError(new AssertionError(s"not reserved: $other"))
        hOut <- handle(DataFlow.Duplex)
        dialling <- ours.connected(None) *> ours.negotiated(hOut)
      yield (accepting, dialling)
    }.map(r => assertEquals(result(r), (Announcement.Announced, Announcement.Announced)))
  }

  // released by the outbound side before the inbound handshake ended: `OutboundIdle` becomes
  // `InboundIdle` with its flow and the inbound side's handle (`Core.hs` 936-945); that move and
  // the outbound negotiation over the accept (1600-1622) are ones the reference's
  // `verifyAbstractTransition` has no case for
  test("a self-connection released by the outbound side before the inbound handshake ends") {
    val outboundIdle = ConnectionState.OutboundIdle(DataFlow.Unidirectional)
    val inboundIdle = ConnectionState.InboundIdle(DataFlow.Unidirectional)
    val runtimeOnly = Set(
      unnegotiatedIn -> ConnectionState.OutboundUni,
      outboundIdle -> inboundIdle
    )
    TestControl
      .executeEmbed(
        Ref.of[IO, Vector[ConnectionEvent]](Vector.empty).flatMap { seen =>
          Handle
            .allow[ConnectionError] {
              for
                cm <- ConnectionManager.create[IO](
                  ConnectionManager.Limits(outboundIdle = 1.hour),
                  Some(event => seen.update(_ :+ event))
                )
                (ours, theirs) <- selfConnection(cm)
                hOut <- handle(DataFlow.Unidirectional)
                hIn <- handle(DataFlow.Unidirectional)
                _ <- ours.negotiated(hOut)
                releasing <- ours.releaseOutbound.start
                _ <- IO.sleep(1.second)
                idle <- ours.state
                _ <- theirs.negotiated(hIn)
                released <- releasing.joinWithNever
                after <- ours.state
                events <- seen.get
              yield (idle, released, after, events)
            }
            .rescue(e => IO(fail(e.message)))
        }
      )
      .map { (idle, released, after, events) =>
        allValid(events, runtimeOnly)
        assertEquals(
          events.collect { case ConnectionEvent.Changed(_, from, to) => from -> to },
          selfConnected ++ Vector(
            unnegotiatedIn -> ConnectionState.OutboundUni,
            ConnectionState.OutboundUni -> outboundIdle,
            outboundIdle -> inboundIdle
          )
        )
        assertEquals(idle, ConnectionState.OutboundIdle(DataFlow.Unidirectional))
        assertEquals(after, ConnectionState.InboundIdle(DataFlow.Unidirectional))
        assertEquals(
          released,
          OperationResult.Unsupported(Some(ConnectionState.InboundIdle(DataFlow.Unidirectional)))
        )
      }
  }

  // mirrored behaviour (ouroboros-network c45735a5, `ConnectionManager/Core.hs`): only an admission
  // (802-808) and the promotions that prune (1914-1921, 2127-2136, 2166-2175) look at the hard limit.
  // An outbound idle connection has no inbound place (`isInboundConn`, 259-269), so another accept
  // may take the last one; the accepting side's handshake then ends and makes the self-connection
  // inbound idle (936-945) without looking, one over the limit for each such connection. This is what
  // the two managers do when asked, not a case shown to be reachable over TCP: the reference notes that
  // on Linux a dial from an address to itself connects and its accept never returns (1513-1521), and
  // the dial that shares the accept's addresses is this node's own, which no remote peer can make
  test("each self-connection whose inbound handshake ends late adds one over a full hard limit") {
    Settled(settle =>
      managed(ConnectionManager.Limits(hard(1)), runtimeMoves) { m =>
        val inbound = m.cm.snapshot.map(_.counters.inbound)
        (letGo(m.cm, 1, settle), letGo(m.cm, 2, settle)).tupled.use { (first, second) =>
          for
            idle <- (first.state, second.state).tupled
            _ <- accepted(m.cm, 3, DataFlow.Duplex)
            full <- inbound
            refused <- attempt(m.cm.include(peer(4), None).allocated.void)
            hFirst <- handle(DataFlow.Unidirectional)
            _ <- first.negotiated(hFirst)
            one <- inbound
            hSecond <- handle(DataFlow.Unidirectional)
            _ <- second.negotiated(hSecond)
            two <- inbound
          yield (idle, full, refused, one, two)
        }
      }
    ).map { r =>
      val (idle, full, refused, one, two) = result(r)
      val outboundIdle = ConnectionState.OutboundIdle(DataFlow.Unidirectional)
      assertEquals(idle, (outboundIdle, outboundIdle))
      assertEquals(refused, Left(ConnectionError.InboundLimit(peer(4).toString, 1)))
      assertEquals((full, one, two), (1, 2, 3))
    }
  }

  // `numberOfConns + 1 - hardLimit` connections go (`Core.hs` 2122-2139), those this node did not dial
  // first (`Diffusion/Policies.hs` 234-243, both ouroboros-network c45735a5): with four inbound under a
  // limit of three, two of the four, and the promoted one stays and makes three
  test("a promotion with the hard limit already passed prunes down to it") {
    Settled(settle =>
      managed(ConnectionManager.Limits(hard(3)), runtimeMoves) { m =>
        letGo(m.cm, 1, settle).use { late =>
          for
            others <- Vector(2, 3, 4).traverse(accepted(m.cm, _, DataFlow.Duplex).map(_._1))
            hLate <- handle(DataFlow.Unidirectional)
            _ <- late.negotiated(hLate)
            (ours, _, _) <- dialled(m.cm, 5, DataFlow.Duplex)
            before <- m.cm.snapshot.map(_.counters.inbound)
            _ <- ours.promotedToWarmRemote
            after <- m.cm.snapshot.map(_.counters.inbound)
            promoted <- ours.state
            states <- (late +: others).traverse(_.state)
            events <- m.events
          yield (before, after, promoted, states, events)
        }
      }
    ).map { r =>
      val (before, after, promoted, states, events) = result(r)
      assertEquals((before, after), (4, 3))
      assertEquals(promoted, ConnectionState.Duplex)
      assertEquals(states.count(_ == ConnectionState.Terminated), 2)
      assertEquals(
        events.collect { case ConnectionEvent.Pruned(p, n, c) => (p.size, n, c) },
        Vector((2, 2, 5))
      )
    }
  }

  // ------------------------------------------------------------------ model

  /** Every move the reference's runtime makes that `verifyAbstractTransition` has no case for: the
    * outbound negotiation over an accepted self-connection (`Core.hs` 1600-1622), `releaseInbound`
    * on a connection the peer still uses (1203-1215) and `SelfConnIdle` (936-945).
    */
  private val runtimeMoves: Set[(ConnectionState, ConnectionState)] =
    DataFlow.values.toSet.flatMap { flow =>
      Set(
        unnegotiatedIn -> (flow match
          case DataFlow.Unidirectional => ConnectionState.OutboundUni
          case DataFlow.Duplex         => dupTicking),
        ConnectionState.Inbound(flow) -> ConnectionState.Terminating,
        ConnectionState.OutboundIdle(flow) -> ConnectionState.InboundIdle(flow)
      )
    }

  private enum Op:
    case Accept(peer: Int, local: Int)
    case Acquire(peer: Int, inbound: Boolean, kind: OutboundLimit.Dial)

    /** The dial's `connect` returned, from `local`: an accept of the same identity shares it. */
    case Connect(peer: Int, local: Int)

    /** The handshake of the dialling side ends, that of an accept that shares the entry does not.
      */
    case NegotiateDial(peer: Int, duplex: Boolean)

    /** The handshake of every side that has run none ends. */
    case Negotiate(peer: Int, duplex: Boolean)
    case AwakeRemote(peer: Int)
    case IdleRemote(peer: Int)
    case ReleaseInbound(peer: Int)
    case ReleaseOutbound(peer: Int)
    case Close(peer: Int)
    case Wait

  /** Who holds a transport in the model: the handler that accepted it or dialled it. The two of a
    * self-connection hold one entry of the table, with one id, and each runs a handshake.
    */
  private final case class Owner(
      connection: Connection[IO],
      release: IO[Unit],
      side: Provenance,
      counted: Boolean
  ):
    val handler: (Long, Provenance) = (connection.id, side)

  private val ops: Gen[List[Op]] =
    val p = Gen.choose(1, 4)
    val any: Gen[Op] =
      Gen.oneOf(
        Gen.zip(p, Gen.choose(1, 2)).map(Op.Accept(_, _)),
        Gen
          .zip(p, Gen.oneOf(true, false), Gen.oneOf(OutboundLimit.Dial.values.toSeq))
          .map(Op.Acquire(_, _, _)),
        Gen.zip(p, Gen.choose(1, 2)).map(Op.Connect(_, _)),
        Gen.zip(p, Gen.oneOf(true, false)).map(Op.NegotiateDial(_, _)),
        Gen.zip(p, Gen.oneOf(true, false)).map(Op.Negotiate(_, _)),
        p.map(Op.AwakeRemote(_)),
        p.map(Op.IdleRemote(_)),
        p.map(Op.ReleaseInbound(_)),
        p.map(Op.ReleaseOutbound(_)),
        p.map(Op.Close(_)),
        Gen.const(Op.Wait)
      )
    // a self-connection the dialling side let go of before the accepting side's handshake ended:
    // too rare in a script of single steps
    val letGo = Gen
      .zip(p, Gen.oneOf(OutboundLimit.Dial.values.toSeq))
      .map((n, kind) =>
        List(
          Op.Acquire(n, false, kind),
          Op.Connect(n, 1),
          Op.Accept(n, 1),
          Op.NegotiateDial(n, false),
          Op.ReleaseOutbound(n)
        )
      )
    Gen.listOf(Gen.frequency(12 -> any.map(List(_)), 1 -> letGo)).map(_.flatten)

  /** Runs `script` against a manager with three inbound and three outbound places. It raises when a
    * change, a refusal or a step's counters are not what the model allows, and tells whether
    * nothing is left once every owner has let go.
    */
  private def holds(script: List[Op]): Boolean = ran(script).nothingLeft

  /** What a script that the model allows did: whether nothing is left once every owner has let go,
    * and the inbound count before and after each late end of a self-connection's handshake.
    */
  private final case class Ran(nothingLeft: Boolean, late: Vector[(Int, Int)])

  private def ran(script: List[Op]): Ran =
    val most = 3
    val places = 3
    val limits = ConnectionManager.Limits(
      hard(places),
      outbound = OutboundLimit.AtMost(OutboundLimit.Connections.from(most).toOption.get),
      timeWait = 2.seconds,
      outboundIdle = 1.second
    )
    Settled
      .timed(settle =>
        managed(limits, runtimeMoves) { m =>
          // the owners of transports, the outbound uses (and whether each is a dial's), the model
          // of the dials in outbound use, from the reservation until its use is released or its
          // owner lets go, whichever is first, the handlers whose handshake was run, and the
          // inbound count before and after each late end of a self-connection's handshake
          (
            Ref.of[IO, Map[Int, Vector[Owner]]](Map.empty),
            Ref.of[IO, Map[Int, (Connection[IO], Boolean)]](Map.empty),
            Ref.of[IO, Set[Long]](Set.empty),
            Ref.of[IO, Set[(Long, Provenance)]](Set.empty),
            Ref.of[IO, Vector[(Int, Int)]](Vector.empty)
          ).tupled.flatMap { (owners, uses, dials, handshakes, late) =>
            def owned(n: Int): IO[Vector[Owner]] = owners.get.map(_.getOrElse(n, Vector.empty))
            def own(n: Int, owner: Owner): IO[Unit] =
              owners.update(m => m.updated(n, m.getOrElse(n, Vector.empty) :+ owner))
            val inbound: IO[Int] = m.cm.snapshot.map(_.counters.inbound)
            // the inbound count does not grow past the hard limit, except that the late end of a
            // self-connection's handshake, which `run` tells, adds its one whatever the limit
            // (`Core.hs` 936-945)
            def bounded(run: IO[Boolean]): IO[Unit] =
              for
                _ <- settle
                before <- inbound
                ranLate <- run
                _ <- settle
                after <- inbound
                _ <- IO.raiseUnless(
                  if ranLate then after == before + 1 else after <= before.max(places)
                )(
                  new IllegalStateException(
                    s"$before inbound became $after under the hard limit $places, late: $ranLate"
                  )
                )
                _ <- late.update(_ :+ (before, after)).whenA(ranLate)
              yield ()
            // a handler reads the result of its handshake once (`Core.hs` 895-945, 1584-1652). It is
            // late when it is the accepting one of a connection this side also dialled, and takes it
            // from outbound idle to inbound idle
            def handshake(owner: Owner, duplex: Boolean): IO[Unit] =
              val c = owner.connection
              def ended(using Handle[IO, ConnectionError]): IO[Boolean] = for
                before <- c.state
                _ <- c.connected(None).whenA(before == ConnectionState.ReservedOutbound)
                h <- handle(if duplex then DataFlow.Duplex else DataFlow.Unidirectional)
                _ <- c.negotiated(h)
                after <- c.state
                shared <- owners.get.map(
                  _.values.flatten.exists(_.handler == (c.id, Provenance.Outbound))
                )
              yield owner.side == Provenance.Inbound && shared && ((before, after) match
                case (ConnectionState.OutboundIdle(_), ConnectionState.InboundIdle(_)) => true
                case _                                                                 => false)
              handshakes
                .modify(run => (run + owner.handler, !run(owner.handler)))
                .ifM(
                  bounded(
                    Handle.allow[ConnectionError](ended).rescue(_ => IO.pure(false))
                  ),
                  IO.unit
                )
            def quietly(program: Handle[IO, ConnectionError] ?=> IO[Unit]): IO[Unit] =
              Handle.allow[ConnectionError](program).rescue(_ => IO.unit)
            // a counted dial is refused at the limit only when the model's dials reached it, and
            // taken only when they had not; a local root's is never refused by the limit
            def limited(kind: OutboundLimit.Dial)(
                program: Handle[IO, ConnectionError] ?=> IO[Unit]
            ): IO[Unit] =
              Handle.allow[ConnectionError](program).rescue {
                case ConnectionError.OutboundLimit(_, limit) =>
                  dials.get.flatMap(d =>
                    IO.raiseUnless(
                      kind == OutboundLimit.Dial.Counted && limit == most && d.sizeIs >= most
                    )(
                      new IllegalStateException(
                        s"$kind refused at $limit with ${d.size} dials in use"
                      )
                    )
                  )
                case _ => IO.unit
              }
            def step(op: Op): IO[Unit] = op match
              case Op.Accept(n, l) =>
                inbound.flatMap(before =>
                  quietly(
                    m.cm.include(peer(n), Some(local(l))).allocated.flatMap { (c, release) =>
                      IO.raiseUnless(before < places)(
                        new IllegalStateException(s"admitted with $before inbound of $places")
                      ) *> own(n, Owner(c, release, Provenance.Inbound, false))
                    }
                  )
                )
              case Op.Acquire(n, inbound, kind) =>
                val counted = kind == OutboundLimit.Dial.Counted
                limited(kind)(
                  IO.race(
                    m.cm
                      .acquire(
                        peer(n),
                        if inbound then Provenance.Inbound else Provenance.Outbound,
                        IO.pure(kind)
                      )
                      .allocated,
                    IO.sleep(3.seconds)
                  ).flatMap {
                    case Left((Acquired.Reserved(c), release)) =>
                      dials.get.flatMap(d =>
                        IO.raiseUnless(!counted || d.sizeIs < most)(
                          new IllegalStateException(s"reserved with ${d.size} dials in use")
                        )
                      ) *> own(n, Owner(c, release, Provenance.Outbound, counted)) *>
                        uses.update(_.updated(n, (c, counted))) *>
                        dials.update(_ + c.id).whenA(counted)
                    case Left((Acquired.Reused(c, _), _)) => uses.update(_.updated(n, (c, false)))
                    case Right(_)                         => IO.unit
                  }
                )
              case Op.Connect(n, l) =>
                owned(n).flatMap(_.filter(_.side == Provenance.Outbound).traverse_ { o =>
                  o.connection.state.flatMap(s =>
                    quietly(o.connection.connected(Some(local(l))))
                      .whenA(s == ConnectionState.ReservedOutbound)
                  )
                })
              case Op.NegotiateDial(n, duplex) =>
                owned(n).flatMap(
                  _.filter(_.side == Provenance.Outbound).traverse_(handshake(_, duplex))
                )
              case Op.Negotiate(n, duplex) => owned(n).flatMap(_.traverse_(handshake(_, duplex)))
              case Op.AwakeRemote(n) =>
                owned(n).flatMap(_.traverse_(_.connection.promotedToWarmRemote))
              case Op.IdleRemote(n) =>
                owned(n).flatMap(_.traverse_(_.connection.demotedToColdRemote))
              case Op.ReleaseInbound(n) =>
                owned(n).flatMap(_.traverse_(_.connection.releaseInbound))
              case Op.ReleaseOutbound(n) =>
                uses
                  .modify(m => (m - n, m.get(n)))
                  .flatMap(_.traverse_ { (c, dial) =>
                    dials.update(_ - c.id).whenA(dial) *> c.releaseOutbound.start.void
                  })
              case Op.Close(n) =>
                owners
                  .modify(m => (m - n, m.getOrElse(n, Vector.empty)))
                  .flatMap(_.traverse_ { o =>
                    dials.update(_ - o.connection.id).whenA(o.counted) *> o.release
                  })
              case Op.Wait => IO.sleep(1500.millis)
            // each step settles before the checks: every fiber it started (a release, which
            // gives its dial's place back in its first step) has done all it can
            for
              _ <- script.traverse_(op =>
                (op match
                  // each of its handshakes is bounded by itself
                  case Op.Negotiate(_, _) | Op.NegotiateDial(_, _) => step(op)
                  case _                                           => bounded(step(op).as(false))
                ) *> settle *> check(m.cm) *> dialsAre(m.cm, dials)
              )
              _ <- owners.get.flatMap(_.values.flatten.toList.traverse_(_.release))
              _ <- IO.sleep(5.seconds)
              last <- m.cm.snapshot
              lateEnds <- late.get
            yield Ran(
              last.connections.isEmpty && last.counters == Counters.zero && last.dials == 0,
              lateEnds
            )
          }
        }
      )
      .map(result)
      .unsafeRunSync()

  property(
    "every change is one the reference accepts or its runtime makes, the counters follow the table and pass the hard limit only by a late self-connection, the outbound limit counts the dials in outbound use, and nothing leaks"
  ) {
    forAll(ops)(holds)
  }

  // the script that found #1226: a second handshake of the first connection's own handler, which no
  // handler runs, passed for the late end of a self-connection's and made the connection, which the
  // outbound side had let go of, inbound idle without a place under the hard limit
  test(
    "a handler negotiates once, so a released connection does not come back over the hard limit"
  ) {
    val script = List(
      Op.Accept(2, 2),
      Op.Acquire(1, false, OutboundLimit.Dial.Counted),
      Op.Negotiate(2, true),
      Op.Accept(1, 2),
      Op.Acquire(2, false, OutboundLimit.Dial.Counted),
      Op.ReleaseInbound(2),
      Op.Accept(2, 1),
      Op.Negotiate(1, true),
      Op.ReleaseOutbound(1),
      Op.ReleaseOutbound(2),
      Op.Negotiate(2, true)
    )
    // run before the assertion, whose clue capture would hold the suite's monitor (TST-5)
    val nothingLeft = holds(script)
    assert(nothingLeft, "a connection, a place or a counter is left")
  }

  test("the model reaches a self-connection whose late handshake goes over the hard limit") {
    val script = List(
      Op.Acquire(1, false, OutboundLimit.Dial.Counted),
      Op.Connect(1, 1),
      Op.Accept(1, 1),
      Op.NegotiateDial(1, false),
      Op.ReleaseOutbound(1),
      Op.Accept(2, 1),
      Op.Accept(3, 1),
      Op.Accept(4, 1),
      Op.Negotiate(1, false),
      Op.Negotiate(2, true),
      Op.AwakeRemote(2)
    )
    val outcome = ran(script)
    assertEquals(outcome, Ran(nothingLeft = true, late = Vector(3 -> 4)))
  }

  /** After every step: the counters are those of the table, read from one look at it. */
  private def check(cm: ConnectionManager[IO]): IO[Unit] =
    cm.snapshot.flatMap { s =>
      val c = Counters.of(s.connections.map(_._2))
      IO.raiseUnless(c == s.counters)(
        new IllegalStateException(s"the table counts $c, the snapshot says ${s.counters}")
      )
    }

  /** After every step: the manager counts the dials the model says are in outbound use. */
  private def dialsAre(cm: ConnectionManager[IO], model: Ref[IO, Set[Long]]): IO[Unit] =
    (cm.snapshot, model.get).flatMapN((s, d) =>
      IO.raiseUnless(s.dials == d.size)(
        new IllegalStateException(s"${s.dials} dials counted, ${d.size} in outbound use")
      )
    )
