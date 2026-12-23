// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{Deferred, IO, Outcome}
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  ElId,
  IsBigLedgerPeer,
  LeiosJobId,
  OfferedHalves,
  PeerOffer,
  TwoCertificationClaims
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  FetchEvent,
  FetchOutstanding,
  FetchRequest,
  FetchRoutine,
  HedgeCause,
  Invocation,
  MonotonicTime,
  OfferTimes,
  Ordinal,
  PeerPenalty,
  RequestSummary,
  Score,
  Work
}
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, Settled}
import xyz.kd5ujc.scarab.node.{LeiosAnnouncementToFocus, LeiosPeerLifetimeId}
import xyz.kd5ujc.scarab.node.forge.ForgedLeiosEb
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbPoint}
import xyz.kd5ujc.scarab.storage.UnexpectedLeiosStore

import RepliesFixture.*
import Readiness.WakeReason

/** The upstream peers' registrations, offers and certification claims: the cases of
  * `Test/Consensus/Leios/LeiosFetch/Ownership.hs` (ouroboros-consensus ee9649b0) on them, and
  * Scarab's own for what several mini-protocols of one peer see of a registration.
  */
class FetchPeersSuite extends FailsOnUncaught:
  import FetchPeersSuite.*

  private def simulated(name: String)(
      scenario: (FiniteDuration => IO[Unit]) ?=> Rig => IO[Unit]
  )(using munit.Location): Unit =
    test(name)(Settled.advanced((_, advance) => rig.flatMap(scenario(using advance))))

  private def advance(by: FiniteDuration)(using move: FiniteDuration => IO[Unit]): IO[Unit] =
    move(by)

  // `offerReadiness` (`Ownership.hs:184-220` at ee9649b0)
  simulated("offer readiness ignores repetitions but preserves new metadata")(r =>
    r.registered(peer)(id =>
      for
        first <- r.offered(id, bodyOf(100))
        _ <- advance(1.second)
        duplicate <- r.offered(id, bodyOf(100))
        closure <- r.offered(id, PeerOffer(None, OfferedHalves.Closure))
        times <- r.peer(id).map(_.offerTimes)
        bounds <- r.offered(id, trusted(100))
        sameBounds <- r.offered(id, trusted(100))
        size <- r.offered(id, trusted(200))
        sameSize <- r.offered(id, trusted(200))
        known <- r.peer(id)
        // An equal offer with missing arrival metadata still changes ranking facts.
        _ <- r.ctx.facts.changePeer(id)((p, _) =>
          (p.copy(offerTimes = p.offerTimes - point), (), Readiness.Notice.Quiet)
        )
        repaired <- r.offered(id, trusted(200))
      yield
        assertEquals(
          Vector(first, duplicate, closure, bounds, sameBounds, size, sameSize, repaired),
          Vector(true, false, true, true, false, true, false, true)
        )
        assertEquals(known.offerTimes, times)
        assertEquals(
          times,
          SortedMap(
            point -> OfferTimes(Some(at(Duration.Zero)), Some(at(1.second)))
          )
        )
        assertEquals(
          known.offerings,
          SortedMap(
            point -> PeerOffer(
              Some(unbounded),
              OfferedHalves.BodyAndClosure(BytesSize.wrap(200))
            )
          )
        )
    )
  )

  // `prunedOfferReadiness` (`Ownership.hs:222-241` at ee9649b0)
  simulated("pruned offers are silent and the frontier remains inclusive")(r =>
    val newer = point.copy(slot = slot(6))
    r.registered(peer)(id =>
      for
        _ <- r.ctx.facts.pruneTo(slot(6)) *> r.ready
        old <- r.offered(id, bodyOf(100))
        empty <- r.peer(id)
        current <- r.offered(id, bodyOf(100), newer)
        known <- r.peer(id)
      yield
        assertEquals(old, false)
        assertEquals(empty, FetchPeer.fresh(IsBigLedgerPeer.NotBigLedgerPeer))
        assertEquals(current, true)
        assertEquals(known.offerings.keySet.toSet, Set(newer))
    )
  )

  // `unregisterReadiness` (`Ownership.hs:243-268` at ee9649b0)
  simulated("kernel unregister still wakes logical release after client cleanup")(r =>
    for
      _ <- r.bodyHeld
      before <- r.registered(peer)(id =>
        needed(r.ctx.client(id).use(_ => r.assigned)) *> r.ready *>
          r.ctx.outstanding.read.map(_.requestedJobs.contains(id))
      )
      dirty <- r.ready
      after <- r.ctx.outstanding.read
      peers <- r.ctx.facts.peers
    yield
      assertEquals(before, true, "the client's end keeps the assignment of a registered peer")
      assertEquals(dirty, true)
      assertEquals(after.requestedJobs.isEmpty, true)
      assertEquals(peers.registered.isEmpty, true)
  )

  // `prunerReadiness` (`Ownership.hs:270-305` at ee9649b0), with the tip's slot given
  simulated("pruning publishes readiness with its advanced frontier")(r =>
    r.registered(peer)(id =>
      for
        _ <- r.offered(id, trusted(100))
        _ <- needed(r.ctx.client(id).use(_ => r.assigned))
        released <- r.ctx.facts.facts.map(_.ledger.leases.isEmpty)
        _ <- r.ready
        _ <- r.ctx.kernel().prunedToImmTip(slot(6))
        dirty <- r.ready
        out <- r.ctx.outstanding.read
        known <- r.peer(id)
      yield
        assertEquals(released, true, "the client's end keeps no physical debt")
        assertEquals(dirty, true)
        assertEquals(out.ebState.contains(point), false)
        assertEquals(known, FetchPeer.fresh(IsBigLedgerPeer.NotBigLedgerPeer))
    )
  )

  simulated("a peer's mini-protocols share its registration, and the first to end ends it")(r =>
    for
      ended <- IO.deferred[Unit]
      _ <- r.registered(peer)(first =>
        for
          _ <- r.offered(first, bodyOf(100))
          other <- IO.deferred[LeiosPeerLifetimeId[Int]]
          running <- r
            .registered(peer)(second => other.complete(second) *> ended.get)
            .start
          second <- other.get
          _ = assertEquals(second, first)
          _ <- ended.complete(()) *> running.joinWithNever
          // what is left of the first reads and writes its own, which no decision sees
          _ <- r.claimed(first, point)
          _ <- r.offered(first, trusted(100))
          held <- r.ctx.facts.peers
          _ = assertEquals(held.registered.isEmpty, true)
          _ = assertEquals(held.offers, Map.empty)
          _ = assertEquals(held.get(first).map(_.certificationClaims.size), Some(1))
          again <- r.registered(peer)(third =>
            r.ctx.facts.peers.map(now => (third, now.registered.keySet.toSet))
          )
        yield
          assertEquals(again._1.registration, first.registration + 1)
          assertEquals(again._2, Set(again._1))
      )
      left <- r.ctx.facts.peers
    yield
      assertEquals(left.registered.isEmpty, true)
      assertEquals(left.retired, Map.empty)
      assertEquals(left.users, Map.empty)
  )

  // Whoever holds the outstanding work keeps the peer's end waiting, and a decision behind it. The
  // fibers yield at every other step, so the decision may start within the steps of that end.
  test("a decision that follows a peer's end leaves nothing assigned to it, in any order")(
    (1L to 60L).toList.traverse_(seed =>
      for
        leave <- IO.deferred[Unit]
        decide <- IO.deferred[Unit]
        gate <- hold
        control <- TestControl.execute(
          ending(leave, decide, gate),
          FetchFactsSuite.EveryStep,
          Some(FetchFactsSuite.seedOf(seed))
        )
        // each tick ends with every fiber blocked
        _ <- control.tick *> leave.complete(()) *> control.tick *> decide.complete(()) *>
          control.tick *> gate.release *> control.tick
        result <- control.results
        (out, facts) <- result match
          case Some(Outcome.Succeeded(value)) => IO.pure(value)
          case other => IO.raiseError(new AssertionError(s"the test did not end: $other"))
      yield
        assertEquals(out.requestedJobs.isEmpty, true, clue(seed))
        assertEquals(facts.ledger.leases.isEmpty, true, clue(seed))
        assertEquals(facts.sessions.isEmpty, true, clue(seed))
    )
  )

  /** A peer with an offer, whose registration ends at `leave` and a decision made at `decide`, both
    * while the outstanding work is held at `gate`: what is left.
    */
  private def ending(leave: Deferred[IO, Unit], decide: Deferred[IO, Unit], gate: Hold) =
    for
      r <- rig
      _ <- r.bodyHeld
      joined <- IO.deferred[Unit]
      going <- r
        .registered(peer)(id =>
          r.offered(id, PeerOffer(None, OfferedHalves.Closure)) *>
            needed(r.ctx.client(id).allocated) *> joined.complete(()) *> leave.get
        )
        .start
      _ <- joined.get
      holder <- r.ctx.outstanding.evalUpdate(o => gate.pass.as(o)).start
      _ <- decide.get *> needed(r.ctx.kernel().decide(IO.none, everything))
      _ <- holder.joinWithNever *> going.joinWithNever
      out <- r.ctx.outstanding.read
      facts <- r.ctx.facts.facts
    yield (out, facts)

  simulated("a peer that claims two endorser blocks certified for one election is told so")(r =>
    r.registered(peer)(id =>
      for
        first <- r.claimed(id, point)
        repeated <- r.claimed(id, point)
        second <- r.claimed(id, other)
        _ <- r.ctx.facts.pruneTo(slot(6))
        // older than what is pruned: not counted, whatever it names
        old <- r.claimed(id, other)
      yield
        assertEquals(first, Right(()))
        assertEquals(repeated, Right(()))
        assertEquals(
          second,
          Left(
            TwoCertificationClaims(ElId(point.slot, electee), point.hash, other.hash)
          )
        )
        assertEquals(old, Right(()))
    )
  )

  simulated("the offer of a certified block has its bounds; a jump offers what the last left out")(
    r =>
      val announced =
        AnnouncementFields(ElId(point.slot, electee), point.hash, fixture.size)
      val first = ChainSync.Point.Block(ChainSync.UInt64.Zero, electee)
      r.registered(peer)(id =>
        for
          told <- Handle
            .allow[TwoCertificationClaims](
              r.peers.recordCertOffer(id, announced, unbounded).map(_.asRight[Unit])
            )
            .rescue(_ => IO.pure(Left(())))
          known <- r.peer(id)
          seen <- IO.ref(Vector.empty[ChainSync.Point])
          _ <- r.peers.recordJump(id, first)(from => seen.update(_ :+ from))
          _ <- r.peers.recordJump(id, ChainSync.Point.Origin)(from => seen.update(_ :+ from))
          jumps <- seen.get
        yield
          assertEquals(told, Right(()))
          assertEquals(
            known.offerings,
            SortedMap(
              point -> PeerOffer(Some(unbounded), OfferedHalves.BodyAndClosure(fixture.size))
            )
          )
          assertEquals(known.certificationClaims.values.toVector, Vector(point.hash))
          assertEquals(jumps, Vector(ChainSync.Point.Origin, first))
      )
  )

  // `penalties ++ expiries ++ blocked` before what was admitted, told after the pass
  // (`Kernel.hs:742-759` at ee9649b0)
  simulated("a request overdue is told as its peer's penalty, then as the hedge of its work")(r =>
    val whole = PeerOffer(Some(unbounded), OfferedHalves.BodyAndClosure(fixture.size))
    r.bodyHeld *> r.registered(peer)(slow =>
      r.registered(otherPeer)(quick =>
        needed((r.ctx.client(slow), r.ctx.client(quick)).tupled.use { (first, _) =>
          needed(r.ctx.kernel().decideForever(IO.none, everything)).background.surround(
            for
              _ <- r.peers.recordOffer(slow, point, whole)
              job <- r.ctx.facts.next(first)((key, request) => Right((key, request))).flatMap {
                case FetchFacts.Next.Job(asked) => IO.pure(asked)
                case FetchFacts.Next.Stop()     => fail("told to stop")
              }
              (key, request) = job
              _ <- r.ctx.facts.commitRequest(first, key)
              _ <- IO.monotonic.flatMap(now => r.ctx.facts.observeSend(first, at(now)))
              due <- r.ctx.facts.nextDeadline
              before <- r.ctx.events.get
              _ <- r.peers.recordOffer(quick, point, whole) *> advance(30.seconds)
              told <- r.ctx.events.get
            yield
              val work = request match
                case FetchRequest.Transactions(at, jobs) => Work.Job(at, LeiosJobId(jobs.head._1))
                case FetchRequest.Body(at, _, _)         => Work.Body(at)
              val late = due.getOrElse(fail("no deadline"))
              val summary = RequestSummary(Ordinal.first, work, fixture.closure)
              assertEquals(before, Vector.empty[FetchEvent[LeiosPeerLifetimeId[Int]]])
              assertEquals(
                told.take(2),
                Vector[FetchEvent[LeiosPeerLifetimeId[Int]]](
                  FetchEvent.Policy(
                    slow,
                    Invocation.first,
                    FetchRoutine.PenaltyCharged(
                      summary,
                      late,
                      PeerPenalty.Clear.snapshot,
                      Score.zero,
                      PeerPenalty.Clear.charge(late).snapshot
                    )
                  ),
                  FetchEvent.Policy(
                    quick,
                    Invocation.first.next,
                    FetchRoutine.HedgeOpened(summary, HedgeCause.OwnHeadExpiry)
                  )
                )
              )
          )
        })
      )
    )
  )

object FetchPeersSuite:
  /** The peer's offers forgotten, its claims and jump kept. */
  def forgottenOffers[P](shared: FetchShared[IO, P], id: LeiosPeerLifetimeId[P]): IO[Unit] =
    shared.facts
      .changePeer(id)((peer, _) =>
        (
          peer.copy(offerings = peer.offerings.empty, offerTimes = peer.offerTimes.empty),
          (),
          Readiness.Notice.Quiet
        )
      )
      .void

  private type Id = LeiosPeerLifetimeId[Int]

  val point: EbPoint = fixture.point
  val other: EbPoint = point.copy(hash = hashOf(ascii("another")))

  def at(d: FiniteDuration): MonotonicTime = MonotonicTime.of(d)
  def bodyOf(size: Long): PeerOffer =
    PeerOffer(None, OfferedHalves.Body(BytesSize.wrap(size)))
  def trusted(size: Long): PeerOffer = bodyOf(size).copy(ebBounds = Some(unbounded))

  /** Every endorser block may be fetched, and none is too late to vote on. */
  val everything: IO[FetchKernel.Forecasts[Unit]] =
    IO.pure(FetchKernel.Forecasts(_ => Right(unbounded), _ => None))

  def rig: IO[Rig] = contextOf[Id](
    new UnexpectedLeiosStore("nothing is stored here"),
    Vector(point),
    LeiosPeerLifetimeId(_, 0L)
  ).map(ctx => Rig(ctx, FetchPeers(ctx.facts, ctx.outstanding)))

  final case class Rig(
      ctx: ContextOf[Id],
      peers: FetchPeers[IO, Int, LeiosAnnouncementToFocus, ForgedLeiosEb, Fault]
  ):
    def registered[A](q: Int)(use: Id => IO[A]): IO[A] =
      needed(peers.registered(q, IsBigLedgerPeer.NotBigLedgerPeer).use(use))

    def peer(id: Id): IO[FetchPeer] =
      ctx.facts.peers.map(_.get(id).getOrElse(munit.Assertions.fail("no such peer")))

    /** `kernelReady`: takes the signal if it is given, with no timer. */
    def ready: IO[Boolean] =
      ctx.facts.readiness
        .waitForWakeup(Some(at(Duration.Zero)))
        .map(_ == WakeReason.Signalled)

    /** The offer recorded, and whether the coordinator is woken by it. */
    def offered(id: Id, offer: PeerOffer, eb: EbPoint = point): IO[Boolean] =
      peers.recordOffer(id, eb, offer) *> ready

    def claimed(id: Id, eb: EbPoint): IO[Either[TwoCertificationClaims, Unit]] =
      Handle
        .allow[TwoCertificationClaims](
          peers
            .noteClaim(id, ElId(eb.slot, electee), eb.hash)
            .map(_.asRight[TwoCertificationClaims])
        )
        .rescue(e => IO.pure(e.asLeft))

    /** The fixture's body held, both its transactions still to fetch. */
    def bodyHeld: IO[Unit] = ctx.outstanding.update(
      _.acquireEbBody(
        point,
        FetchOutstanding.jobPool(
          config,
          fixture.refs.zipWithIndex.map(_.swap).toMap
        )
      )
    )

    /** One pass of the decision, the registered peer offering all of the fixture. */
    def assigned: IO[Unit] = ctx.facts.peers.flatMap(
      _.registered.keySet.toVector.traverse_(
        ctx.assign(_, point, OfferedHalves.BodyAndClosure(fixture.size), at(Duration.Zero))
      )
    )
