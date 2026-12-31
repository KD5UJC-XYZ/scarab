// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Ref}
import cats.mtl.Raise
import cats.syntax.all.*
import com.comcast.ip4s.*
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger.{Header, PeerError}
import xyz.kd5ujc.scarab.network.*
import xyz.kd5ujc.scarab.node.forge.ForgedChain
import xyz.kd5ujc.scarab.protocol.{ChainSync, NtNHeader}

/** NoLongerIntersects in a pipelined Praos session: the client drains and finds a new intersection
  * with our current chain, ending the session only when there is none (consensus 82ecba329,
  * ChainSync/Client.hs:1497–1511, `findIntersectionTop`).
  */
class PeerReintersectSuite extends FailsOnUncaught:
  private final case class Run(
      offered: Vector[Vector[ChainSync.Point]],
      outstandingAtReintersection: Option[Int],
      events: Either[Fault, Vector[SyncEvent]],
      stopped: Option[AfterStop] = None,
      atRest: Option[AtRest] = None
  )

  /** What a session told to stop did: the replies the peer `owed` when it was told, and, once every
    * fiber had done all it could, how many intersections it had sought in all, how many headers it
    * had asked for since, and how many replies were still outstanding.
    */
  private final case class AfterStop(
      owed: Int,
      intersections: Int,
      requested: Int,
      outstanding: Int
  )

  /** How a session told to stop left ChainSync: what quiescing it returned, and how often it sent
    * `MsgDone` itself.
    */
  private final case class AtRest(ended: Option[Peer.ChainSyncEnd], done: Int)

  /** When the governor tells the session to stop, if it does. */
  private enum Stop:
    case Never
    case WithDetachedHeader

    /** While the replies are drained before the new intersection, which the session is quiesced in.
      */
    case WhileDraining
    case WithIntersection
    case WithHeader

  private val chain = ForgedChain.forge(5000 until 5020).map { c =>
    assert(c.headers.size >= 3, s"forged ${c.headers.size} headers")
    c.headers.take(3)
  }

  private def wire(header: Header.Shelley): NtNHeader = NtNHeader(header.era, header.raw, None)

  /** The peer's first header detaches the candidate from our chain, unless `first` says else. The
    * second FindIntersect finds `headers(i)` when `reintersection` is `Some(i)`, after which the
    * peer serves `headers(i + 1)`. With a `stop`, the follower is busy when it comes: it takes the
    * events before it and no more.
    */
  private def session(
      headers: Vector[Header.Shelley],
      reintersection: Option[Int],
      stop: Stop = Stop.Never,
      first: HeaderGate.Acceptance = HeaderGate.Acceptance.Restart(ChainSync.Point.Origin)
  ): IO[Run] =
    Settled.timed { settle =>
      // far enough ahead that the session pipelines
      val tip =
        ChainSync.Tip(headers.last.point, ChainSync.UInt64.saturating(headers.last.blockNo + 8))
      val ours = Vector(headers(0).point, ChainSync.Point.Origin)
      for
        offered <- Ref.of[IO, Vector[Vector[ChainSync.Point]]](Vector.empty)
        gates <- Ref.of[IO, Int](0)
        closeSignal <- Deferred[IO, NetworkError]
        pending <- Ref.of[IO, Vector[ChainSyncClient.Update[NtNHeader]]](
          Vector.fill(3)(ChainSyncClient.Update.RollForward(wire(headers(2)), tip))
        )
        inFlight <- Ref.of[IO, Int](0)
        atReintersection <- Ref.of[IO, Option[Int]](None)
        control <- Ref.of[IO, ProtocolResults.Control](ProtocolResults.Control.Continue)
        requested <- Ref.of[IO, Int](0)
        owed <- Ref.of[IO, Int](0)
        dones <- Ref.of[IO, Int](0)
        draining <- Deferred[IO, Unit]
        drainAnswered <- Deferred[IO, Unit]
        told = (at: Stop) =>
          (inFlight.get.flatMap(owed.set) *> requested.set(0) *>
            control.set(ProtocolResults.Control.Terminate)).whenA(at == stop)
        pipeline = new ChainSyncClient.Pipeline[IO, NtNHeader]:
          def findIntersect(points: Vector[ChainSync.Point])(using Raise[IO, NetworkError]) =
            offered.updateAndGet(_ :+ points).flatMap { calls =>
              if calls.size == 1 then IO.pure(Some(ChainSync.Point.Origin -> tip))
              else
                inFlight.get.flatMap(n => atReintersection.set(Some(n))) *>
                  told(Stop.WithIntersection) *> reintersection
                    .traverse { i =>
                      pending
                        .set(Vector(ChainSyncClient.Update.RollForward(wire(headers(i + 1)), tip)))
                        .as(headers(i).point -> tip)
                    }
            }
          def findIntersectResult(points: Vector[ChainSync.Point])(using
              Raise[IO, NetworkError]
          ) = IO(fail("no chain-sync jumping in a Praos session"))
          def submit(using Raise[IO, NetworkError]) =
            IO(fail("production submits a captured receiver hook"))
          def submitObserved(hook: ChainSyncClient.ReceiverHook[IO])(using
              Raise[IO, NetworkError]
          ) = requested.update(_ + 1) *> inFlight.update(_ + 1)
          def tryCollect(onAwait: Raise[IO, NetworkError] ?=> IO[Unit])(using
              Raise[IO, NetworkError]
          ) =
            (inFlight.get, pending.get).tupled.flatMap {
              // the peer answers once two requests are out, so that a reply is still owed
              case (n, next +: rest) if n > 1 =>
                pending.set(rest) *> inFlight.update(_ - 1) *>
                  offered.get.flatMap(calls =>
                    told(if calls.size > 1 then Stop.WithHeader else Stop.WithDetachedHeader)
                  ) *>
                  IO.pure(Some(next))
              case _ => IO.pure(None)
            }
          def collect(onAwait: Raise[IO, NetworkError] ?=> IO[Unit])(using
              Raise[IO, NetworkError]
          ) =
            tryCollect(onAwait).flatMap(
              _.fold(IO.never[ChainSyncClient.Update[NtNHeader]])(IO.pure)
            )
          def serviceAwait(onAwait: Raise[IO, NetworkError] ?=> IO[Unit])(using
              Raise[IO, NetworkError]
          ) = IO.unit
          def outstanding = inFlight.get
          // The outstanding requests are answered at once and their replies discarded.
          def drain(
              onAwait: Raise[IO, NetworkError] ?=> IO[Unit]
          )(onUpdate: ChainSyncClient.Update[NtNHeader] => IO[Unit])(using
              Raise[IO, NetworkError]
          ) =
            (told(Stop.WhileDraining) *> draining.complete(()) *> drainAnswered.get)
              .whenA(stop == Stop.WhileDraining) *> inFlight.set(0) *> pending.set(Vector.empty)
          def requestNext(using Raise[IO, NetworkError]) = IO(fail("legacy request"))
          def requestNextBatch(n: Int)(using Raise[IO, NetworkError]) = IO(fail("legacy batch"))
          def done(using Raise[IO, NetworkError]) = dones.update(_ + 1)
          def idle = inFlight.get.map(_ == 0)
          def idling = IO.pure(false)
        mux = new Mux[IO]:
          def installApplication(initiators: Set[Int], responders: Set[Int])(using
              Raise[IO, NetworkError]
          ) = IO.unit
          def awaitResponderActivity(using Raise[IO, NetworkError]) = IO.never
          def channel(protocol: Int)(using Raise[IO, NetworkError]): IO[MuxChannel[IO]] =
            IO(fail(s"unexpected channel $protocol"))
          def channel(protocol: Int, role: Mux.Role)(using Raise[IO, NetworkError]) =
            channel(protocol)
          def closed = closeSignal.get
          def failure = closeSignal.tryGet
          def abort(cause: NetworkError) = closeSignal.complete(cause).void
        blocks = new BlockFetchClient[IO]:
          def requestRange(from: ChainSync.Point, to: ChainSync.Point)(using
              Raise[IO, NetworkError]
          ): IO[Option[Vector[Bytes]]] = IO.never
          def done(using Raise[IO, NetworkError]) = IO.unit
          def idle = IO.pure(true)
        // The first gate finds `first`, by default that the candidate is detached; a gate started at the new intersection
        // accepts.
        gate = (_: ChainSync.Point) =>
          gates.getAndUpdate(_ + 1).map { n =>
            new HeaderGate[IO]:
              def counts = IO.pure(HeaderGate.Counts(0, 0, 0))
              def accept(batch: Vector[SyncEvent])(using Raise[IO, PeerError]) = IO.unit
              override def acceptOrRestart(batch: Vector[SyncEvent])(using
                  Raise[IO, PeerError],
                  cats.Functor[IO]
              ) =
                IO.pure(
                  if n == 0 then first
                  else HeaderGate.Acceptance.Accepted
                )
          }
        check = new HeaderCheck[IO]:
          def withLeios(leios: xyz.kd5ujc.scarab.node.LeiosChainSync[IO]): HeaderCheck[IO] = this
          def start(point: ChainSync.Point) = gate(point)
          override def capture(using cats.Applicative[IO]) =
            IO.pure(
              Some(
                HeaderCheck.Captured(
                  ours,
                  gate,
                  Map(headers(0).point -> Option(headers(0).blockNo))
                    .updated(ChainSync.Point.Origin, None)
                )
              )
            )
        events <- Peer
          .over(
            NodeToNodeConnection(15, pipeline, blocks, mux, chainSyncPipeline = Some(pipeline)),
            Peer.Settings(
              SocketAddress[Host](ip"10.7.0.1", port"3001"),
              42,
              byronEpochSlots = 21600,
              pipelineWindow =
                ChainSyncPipelineDecision.Window.checked(2, 4).fold(e => fail(e.toString), identity)
            ),
            heightSnapshot = ChainSyncHeights.origin,
            chain = Peer.Chain.Praos(Some(check)),
            control = Some(control.get)
          )
          .use { peer =>
            val left = (owed.get, offered.get.map(_.size), requested.get, inFlight.get)
              .mapN(AfterStop(_, _, _, _))
            // the block of a header is never sent, so with one there only its ChainSync is drained,
            // which a new intersection waits for
            val rests = stop match
              case Stop.WithHeader =>
                Fault
                  .fiber(peer.intersect(Vector(ChainSync.Point.Origin)))
                  .map(ended => assert(ended.isRight, ended.toString))
                  .as(None)
              case Stop.Never => IO.pure(None)
              case Stop.WithDetachedHeader | Stop.WhileDraining | Stop.WithIntersection =>
                peer.quiesce.flatMap(ended => dones.get.map(n => Some(AtRest(ended, n))))
            def taking(events: Int) = Fault
              .fiber(
                peer.intersect(Vector(ChainSync.Point.Origin)) *>
                  Vector.fill(events)(()).traverse(_ => peer.next)
              )
            stop match
              case Stop.Never => taking(2).timeout(1.minute).map((_, None, None))
              // the follower leaves `next` as the stop comes
              case Stop.WhileDraining =>
                for
                  first <- IO.race(draining.get, taking(2))
                  _ = assertEquals(first, Left(()))
                  rest <- rests.background.use(quiesced =>
                    settle *> drainAnswered.complete(()) *> quiesced.flatMap(_.embedNever)
                  )
                  after <- left
                yield (Right(Vector.empty), Some(after), rest)
              case Stop.WithDetachedHeader | Stop.WithIntersection | Stop.WithHeader =>
                for
                  taken <- taking(if stop == Stop.WithHeader then 2 else 1).timeout(1.minute)
                  after <- settle *> left
                  // at rest, it ends once it is drained
                  rest <- if after.outstanding == 0 then rests else IO.pure(None)
                yield (taken, Some(after), rest)
          }
        calls <- offered.get
        drained <- atReintersection.get
        (taken, stopped, atRest) = events
      yield Run(calls, drained, taken, stopped, atRest)
    }

  test("a detached candidate re-intersects with our chain and the session continues") {
    chain.flatMap { headers =>
      session(headers, Some(0)).map { run =>
        assertEquals(run.offered.size, 2)
        assertEquals(run.offered(1), Vector(headers(0).point, ChainSync.Point.Origin))
        // the pipe is drained before the new FindIntersect (drainThePipe, Client.hs:1504,
        // ouroboros-consensus 82ecba32)
        assertEquals(run.outstandingAtReintersection, Some(0))
        val events = run.events.fold(f => fail(s"session ended: $f"), identity)
        assertEquals(
          events.map {
            case SyncEvent.RollBackward(point, _) => Left(point)
            case SyncEvent.RollForward(h, _)      => Right(h.point)
          },
          Vector(Left(headers(0).point), Right(headers(1).point))
        )
      }
    }
  }

  test("without an intersection with our chain the session ends as NoIntersection") {
    chain.flatMap(session(_, None)).map { run =>
      assertEquals(run.offered.size, 2)
      run.events match
        case Left(Fault.Failed(PeerError.NoIntersection)) => ()
        case other => fail(s"expected NoIntersection, got $other")
    }
  }

  test("a session told to stop asks for no header, whatever the follower is busy with") {
    // the control message is read before every next action (`nextStep`, Client.hs:1258-1265,
    // ouroboros-consensus 88ae3dbc): after a new intersection, and after a header, whose other
    // outstanding replies are collected. The intersection that a detached header calls for is sought
    // all the same: no `nextStep` comes before it (Client.hs:1506-1514)
    chain.flatMap(headers =>
      List(
        (Stop.WithDetachedHeader, 1, AfterStop(1, 2, 0, 0)),
        (Stop.WithIntersection, 1, AfterStop(0, 2, 0, 0)),
        (Stop.WithHeader, 2, AfterStop(1, 2, 0, 0))
      ).traverse_((stop, events, after) =>
        session(headers, Some(0), stop)
          .map { run =>
            assertEquals(run.events.map(_.size), Right(events), stop.toString)
            assertEquals(run.stopped, Some(after), stop.toString)
          }
          .replicateA_(20)
      )
    )
  }

  test("an intersection already decided on is sought though the session is quiesced before it") {
    // `drainThePipe n $ findIntersectionTop` (Client.hs:1281-1290, 1506-1514, ouroboros-consensus
    // 88ae3dbc) goes from the drain to the intersection without a look at the control message
    chain.flatMap(
      session(_, Some(0), Stop.WhileDraining)
        .map { run =>
          assertEquals(run.stopped, Some(AfterStop(1, 2, 0, 0)))
          assertEquals(run.atRest, Some(AtRest(None, 0)))
        }
        .replicateA_(20)
    )
  }

  test("a session told to stop that finds no new intersection has ended ChainSync, with that") {
    // `recvMsgIntersectNotFound` terminates with `NoMoreIntersection` (Client.hs:1073-1082,
    // ouroboros-consensus 88ae3dbc): the one `MsgDone`, and the client's result
    chain.flatMap(headers =>
      List(Stop.WithDetachedHeader, Stop.WhileDraining, Stop.WithIntersection).traverse_(stop =>
        session(headers, None, stop)
          .map(run =>
            assertEquals(
              run.atRest,
              Some(AtRest(Some(Peer.ChainSyncEnd.NoMoreIntersection), 1)),
              stop.toString
            )
          )
          .replicateA_(20)
      )
    )
  }

  test("a session told to stop as it ends for a rollback past the intersection ends with that") {
    // `terminateAfterDrain n $ RolledBackPastIntersection` (Client.hs:1578-1582,
    // ouroboros-consensus 88ae3dbc)
    chain.flatMap(headers =>
      session(
        headers,
        None,
        Stop.WhileDraining,
        HeaderGate.Acceptance.End(headers(1).point)
      ).map { run =>
        assertEquals(run.stopped, Some(AfterStop(1, 1, 0, 0)))
        assertEquals(
          run.atRest,
          Some(AtRest(Some(Peer.ChainSyncEnd.RolledBackPastIntersection(headers(1).point)), 1))
        )
      }.replicateA_(20)
    )
  }
