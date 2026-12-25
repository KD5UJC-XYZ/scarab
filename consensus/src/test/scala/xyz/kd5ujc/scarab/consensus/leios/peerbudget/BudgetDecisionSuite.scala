// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.peerbudget

import cats.data.{NonEmptyMap, NonEmptySet, NonEmptyVector}
import munit.FunSuite
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AcquiredFrom,
  AnnouncementFields,
  BytesSize,
  EbBounds,
  ElId,
  IsBigLedgerPeer,
  LeiosAcquisition,
  LeiosJob,
  LeiosJobId,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.{ebPointOrdering, given}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{ElectionFocus, FetchRequest, LeiosVotingHorizon}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The decision of what is asked of each peer within its budget, against the reference's own cases,
  * those of
  * `ouroboros-consensus-diffusion/test/consensus-test/Test/Consensus/Leios/LeiosFetch/Decision.hs`
  * of ouroboros-consensus ea09ca5b, each built as the reference's fixture builds it (its
  * `prop_bookkeeping` is `BudgetBookkeepingSuite`; the order of the tiers, the partition into jobs
  * and the check of an answer, which the Leios build's fetch shares, are `PriorityTiersSuite` and
  * `LeiosJobsSuite`); and cases of Scarab's own for what each point's state and job pool do.
  */
class BudgetDecisionSuite extends FunSuite:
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

  private val limits = FetchLimits.default
  private def empty: BudgetOutstanding[Pid] = BudgetOutstanding.empty[Pid](StdGen.mk(0), slot(0))
  private val maxSize = size(0xffffffffL)
  private val anyBounds: Word64 => Either[Unit, EbBounds] = _ =>
    Right(EbBounds(maxSize, maxSize, Word64.fromUnsigned(-1L)))

  /** The horizon of these tests: `priorityWindow` slots before `current`. */
  private def horizon(current: Long): Option[LeiosVotingHorizon] =
    Some(LeiosVotingHorizon(slot(current), slot(10)))

  /** One peer's offers, decided with no big-ledger peer. */
  private def decide(
      o: BudgetOutstanding[Pid],
      offers: SortedMap[EbPoint, PeerOffer],
      current: Long = 0,
      forecast: Word64 => Either[Unit, EbBounds] = anyBounds
  ): Decided[Pid] =
    BudgetDecision
      .iteration(limits, forecast, horizon(current), SortedMap(peerA -> offers), Map.empty, o)

  private def offer(p: EbPoint, halves: OfferedHalves): SortedMap[EbPoint, PeerOffer] =
    SortedMap(p -> PeerOffer(None, halves))

  /** What `pruneOffers` leaves of the peer's offers after the decision. */
  private def left(
      d: Decided[Pid],
      offers: SortedMap[EbPoint, PeerOffer]
  ): SortedMap[EbPoint, PeerOffer] =
    OfferPrune.prune(
      d.prunes.get(peerA).fold(Map.empty[EbPoint, OfferPrune])(_.toSortedMap),
      offers
    )

  /** The point announced, and its election fetching it. */
  private def announced(o: BudgetOutstanding[Pid], p: EbPoint): BudgetOutstanding[Pid] =
    o.recordReferencedPoint(p, None).focusElectionIfUnfocused(ElId(p.slot, fixtureElectee), p.hash)

  /** `Scenario`: the state, and the points each peer offers the body of, with their sizes. */
  private final case class Scenario(
      outstanding: BudgetOutstanding[Pid],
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
    def run: SortedMap[Pid, NonEmptyVector[FetchRequest]] = runAt(0)
    def runAt(
        current: Long,
        forecast: Word64 => Either[Unit, EbBounds] = anyBounds
    ): SortedMap[Pid, NonEmptyVector[FetchRequest]] =
      def offered(p: EbPoint) =
        p -> PeerOffer(None, OfferedHalves.Body(sizes.getOrElse(p, BytesSize.zero)))
      BudgetDecision
        .iteration(
          limits,
          forecast,
          horizon(current),
          offerings.map((peer, points) => peer -> SortedMap.from(points.iterator.map(offered))),
          Map.empty,
          outstanding
        )
        .requests

  private val scenario = Scenario(empty, SortedMap.empty, Map.empty)

  private def bodiesOf(
      reqs: SortedMap[Pid, NonEmptyVector[FetchRequest]],
      peer: Pid
  ): Vector[(EbPoint, BytesSize)] =
    reqs.get(peer).toVector.flatMap(_.toVector).collect { case FetchRequest.Body(p, sz, _) =>
      (p, sz)
    }

  private def txsOf(
      reqs: SortedMap[Pid, NonEmptyVector[FetchRequest]],
      peer: Pid
  ): Vector[FetchRequest.Transactions] =
    reqs.get(peer).toVector.flatMap(_.toVector).collect { case r: FetchRequest.Transactions => r }

  /** `requestedOffsets`: every offset the requests ask a peer for. */
  private def requestedOffsets(
      reqs: SortedMap[Pid, NonEmptyVector[FetchRequest]]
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
      .withRequestedBytesPerPeer(peerA, limits.maxRequestedPerPeer + size(1))
      .offersBody(peerA, point(1, 'a'))
      .offersBody(peerB, point(1, 'a'))
      .run
    assertEquals(reqs.keySet, Set(peerB))
  }

  test("a request over what remains of the peer's budget is not made, and ends the peer's walk") {
    val cap = limits.maxRequestedPerPeer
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
    .of(limits.maxJob, limits.maxJobTxCount, SortedMap(0 -> (txHashOf(0), size(100))))

  test("a peer offering both halves is asked for the body once, and for the closure once held") {
    val p = point(1, 'a')
    val offers = offer(p, OfferedHalves.BodyAndClosure(size(1024)))
    val first = decide(scenario.withMissingBody(p, 1024).outstanding, offers)
    assertEquals(bodiesOf(first.requests, peerA), Vector(p -> size(1024)))
    val offers1 = left(first, offers)
    // the reply arrived, but its write has not settled, so the body is not held yet
    val arrived = BudgetDecision.refundEbRequest(peerA, p, size(1024), first.outstanding)
    val second = decide(arrived, offers1)
    assertEquals(second.requests, SortedMap.empty[Pid, NonEmptyVector[FetchRequest]])
    val third = decide(arrived.acquireEbBody(p, oneMiss), offers1)
    assertEquals(requestedOffsets(third.requests), SortedSet(0))
  }

  test("a closure offered between a decision and its pruning is still asked for") {
    val p = point(1, 'a')
    val missing = scenario.withMissingBody(p, 1024).outstanding
    val bodyOffered = offer(p, OfferedHalves.Body(size(1024)))
    def closureRequested(o: BudgetOutstanding[Pid]): SortedSet[Int] =
      val d = decide(o, bodyOffered)
      val merged =
        bodyOffered.map((q, older) => q -> PeerOffer(None, OfferedHalves.Closure).combine(older))
      val held = BudgetDecision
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
    assertEquals(d.requests, SortedMap.empty[Pid, NonEmptyVector[FetchRequest]])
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
              Word64.fromUnsigned(-1L)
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
    assertEquals(beyond.requests, SortedMap.empty[Pid, NonEmptyVector[FetchRequest]])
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
      EbBounds(size(51), size(9), Word64.fromUnsigned(52L))
    assertEquals(
      asked(None, at => Either.cond(at == slot(3), ofSlot3, ())),
      Some(Vector(FetchRequest.Body(p, size(50), ofSlot3)))
    )
    val brought =
      EbBounds(size(73), size(11), Word64.fromUnsigned(74L))
    assertEquals(
      asked(Some(brought), _ => Left(())),
      Some(Vector(FetchRequest.Body(p, size(50), brought)))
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
    assertEquals(left(d, offers), offer(late, OfferedHalves.Closure))
  }

  test("an offer of a point no election focuses is skipped, not pruned") {
    val p = point(3, 'a')
    // tracked, and its endorser block is fetched, but by an election of another slot
    val o = announced(empty.recordReferencedPoint(p, None), point(4, 'a'))
    val d = decide(o, offer(p, OfferedHalves.Body(size(5))))
    assertEquals(d.requests, SortedMap.empty[Pid, NonEmptyVector[FetchRequest]])
    assertEquals(d.prunes, SortedMap.empty[Pid, NonEmptyMap[EbPoint, OfferPrune]])
  }

  test("a peer is asked for what a certificate names first, then by age within the window") {
    val (stale, old, fresh) = (point(5, 'a'), point(95, 'b'), point(99, 'c'))
    val listed = Vector(stale, old, fresh).foldLeft(empty)(announced)
    val offers = Vector(stale, old, fresh)
      .map(_ -> PeerOffer(None, OfferedHalves.Body(size(1024))))
      .to(SortedMap)
    def asked(
        o: BudgetOutstanding[Pid],
        h: Option[LeiosVotingHorizon],
        budget: Long = limits.maxRequestedPerPeer.toLong
    ): Vector[EbPoint] =
      val within = limits.copy(maxRequestedPerPeer = size(budget))
      bodiesOf(
        BudgetDecision
          .iteration(within, anyBounds, h, SortedMap(peerA -> offers), Map.empty, o)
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

  test("a peer's offers of one slot are walked by point, whatever the map's own order") {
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
    LeiosJobPool.of(limits.maxJob, limits.maxJobTxCount, misses(ids))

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
    assertEquals(pruned.prunedSlot, slot(6))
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
    def forged(o: BudgetOutstanding[Pid]) =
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
    val o = BudgetOutstanding.initialized[Pid](StdGen.mk(0), points, slot(4))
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
    assertEquals(o.prunedSlot, slot(4))
    val focused = points.foldLeft(o)(announced)
    val offers = SortedMap.from(
      points.map(_ -> PeerOffer(None, OfferedHalves.BodyAndClosure(size(99))))
    )
    val d = decide(focused, offers, current = 10)
    assertEquals(d.requests, SortedMap.empty[Pid, NonEmptyVector[FetchRequest]])
    assertEquals(left(d, offers), SortedMap.empty[EbPoint, PeerOffer])
  }

  test("a big-ledger peer has a larger, but still finite, closure budget") {
    val ids = Vector(0, 1, 2, 3, 4)
    val p = point(10, 'c')
    def run(big: Map[Pid, IsBigLedgerPeer], used: BytesSize): SortedSet[Int] =
      val o = announced(empty, p).acquireEbBody(p, demoPool(ids))
      requestedOffsets(
        BudgetDecision
          .iteration(
            limits,
            anyBounds,
            horizon(11),
            SortedMap(peerA -> offer(p, OfferedHalves.Closure)),
            big,
            o.copy(requestedBytesSizePerPeer = SortedMap(peerA -> used))
          )
          .requests
      )
    val ordinaryCap = limits.maxRequestedPerPeer
    val bigCap = limits.maxRequestedPerBigLedgerPeer
    val big = Map(peerA -> IsBigLedgerPeer.BigLedgerPeer)
    assertEquals(run(Map.empty, ordinaryCap + size(1)), SortedSet.empty[Int])
    assertEquals(run(big, ordinaryCap + size(1)), SortedSet.from(ids))
    assertEquals(run(big, bigCap + size(1)), SortedSet.empty[Int])
  }

  test("the jobs drawn are the reference's: its StdGen's uniform index into the ascending bucket") {
    // The orders `Picks.hs` (scripts/oracle/leios-stdgen) printed on 2026-11-21 with the Leios
    // build's `random-1.3.1-126384cd` (GHC 9.10.3, the Leios reference image). The program is a
    // transcription of the draw loop of `pickLeastRequestedJobExcept` and `pickJobs`, not the
    // reference's functions: one bucket of ids, `uniformR (0, size - 1)` of the generator the last
    // draw returned picking the id at that index of the ascending list, and that id then excluded.
    def order(seed: Long, n: Int): Vector[Int] =
      BudgetDecision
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
      BudgetDecision.pickJobs(
        StdGen.mk(4),
        SortedSet.empty,
        LeiosJobPool.of(size(1000000), 1, misses(0 to 5)),
        96L
      )
    assertEquals(picked.map(_._1.toInt), Vector(5, 3, 4))
    assertEquals(stopped, BudgetDecision.PickingStopped.OverBudget)
    assertEquals(undone.jobs.filter(_._2.multiplicity > 0).keySet, SortedSet(3, 4, 5))
    assertEquals(
      undone.pickLeastRequestedExcept(gen, SortedSet(3, 4, 5)).map(_._1.toInt),
      Some(1)
    )
    val (_, rest, _, done) =
      BudgetDecision.pickJobs(
        StdGen.mk(0),
        SortedSet.empty,
        LeiosJobPool.of(size(1000000), 1, misses(0 to 5)),
        Long.MaxValue
      )
    assertEquals(done, BudgetDecision.PickingStopped.Exhausted)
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
    // a peer offering both is asked for the certified one only, and its other offer is kept
    val body = OfferedHalves.Body(size(1024))
    val d = decide(certified, offer(pA, body) ++ offer(pB, body), current = 11)
    assertEquals(bodiesOf(d.requests, peerA).map(_._1), Vector(pB))
    assertEquals(d.prunes.get(peerA).map(_.keys.toSortedSet), Some(SortedSet(pB)))
    // older than what has been pruned: nothing changes
    val pruned = BudgetOutstanding.empty[Pid](StdGen.mk(0), slot(20))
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
    def asked(o: BudgetOutstanding[Pid]): Decided[Pid] =
      BudgetDecision.iteration(
        limits.copy(maxRequestedPerPeer = size(40)),
        anyBounds,
        horizon(100),
        SortedMap(peerA -> offers),
        Map.empty,
        o
      )
    val first = asked(o)
    val requests = first.requests.get(peerA).toVector.flatMap(_.toVector)
    assertEquals(
      requests.map {
        case FetchRequest.Body(p, _, _)         => p -> Vector.empty[Int]
        case FetchRequest.Transactions(p, jobs) => p -> jobs.toSortedMap.keys.toVector
      },
      Vector(stale -> Vector(0))
    )
    // the job done and its bytes returned, the announced body is asked for
    val done = txsOf(first.requests, peerA).foldLeft(first.outstanding)((acc, r) =>
      BudgetDecision.completeTxRequest(
        peerA,
        r,
        BudgetDecision.refundTxRequest(peerA, txSizeOf(0), acc)
      )
    )
    val next = asked(done)
    assertEquals(bodiesOf(next.requests, peerA), Vector(fresh -> size(16)))
    assertEquals(txsOf(next.requests, peerA), Vector.empty[FetchRequest.Transactions])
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

  test(
    "the decision walks offers in point order and peers in their order, whatever the maps' own"
  ) {
    // a budget that one body request of 600 bytes exhausts: only the first point walked is asked for
    val tight = limits.copy(maxRequestedPerPeer = size(600))
    val points = Vector(95L, 100L, 90L).map(s => point(s, ('a' + s % 26).toChar))
    val o = points.foldLeft(empty)(announced)
    val body = PeerOffer(None, OfferedHalves.Body(size(600)))
    def offersIn(ordering: Ordering[EbPoint]) =
      SortedMap.from(points.map(_ -> body))(using ordering)
    def run(peerOrdering: Ordering[Pid], pointOrdering: Ordering[EbPoint]) =
      BudgetDecision
        .iteration(
          tight,
          anyBounds,
          horizon(100),
          SortedMap.from(Vector(peerA, peerB).map(_ -> offersIn(pointOrdering)))(using
            peerOrdering
          ),
          Map.empty,
          o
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
      BudgetDecision
        .iteration(
          limits.copy(maxRequestedPerPeer = size(32)),
          anyBounds,
          horizon(11),
          SortedMap.from(Vector(peerA, peerB).map(_ -> closure))(using peerOrdering),
          Map.empty,
          o
        )
        .requests
        .map((peer, reqs) =>
          peer -> reqs.toVector.collect { case FetchRequest.Transactions(_, jobs) =>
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
    val small = limits.copy(maxRequest = size(130))
    val reqs = BudgetDecision.batchTxsRequests(small, point(1, 'a'), picked)
    assertEquals(
      reqs.collect { case FetchRequest.Transactions(p, jobs) =>
        (p, jobs.keys.toSortedSet.toVector)
      },
      Vector(point(1, 'a') -> Vector(0, 1), point(1, 'a') -> Vector(2))
    )
  }

  /** The point held with one job per transaction of `ids`, and the decision's transactions requests
    * to `peerA` for it, with the state after the decision.
    */
  private def heldAndAsked(
      p: EbPoint,
      ids: Seq[Int]
  ): (BudgetOutstanding[Pid], Vector[FetchRequest.Transactions]) =
    val held = announced(empty, p).acquireEbBody(p, LeiosJobPool.of(size(64), 1, misses(ids)))
    val d = decide(held, offer(p, OfferedHalves.Closure))
    (d.outstanding, txsOf(d.requests, peerA))

  private def poolAt(o: BudgetOutstanding[Pid], p: EbPoint): Option[LeiosJobPool] =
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
    val removed = BudgetDecision.removePeer(peerA, o)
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
    val once = BudgetDecision.refundEbRequest(peerA, p, size(100), o)
    assertEquals(once, empty)
    assertEquals(BudgetDecision.refundEbRequest(peerA, p, size(100), once), once)
    val partial = BudgetDecision.refundTxRequest(peerA, size(40), o)
    assertEquals(partial.requestedBytesSizePerPeer.get(peerA), Some(size(60)))
    assertEquals(BudgetDecision.refundTxRequest(peerB, size(40), o), o)
  }

  test("completed jobs leave the pool for every peer and the peer's jobs in flight") {
    val p = point(10, 'c')
    val (asked, requests) = heldAndAsked(p, 0 to 2)
    assertEquals(requests.size, 1)
    val done =
      requests.foldLeft(asked)((acc, r) => BudgetDecision.completeTxRequest(peerA, r, acc))
    assertEquals(done.requestedJobsPerPeer.get(peerA), None)
    assert(poolAt(done, p).exists(_.isEmpty))
    // with nothing left to fetch the whole offer is pruned
    val offers = offer(p, OfferedHalves.Closure)
    val again = decide(done, offers)
    assertEquals(again.requests, SortedMap.empty[Pid, NonEmptyVector[FetchRequest]])
    assertEquals(left(again, offers), SortedMap.empty[EbPoint, PeerOffer])
  }

  test("an answer's pending jobs are those of its own point still in the pool") {
    val p = point(10, 'c')
    val (asked, requests) = heldAndAsked(p, 0 to 1)
    val req = requests.headOption.getOrElse(fail("no request"))
    assertEquals(BudgetDecision.pendingJobs(req, asked), req.jobs.toSortedMap)
    // another peer's answer retired job 0 already
    val job0 = req.copy(jobs = NonEmptyMap.one(0, req.jobs(0).getOrElse(fail("no job 0"))))
    val oneDone = BudgetDecision.completeTxRequest(peerB, job0, asked)
    assertEquals(BudgetDecision.pendingJobs(req, oneDone).keySet, Set(1))
    // an answer of the same endorser block at another slot has none
    assertEquals(
      BudgetDecision.pendingJobs(req.copy(point = point(11, 'c')), asked),
      SortedMap.empty[Int, LeiosJob]
    )
    assertEquals(
      BudgetDecision.pendingJobs(req, asked.prunedToImmTip(slot(11))),
      SortedMap.empty[Int, LeiosJob]
    )
  }

  test("the voting horizon wraps at the greatest slot, as the reference's slot arithmetic does") {
    // `a + l < s` of `SlotNo`s, `Word64`s (`Decision.hs:916-919` at ea09ca5b)
    val last = Word64.fromUnsigned(-1L)
    val (older, newer) = (EbPoint(Word64.fromUnsigned(-2L), eb('a')), EbPoint(last, eb('b')))
    val body = PeerOffer(None, OfferedHalves.Body(limits.maxRequestedPerPeer))
    def asked(current: Word64) = BudgetDecision
      .iteration(
        limits,
        anyBounds,
        Some(LeiosVotingHorizon(current, slot(2))),
        SortedMap(peerA -> SortedMap(older -> body, newer -> body)),
        Map.empty,
        announced(announced(empty, older), newer)
      )
      .requests
      .get(peerA)
      .fold(Vector.empty[EbPoint])(_.toVector.map(_.point))
    // both sums wrap to a slot before the current one, so both are stale and the freshest is first
    assertEquals(asked(last), Vector(newer))
    // the sums, 0 and 1, are not before the slot 0: both are worth voting on, the oldest first
    assertEquals(asked(slot(0)), Vector(older))
  }
