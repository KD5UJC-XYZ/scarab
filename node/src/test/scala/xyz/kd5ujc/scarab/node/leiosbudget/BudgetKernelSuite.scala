// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosbudget

import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.std.Queue
import cats.effect.testkit.TestControl
import cats.mtl.Handle
import cats.syntax.all.*
import fs2.io.file.Files
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  ElId,
  LeiosAcquisition,
  LeiosClaim,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  TwoCertificationClaims
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{ElectionFocus, FetchRequest}
import xyz.kd5ujc.scarab.consensus.leios.peerbudget.{EbFetchState, EbState}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.rbHash
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.{LeiosAcquisitions, LeiosFetchPolicy, LeiosFetchRig}
import xyz.kd5ujc.scarab.node.leiosfetch.{Admission, KernelFault, MemoryLeiosWriter}
import xyz.kd5ujc.scarab.node.leiosfetch.RepliesFixture.*
import xyz.kd5ujc.scarab.protocol.{ChainSync, EbPoint, ReferenceBuild}
import xyz.kd5ujc.scarab.storage.{LeiosStoreError, LeiosStoreSuite}

import BudgetRig.{fullOffer, held, queued, registered}

/** The node's part of the fetch of cardano-node 12.0.0 (`MiniProtocol/LeiosFetch/Kernel.hs` of
  * ouroboros-consensus ea09ca5b): one decision queues each registered peer's requests and prunes
  * its offers, the loop decides once per wake-up at most every 20 ms, announcements and the node's
  * own endorser blocks are taken in one at a time, what is pruned at the immutable tip stays so, a
  * peer's registration ends with what it had in flight given back, and the state starts from the
  * store's complete closures.
  */
class BudgetKernelSuite extends FailsOnUncaught:
  private val unlimited = IO.pure(LeiosFetchRig.unbounded)
  private val empty = MemoryLeiosWriter.create()

  private def at(n: Long, i: Int = 0): EbPoint =
    EbPoint(slot(n), if i == 0 then fixture.point.hash else LeiosStoreSuite.hash(i))

  /** The focus of the elections of these points, each on what it announced. */
  private def focused(points: Vector[EbPoint]): Map[ElId, ElectionFocus] =
    points.map(p => ElId(p.slot, electee) -> ElectionFocus.Announced(p.hash)).toMap
  private def decide(shared: BudgetShared[IO, Int], n: Long): IO[Unit] =
    shared.kernel.decide(IO.pure(Some(slot(n))), unlimited)
  private def asked(point: EbPoint): FetchRequest =
    FetchRequest.Body(point, fixture.size, unbounded)
  private def failed(fault: KernelFault): IO[Unit] =
    IO.raiseError(new AssertionError(fault.toString))

  /** A run in simulated time, which goes as far as it can at each `tick`. */
  private final class Driven[A](
      control: TestControl[Either[A, Unit]],
      stop: Deferred[IO, Unit],
      cancelled: Ref[IO, Boolean]
  ):
    def tick: IO[Unit] = control.tick

    /** Lets `time` pass, and what is then due run. */
    def advance(time: FiniteDuration): IO[Unit] = control.advanceAndTick(time)

    /** What the run ended with, if it has ended. */
    def result: IO[Option[A]] = control.results.flatMap {
      case Some(Outcome.Succeeded(ended)) => IO.pure(ended.left.toOption)
      case Some(Outcome.Errored(e))       => IO.raiseError(e)
      case Some(Outcome.Canceled())       => IO(fail("the run was cancelled"))
      case None                           => IO.pure(None)
    }

    /** What has not ended is cancelled, and its finalizers run; a run that failed, or was cancelled
      * by another, fails the case.
      */
    def end: IO[Unit] = stop.complete(()) *> control.tick *> control.results.flatMap {
      case Some(Outcome.Succeeded(_)) =>
        cancelled.get.flatMap(early => IO(assert(!early, "the run was cancelled")))
      case Some(Outcome.Errored(e)) => IO.raiseError(e)
      case Some(Outcome.Canceled()) => IO(fail("the run was cancelled"))
      case None                     => IO(fail("the run does not stop"))
    }

  /** `run` in simulated time, ended with its finalizers however the case ends. A race whose one
    * side is cancelled waits for the other, so that a run cancelled before the stop is noted here.
    */
  private def driven[A](run: IO[A]): Resource[IO, Driven[A]] =
    Resource.make(
      (IO.deferred[Unit], Ref.of[IO, Boolean](false)).flatMapN { (stop, cancelled) =>
        val noted = run.onCancel(stop.tryGet.flatMap(ended => cancelled.set(ended.isEmpty)))
        TestControl
          .execute(IO.race(noted, stop.get))
          .map(control => Driven(control, stop, cancelled))
      }
    )(_.end)

  test("a run that fails after its last look, or is cancelled within, fails its case") {
    val fault = new IllegalStateException("after the look")
    def ended(run: IO[Unit]) = driven(IO.sleep(1.second) *> run)
      .use(d => d.tick *> d.result.map(assertEquals(_, None)) *> d.advance(1.second))
      .attempt
    for
      errored <- ended(IO.raiseError(fault))
      cancelled <- ended(IO.canceled)
      quiet <- ended(IO.unit)
    yield
      assertEquals(errored, Left(fault))
      assert(cancelled.isLeft, cancelled.toString)
      assertEquals(quiet, Right(()))
  }

  test("a decision queues a registered peer's requests and drops the offers it finds dead") {
    val (fresh, done) = (at(10, 1), at(11, 2))
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      _ <- shared.outstanding.update(o =>
        BudgetRig
          .announced(BudgetRig.announced(o, fresh), done)
          .acquireEbBody(done, LeiosJobPool.empty)
      )
      _ <- (registered(shared, 1), registered(shared, 2)).tupled.use {
        case ((one, first), (two, second)) =>
          for
            _ <- shared.peers.recordOffer(one, fresh, fullOffer)
            _ <- shared.peers.recordOffer(two, done, fullOffer)
            _ <- decide(shared, 11)
            requests <- Vector(first, second).traverse(queued)
            offers <- Vector(one, two).traverse(held(shared, _).map(_.offerings.keySet.toSet))
            after <- shared.outstanding.read
          yield
            assertEquals(requests, Vector(Vector(asked(fresh)), Vector.empty))
            // the offer of a body held with nothing left to fetch is dead; the other is kept for
            // its closure
            assertEquals(offers, Vector(Set(fresh), Set.empty[EbPoint]))
            assertEquals(after.requestedBytesSizePerPeer.get(one), Some(fixture.size))
      }
      released <- shared.outstanding.read
      left <- shared.registry.get
    yield
      // what a peer had in flight is given back as it is unregistered, for another to be asked
      assert(released.requestedEbPeers.isEmpty)
      assert(released.requestedBytesSizePerPeer.isEmpty)
      assert(left.peers.registered.isEmpty)
      assert(left.peers.retired.isEmpty)
  }

  test("a peer's end and a decision, in either order, leave no request of it in flight") {
    Vector(true, false).traverse_ { decisionFirst =>
      for
        shared <- empty.flatMap(BudgetRig.shared(_))
        _ <- shared.outstanding.update(BudgetRig.announced(_, at(10)))
        (ending, deciding, release) <- (
          IO.deferred[Unit],
          IO.deferred[Unit],
          IO.deferred[Unit]
        ).tupled
        ended <- driven(
          (
            shared.outstanding.evalUpdate(release.get.as(_)),
            registered(shared, 1).use((id, _) =>
              shared.peers.recordOffer(id, at(10), fullOffer) *> ending.get
            ),
            deciding.get *> decide(shared, 11)
          ).parTupled.void
        ).use(run =>
          // the state is held, then the two come to wait for it one after the other
          run.tick *>
            (if decisionFirst then deciding else ending).complete(()) *> run.tick *>
            (if decisionFirst then ending else deciding).complete(()) *> run.tick *>
            release.complete(()) *> run.tick *> run.result
        )
        after <- shared.outstanding.read
      yield
        assertEquals(ended, Some(()))
        assert(after.requestedEbPeers.isEmpty, s"decision first: $decisionFirst")
        assert(after.requestedBytesSizePerPeer.isEmpty)
    }
  }

  test("a peer registered again as the decision waits is assigned nothing of its first offers") {
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      _ <- shared.outstanding.update(BudgetRig.announced(_, at(10)))
      ending <- IO.deferred[Unit]
      (deciding, decided, release) <- (
        IO.deferred[Unit],
        IO.deferred[Unit],
        IO.deferred[Unit]
      ).tupled
      (registeredStill, result) <- driven(
        (
          shared.outstanding.evalUpdate(release.get.as(_)),
          registered(shared, 1)
            .use((id, requests) =>
              shared.peers.recordOffer(id, at(10), fullOffer) *> ending.get.as((id, requests))
            )
            .flatMap((first, retired) =>
              registered(shared, 1).use((second, requests) =>
                decided.get *> (queued(retired), queued(requests)).mapN((first, second, _, _))
              )
            ),
          deciding.get *> decide(shared, 11) *> decided.complete(())
        ).parTupled.map(_._2)
      ).use(run =>
        for
          _ <- run.tick *> ending.complete(()) *> run.tick
          registeredStill <- shared.registry.get.map(_.peers.registered.size)
          _ <- deciding.complete(()) *> run.tick
          _ <- release.complete(()) *> run.tick
          result <- run.result
        yield (registeredStill, result)
      )
      after <- shared.outstanding.read
    yield
      assertEquals(registeredStill, 1, "the peer's end waits for the state")
      result match
        case Some((first, second, onRetired, onRegistered)) =>
          assertNotEquals(first, second, "each registration has a key of its own")
          assertEquals((onRetired, onRegistered), (Vector.empty, Vector.empty))
        case other => fail(s"the decision ends: $other")
      assert(after.requestedBytesSizePerPeer.isEmpty)
  }

  test("a peer's mini-protocols share its registration, which the first to end takes away") {
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      result <- registered(shared, 1).use((first, requests) =>
        for
          inner <- registered(shared, 1).use((id, same) => IO.pure((id, same eq requests)))
          between <- shared.registry.get.map(_.peers.registered.keySet.toVector)
          // those still running keep what is held of the peer
          kept <- held(shared, first)
          later <- registered(shared, 1).use((id, other) => IO.pure((id, other eq requests)))
        yield (first, inner, between, kept.requestsToSend eq requests, later)
      )
    yield
      val (first, inner, between, kept, later) = result
      assertEquals(inner, (first, true))
      assertEquals(between, Vector.empty)
      assert(kept)
      assertNotEquals(later._1, first)
      assert(!later._2, "a later registration starts with nothing")
  }

  test("an election's announcement is focused once, and a request for what it names is decided") {
    val (named, later) = (at(10), at(11))
    val onset = Some(3.seconds)
    val fields = AnnouncementFields(ElId(named.slot, electee), named.hash, fixture.size)
    val rival = fields.copy(ebHash = LeiosStoreSuite.hash(3))
    val anc = AnnouncingHeader(LeiosFetchRig.header, _: AnnouncementFields)
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      result <- registered(shared, 1).use((id, requests) =>
        shared
          .threads(IO.pure(Some(slot(11))), unlimited, IO.never, failed)
          .surround(
            for
              _ <- Vector(named, later).traverse_(shared.peers.recordOffer(id, _, fullOffer))
              first <- shared.admitAnnouncement(anc(fields), onset)
              taken <- requests.take
              second <- shared.admitAnnouncement(anc(rival), onset)
              // acted on once the queue's next announcement is
              _ <- shared
                .admitAnnouncement(anc(fields.copy(election = ElId(later.slot, electee))), onset)
              _ <- requests.take
            yield (first, taken, second)
          )
          .soon
      )
      after <- shared.outstanding.read
    yield
      assertEquals(
        result,
        (
          Admission.Admitted[IO](),
          RequestsToSend.Taken.Request(asked(named)),
          Admission.Admitted[IO]()
        )
      )
      assertEquals(after.ebState.get(named), Some(EbState(onset, EbFetchState.NoBody)))
      assertEquals(after.ebState.get(EbPoint(named.slot, rival.ebHash)), None)
  }

  test("a verified certificate moves its election's focus, and what it names is asked for") {
    val (announced, certified) = (at(10), at(10, 3))
    val fields = AnnouncementFields(ElId(certified.slot, electee), certified.hash, fixture.size)
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      _ <- shared.outstanding.update(BudgetRig.announced(_, announced))
      claims <- Queue.unbounded[IO, NonEmptyVector[(LeiosClaim, AnnouncementFields)]]
      taken <- registered(shared, 1).use((id, requests) =>
        shared
          .threads(IO.pure(Some(slot(11))), unlimited, claims.take, failed)
          .surround(
            shared.peers.recordOffer(id, certified, fullOffer) *>
              claims.offer(
                NonEmptyVector.one((LeiosClaim(certified.slot, rbHash(1)), fields))
              ) *> requests.take
          )
          .soon
      )
      after <- shared.outstanding.read
    yield
      assertEquals(taken, RequestsToSend.Taken.Request(asked(certified)))
      assertEquals(
        after.elFocus.get(fields.election),
        Some(ElectionFocus.Certified(certified.hash))
      )
  }

  test("a certifying header offers all of what its predecessor announced, unless it contradicts") {
    val announced = AnnouncementFields(ElId(slot(10), electee), fixture.point.hash, fixture.size)
    val rival = announced.copy(ebHash = LeiosStoreSuite.hash(3))
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      (refused, peer) <- registered(shared, 1).use((id, _) =>
        def offered(fields: AnnouncementFields): IO[Option[TwoCertificationClaims]] =
          Handle
            .allow[TwoCertificationClaims](
              shared.peers.recordCertOffer(id, fields, unbounded).as(None)
            )
            .rescue(two => IO.pure(Some(two)))
        Vector(announced, announced, rival).traverse(offered).product(held(shared, id))
      )
    yield
      assertEquals(
        refused,
        Vector(
          None,
          None,
          Some(TwoCertificationClaims(announced.election, announced.ebHash, rival.ebHash))
        )
      )
      assertEquals(
        peer.offerings.toMap,
        Map(
          announced.point ->
            PeerOffer(Some(unbounded), OfferedHalves.BodyAndClosure(announced.ebBodySize))
        )
      )
      assertEquals(peer.certificationClaims.toMap, Map(announced.election -> announced.ebHash))
  }

  test("an announcement taken from the queue is not acted on before its acceptance has ended") {
    for
      accepted <- IO.deferred[Unit]
      shared <- empty.flatMap(BudgetRig.shared(_, published = accepted.get))
      fields = AnnouncementFields(ElId(slot(10), electee), fixture.point.hash, fixture.size)
      (before, after) <- driven(
        shared
          .threads(IO.pure(None), unlimited, IO.never, failed)
          .surround(
            shared.admitAnnouncement(AnnouncingHeader(LeiosFetchRig.header, fields), None) *>
              IO.never[Unit]
          )
      ).use(run =>
        for
          _ <- run.tick
          before <- shared.outstanding.read
          _ <- accepted.complete(()) *> run.tick
          after <- shared.outstanding.read
        yield (before, after)
      )
    yield
      assert(before.ebState.isEmpty)
      assert(before.elFocus.isEmpty)
      assertEquals(after.ebState.keySet.toSet, Set(at(10)))
  }

  test("the loop decides once per wake-up, at most once every 20 ms") {
    TestControl.executeEmbed(
      for
        shared <- empty.flatMap(BudgetRig.shared(_))
        times <- IO.ref(Vector.empty[FiniteDuration])
        (first, second) <- (IO.deferred[Unit], IO.deferred[Unit]).tupled
        slotRead = IO.monotonic
          .flatMap(now => times.updateAndGet(_ :+ now))
          .flatTap(ts => first.complete(()).whenA(ts.sizeIs == 1))
          .flatTap(ts => second.complete(()).whenA(ts.sizeIs == 2))
          .as(Option(slot(1)))
        result <- shared
          .threads(slotRead, unlimited, IO.never, failed)
          .surround(
            IO.monotonic.flatMap(start =>
              // woken again as soon as the first decision is made: the second waits out the pace
              shared.readiness.signal *> first.get *> shared.readiness.signal *> second.get *>
                times.get.map(_.map(_ - start))
            )
          )
      yield assertEquals(result, Vector(Duration.Zero, BudgetKernel.LoopInterval))
    )
  }

  test("an exception in the decision loop goes to the node's sink, which stops the node") {
    val boom = new IllegalStateException("the forecast failed")
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      stopped <- IO.deferred[KernelFault]
      seen <- shared
        .threads[Unit](IO.pure(None), IO.raiseError(boom), IO.never, stopped.complete(_).void)
        .surround(shared.readiness.signal *> stopped.get)
        .soon
    yield seen match
      case KernelFault.Defect(cause) => assertEquals(cause, boom)
      case other                     => fail(s"not the loop's exception: $other")
  }

  test("a write that fails for the node's own endorser block goes to the node's sink") {
    for
      shared <- BudgetRig.shared(BudgetFailingStore(LeiosStoreError.Closed))
      stopped <- IO.deferred[KernelFault]
      anc = AnnouncingHeader(
        LeiosFetchRig.header,
        AnnouncementFields(ElId(slot(5), electee), forged.point.hash, forgedBlock.size)
      )
      seen <- shared
        .threads[Unit](IO.pure(None), unlimited, IO.never, stopped.complete(_).void)
        .surround(shared.admitForged(anc, None, forged) *> stopped.get)
        .soon
    yield seen match
      case KernelFault.Storage(cause) => assertEquals(cause, LeiosStoreError.Closed)
      case other                      => fail(s"not the store's failure: $other")
  }

  test("the node's own endorser blocks are queued without a bound and taken in one at a time") {
    // one more than the fetch of the Leios build admits before its worker takes one (4,
    // ouroboros-consensus ee9649b0 `MiniProtocol/LeiosFetch/Kernel.hs:286`)
    val points = Vector(5L, 6L, 7L, 8L, 9L)
    for
      gate <- hold
      store <- MemoryLeiosWriter.create(landing = _ => gate.pass)
      acquisitions <- LeiosAcquisitions.create[IO]
      acquired <- acquisitions.subscribed
      shared <- BudgetRig.shared(store, acquisitions = Some(acquisitions))
      // each in the election that announces it, whatever slot the block was made for
      ancs = points.map(n =>
        AnnouncingHeader(
          LeiosFetchRig.header,
          AnnouncementFields(ElId(slot(n), electee), forged.point.hash, forgedBlock.size)
        )
      )
      admitted <- driven(ancs.traverse(shared.admitForged(_, None, forged)))
        .use(run => run.tick *> run.result)
      before <- shared.outstanding.read
      (writing, taken) <- driven(
        shared
          .threads(IO.pure(None), unlimited, IO.never, failed)
          .surround(acquired.take.replicateA(2 * points.size))
      ).use(run =>
        (run.tick *> store.writes, gate.release *> run.tick *> run.result).tupled
          .guarantee(gate.release)
      )
      after <- shared.outstanding.read
    yield
      assertEquals(
        admitted,
        Some(points.map(_ => Admission.Admitted[IO]())),
        "the forge waits for no worker"
      )
      assert(before.ebState.isEmpty, "nothing is focused before the endorser block is taken in")
      assert(before.elFocus.isEmpty)
      assertEquals(writing.size, 1, "the next waits until the first has landed")
      assertEquals(
        taken.map(_.toVector.map {
          case LeiosAcquisition.Eb(p, _, _, _) => Note.Body(p)
          case LeiosAcquisition.EbTxs(p)       => Note.Closure(p)
        }),
        Some(
          points.flatMap(n =>
            Vector(Note.Body(forgedBlock.at(n).point), Note.Closure(forgedBlock.at(n).point))
          )
        ),
        "every endorser block is taken in"
      )
      assertEquals(after.elFocus.toMap, focused(points.map(forgedBlock.at(_).point)))
  }

  test(
    "announcements are queued without a bound, and each is focused once the node takes them in"
  ) {
    // one more than the fetch of the Leios build admits (128, ouroboros-consensus ee9649b0
    // `MiniProtocol/LeiosFetch/Kernel.hs:284`)
    val points = Vector.range(1L, 130L).map(at(_))
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      admitted <- driven(
        points.traverse(p =>
          shared.admitAnnouncement(
            AnnouncingHeader(
              LeiosFetchRig.header,
              AnnouncementFields(ElId(p.slot, electee), p.hash, fixture.size)
            ),
            None
          )
        )
      ).use(run => run.tick *> run.result)
      before <- shared.outstanding.read
      after <- driven(
        shared.threads(IO.pure(None), unlimited, IO.never, failed).surround(IO.never[Unit])
      ).use(_.tick *> shared.outstanding.read)
    yield
      assertEquals(
        admitted,
        Some(points.map(_ => Admission.Admitted[IO]())),
        "an announcement waits for no worker"
      )
      assert(before.ebState.isEmpty)
      assert(before.elFocus.isEmpty)
      assertEquals(after.elFocus.toMap, focused(points))
      assertEquals(after.ebState.keySet.toSet, points.toSet)
  }

  test(
    "the state, the cache, the offers and the claims are pruned below the immutable tip, and no older come"
  ) {
    val (old, late, next, kept) = (at(5, 1), at(9, 3), at(10, 4), at(20, 2))
    val closure = PeerOffer(None, OfferedHalves.Closure)
    def el(p: EbPoint) = ElId(p.slot, electee)
    def claim(shared: BudgetShared[IO, Int], id: xyz.kd5ujc.scarab.node.LeiosPeerLifetimeId[Int])(
        p: EbPoint,
        names: EbPoint
    ): IO[Boolean] =
      Handle
        .allow[TwoCertificationClaims](
          shared.peers.noteClaim(id, el(p), names.hash).as(true)
        )
        .rescue(_ => IO.pure(false))
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      _ <- shared.outstanding.update(o => BudgetRig.announced(BudgetRig.announced(o, old), kept))
      _ <- registered(shared, 1).use((id, _) =>
        for
          _ <- Vector(old, kept).traverse_(shared.peers.recordOffer(id, _, fullOffer))
          _ <- Vector(old, kept).traverse(p => claim(shared, id)(p, p))
          _ <- shared.prunedToImmTip(slot(10))
          pruned <- held(shared, id)
          _ <- Vector(late, next).traverse_(shared.peers.recordOffer(id, _, closure))
          older <- claim(shared, id)(late, late)
          contradicting <- claim(shared, id)(late, old)
          newer <- claim(shared, id)(next, next)
          two <- claim(shared, id)(next, kept)
          after <- held(shared, id)
        yield
          assertEquals(pruned.offerings.keySet.toSet, Set(kept))
          assertEquals(pruned.certificationClaims.keySet.toSet, Set(el(kept)))
          assertEquals((older, contradicting, newer), (true, true, true))
          assert(!two, "one election's second claim names another endorser block")
          assertEquals(after.offerings.keySet.toSet, Set(next, kept))
          assertEquals(after.certificationClaims.keySet.toSet, Set(el(next), el(kept)))
      )
      after <- shared.outstanding.read
    yield
      assertEquals(after.ebState.keySet.toSet, Set(kept))
      assertEquals(after.prunedSlot, slot(10))
  }

  test("a jump's offers are recorded from the header the previous jump ended at") {
    def header(n: Long) = ChainSync.Point.Block(
      ChainSync.UInt64.saturating(BigInt(n)),
      xyz.kd5ujc.scarab.codec.Bytes(Vector.fill(32)(n.toByte))
    )
    for
      shared <- empty.flatMap(BudgetRig.shared(_))
      seen <- IO.ref(Vector.empty[ChainSync.Point])
      _ <- registered(shared, 1).use((id, _) =>
        Vector(header(3), header(8)).traverse_(newest =>
          shared.peers.recordJump(id, newest)(from => seen.update(_ :+ from))
        )
      )
      from <- seen.get
    yield assertEquals(from, Vector(ChainSync.Point.Origin, header(3)))
  }

  test("a cancelled wait for a request takes none, and a stop comes before those still queued") {
    for
      requests <- RequestsToSend.create[IO]
      cancelling <- IO.deferred[Unit]
      (before, ended, first) <- (
        driven(requests.take),
        // a wait of its own, cancelled while there is nothing to take
        driven(requests.take.start.flatMap(wait => cancelling.get *> wait.cancel *> wait.join))
      ).tupled.use((waiting, cancelled) =>
        for
          _ <- waiting.tick *> cancelled.tick
          before <- waiting.result
          _ <- cancelling.complete(()) *> cancelled.tick
          ended <- cancelled.result
          _ <- requests.offer(NonEmptyVector.of(asked(at(1)), asked(at(2)), asked(at(3))))
          // whatever is left of the cancelled wait has its turn at the queue first
          _ <- cancelled.tick *> waiting.tick
          first <- waiting.result
        yield (before, ended, first)
      )
      second <- requests.take.soon
      _ <- requests.terminate
      stopped <- requests.take.soon
      _ <- requests.offer(NonEmptyVector.one(asked(at(4))))
      again <- requests.take.soon
    yield
      assertEquals(before, None)
      assert(ended.exists(_.isCanceled), s"the wait is cancelled: $ended")
      assertEquals(first, Some(RequestsToSend.Taken.Request(asked(at(1)))))
      assertEquals(second, RequestsToSend.Taken.Request(asked(at(2))))
      // the third is still queued
      assertEquals((stopped, again), (RequestsToSend.Taken.Stop, RequestsToSend.Taken.Stop))
  }

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  dirs.test("the state starts from the store's complete closures at or after the immutable tip")(
    dir =>
      stored(dir / "leios").use(store =>
        for
          _ <- Vector(3L, 12L).traverse_(n =>
            LeiosStoreSuite.ok(
              LeiosFetchRig.write(
                store,
                fixture.at(n).point,
                fixture.eb,
                fixture.supplied.toVector
              )
            )
          )
          shared <- BudgetRig.shared(store, tip = 10)
          o <- shared.outstanding.read
          pruned <- shared.registry.get.map(_.prunedSlot)
        yield
          assertEquals((o.prunedSlot, pruned), (slot(10), slot(10)))
          // each point on its own: the older is not held, so that it would be fetched again
          assertEquals(
            o.ebState.toMap,
            Map(
              fixture.at(12).point ->
                EbState(None, EbFetchState.BodyAcquired(LeiosJobPool.empty))
            )
          )
      )
  )

  test("each build has its reference's fetch, and the release lines before 12.0 have none") {
    val expected: ReferenceBuild => Option[LeiosFetchPolicy] =
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 => None
      case ReferenceBuild.Leios                                    => Some(LeiosFetchPolicy.Ranked)
      case ReferenceBuild.Release12_0 => Some(LeiosFetchPolicy.PeerBudget)
    assertEquals(
      ReferenceBuild.values.toVector.map(LeiosFetchPolicy.of),
      ReferenceBuild.values.toVector.map(expected)
    )
  }
