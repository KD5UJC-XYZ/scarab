// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios

import cats.data.{NonEmptyMap, NonEmptySet, NonEmptyVector}
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.Work
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import LeiosOrders.given

/** The Leios fetch decision against the reference's own cases, those of
  * `Test/Consensus/Leios/LeiosFetch/Decision.hs` of ouroboros-consensus d6856cd1, each built as the
  * reference's fixture builds it (its `prop_bookkeeping` is [[LeiosFetchBookkeepingSuite]]), and
  * the cases of the same file at ee9649b0 for the certified focus and the three tiers; and cases of
  * Scarab's own for what each point's state, job pool and answer check do.
  */
class LeiosFetchLogicSuite extends ScalaCheckSuite:
  private type Pid = Int
  private val peerA: Pid = 0
  private val peerB: Pid = 1

  private def slot(n: Long): Word64 = Word64.from(BigInt(n)).fold(e => fail(e.toString), identity)
  private def eb(c: Char): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(c.toByte)))
  private def point(s: Long, c: Char): EbPoint = EbPoint(slot(s), eb(c))
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  // `fixtureElectee`: one pool announced everything, so an election is just its slot
  private val fixtureElectee = Bytes(Vector.fill[Byte](28)(0))
  private def election(s: Long): ElId = ElId(slot(s), fixtureElectee)

  private val env = LeiosFetchStaticEnv.demo
  private def empty: LeiosOutstanding[Pid] = LeiosOutstanding.empty[Pid](StdGen.mk(0), slot(0))
  private val maxSize = size(0xffffffffL)
  private val anyBounds: Word64 => Either[Unit, EbBounds] = _ =>
    Right(EbBounds(maxSize, maxSize, xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(-1L)))

  /** The horizon of these tests: `priorityWindow` slots before `current`. */
  private def horizon(current: Long): Option[LeiosVotingHorizon] =
    Some(LeiosVotingHorizon(slot(current), slot(10)))

  /** One peer's offers, decided with no big-ledger peer. */
  private def decide(
      o: LeiosOutstanding[Pid],
      offers: SortedMap[EbPoint, PeerOffer],
      current: Long = 0,
      forecast: Word64 => Either[Unit, EbBounds] = anyBounds,
      writes: LocalWrites = LocalWrites.none
  ): LeiosFetchDecision[Pid] =
    LeiosFetchLogic
      .iteration(
        env,
        forecast,
        horizon(current),
        SortedMap(peerA -> offers),
        Map.empty,
        o,
        writes
      )

  private def offer(p: EbPoint, halves: OfferedHalves): SortedMap[EbPoint, PeerOffer] =
    SortedMap(p -> PeerOffer(None, halves))

  /** What `pruneOffers` leaves of the peer's offers after the decision. */
  private def left(
      d: LeiosFetchDecision[Pid],
      offers: SortedMap[EbPoint, PeerOffer]
  ): SortedMap[EbPoint, PeerOffer] =
    OfferPrune.prune(
      d.prunes.get(peerA).fold(Map.empty[EbPoint, OfferPrune])(_.toSortedMap),
      offers
    )

  /** The point announced, and its election fetching it. */
  private def announced(o: LeiosOutstanding[Pid], p: EbPoint): LeiosOutstanding[Pid] =
    o.recordReferencedPoint(p, None).focusElectionIfUnfocused(ElId(p.slot, fixtureElectee), p.hash)

  /** `Scenario`: the state, and the points each peer offers the body of, with their sizes. */
  private final case class Scenario(
      outstanding: LeiosOutstanding[Pid],
      offerings: SortedMap[Pid, SortedSet[EbPoint]],
      sizes: Map[EbPoint, BytesSize]
  ):
    def withMissingBody(p: EbPoint, n: Long): Scenario =
      copy(outstanding = announced(outstanding, p), sizes = sizes.updated(p, size(n)))
    def alreadyRequestedEbFrom(p: EbPoint, peer: Pid): Scenario =
      copy(outstanding =
        outstanding.copy(
          requestedEbPeers = outstanding.requestedEbPeers.updated(p, NonEmptySet.one(peer)),
          requestedEbsPerPeer = outstanding.requestedEbsPerPeer.updated(peer, NonEmptySet.one(p))
        )
      )
    def withRequestedBytesPerPeer(peer: Pid, n: BytesSize): Scenario =
      copy(outstanding =
        outstanding.copy(requestedBytesSizePerPeer =
          outstanding.requestedBytesSizePerPeer.updated(peer, n)
        )
      )
    def offersBody(peer: Pid, points: EbPoint*): Scenario =
      val held = offerings.getOrElse(peer, SortedSet.empty[EbPoint])
      copy(offerings = offerings.updated(peer, held ++ points))
    def run: SortedMap[Pid, NonEmptyVector[LeiosFetchRequest]] = runAt(0)
    def runAt(
        current: Long,
        forecast: Word64 => Either[Unit, EbBounds] = anyBounds
    ): SortedMap[Pid, NonEmptyVector[LeiosFetchRequest]] =
      def offered(p: EbPoint) =
        p -> PeerOffer(None, OfferedHalves.Body(sizes.getOrElse(p, BytesSize.zero)))
      LeiosFetchLogic
        .iteration(
          env,
          forecast,
          horizon(current),
          offerings.map((peer, points) => peer -> SortedMap.from(points.iterator.map(offered))),
          Map.empty,
          outstanding,
          LocalWrites.none
        )
        .requests

  private val scenario = Scenario(empty, SortedMap.empty, Map.empty)

  private def bodiesOf(
      reqs: SortedMap[Pid, NonEmptyVector[LeiosFetchRequest]],
      peer: Pid
  ): Vector[(EbPoint, BytesSize)] =
    reqs.get(peer).toVector.flatMap(_.toVector).collect { case LeiosFetchRequest.Block(p, sz, _) =>
      (p, sz)
    }

  private def txsOf(
      reqs: SortedMap[Pid, NonEmptyVector[LeiosFetchRequest]],
      peer: Pid
  ): Vector[LeiosFetchRequest.BlockTxs] =
    reqs.get(peer).toVector.flatMap(_.toVector).collect { case r: LeiosFetchRequest.BlockTxs => r }

  /** `requestedOffsets`: every offset the requests ask a peer for. */
  private def requestedOffsets(
      reqs: SortedMap[Pid, NonEmptyVector[LeiosFetchRequest]]
  ): SortedSet[Int] =
    SortedSet.from(
      reqs.keys.toVector
        .flatMap(txsOf(reqs, _))
        .flatMap(_.jobs.toSortedMap.values.flatMap(_.offsets.toSortedSet))
    )

  test("single missing body with one offering peer issues one request") {
    val reqs = scenario.withMissingBody(point(1, 'a'), 1024).offersBody(peerA, point(1, 'a')).run
    assertEquals(bodiesOf(reqs, peerA), Vector(point(1, 'a') -> size(1024)))
  }

  test("no request when no peer offers the body") {
    val reqs = scenario.withMissingBody(point(1, 'a'), 1024).offersBody(peerA, point(1, 'b')).run
    assertEquals(reqs.keySet, Set.empty[Pid])
  }

  test("a peer already asked for a body is not asked again") {
    val reqs = scenario
      .withMissingBody(point(1, 'a'), 1024)
      .alreadyRequestedEbFrom(point(1, 'a'), peerA)
      .offersBody(peerA, point(1, 'a'))
      .offersBody(peerB, point(1, 'a'))
      .run
    assertEquals(reqs.keySet, Set(peerB))
  }

  test("both offering peers are selected (no per-EB cap)") {
    val reqs = scenario
      .withMissingBody(point(1, 'a'), 1024)
      .offersBody(peerA, point(1, 'a'))
      .offersBody(peerB, point(1, 'a'))
      .run
    assertEquals(reqs.size, 2)
  }

  test("per-peer byte budget exhausted skips that peer") {
    val reqs = scenario
      .withMissingBody(point(1, 'a'), 1024)
      .withRequestedBytesPerPeer(peerA, env.maxRequestedBytesSizePerPeer + size(1))
      .offersBody(peerA, point(1, 'a'))
      .offersBody(peerB, point(1, 'a'))
      .run
    assertEquals(reqs.keySet, Set(peerB))
  }

  test("a request over what remains of the peer's budget is not made, and ends the peer's walk") {
    val cap = env.maxRequestedBytesSizePerPeer
    // both points are in the high tier, walked oldest first: the smaller body offered after the one
    // that does not fit is not asked for either
    def bodiesRequested(used: BytesSize): Vector[EbPoint] =
      bodiesOf(
        scenario
          .withMissingBody(point(1, 'a'), 1024)
          .withMissingBody(point(2, 'b'), 100)
          .withRequestedBytesPerPeer(peerA, used)
          .offersBody(peerA, point(1, 'a'), point(2, 'b'))
          .runAt(2),
        peerA
      ).map(_._1)
    assertEquals(bodiesRequested(cap - size(1024)), Vector(point(1, 'a')))
    assertEquals(bodiesRequested(cap - size(1023)), Vector.empty)
  }

  private val oneMiss: LeiosJobPool = LeiosJobPool
    .of(env.maxJobBytesSize, env.maxJobTxCount, SortedMap(0 -> (txHashOf(0), size(100))))

  test("a peer offering both halves is asked for the body until it is held, and then the closure") {
    val p = point(1, 'a')
    val offers = offer(p, OfferedHalves.BodyAndClosure(size(1024)))
    val first = decide(scenario.withMissingBody(p, 1024).outstanding, offers)
    assertEquals(bodiesOf(first.requests, peerA), Vector(p -> size(1024)))
    val offers1 = left(first, offers)
    // the offer is kept, and not asked for while the request is in flight, nor once the reply
    // arrived and its write has not settled; a body nobody took in is asked for again
    assertEquals(offers1, offers)
    val none = SortedMap.empty[Pid, NonEmptyVector[LeiosFetchRequest]]
    assertEquals(decide(first.outstanding, offers1).requests, none)
    val arrived = LeiosFetchLogic.refundEbRequest(peerA, p, size(1024), first.outstanding)
    val writing = LocalWrites.none.claimed(LocalWrites.works(Vector(Work.Body(p))))._1
    assertEquals(decide(arrived, offers1, writes = writing).requests, none)
    assertEquals(decide(arrived, offers1).requests, first.requests)
    val third = decide(arrived.acquireEbBody(p, oneMiss), offers1)
    assertEquals(requestedOffsets(third.requests), SortedSet(0))
  }

  test("a closure offered between a decision and its pruning is still asked for") {
    val p = point(1, 'a')
    val missing = scenario.withMissingBody(p, 1024).outstanding
    val bodyOffered = offer(p, OfferedHalves.Body(size(1024)))
    def closureRequested(o: LeiosOutstanding[Pid]): SortedSet[Int] =
      val d = decide(o, bodyOffered)
      val merged =
        bodyOffered.map((q, older) => q -> PeerOffer(None, OfferedHalves.Closure).combine(older))
      val held = LeiosFetchLogic
        .refundEbRequest(peerA, p, size(1024), d.outstanding)
        .acquireEbBody(p, oneMiss)
      requestedOffsets(decide(held, left(d, merged)).requests)
    assertEquals(closureRequested(missing), SortedSet(0))
    assertEquals(closureRequested(missing.acquireEbBody(p, oneMiss)), SortedSet(0))
  }

  test("an endorser block the node forged is not fetched, and the whole offer is pruned") {
    val p = point(1, 'a')
    val offers = offer(p, OfferedHalves.BodyAndClosure(size(1024)))
    val (held, _) = scenario
      .withMissingBody(p, 1024)
      .outstanding
      .holdForgedEb(election(1), eb('a'), size(1024), BigInt(0))
    val d = decide(held, offers)
    assertEquals(d.requests, SortedMap.empty[Pid, NonEmptyVector[LeiosFetchRequest]])
    assertEquals(left(d, offers), SortedMap.empty[EbPoint, PeerOffer])
  }

  test("a body rejected as too big is not fetched again at its point, whatever the bounds") {
    val p = point(1, 'a')
    val base = scenario.withMissingBody(p, 1024)
    val reqs = base
      .copy(outstanding = base.outstanding.acquireEbBody(p, LeiosJobPool.empty))
      .offersBody(peerA, p)
      .runAt(
        0,
        _ =>
          Right(
            EbBounds(
              size(1024),
              size(5000),
              xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(-1L)
            )
          )
      )
    assertEquals(reqs.keySet, Set.empty[Pid])
  }

  test("a body beyond the forecast is not requested and its offer is kept for a later pass") {
    val p = point(1, 'a')
    val offers = offer(p, OfferedHalves.Body(size(1024)))
    val beyond =
      decide(scenario.withMissingBody(p, 1024).outstanding, offers, forecast = _ => Left(()))
    assertEquals(beyond.requests, SortedMap.empty[Pid, NonEmptyVector[LeiosFetchRequest]])
    assert(!beyond.prunes.contains(peerA))
    assertEquals(
      bodiesOf(decide(beyond.outstanding, left(beyond, offers)).requests, peerA),
      Vector(p -> size(1024))
    )
  }

  test("a body request carries the bounds of its own slot, or those its offer brought") {
    val p = point(3, 'a')
    val o = scenario.withMissingBody(p, 50).outstanding
    def asked(brought: Option[EbBounds], forecast: Word64 => Either[Unit, EbBounds]) =
      val halves = OfferedHalves.Body(size(50))
      decide(o, SortedMap(p -> PeerOffer(brought, halves)), forecast = forecast).requests
        .get(peerA)
        .map(_.toVector)
    val ofSlot3 =
      EbBounds(size(51), size(9), xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(52L))
    assertEquals(
      asked(None, at => Either.cond(at == slot(3), ofSlot3, ())),
      Some(Vector(LeiosFetchRequest.Block(p, size(50), ofSlot3)))
    )
    val brought =
      EbBounds(size(73), size(11), xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(74L))
    assertEquals(
      asked(Some(brought), _ => Left(())),
      Some(Vector(LeiosFetchRequest.Block(p, size(50), brought)))
    )
  }

  test("one endorser block at two slots is fetched at each") {
    val (early, late) = (point(3, 'a'), point(7, 'a'))
    val o = announced(announced(empty, early), late).acquireEbBody(early, LeiosJobPool.empty)
    val offers = offer(early, OfferedHalves.BodyAndClosure(size(50))) ++
      offer(late, OfferedHalves.BodyAndClosure(size(50)))
    val d = decide(o, offers)
    assertEquals(bodiesOf(d.requests, peerA), Vector(late -> size(50)))
    // the point held leaves the other's state alone
    assertEquals(o.ebState.get(late).map(_.fetch), Some(EbFetchState.NoBody))
    assertEquals(left(d, offers), offer(late, OfferedHalves.BodyAndClosure(size(50))))
  }

  test("an offer of a point no election focuses is skipped, not pruned") {
    val p = point(3, 'a')
    // tracked, and its endorser block is fetched, but by an election of another slot
    val o = announced(empty.recordReferencedPoint(p, None), point(4, 'a'))
    val d = decide(o, offer(p, OfferedHalves.Body(size(5))))
    assertEquals(d.requests, SortedMap.empty[Pid, NonEmptyVector[LeiosFetchRequest]])
    assertEquals(d.prunes, SortedMap.empty[Pid, NonEmptyMap[EbPoint, OfferPrune]])
  }

  /** Offers of one endorser block at `slots`, the payload the slot: a certified focus at the slots
    * of `certified`, an announced one at the others.
    */
  private def ranked(certified: Set[Long], slots: Long*): Vector[(EbPoint, ElectionFocus, Long)] =
    slots.toVector.map { a =>
      val p = point(a, 'x')
      val focus =
        if certified(a) then ElectionFocus.Certified(p.hash) else ElectionFocus.Announced(p.hash)
      (p, focus, a)
    }

  test("consensus voting tiers precede freshest stale work") {
    val offers = ranked(Set.empty, 0, 105, 90, 50, 100, 89, 101, 95)
    assertEquals(
      LeiosFetchLogic.priorityTiers(horizon(100), offers),
      (Vector.empty[Long], Vector[Long](90, 95, 100, 101, 105), Vector[Long](89, 50, 0))
    )
    // with the horizon unknown, everything is worth voting on, oldest first
    assertEquals(
      LeiosFetchLogic.priorityTiers(None, offers),
      (Vector.empty[Long], Vector[Long](0, 50, 89, 90, 95, 100, 101, 105), Vector.empty[Long])
    )
  }

  test("certified points precede both other tiers, oldest first") {
    assertEquals(
      LeiosFetchLogic
        .priorityTiers(
          horizon(100),
          ranked(Set(100, 0, 95), 0, 105, 90, 50, 100, 89, 101, 95)
        ),
      (Vector[Long](0, 95, 100), Vector[Long](90, 101, 105), Vector[Long](89, 50))
    )
  }

  test("certified points precede other points while syncing") {
    assertEquals(
      LeiosFetchLogic.priorityTiers(None, ranked(Set(50, 95), 100, 95, 90, 50, 0)),
      (Vector[Long](50, 95), Vector[Long](0, 90, 100), Vector.empty[Long])
    )
  }

  test("priority window arithmetic does not wrap at the maximum slot") {
    val last = Word64.fromUnsigned(-1L)
    assertEquals(
      LeiosFetchLogic.priorityTiers(
        Some(LeiosVotingHorizon(last, last)),
        Vector((EbPoint(last, eb('x')), ElectionFocus.Announced(eb('x')), ()))
      ),
      (Vector.empty[Unit], Vector(()), Vector.empty[Unit])
    )
  }

  test("a peer is asked for what a certificate names first, then by age within the window") {
    val (stale, old, fresh) = (point(5, 'a'), point(95, 'b'), point(99, 'c'))
    val listed = Vector(stale, old, fresh).foldLeft(empty)(announced)
    val offers = Vector(stale, old, fresh)
      .map(_ -> PeerOffer(None, OfferedHalves.Body(size(1024))))
      .to(SortedMap)
    def asked(
        o: LeiosOutstanding[Pid],
        h: Option[LeiosVotingHorizon],
        budget: Long = env.maxRequestedBytesSizePerPeer.toLong
    ): Vector[EbPoint] =
      val within = env.copy(maxRequestedBytesSizePerPeer = size(budget))
      bodiesOf(
        LeiosFetchLogic
          .iteration(
            within,
            anyBounds,
            h,
            SortedMap(peerA -> offers),
            Map.empty,
            o,
            LocalWrites.none
          )
          .requests,
        peerA
      ).map(_._1)
    assertEquals(asked(listed, horizon(100)), Vector(old, fresh, stale))
    // certified, though it is too old to vote on: it is the one request a small budget holds
    val recovering = listed.focusCertifiedEb(election(5), eb('a'))
    assertEquals(asked(recovering, horizon(100)), Vector(stale, old, fresh))
    assertEquals(asked(recovering, horizon(100), budget = 1500), Vector(stale))
    // the same for a certified endorser block of the window, also while the horizon is unknown
    val certified = listed.focusCertifiedEb(election(99), eb('c'))
    assertEquals(asked(certified, horizon(100)), Vector(fresh, old, stale))
    assertEquals(asked(certified, None), Vector(fresh, stale, old))
    assertEquals(asked(certified, None, budget = 1500), Vector(fresh))
  }

  test("offers of one slot keep their order in every tier, and the peer's are by point") {
    def at(s: Long, c: Char, certified: Boolean): (EbPoint, ElectionFocus, Char) =
      val focus =
        if certified then ElectionFocus.Certified(eb(c)) else ElectionFocus.Announced(eb(c))
      (point(s, c), focus, c)
    val offers = Vector(
      at(5, 'f', certified = false),
      at(5, 'e', certified = false),
      at(95, 'd', certified = false),
      at(95, 'c', certified = false),
      at(7, 'b', certified = true),
      at(7, 'a', certified = true)
    )
    assertEquals(
      LeiosFetchLogic.priorityTiers(horizon(100), offers),
      (Vector('b', 'a'), Vector('d', 'c'), Vector('f', 'e'))
    )
    // two elections of a stale slot: the lower hash first, though the map given runs backwards
    val (lower, higher) = (point(5, 'a'), point(5, 'b'))
    val elsewhere = ElId(slot(5), Bytes(Vector.fill[Byte](28)(1)))
    val listed = announced(empty, lower)
      .recordReferencedPoint(higher, None)
      .focusElectionIfUnfocused(elsewhere, higher.hash)
    val backwards = SortedMap(
      lower -> PeerOffer(None, OfferedHalves.Body(size(50))),
      higher -> PeerOffer(None, OfferedHalves.Body(size(50)))
    )(using Ordering[EbPoint].reverse)
    assertEquals(backwards.keys.toVector, Vector(higher, lower))
    assertEquals(
      bodiesOf(decide(listed, backwards, current = 100).requests, peerA).map(_._1),
      Vector(lower, higher)
    )
  }

  // the transactions of the reference's invariant fixtures
  private def txBytesOf(i: Int): Bytes = Bytes((i + 1).toByte +: Vector.fill[Byte](31)(0))
  private def txHashOf(i: Int): LeiosTxHash =
    LeiosTxHash.fromBytes(Blake2b.hash256.hash(txBytesOf(i)))
  private def txSizeOf(i: Int): BytesSize = size(txBytesOf(i).size.toLong)
  private def misses(ids: Seq[Int]): SortedMap[Int, (LeiosTxHash, BytesSize)] =
    SortedMap.from(ids.zipWithIndex.map((i, off) => off -> (txHashOf(i), txSizeOf(i))))
  private def demoPool(ids: Seq[Int]): LeiosJobPool =
    LeiosJobPool.of(env.maxJobBytesSize, env.maxJobTxCount, misses(ids))

  test("a body is held only by a settled write, once, at its own point") {
    val (p, other) = (point(5, 'a'), point(6, 'a'))
    val pool = demoPool(Seq(0, 1))
    val listed = empty.recordReferencedPoint(p, None).recordReferencedPoint(other, None)
    assertEquals(listed.ebState.get(p), Some(EbState(None, EbFetchState.NoBody)))
    val held = listed.acquireEbBody(p, pool)
    assertEquals(held.ebState.get(p), Some(EbState(None, EbFetchState.BodyAcquired(pool))))
    assertEquals(held.ebState.get(other), Some(EbState(None, EbFetchState.NoBody)))
    // a concurrent redundant delivery keeps the pool it found
    assertEquals(held.acquireEbBody(p, LeiosJobPool.empty), held)
    // a point pruned before its write landed is not tracked again
    assertEquals(empty.acquireEbBody(p, pool), empty)
  }

  test("a point is kept until its own slot is below the immutable tip, and never listed again") {
    val (early, late) = (point(5, 'a'), point(8, 'a'))
    val o = announced(announced(empty, early), late)
    assertEquals(o.prunedToImmTip(slot(5)).ebState.keySet, SortedSet(early, late))
    val pruned = o.prunedToImmTip(slot(6))
    assertEquals(pruned.ebState.keySet, SortedSet(late))
    assertEquals(pruned.elFocus.keySet, SortedSet(election(8)))
    assertEquals(pruned.outstandingPrunedSlot, slot(6))
    // the pruning never goes back
    assertEquals(pruned.prunedToImmTip(slot(2)), pruned)
    // no announcement, certificate or forge brings a pruned point back, so no late reply can meet
    // another pool at its point
    val fields = AnnouncementFields(election(5), eb('a'), size(99))
    assertEquals(pruned.announced(fields, None), (pruned, false))
    assertEquals(pruned.focusCertifiedEb(election(5), eb('a')), pruned)
    assertEquals(
      pruned.holdForgedEb(election(5), eb('a'), size(99), BigInt(0)),
      (pruned, Vector.empty)
    )
  }

  test("the first onset recorded for a point is kept") {
    import scala.concurrent.duration.*
    val p = point(5, 'a')
    def onsetOf(onsets: Option[FiniteDuration]*) =
      onsets.foldLeft(empty)(_.recordReferencedPoint(p, _)).ebState.get(p).map(_.onset)
    assertEquals(onsetOf(None), Some(None))
    assertEquals(onsetOf(None, Some(5.seconds)), Some(Some(5.seconds)))
    assertEquals(onsetOf(Some(5.seconds), None), Some(Some(5.seconds)))
    assertEquals(onsetOf(Some(5.seconds), Some(3.seconds)), Some(Some(5.seconds)))
  }

  test("a forged endorser block is held, focused, and emits what its point has not emitted") {
    import scala.concurrent.duration.*
    val p = point(5, 'a')
    val body = LeiosAcquisition.Eb(p, size(99), BigInt(700), AcquiredFrom.Forged)
    val closure = LeiosAcquisition.EbTxs(p)
    def forged(o: LeiosOutstanding[Pid]) =
      o.holdForgedEb(election(5), eb('a'), size(99), BigInt(700))
    def heldWith(onset: Option[FiniteDuration]) =
      Some(EbState(onset, EbFetchState.BodyAcquired(LeiosJobPool.empty)))
    val (fresh, all) = forged(empty)
    assertEquals(all, Vector(body, closure))
    assertEquals(fresh.ebState.get(p), heldWith(None))
    assert(fresh.isFocused(p))
    // announced first: the onset is kept
    val (known, both) = forged(empty.recordReferencedPoint(p, Some(5.seconds)))
    assertEquals((known.ebState.get(p), both), (heldWith(Some(5.seconds)), Vector(body, closure)))
    // a peer's body was held first, with its closure still to fetch
    val (partial, rest) =
      forged(empty.recordReferencedPoint(p, None).acquireEbBody(p, demoPool(Seq(0))))
    assertEquals((partial.ebState.get(p), rest), (heldWith(None), Vector(closure)))
    // already whole: nothing to emit again
    assertEquals(forged(fresh), (fresh, Vector.empty))
    // the same endorser block forged at a later slot is another point, and is emitted there
    val later = point(9, 'a')
    val (_, again) = fresh.holdForgedEb(election(9), eb('a'), size(99), BigInt(700))
    assertEquals(
      again,
      Vector(
        LeiosAcquisition.Eb(later, size(99), BigInt(700), AcquiredFrom.Forged),
        LeiosAcquisition.EbTxs(later)
      )
    )
  }

  test("start-up seeding holds each point the store holds whole, and nothing is fetched there") {
    val points = Vector(point(5, 'a'), point(8, 'a'), point(6, 'b'))
    val o = LeiosOutstanding.initialized[Pid](StdGen.mk(0), points, slot(4))
    assertEquals(
      o.ebState,
      SortedMap.from(
        points.map(_ -> EbState(None, EbFetchState.BodyAcquired(LeiosJobPool.empty)))
      )
    )
    assert(
      o.requestedBytesSizePerPeer.isEmpty && o.requestedEbPeers.isEmpty &&
        o.requestedEbsPerPeer.isEmpty && o.requestedJobsPerPeer.isEmpty
    )
    assertEquals(o.outstandingPrunedSlot, slot(4))
    val focused = points.foldLeft(o)(announced)
    val offers = SortedMap.from(
      points.map(_ -> PeerOffer(None, OfferedHalves.BodyAndClosure(size(99))))
    )
    val d = decide(focused, offers, current = 10)
    assertEquals(d.requests, SortedMap.empty[Pid, NonEmptyVector[LeiosFetchRequest]])
    assertEquals(left(d, offers), SortedMap.empty[EbPoint, PeerOffer])
  }

  test("a big-ledger peer has a larger, but still finite, closure budget") {
    val ids = Vector(0, 1, 2, 3, 4)
    val p = point(10, 'c')
    def run(big: Map[Pid, IsBigLedgerPeer], used: BytesSize): SortedSet[Int] =
      val o = announced(empty, p).acquireEbBody(p, demoPool(ids))
      requestedOffsets(
        LeiosFetchLogic
          .iteration(
            env,
            anyBounds,
            horizon(11),
            SortedMap(peerA -> offer(p, OfferedHalves.Closure)),
            big,
            o.copy(requestedBytesSizePerPeer = SortedMap(peerA -> used)),
            LocalWrites.none
          )
          .requests
      )
    val ordinaryCap = env.maxRequestedBytesSizePerPeer
    val bigCap = env.maxRequestedBytesSizePerBigLedgerPeer
    val big = Map(peerA -> IsBigLedgerPeer.BigLedgerPeer)
    assertEquals(run(Map.empty, ordinaryCap + size(1)), SortedSet.empty[Int])
    assertEquals(run(big, ordinaryCap + size(1)), SortedSet.from(ids))
    assertEquals(run(big, bigCap + size(1)), SortedSet.empty[Int])
  }

  test("job assignment draws within the least-requested bucket, at random, respecting exclusions") {
    // `maxJobTxCount` 1: each transaction is its own job, all at multiplicity 0
    val pool0 = LeiosJobPool.of(size(1000000), 1, misses(0 to 5))
    def pickId(pool: LeiosJobPool, excluded: SortedSet[Int], s: Long): Option[Int] =
      pool.pickLeastRequestedExcept(StdGen.mk(s), excluded).map(_._1.toInt)
    val drawn = (0L to 99L).flatMap(pickId(pool0, SortedSet.empty, _)).toSet
    assert(drawn.sizeIs > 1, "shuffles")
    assert(drawn.subsetOf((0 to 5).toSet))
    assertEquals((0L to 50L).flatMap(pickId(pool0, SortedSet(0, 1, 2, 3, 4), _)).toSet, Set(5))
    val pool1 = pool0
      .pickLeastRequestedExcept(StdGen.mk(0), SortedSet(1, 2, 3, 4, 5))
      .fold(fail("the sole job was not picked"))(_._3)
    val drawn1 = (0L to 50L).flatMap(pickId(pool1, SortedSet.empty, _)).toSet
    assert(!drawn1.contains(0), "the least-requested bucket wins")
    assert(drawn1.sizeIs > 1)
    // every job excluded: nothing, and no draw
    assertEquals(pool0.pickLeastRequestedExcept(StdGen.mk(0), SortedSet.from(0 to 5)), None)
  }

  test("the jobs drawn are the reference's: its StdGen's uniform index into the ascending bucket") {
    // The orders `Picks.hs` (scripts/oracle/leios-stdgen) printed on 2026-11-21 with the Leios
    // build's `random-1.3.1-126384cd` (GHC 9.10.3, the Leios reference image). The program is a
    // transcription of the draw loop of `pickLeastRequestedJobExcept` and `pickJobs`, not the
    // reference's functions: one bucket of ids, `uniformR (0, size - 1)` of the generator the last
    // draw returned picking the id at that index of the ascending list, and that id then excluded.
    def order(seed: Long, n: Int): Vector[Int] =
      LeiosFetchLogic
        .pickJobs(
          StdGen.mk(seed),
          SortedSet.empty,
          LeiosJobPool.of(size(1000000), 1, misses(0 until n)),
          Long.MaxValue
        )
        ._1
        .map(_._1.toInt)
    assertEquals(order(0, 6), Vector(0, 1, 2, 5, 3, 4))
    assertEquals(order(4, 6), Vector(5, 3, 4, 1, 2, 0))
    assertEquals(order(7, 10), Vector(3, 0, 4, 5, 7, 8, 6, 9, 2, 1))
    // the budget: each job is 32 bytes, so a fourth does not fit in 96, and its draw is undone
    val (picked, undone, gen, stopped) =
      LeiosFetchLogic.pickJobs(
        StdGen.mk(4),
        SortedSet.empty,
        LeiosJobPool.of(size(1000000), 1, misses(0 to 5)),
        96L
      )
    assertEquals(picked.map(_._1.toInt), Vector(5, 3, 4))
    assertEquals(stopped, LeiosFetchLogic.PickingStopped.OverBudget)
    assertEquals(undone.jobs.filter(_._2.multiplicity > 0).keySet, SortedSet(3, 4, 5))
    assertEquals(
      undone.pickLeastRequestedExcept(gen, SortedSet(3, 4, 5)).map(_._1.toInt),
      Some(1)
    )
    val (_, rest, _, done) =
      LeiosFetchLogic.pickJobs(
        StdGen.mk(0),
        SortedSet.empty,
        LeiosJobPool.of(size(1000000), 1, misses(0 to 5)),
        Long.MaxValue
      )
    assertEquals(done, LeiosFetchLogic.PickingStopped.Exhausted)
    assertEquals(rest.jobs.values.map(_.multiplicity).toSet, Set(1))
  }

  test("only the announcement that takes an election's focus is tracked") {
    val el = election(5)
    val (o1, woke1) = empty.announced(AnnouncementFields(el, eb('a'), size(99)), None)
    val (o2, woke2) = o1.announced(AnnouncementFields(el, eb('b'), size(99)), None)
    assertEquals(o2.ebState.keySet, SortedSet(point(5, 'a')))
    assertEquals(o2.elFocus.get(el), Some(ElectionFocus.Announced(eb('a'))))
    assert(woke1 && !woke2)
  }

  test("a certificate moves its election's focus and lists its endorser block, unless too old") {
    val (pA, pB) = (point(10, 'a'), point(10, 'b'))
    val listed = announced(empty, pA).focusElectionIfUnfocused(election(10), eb('b'))
    val certified = listed.focusCertifiedEb(election(10), eb('b'))
    assertEquals(listed.elFocus.get(election(10)), Some(ElectionFocus.Announced(eb('a'))))
    assertEquals(certified.elFocus.get(election(10)), Some(ElectionFocus.Certified(eb('b'))))
    assertEquals(certified.ebState.get(pB), Some(EbState(None, EbFetchState.NoBody)))
    // a peer offering both is asked for the certified one only, and both offers are kept
    val body = OfferedHalves.Body(size(1024))
    val d = decide(certified, offer(pA, body) ++ offer(pB, body), current = 11)
    assertEquals(bodiesOf(d.requests, peerA).map(_._1), Vector(pB))
    assert(!d.prunes.contains(peerA))
    // older than what has been pruned: nothing changes
    val pruned = LeiosOutstanding.empty[Pid](StdGen.mk(0), slot(20))
    assertEquals(pruned.focusCertifiedEb(election(10), eb('a')), pruned)
    // nor does its first endorser block's certificate bring back an election pruned meanwhile
    val retired = certified.prunedToImmTip(slot(11))
    assertEquals(
      retired.focusCertifiedEb(election(10), eb('a')).elFocus,
      SortedMap.empty[ElId, ElectionFocus]
    )
  }

  test("the latest certificate of an election has its focus, and the one before keeps its state") {
    val (pA, pB) = (point(10, 'a'), point(10, 'b'))
    val pool = demoPool(Seq(0))
    val first = empty.focusCertifiedEb(election(10), eb('a')).acquireEbBody(pA, pool)
    val second = first.focusCertifiedEb(election(10), eb('b'))
    assertEquals(first.pointFocus(pA), Some(ElectionFocus.Certified(eb('a'))))
    assertEquals(second.elFocus.get(election(10)), Some(ElectionFocus.Certified(eb('b'))))
    assertEquals(second.pointFocus(pA), None)
    assertEquals(second.ebState.get(pA), Some(EbState(None, EbFetchState.BodyAcquired(pool))))
    assertEquals(second.ebState.get(pB), Some(EbState(None, EbFetchState.NoBody)))
  }

  test("a certified closure takes the last of a peer's budget before an announced body") {
    val (stale, fresh) = (point(5, 'a'), point(99, 'b'))
    val o = announced(empty.focusCertifiedEb(election(5), eb('a')), fresh)
      .acquireEbBody(stale, demoPool(Seq(0)))
    val offers = offer(stale, OfferedHalves.Closure) ++ offer(fresh, OfferedHalves.Body(size(16)))
    // room for the job's 32 bytes or the body's 16, not for both
    def asked(o: LeiosOutstanding[Pid]): LeiosFetchDecision[Pid] =
      LeiosFetchLogic.iteration(
        env.copy(maxRequestedBytesSizePerPeer = size(40)),
        anyBounds,
        horizon(100),
        SortedMap(peerA -> offers),
        Map.empty,
        o,
        LocalWrites.none
      )
    val first = asked(o)
    val requests = first.requests.get(peerA).toVector.flatMap(_.toVector)
    assertEquals(
      requests.map {
        case LeiosFetchRequest.Block(p, _, _)    => p -> Vector.empty[Int]
        case LeiosFetchRequest.BlockTxs(p, jobs) => p -> jobs.toSortedMap.keys.toVector
      },
      Vector(stale -> Vector(0))
    )
    // the job done and its bytes returned, the announced body is asked for
    val done = txsOf(first.requests, peerA).foldLeft(first.outstanding)((acc, r) =>
      LeiosFetchLogic.completeTxRequest(
        peerA,
        r,
        LeiosFetchLogic.refundTxRequest(peerA, txSizeOf(0), acc)
      )
    )
    val next = asked(done)
    assertEquals(bodiesOf(next.requests, peerA), Vector(fresh -> size(16)))
    assertEquals(txsOf(next.requests, peerA), Vector.empty[LeiosFetchRequest.BlockTxs])
  }

  test("certified points are pruned and cannot be reintroduced by an old certificate") {
    val pruned = empty
      .focusCertifiedEb(election(20), eb('b'))
      .focusCertifiedEb(election(10), eb('a'))
      .prunedToImmTip(slot(20))
    assertEquals(
      pruned.elFocus,
      SortedMap[ElId, ElectionFocus](election(20) -> ElectionFocus.Certified(eb('b')))
    )
    assertEquals(pruned.focusCertifiedEb(election(10), eb('a')).elFocus, pruned.elFocus)
  }

  test("a certificate promotes the same focused hash without disturbing acquisition") {
    val p = point(10, 'a')
    val held = announced(empty, p).acquireEbBody(p, demoPool(Seq(0)))
    val certified = held.focusCertifiedEb(election(10), eb('a'))
    assertEquals(held.pointFocus(p), Some(ElectionFocus.Announced(eb('a'))))
    assertEquals(certified.pointFocus(p), Some(ElectionFocus.Certified(eb('a'))))
    assertEquals(certified.ebState, held.ebState)
    // a later announcement cannot demote the certified focus, of this endorser block or another
    assertEquals(certified.focusElectionIfUnfocused(election(10), eb('b')), certified)
    for c <- List('a', 'b') do
      val later = AnnouncementFields(election(10), eb(c), size(99))
      assertEquals(certified.announced(later, None), (certified, false))
    // nor does the node's own forge of it
    assertEquals(
      certified.holdForgedEb(election(10), eb('a'), size(99), BigInt(0))._1.pointFocus(p),
      Some(ElectionFocus.Certified(eb('a')))
    )
  }

  test("certification wins over an announced match in either election order") {
    val (announcedA, certifiedA) =
      (ElectionFocus.Announced(eb('a')), ElectionFocus.Certified(eb('a')))
    for focuses <- List(List(announcedA, certifiedA), List(certifiedA, announcedA)) do
      val o = focuses.zipWithIndex.foldLeft(empty) { case (acc, (focus, n)) =>
        acc.focusElection(ElId(slot(10), Bytes(Vector.fill[Byte](28)(n.toByte))), focus)
      }
      assertEquals(o.pointFocus(point(10, 'a')), Some(certifiedA))
  }

  test("certification of another hash or slot does not certify this point") {
    val o = empty
      .focusElection(election(9), ElectionFocus.Certified(eb('a')))
      .focusElection(election(10), ElectionFocus.Announced(eb('a')))
      .focusElection(
        ElId(slot(10), Bytes(Vector.fill[Byte](28)(1))),
        ElectionFocus.Certified(eb('b'))
      )
      .focusElection(election(11), ElectionFocus.Certified(eb('a')))
    assertEquals(o.pointFocus(point(10, 'a')), Some(ElectionFocus.Announced(eb('a'))))
    assertEquals(o.pointFocus(point(10, 'c')), None)
  }

  test("a certificate leaves a body we already hold held") {
    val p = point(7, 'a')
    val held = empty.recordReferencedPoint(p, None).acquireEbBody(p, demoPool(Seq(0)))
    assertEquals(held.focusCertifiedEb(election(7), eb('a')).ebState, held.ebState)
  }

  test("a point is focused by an election of its own slot only, whichever pool's it is") {
    val o = empty
      .focusElection(
        ElId(slot(5), Bytes(Vector.fill[Byte](28)(1))),
        ElectionFocus.Announced(eb('a'))
      )
      .focusElection(
        ElId(slot(5), Bytes(Vector.fill[Byte](28)(-1))),
        ElectionFocus.Announced(eb('b'))
      )
      .focusElection(
        ElId(slot(6), Bytes(Vector.fill[Byte](28)(1))),
        ElectionFocus.Announced(eb('c'))
      )
    assert(o.isFocused(point(5, 'a')) && o.isFocused(point(5, 'b')) && o.isFocused(point(6, 'c')))
    assert(
      !o.isFocused(point(6, 'a')) && !o.isFocused(point(5, 'c')) && !o.isFocused(point(4, 'a'))
    )
  }

  test("jobs partition the misses greedily by count and bytes") {
    // 32-byte transactions, at most 64 bytes or 3 transactions a job
    val byBytes = LeiosJobPool.of(size(64), 3, misses(0 to 4))
    assertEquals(
      byBytes.jobs.values.map(_.job.offsets.toSortedSet.toVector).toVector,
      Vector(Vector(0, 1), Vector(2, 3), Vector(4))
    )
    val byCount = LeiosJobPool.of(size(1000), 2, misses(0 to 4))
    assertEquals(
      byCount.jobs.values.map(_.job.bytes).toVector,
      Vector(size(64), size(64), size(32))
    )
    // the commitment covers the hashes and the sizes in offset order
    assertEquals(
      byCount.lookup(LeiosJobId(0)).map(_.commitment),
      Some(JobCommitment.of(Vector(txHashOf(0) -> size(32), txHashOf(1) -> size(32))))
    )
    // an oversized transaction forms a job of its own
    assertEquals(LeiosJobPool.of(size(10), 5, misses(0 to 1)).jobs.size, 2)
    assert(LeiosJobPool.of(size(10), 5, SortedMap.empty).isEmpty)
  }

  test("jobs partition the misses in ascending offset order, whatever the map's own order") {
    // three 30 KiB transactions and 64 KiB jobs: {0, 1} and {2}, as `IntMap.toAscList` walks them
    val big = SortedMap.from((0 to 2).map(off => off -> (txHashOf(off), size(30L * 1024L))))
    val descending = SortedMap.from(big)(using Ordering.Int.reverse)
    val ascendingPool = LeiosJobPool.of(env.maxJobBytesSize, env.maxJobTxCount, big)
    val descendingPool = LeiosJobPool.of(env.maxJobBytesSize, env.maxJobTxCount, descending)
    assertEquals(descendingPool, ascendingPool)
    assertEquals(
      descendingPool.jobs.values.map(_.job.offsets.toSortedSet.toVector).toVector,
      Vector(Vector(0, 1), Vector(2))
    )
    // a correct answer to the job is ingested
    val job = descendingPool.lookup(LeiosJobId(0)).fold(fail("no job"))(identity)
    val sized = SortedMap(0 -> txBytesOf(0), 1 -> txBytesOf(1))
    val small =
      LeiosJobPool.of(size(1000), 10, SortedMap.from(misses(0 to 1))(using Ordering.Int.reverse))
    val smallJob = small.lookup(LeiosJobId(0)).fold(fail("no job"))(identity)
    assertEquals(
      LeiosFetchLogic.checkJobCommitment(sized, LeiosJobId(0), smallJob).map(_.map(_._1)),
      Right(Vector(0, 1))
    )
    assertEquals(
      job.commitment,
      JobCommitment.of(Vector(0, 1).map(i => txHashOf(i) -> size(30L * 1024L)))
    )
  }

  test("a job's commitment hashes each hash followed by its size in four big-endian bytes") {
    val bytes = txHashOf(0).bytes ++ Bytes(Vector[Byte](0, 0, 1, 2)) ++
      txHashOf(1).bytes ++ Bytes(Vector[Byte](-1, -2, -3, -4))
    val sizes = Vector(txHashOf(0) -> size(0x102), txHashOf(1) -> size(0xfffefdfcL))
    assertEquals(JobCommitment.of(sizes).bytes, Blake2b.hash256.hash(bytes))
  }

  test(
    "the decision walks offers in point order and peers in their order, whatever the maps' own"
  ) {
    // a budget that one body request of 600 bytes exhausts: only the first point walked is asked for
    val tight = env.copy(maxRequestedBytesSizePerPeer = size(600))
    val points = Vector(95L, 100L, 90L).map(s => point(s, ('a' + s % 26).toChar))
    val o = points.foldLeft(empty)(announced)
    val body = PeerOffer(None, OfferedHalves.Body(size(600)))
    def offersIn(ordering: Ordering[EbPoint]) =
      SortedMap.from(points.map(_ -> body))(using ordering)
    def run(peerOrdering: Ordering[Pid], pointOrdering: Ordering[EbPoint]) =
      LeiosFetchLogic
        .iteration(
          tight,
          anyBounds,
          horizon(100),
          SortedMap.from(Vector(peerA, peerB).map(_ -> offersIn(pointOrdering)))(using
            peerOrdering
          ),
          Map.empty,
          o,
          LocalWrites.none
        )
        .requests
    val reference = run(Ordering.Int, ebPointOrdering)
    // the freshest window oldest first: slot 90 is walked first, for both peers
    assertEquals(
      Vector(peerA, peerB).map(bodiesOf(reference, _).map(_._1)),
      Vector(Vector(points(2)), Vector(points(2)))
    )
    assertEquals(run(Ordering.Int.reverse, ebPointOrdering.reverse), reference)
    assertEquals(run(Ordering.Int, ebPointOrdering.reverse), reference)
  }

  test("the peers draw their closure jobs in their order, whatever the offerings map's own") {
    // one job per 32-byte transaction, and a budget of one job: the generator's first draw goes to
    // the peer walked first, as the reference's fold over `Map (PeerId pid)` walks them
    val p = point(10, 'c')
    val o = announced(empty, p).acquireEbBody(p, LeiosJobPool.of(size(1000), 1, misses(0 to 5)))
    val closure = offer(p, OfferedHalves.Closure)
    def run(peerOrdering: Ordering[Pid]) =
      LeiosFetchLogic
        .iteration(
          env.copy(maxRequestedBytesSizePerPeer = size(32)),
          anyBounds,
          horizon(11),
          SortedMap.from(Vector(peerA, peerB).map(_ -> closure))(using peerOrdering),
          Map.empty,
          o,
          LocalWrites.none
        )
        .requests
        .map((peer, reqs) =>
          peer -> reqs.toVector.collect { case LeiosFetchRequest.BlockTxs(_, jobs) =>
            jobs.keys.toSortedSet.toVector
          }
        )
    val reference = run(Ordering.Int)
    assertEquals(run(Ordering.Int.reverse), reference)
    // the draws are the reference's: `uniformR (0, 5)` of `mkStdGen 0` is 0, then `uniformR (0, 4)`
    // of the generator it returns picks among ids 1 to 5 (StdGenSuite, the Picks.hs order 0, 1)
    assertEquals(reference.get(peerA), Some(Vector(Vector(0))))
    assertEquals(reference.get(peerB), Some(Vector(Vector(1))))
  }

  test("requests are cut at the request bound, a job never split") {
    val pool = LeiosJobPool.of(size(64), 2, misses(0 to 5))
    val picked =
      NonEmptyVector.fromVectorUnsafe(pool.jobs.toVector.map((i, st) => LeiosJobId(i) -> st.job))
    val small = env.copy(maxRequestBytesSize = size(130))
    val reqs = LeiosFetchLogic.batchTxsRequests(small, point(1, 'a'), picked)
    assertEquals(
      reqs.collect { case LeiosFetchRequest.BlockTxs(p, jobs) =>
        (p, jobs.keys.toSortedSet.toVector)
      },
      Vector(point(1, 'a') -> Vector(0, 1), point(1, 'a') -> Vector(2))
    )
  }

  test("popLeftmostOffset as the reference's examples") {
    def all(w: Long) = Vector.unfold(w)(LeiosFetchLogic.popLeftmostOffset)
    assertEquals(all(0L), Vector.empty)
    assertEquals(all(1L), Vector(63))
    assertEquals(all(1L << 34), Vector(29))
    assertEquals(all(Long.MinValue | (1L << 62) | 8L), Vector(0, 1, 60))
  }

  property("bitmapOffsets inverts offsetsToBitmap") {
    Prop.forAll(Gen.containerOf[Set, Int](Gen.choose(0, 17141))) { offsets =>
      val sorted = SortedSet.from(offsets)
      val bitmaps = LeiosFetchLogic.offsetsToBitmap(sorted)
      LeiosFetchLogic.bitmapOffsets(bitmaps) == sorted.toVector &&
      bitmaps.map(_._1) == bitmaps.map(_._1).sorted.distinct &&
      bitmaps.forall(_._2 != 0L)
    }
  }

  /** The point held with one job per transaction of `ids`, and the decision's transactions requests
    * to `peerA` for it, with the state after the decision.
    */
  private def heldAndAsked(
      p: EbPoint,
      ids: Seq[Int]
  ): (LeiosOutstanding[Pid], Vector[LeiosFetchRequest.BlockTxs]) =
    val held = announced(empty, p).acquireEbBody(p, LeiosJobPool.of(size(64), 1, misses(ids)))
    val d = decide(held, offer(p, OfferedHalves.Closure))
    (d.outstanding, txsOf(d.requests, peerA))

  private def poolAt(o: LeiosOutstanding[Pid], p: EbPoint): Option[LeiosJobPool] =
    o.ebState.get(p).map(_.fetch).collect { case EbFetchState.BodyAcquired(jobs) => jobs }

  test("a removed peer's budget, body requests and jobs are released") {
    val (p, z) = (point(10, 'c'), point(10, 'z'))
    val (asked, _) = heldAndAsked(p, 0 to 4)
    val o = asked.copy(
      requestedEbPeers = SortedMap(z -> NonEmptySet.of(peerA, peerB)),
      requestedEbsPerPeer = SortedMap(peerA -> NonEmptySet.one(z), peerB -> NonEmptySet.one(z))
    )
    assertEquals(
      o.requestedJobsPerPeer.get(peerA),
      Some(SortedMap(p -> NonEmptySet.of(0, 1, 2, 3, 4)))
    )
    val removed = LeiosFetchLogic.removePeer(peerA, o)
    assertEquals(removed.requestedBytesSizePerPeer.get(peerA), None)
    assertEquals(removed.requestedJobsPerPeer.get(peerA), None)
    assertEquals(removed.requestedEbPeers, SortedMap(z -> NonEmptySet.one(peerB)))
    assertEquals(removed.requestedEbsPerPeer, SortedMap(peerB -> NonEmptySet.one(z)))
    assertEquals(poolAt(removed, p).map(_.jobs.values.map(_.multiplicity).toSet), Some(Set(0)))
  }

  test("a refund is made once: a peer refunded in bulk is not refunded again") {
    val p = point(1, 'a')
    val o = empty.copy(
      requestedBytesSizePerPeer = SortedMap(peerA -> size(100)),
      requestedEbPeers = SortedMap(p -> NonEmptySet.one(peerA)),
      requestedEbsPerPeer = SortedMap(peerA -> NonEmptySet.one(p))
    )
    val once = LeiosFetchLogic.refundEbRequest(peerA, p, size(100), o)
    assertEquals(once, empty)
    assertEquals(LeiosFetchLogic.refundEbRequest(peerA, p, size(100), once), once)
    val partial = LeiosFetchLogic.refundTxRequest(peerA, size(40), o)
    assertEquals(partial.requestedBytesSizePerPeer.get(peerA), Some(size(60)))
    assertEquals(LeiosFetchLogic.refundTxRequest(peerB, size(40), o), o)
  }

  test("completed jobs leave the pool for every peer and the peer's jobs in flight") {
    val p = point(10, 'c')
    val (asked, requests) = heldAndAsked(p, 0 to 2)
    assertEquals(requests.size, 1)
    val done =
      requests.foldLeft(asked)((acc, r) => LeiosFetchLogic.completeTxRequest(peerA, r, acc))
    assertEquals(done.requestedJobsPerPeer.get(peerA), None)
    assert(poolAt(done, p).exists(_.isEmpty))
    // with nothing left to fetch the whole offer is pruned
    val offers = offer(p, OfferedHalves.Closure)
    val again = decide(done, offers)
    assertEquals(again.requests, SortedMap.empty[Pid, NonEmptyVector[LeiosFetchRequest]])
    assertEquals(left(again, offers), SortedMap.empty[EbPoint, PeerOffer])
  }

  test("an answer's pending jobs are those of its own point still in the pool") {
    val p = point(10, 'c')
    val (asked, requests) = heldAndAsked(p, 0 to 1)
    val req = requests.headOption.getOrElse(fail("no request"))
    assertEquals(LeiosFetchLogic.pendingJobs(req, asked), req.jobs.toSortedMap)
    // another peer's answer retired job 0 already
    val job0 = req.copy(jobs = NonEmptyMap.one(0, req.jobs(0).getOrElse(fail("no job 0"))))
    val oneDone = LeiosFetchLogic.completeTxRequest(peerB, job0, asked)
    assertEquals(LeiosFetchLogic.pendingJobs(req, oneDone).keySet, Set(1))
    // an answer of the same endorser block at another slot has none
    assertEquals(
      LeiosFetchLogic.pendingJobs(req.copy(point = point(11, 'c')), asked),
      SortedMap.empty[Int, LeiosJob]
    )
    assertEquals(
      LeiosFetchLogic.pendingJobs(req, asked.prunedToImmTip(slot(11))),
      SortedMap.empty[Int, LeiosJob]
    )
  }

  test("an answer is checked for its count, and against each job's size and commitment") {
    val id = LeiosJobId(0)
    val pool = LeiosJobPool.of(size(1000), 10, misses(0 to 2))
    val job = pool.lookup(id).fold(fail("no job"))(identity)
    val req: LeiosFetchRequest.BlockTxs =
      LeiosFetchRequest.BlockTxs(point(1, 'a'), NonEmptyMap.one(0, job))
    val txs = Vector(0, 1, 2).map(txBytesOf)
    val good = SortedMap.from(txs.zipWithIndex.map(_.swap))
    assertEquals(LeiosFetchLogic.alignedReply(req, txs), Right(good))
    assertEquals(
      LeiosFetchLogic.alignedReply(req, txs.init),
      Left(LeiosTxsReplyFault.WrongCount(3, 2))
    )
    assertEquals(LeiosFetchLogic.checkJobSize(good, id, job), Right(()))
    assertEquals(
      LeiosFetchLogic.checkJobCommitment(good, id, job).map(_.map(_._1)),
      Right(Vector(0, 1, 2))
    )
    assertEquals(
      LeiosFetchLogic
        .checkJobSize(good.updated(2, txBytesOf(2) ++ Bytes(Vector[Byte](0))), id, job),
      Left(LeiosTxsReplyFault.JobByteSizeMismatch(id))
    )
    // the right sizes, the wrong transaction
    assertEquals(
      LeiosFetchLogic.checkJobCommitment(good.updated(2, txBytesOf(7)), id, job),
      Left(LeiosTxsReplyFault.JobCommitmentMismatch(id))
    )
    // the right transactions, at a size the body does not declare: the total agrees, not the sizes
    val declared = misses(0 to 1)
      .updated(0, (txHashOf(0), size(31)))
      .updated(1, (txHashOf(1), size(33)))
    val odd = LeiosJobPool.of(size(1000), 10, declared).lookup(id).fold(fail("no job"))(identity)
    assertEquals(LeiosFetchLogic.checkJobSize(good, id, odd), Right(()))
    assertEquals(
      LeiosFetchLogic.checkJobCommitment(good, id, odd),
      Left(LeiosTxsReplyFault.JobCommitmentMismatch(id))
    )
  }

  test("endorser-block hashes order as the reference's PackedBytes 32") {
    // `Order.hs` (scripts/oracle/leios-stdgen) printed [GT, LT, LT, LT] for these four pairs with
    // the `cardano-crypto-class-2.6.0.0` unit of the Leios reference image on 2026-11-21. The pairs
    // separate the unsigned lexicographic order from the signed order and the word-reversed order.
    def h(bytes: Int*): EbHash = EbHash.fromBytes(Bytes(bytes.map(_.toByte).toVector))
    val a = h(0x80 +: Seq.fill(31)(0)*)
    val b = h(0x7f +: Seq.fill(31)(0xff)*)
    val c = h(Seq.fill(31)(0) :+ 0xff*)
    val d = h(Seq.fill(30)(0) ++ Seq(1, 0)*)
    val e = h(Seq.fill(8)(0) ++ Seq(0x80) ++ Seq.fill(23)(0)*)
    val f = h(Seq.fill(7)(0) ++ Seq(1) ++ Seq.fill(24)(0)*)
    val order = LeiosOrders.ebHashOrder
    assertEquals(
      Vector(order.compare(a, b), order.compare(c, d), order.compare(e, f), order.compare(b, a))
        .map(_.sign),
      Vector(1, -1, -1, -1)
    )
  }

  test("offers combine field by field, the newer size winning") {
    import OfferedHalves.*
    val (one, two) = (size(1), size(2))
    val cases = Vector(
      (Body(two), Body(one), Body(two)),
      (Body(two), Closure, BodyAndClosure(two)),
      (Body(two), BodyAndClosure(one), BodyAndClosure(two)),
      (Closure, Body(one), BodyAndClosure(one)),
      (Closure, Closure, Closure),
      (Closure, BodyAndClosure(one), BodyAndClosure(one)),
      (BodyAndClosure(two), Body(one), BodyAndClosure(two)),
      (BodyAndClosure(two), Closure, BodyAndClosure(two)),
      (BodyAndClosure(two), BodyAndClosure(one), BodyAndClosure(two))
    )
    cases.foreach((newer, older, both) => assertEquals(newer.combine(older), both))
    val bounds = Some(
      EbBounds(size(41), size(9), xyz.kd5ujc.scarab.protocol.LeiosWord.Word64.fromUnsigned(42L))
    )
    assertEquals(PeerOffer(None, Closure).combine(PeerOffer(bounds, Closure)).ebBounds, bounds)
    assertEquals(PeerOffer(bounds, Closure).combine(PeerOffer(None, Closure)).ebBounds, bounds)
  }

  test("sizes are Word32s: their sums and differences wrap") {
    assertEquals(size(0xffffffffL) + size(2), size(1))
    assertEquals(size(1) - size(2), size(0xffffffffL))
    assertEquals(BytesSize.wrap(1L << 32), BytesSize.zero)
  }
