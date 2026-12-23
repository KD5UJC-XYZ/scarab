// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.leios.EbBounds
import cats.data.NonEmptyVector
import cats.effect.{Deferred, IO, Outcome, Ref, Resource}
import cats.effect.std.AtomicCell
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.Stream
import fs2.io.file.Files
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  EbFetchState,
  EbState,
  ElId,
  IsBigLedgerPeer,
  LeiosFetchRequest,
  LeiosFetchStaticEnv,
  LeiosJobPool,
  LeiosOutstanding,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.consensus.leios.fetch.EbProgress
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.leiosfetch.FetchKernel
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64
import xyz.kd5ujc.scarab.storage.{LeiosEb, LeiosStoreLocks, LeiosStoreSuite, RocksLeiosStore}

/** The node's Leios fetch logic (`MiniProtocol/LeiosFetch/Kernel.hs` of ouroboros-consensus
  * d6856cd1): one decision queues each registered peer's requests and prunes its offers, the loop
  * decides once per wake at most every 20 ms, announcements focus their endorser blocks, the state
  * and the peers' offers and claims are pruned at the immutable tip and nothing older is recorded
  * after, a peer's registration ends with what it had in flight released, and the state starts from
  * the store's complete closures.
  */
class LeiosFetchKernelSuite extends FailsOnUncaught:
  import LeiosStoreSuite.{ok, allowing, word32, slot, hash}

  private type Id = LeiosPeerLifetimeId[Int]

  private val env = LeiosFetchStaticEnv.demo
  private val issuer = Bytes(Vector.fill(28)(5.toByte))
  private val offered = BytesSize.wrap(1000)
  private val noForecast = IO.pure(LeiosFetchRig.unbounded)

  private val bounds = EbBounds(
    offered,
    BytesSize.wrap(100000),
    xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(-1L)
  )
  private val offer = PeerOffer(Some(bounds), OfferedHalves.BodyAndClosure(offered))

  /** Endorser block `i` announced at slot `s` and focused by its election. */
  private def focused(o: LeiosOutstanding[Id], s: Long, i: Int): LeiosOutstanding[Id] =
    o.announced(AnnouncementFields(ElId(slot(s), issuer), hash(i), offered), None)._1

  private def empty: LeiosOutstanding[Id] = LeiosOutstanding.empty[Id](StdGen.mk(4), slot(0))

  private def sharing(initial: LeiosOutstanding[Id]): IO[LeiosFetchShared[IO, Int]] =
    LeiosFetchShared.create[IO, Int](initial)

  /** `use` while peer `p` is registered, offering `offers`. */
  private def registered[A](
      shared: LeiosFetchShared[IO, Int],
      p: Int,
      offers: Map[EbPoint, PeerOffer]
  )(use: (Id, LeiosPeerVars[IO]) => IO[A]): IO[A] =
    shared.bracketPeer(p, IsBigLedgerPeer.NotBigLedgerPeer)((id, vars) =>
      vars.offerings.set(SortedMap.from(offers)) *> use(id, vars)
    )

  /** The requests queued for a peer, taken. */
  private def queued(vars: LeiosPeerVars[IO]): IO[Vector[LeiosFetchRequest]] =
    Vector
      .empty[LeiosFetchRequest]
      .tailRecM(taken =>
        vars.requestsToSend.tryTake.map {
          case Some(LeiosRequestsToSend.Taken.Request(r))  => Left(taken :+ r)
          case Some(LeiosRequestsToSend.Taken.Stop) | None => Right(taken)
        }
      )

  /** The threads over a central dedup of its own, with nothing forged. */
  private def kernel[E](
      shared: LeiosFetchShared[IO, Int],
      env: LeiosFetchStaticEnv,
      currentSlot: IO[Option[Word64]],
      forecasts: IO[LeiosFetchKernel.Forecasts[E]],
      immutableTips: Stream[IO, BigInt],
      defect: Throwable => IO[Unit]
  ): Resource[IO, Unit] =
    Resource
      .eval(AtomicCell[IO].of(LeiosCentral.empty[IO]))
      .flatMap(central =>
        LeiosFetchKernel.run(
          shared,
          central,
          env,
          currentSlot,
          forecasts,
          immutableTips,
          _ => IO.pure(IO.pure(false)),
          e => IO.raiseError(new AssertionError(e.toString)),
          defect
        )
      )

  test("a decision queues a registered peer's requests and drops the offers it finds dead") {
    val fresh = EbPoint(slot(10), hash(1))
    val held = EbPoint(slot(11), hash(2))
    val initial = focused(focused(empty, 10, 1), 11, 2).acquireEbBody(held, LeiosJobPool.empty)
    for
      shared <- sharing(initial)
      result <- registered(shared, 1, Map(fresh -> offer))((one, first) =>
        registered(shared, 2, Map(held -> offer))((_, second) =>
          for
            _ <- LeiosFetchKernel.step(shared, env, IO.pure(Some(slot(11))), noForecast)
            asked <- Vector(first, second).traverse(queued)
            offers <- Vector(first, second).traverse(_.offerings.get.map(_.keySet.toSet))
            after <- shared.outstanding.get
          yield (one, asked, offers, after)
        )
      )
      released <- shared.outstanding.get
      left <- shared.peers
    yield
      val (one, asked, offers, after) = result
      assertEquals(
        asked,
        Vector(Vector(LeiosFetchRequest.Block(fresh, offered, bounds)), Vector.empty)
      )
      // the offer of a body already held with nothing left to fetch is dead; the other is kept for
      // its closure
      assertEquals(offers, Vector(Set(fresh), Set.empty[EbPoint]))
      assertEquals(after.requestedEbPeers.get(fresh).map(_.toSortedSet.toSet), Some(Set(one)))
      assertEquals(after.requestedBytesSizePerPeer.get(one), Some(offered))
      // what a peer had in flight is released as it is unregistered, for another to be asked
      assertEquals(released.requestedEbPeers.keySet.toSet, Set.empty[EbPoint])
      assertEquals(released.requestedBytesSizePerPeer.keySet.toSet, Set.empty[Id])
      assertEquals(left.size, 0)
  }

  test("a peer unregistered and registered again as the decision waits is assigned nothing") {
    // the decision reads the registered peers once it holds the state, so it never assigns to the
    // registration that is gone, whose requests were released: they would stay in flight forever
    val fresh = EbPoint(slot(10), hash(1))
    for
      shared <- sharing(focused(empty, 10, 1))
      ending <- Deferred[IO, Unit]
      deciding <- Deferred[IO, Unit]
      decided <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      control <- TestControl.execute(
        (
          shared.outstanding.evalUpdate(release.get.as(_)),
          registered(shared, 1, Map(fresh -> offer))((first, vars) => ending.get.as((first, vars)))
            .flatMap((first, retired) =>
              registered(shared, 1, Map.empty)((second, vars) =>
                decided.get *> (shared.outstanding.get, queued(retired), queued(vars))
                  .mapN((first, second, _, _, _))
              )
            ),
          deciding.get *>
            LeiosFetchKernel.step(shared, env, IO.pure(Some(slot(11))), noForecast) *>
            decided.complete(())
        ).parTupled.map(_._2)
      )
      // the state is held; the peer's end waits for it, and the decision, begun while the peer is
      // still registered, waits behind it
      _ <- control.tick *> ending.complete(()) *> control.tick
      stillRegistered <- shared.peers.map(_.size)
      _ <- deciding.complete(()) *> control.tick
      waiting <- control.results
      _ <- release.complete(()) *> control.tick
      result <- control.results
    yield
      assertEquals(stillRegistered, 1, "the peer's end waits for the state")
      assertEquals(waiting, None)
      result match
        case Some(Outcome.Succeeded((first, second, after, onRetired, onActivated))) =>
          assertNotEquals(first, second, "each registration has a key of its own")
          assertEquals(after.requestedBytesSizePerPeer.keySet.toSet, Set.empty[Id])
          assertEquals(after.requestedEbPeers.keySet.toSet, Set.empty[EbPoint])
          assertEquals((onRetired, onActivated), (Vector.empty, Vector.empty))
        case other => fail(s"the decision ends: $other")
  }

  test("a peer's mini-protocols share its registration, which the first to end takes away") {
    for
      shared <- sharing(empty)
      result <- registered(shared, 1, Map.empty)((first, vars) =>
        for
          inner <- shared.bracketPeer(1, IsBigLedgerPeer.NotBigLedgerPeer)((id, same) =>
            IO.pure((id, same eq vars))
          )
          between <- shared.peers.map(_.keySet.toVector)
          later <- registered(shared, 1, Map.empty)((id, other) => IO.pure((id, other eq vars)))
        yield (first, inner, between, later)
      )
    yield
      val (first, inner, between, later) = result
      assertEquals(inner, (first, true))
      assertEquals(between, Vector.empty)
      assertNotEquals(later._1, first)
      assert(!later._2, "a later registration starts with nothing")
  }

  test("a peer's end and a decision, in either order, leave no request of it in flight") {
    val fresh = EbPoint(slot(10), hash(1))
    Vector(true, false).traverse_ { decisionFirst =>
      for
        shared <- sharing(focused(empty, 10, 1))
        ending <- Deferred[IO, Unit]
        deciding <- Deferred[IO, Unit]
        release <- Deferred[IO, Unit]
        control <- TestControl.execute(
          (
            shared.outstanding.evalUpdate(release.get.as(_)),
            registered(shared, 1, Map(fresh -> offer))((_, _) => ending.get),
            deciding.get *>
              LeiosFetchKernel.step(shared, env, IO.pure(Some(slot(11))), noForecast)
          ).parTupled
        )
        // the state is held, then the two come to wait for it one after the other
        _ <- control.tick
        _ <- if decisionFirst then deciding.complete(()) else ending.complete(())
        _ <- control.tick
        _ <- if decisionFirst then ending.complete(()) else deciding.complete(())
        _ <- control.tick
        _ <- release.complete(())
        _ <- control.tick
        ended <- control.results
        after <- shared.outstanding.get
      yield
        assert(ended.exists(_.isSuccess), s"$ended")
        assertEquals(after.requestedEbPeers.keySet.toSet, Set.empty[EbPoint], s"$decisionFirst")
        assertEquals(after.requestedBytesSizePerPeer.keySet.toSet, Set.empty[Id])
    }
  }

  test("an election's announcement is focused once, and a request for what it names is decided") {
    val named = EbPoint(slot(10), hash(1))
    val announced = LeiosAnnouncementToFocus(
      AnnouncementFields(ElId(named.slot, issuer), named.hash, offered),
      Some(3.seconds)
    )
    for
      shared <- sharing(empty)
      result <- registered(shared, 1, Map(named -> offer))((_, vars) =>
        kernel(shared, env, IO.pure(Some(slot(11))), noForecast, Stream.empty, IO.raiseError)
          .surround(
            shared.receipts.admitAnnouncement(hash(9).bytes, announced) *> vars.requestsToSend.take
          )
      )
      after <- shared.outstanding.get
    yield
      assertEquals(
        result,
        LeiosRequestsToSend.Taken.Request(LeiosFetchRequest.Block(named, offered, bounds))
      )
      assertEquals(
        after.ebState.get(named),
        Some(EbState(Some(3.seconds), EbFetchState.NoBody))
      )
  }

  test("the loop decides once per wake, at most once every 20 ms") {
    TestControl.executeEmbed {
      for
        shared <- sharing(empty)
        times <- Ref.of[IO, Vector[FiniteDuration]](Vector.empty)
        first <- Deferred[IO, Unit]
        second <- Deferred[IO, Unit]
        slotRead = IO.monotonic
          .flatMap(now =>
            times
              .updateAndGet(_ :+ now)
              .flatMap(ts =>
                first
                  .complete(())
                  .whenA(ts.sizeIs == 1) *> second.complete(()).whenA(ts.sizeIs == 2)
              )
          )
          .as(Option(slot(1)))
        result <- kernel(shared, env, slotRead, noForecast, Stream.empty, IO.raiseError)
          .surround(
            IO.monotonic.flatMap(start =>
              // woken again as soon as the first decision is made: the second waits out the pace
              shared.wake *> first.get *> shared.wake *> second.get *> times.get
                .map(_.map(_ - start))
            )
          )
      yield assertEquals(result, Vector(Duration.Zero, LeiosFetchKernel.LoopInterval))
    }
  }

  test("an exception in the decision loop goes to the node's sink, which stops the node") {
    val boom = new IllegalStateException("the forecast failed")
    for
      shared <- sharing(empty)
      stopped <- Deferred[IO, Throwable]
      seen <- kernel[Unit](
        shared,
        env,
        IO.pure(None),
        IO.raiseError(boom),
        Stream.empty,
        stopped.complete(_).void
      )
        .surround(shared.wake *> stopped.get)
    yield assertEquals(seen, boom)
  }

  test(
    "the state, the cache, the offers and the claims are pruned below the immutable tip, and no older come"
  ) {
    val (old, late) = (EbPoint(slot(5), hash(1)), EbPoint(slot(9), hash(3)))
    val (kept, next) = (EbPoint(slot(20), hash(2)), EbPoint(slot(10), hash(4)))
    val closure = PeerOffer(None, OfferedHalves.Closure)
    for
      shared <- sharing(focused(focused(empty, 5, 1), 20, 2))
      central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
      _ <- Vector(old, kept).traverse_(shared.txCache.insertBody(_, LeiosStoreSuite.body(1)))
      _ <- registered(shared, 1, Map(old -> offer, kept -> offer))((_, vars) =>
        for
          _ <- vars.certificationClaims.set(
            SortedMap(ElId(slot(5), issuer) -> old.hash, ElId(slot(20), issuer) -> kept.hash)
          )
          _ <- LeiosFetchKernel.pruned(shared, central, slot(10))
          offers <- vars.offerings.get
          claims <- vars.certificationClaims.get
          // recorded after the pruning: the older is ignored, as is a claim for its election
          _ <- shared.recordOffer(vars, late, closure) *> shared.recordOffer(vars, next, closure)
          older <- shared.noteClaim(vars, ElId(late.slot, issuer), late.hash)
          contradicting <- shared.noteClaim(vars, ElId(late.slot, issuer), old.hash)
          newer <- shared.noteClaim(vars, ElId(next.slot, issuer), next.hash)
          offersThen <- vars.offerings.get
          claimsThen <- vars.certificationClaims.get
        yield
          assertEquals(offers.keySet.toSet, Set(kept))
          assertEquals(claims.keySet.toSet, Set(ElId(slot(20), issuer)))
          assertEquals((older, contradicting, newer), (Right(()), Right(()), Right(())))
          assertEquals(offersThen.keySet.toSet, Set(next, kept))
          assertEquals(
            claimsThen.keySet.toSet,
            Set(ElId(slot(10), issuer), ElId(slot(20), issuer))
          )
      )
      _ <- shared.txCache.insertBody(late, LeiosStoreSuite.body(1))
      cached <- shared.txCache.snapshot
      after <- shared.outstanding.get
    yield
      assertEquals(after.ebState.keySet.toSet, Set(kept))
      assertEquals(after.outstandingPrunedSlot, slot(10))
      assertEquals(cached.pointState.keySet.toSet, Set(kept))
  }

  private val dirs = ResourceFunFixture(Files.forAsync[IO].tempDirectory)

  dirs.test("the state starts from the store's complete closures at or after the immutable tip") {
    dir =>
      val txs = Vector.tabulate(2)(LeiosStoreSuite.tx)
      val eb = LeiosStoreSuite.eb(
        NonEmptyVector.fromVectorUnsafe(txs.map(t => LeiosEb.hashTx(t) -> word32(t.size.toLong)))
      )
      val h: EbHash = LeiosEb.hashOf(eb.transactions.toVector)
      val points = Vector(EbPoint(slot(3), h), EbPoint(slot(12), h))
      LeiosStoreLocks
        .resource[IO]
        .flatMap(locks => allowing(RocksLeiosStore.resource[IO](dir / "leios", locks)))
        .use { store =>
          for
            _ <- ok(points.traverse_ { p =>
              LeiosFetchRig.write(store, p, eb, txs.zipWithIndex.map((t, i) => i -> t))
            })
            o <- ok(LeiosFetchKernel.initialized[IO, Int](store, StdGen.mk(4), slot(10)))
            next <- ok(FetchKernel.initialized[IO, Int](store, StdGen.mk(4), slot(10)))
          yield
            assertEquals(next.prunedSlot, slot(10))
            assertEquals(
              next.ebState.toMap.view.mapValues(_.progress).toMap,
              Map(EbPoint(slot(12), h) -> EbProgress.BodyAcquired(LeiosJobPool.empty))
            )
            assertEquals(o.outstandingPrunedSlot, slot(10))
            // each point on its own: the older is not held, so that it would be fetched again
            assertEquals(
              o.ebState.toMap,
              Map(
                EbPoint(slot(12), h) ->
                  EbState(None, EbFetchState.BodyAcquired(LeiosJobPool.empty))
              )
            )
        }
  }
