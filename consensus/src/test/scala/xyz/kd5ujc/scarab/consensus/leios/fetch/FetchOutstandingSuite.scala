// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.data.{NonEmptyMap, NonEmptySet}
import scala.collection.immutable.{SortedMap, SortedSet}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  ElId,
  ElectionFocus,
  JobCommitment,
  LeiosJobId,
  LeiosJobPool,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.LeiosOrders.given
import xyz.kd5ujc.scarab.protocol.EbPoint

import FetchDecisionFixture.*

/** `Test/Consensus/Leios/LeiosFetch/Decision.hs` of ouroboros-consensus ee9649b0, on
  * [[FetchOutstanding]]. Its four cases of the priority tiers are in [[LeiosFetchLogicSuite]], with
  * the function they test, and its `Bookkeeping` is [[FetchBookkeepingSuite]]. After them, cases of
  * Scarab's own for the forge's states and the start-up seeding, which the reference tests through
  * its reply handlers.
  */
class FetchOutstandingSuite extends munit.FunSuite:
  private val peerA = 0
  private val peerB = 1
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  // settlement

  private def settlementBase(maxCount: Int): LeiosJobPool =
    LeiosJobPool.of(size(1000000), maxCount, byOffset(Vector(0, 1).map(txHash(_) -> size(100))))

  /** One request for each peer for the same two offsets: two jobs with a count limit of one, one
    * job with two.
    */
  private def settlementFixture(
      maxCount: Int,
      peers: Int*
  ): (EbPoint, FetchRequest.Transactions, Outstanding) =
    val p = pointOf(5, 'r')
    val initial = settlementBase(maxCount)
    val jobs = initial.jobs.map((id, state) => id -> state.job)
    val ids = NonEmptySet.fromSetUnsafe(jobs.keySet)
    val picked = peers.foldLeft(initial)((pool, _) =>
      jobs.keys.foldLeft(pool)((from, id) =>
        from
          .pickLeastRequestedExcept(StdGen.mk(0), ids.toSortedSet - id)
          .fold(fail("could not pick fixture job"))(_._3)
      )
    )
    val out = nothing.copy(
      ebState = SortedMap(p -> TrackedEb(None, EbProgress.BodyAcquired(picked))),
      requestedJobs = SortedMap.from(peers.map(_ -> SortedMap(p -> ids)))
    )
    (p, FetchRequest.Transactions(p, NonEmptyMap.fromMapUnsafe(jobs)), out)

  test("confirmed jobs complete; missing jobs release only their own picks") {
    val (p, request, initial) = settlementFixture(1, peerA)
    val settled = initial.settleTxRequest(peerA, request, SortedSet(0))
    val pool = poolAt(p, settled)
    assertEquals(pool.lookup(LeiosJobId(0)), None)
    assertEquals(pool, settlementBase(1).complete(LeiosJobId(0)))
    assert(settled.requestedJobs.isEmpty)
    // settling again does not release a pick of another request
    assertEquals(poolAt(p, settled.settleTxRequest(peerA, request, SortedSet.empty)), pool)
  }

  test("partial indivisible job remains requestable in full") {
    val (p, request, initial) = settlementFixture(2, peerA)
    val settled = initial.settleTxRequest(peerA, request, SortedSet(0))
    assertEquals(poolAt(p, settled), settlementBase(2))
    assert(settled.requestedJobs.isEmpty)
  }

  test("late missing receipt cannot release another peer's pick") {
    val (p, request, initial) = settlementFixture(1, peerA, peerB)
    val removed = initial.removePeer(peerA)
    val settled = removed.settleTxRequest(peerA, request, SortedSet.empty)
    assertEquals(poolAt(p, settled), poolAt(p, removed))
    assertEquals(poolAt(p, settled), poolAt(p, settlementFixture(1, peerB)._3))
    assertEquals(settled.requestedJobs, removed.requestedJobs)
  }

  test("late confirmation completes globally without restoring departed owner") {
    val (p, request, initial) = settlementFixture(1, peerA, peerB)
    val settled = initial.removePeer(peerA).settleTxRequest(peerA, request, SortedSet(0, 1))
    assert(poolAt(p, settled).isEmpty)
    assertEquals(settled.requestedJobs.keySet.toSet, Set(peerB))
  }

  // jobs

  test("small default jobs preserve exact fits, short tails and a legal oversized TX") {
    val refs = byOffset(
      Vector(9000, 11000, 1, 20000, 32768, 7000, 12000, 1000, 999).zipWithIndex
        .map((n, off) => txHash(off) -> size(n))
    )
    val pool = FetchOutstanding.jobPool(FetchConfig.default, refs)
    val jobs = pool.jobs.values.toVector.map(_.job)
    val offsets =
      Vector(Vector(0, 1), Vector(2), Vector(3), Vector(4), Vector(5, 6, 7), Vector(8))
    assertEquals(jobs.map(_.offsets.toSortedSet.toVector), offsets)
    assertEquals(jobs.map(_.bytes.toLong), Vector(20000L, 1L, 20000L, 32768L, 20000L, 999L))
    assertEquals(jobs.map(_.commitment), offsets.map(os => JobCommitment.of(os.map(refs))))
    assert(exactIndex(pool), "job reverse index remains exact")
  }

  test("random least multiplicity drawing retains exclusions and reverse indices") {
    // one transaction a job, so that the ids 0 to 5 all start in one bucket
    val pool = LeiosJobPool.of(
      size(1000000),
      1,
      byOffset((0 to 5).toVector.map(txHash(_) -> size(100)))
    )
    def drawn(from: LeiosJobPool, excluded: SortedSet[Int], seeds: Range): Set[Int] =
      seeds
        .flatMap(seed => from.pickLeastRequestedExcept(StdGen.mk(seed), excluded).map(_._1.toInt))
        .toSet
    val any = drawn(pool, SortedSet.empty, 0 to 99)
    assert(any.size > 1, "shuffles: more than one distinct job is drawn")
    assert(any.subsetOf((0 to 5).toSet), "only ever draws real job ids")
    assertEquals(drawn(pool, SortedSet(0, 1, 2, 3, 4), 0 to 50), Set(5))
    val (_, _, taken, _) = pool
      .pickLeastRequestedExcept(StdGen.mk(0), SortedSet(1, 2, 3, 4, 5))
      .getOrElse(fail("forced pick of the sole non-excluded job failed"))
    assert(exactIndex(taken))
    val rest = drawn(taken, SortedSet.empty, 0 to 50)
    assert(!rest.contains(0), "the least-requested bucket wins")
    assert(rest.size > 1, "still shuffles among the least-requested jobs")
  }

  // focus and pruning

  test("verified certificate refocuses an election and pruning cannot resurrect it") {
    val p = pointOf(5, 'f')
    val el = election(p)
    val other = eb('z')
    val initial = announced(p)(nothing)
    val attempted = initial.focusElectionIfUnfocused(el, other)
    val certified = attempted.focusCertifiedEb(el, other)
    val retired = certified.prunedToImmTip(word(6))
    assertEquals(attempted.elFocus.get(el), Some(ElectionFocus.Announced(p.hash)))
    assertEquals(certified.elFocus.get(el), Some(ElectionFocus.Certified(other)))
    assert(certified.ebState.contains(EbPoint(p.slot, other)))
    assertEquals(retired.focusCertifiedEb(el, p.hash).elFocus.get(el), None)
  }

  test("certified points are pruned and cannot be reintroduced by an old certificate") {
    val (old, kept) = (pointOf(10, 'a'), pointOf(20, 'b'))
    val pruned = nothing
      .focusCertifiedEb(election(kept), kept.hash)
      .focusCertifiedEb(election(old), old.hash)
      .prunedToImmTip(word(20))
    assertEquals(
      pruned.elFocus,
      SortedMap(election(kept) -> ElectionFocus.Certified(kept.hash))
    )
    val again = pruned.focusCertifiedEb(election(old), old.hash)
    assertEquals(again.elFocus, pruned.elFocus)
    assertEquals(again.ebState.keySet.toSet, Set(kept))
  }

  test("a certificate promotes the same focused hash without disturbing acquisition") {
    val p = pointOf(10, 'a')
    val jobs =
      FetchOutstanding.jobPool(FetchConfig.default, byOffset(Vector(txHash(0) -> size(100))))
    val before = announced(p)(nothing).acquireEbBody(p, jobs)
    val certified = before.focusCertifiedEb(election(p), p.hash)
    assertEquals(before.pointFocus(p), Some(ElectionFocus.Announced(p.hash)))
    assertEquals(certified.pointFocus(p), Some(ElectionFocus.Certified(p.hash)))
    assertEquals(certified.ebState, before.ebState)
    assertEquals(
      certified.focusElectionIfUnfocused(election(p), eb('b')).elFocus,
      certified.elFocus
    )
  }

  private def electionOf(slot: Long, pool: Int): ElId =
    ElId(word(slot), Bytes(Vector.fill(28)(pool.toByte)))

  test("certification wins over an announced match in either election order") {
    val a = eb('a')
    val focuses = Vector(ElectionFocus.Announced(a), ElectionFocus.Certified(a))
    Vector(focuses, focuses.reverse).foreach(order =>
      val out = nothing.copy(elFocus =
        SortedMap.from(order.zipWithIndex.map((focus, n) => electionOf(10, n) -> focus))
      )
      assertEquals(out.pointFocus(pointOf(10, 'a')), Some(ElectionFocus.Certified(a)))
    )
  }

  test("certification of another hash or slot does not certify this point") {
    val out = nothing.copy(elFocus =
      SortedMap(
        electionOf(9, 0) -> ElectionFocus.Certified(eb('a')),
        electionOf(10, 0) -> ElectionFocus.Announced(eb('a')),
        electionOf(10, 1) -> ElectionFocus.Certified(eb('b')),
        electionOf(11, 0) -> ElectionFocus.Certified(eb('a'))
      )
    )
    assertEquals(out.pointFocus(pointOf(10, 'a')), Some(ElectionFocus.Announced(eb('a'))))
    assertEquals(out.pointFocus(pointOf(10, 'c')), None)
  }

  // Scarab's own

  private val forged = pointOf(7, 'x')
  private val oneJob = settlementBase(2)
  private def progress(out: Outstanding): Option[EbProgress] =
    out.ebState.get(forged).map(_.progress)

  test("the node's own forge keeps what its point had emitted, and only its writes settle it") {
    import AlreadyEmitted.*
    val before = announced(forged)(nothing)
    Vector(
      nothing -> Nothing,
      before -> Nothing,
      before.acquireEbBody(forged, oneJob) -> Body,
      before.acquireEbBody(forged, LeiosJobPool.empty) -> BodyAndClosure
    ).foreach { (out, emitted) =>
      val marked = out.markReceivingFromForge(forged)
      assertEquals(progress(marked), Some(EbProgress.ReceivingFromForge(emitted)))
      assertEquals(marked.markReceivingFromForge(forged), marked)
      assertEquals(marked.acquireEbBody(forged, oneJob), marked)
      assertEquals(marked.abandonClosure(forged), marked)
      assert(!marked.stillNeeds(Work.Body(forged)))
      val (settled, said) = marked.settleReceivingFromForge(forged)
      assertEquals(said, Some(emitted))
      assertEquals(progress(settled), Some(EbProgress.BodyAcquired(LeiosJobPool.empty)))
      assertEquals(settled.settleReceivingFromForge(forged), (settled, None))
      val coverage = SortedMap(forged -> ClosureCoverage.beginForged(word(1)))
      val retired = marked.copy(coverage = coverage).retireReceivingFromForge(forged)
      assertEquals(progress(retired), Some(EbProgress.BodyAcquired(LeiosJobPool.empty)))
      assert(retired.coverage.isEmpty)
    }
    assertEquals(nothing.retireReceivingFromForge(forged), nothing)
    assertEquals(nothing.settleReceivingFromForge(forged), (nothing, None))
  }

  test("a point keeps its first onset, and its body once held") {
    val timed = nothing.recordReferencedPoint(forged, Some(42.seconds))
    assertEquals(timed.recordReferencedPoint(forged, Some(43.seconds)), timed)
    assertEquals(timed.recordReferencedPoint(forged, None), timed)
    assertEquals(
      nothing.recordReferencedPoint(forged, None).recordReferencedPoint(forged, Some(42.seconds)),
      timed
    )
    val held = timed.acquireEbBody(forged, oneJob)
    assertEquals(held.acquireEbBody(forged, LeiosJobPool.empty), held)
    assertEquals(nothing.acquireEbBody(forged, oneJob), nothing)
    assertEquals(held.markReceivingFromForge(forged).ebState(forged).onset, Some(42.seconds))
  }

  test("start-up seeding holds the stored closures, and the pruning never goes back") {
    val points = Vector(pointOf(5, 'a'), pointOf(8, 'b'))
    val out = FetchOutstanding.initialized[Int](StdGen.mk(3), points, word(4))
    assertEquals(
      out.ebState,
      SortedMap.from(
        points.map(_ -> TrackedEb(None, EbProgress.BodyAcquired(LeiosJobPool.empty)))
      )
    )
    assertEquals(out.prunedSlot, word(4))
    assertEquals(out.prng, StdGen.mk(3))
    assertEquals(out.prunedToImmTip(word(6)).prunedToImmTip(word(2)).prunedSlot, word(6))
    val coverage = SortedMap.from(points.map(_ -> ClosureCoverage.beginForged(word(1))))
    assertEquals(
      out.copy(coverage = coverage).prunedToImmTip(word(6)).coverage.keySet.toSet,
      Set(points(1))
    )
  }
