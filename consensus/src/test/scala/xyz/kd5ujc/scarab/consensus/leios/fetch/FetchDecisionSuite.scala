// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.data.{NonEmptyMap, State}
import cats.syntax.all.*
import scala.collection.immutable.SortedSet
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  EbBounds,
  IsBigLedgerPeer,
  LeiosJob,
  LeiosJobId,
  LeiosJobPool,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.protocol.EbPoint
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import FetchDecisionFixture.*
import FetchRuntime.given
import FetchRuntimeSuite.{at as _, *}
import FetchTimes.at

/** `Test/Consensus/Leios/LeiosFetch/Assignment.hs` of ouroboros-consensus ee9649b0, whole, on the
  * pure decision: every `atomically` of the decision is one run over the facts. After them, cases
  * of Scarab's own.
  *
  * The reference's jobs without a transaction are jobs of one here, whose pool holds no empty job;
  * nothing the cases read depends on it.
  */
class FetchDecisionSuite extends munit.FunSuite:
  private def size(n: Long): BytesSize = BytesSize.wrap(n)

  // fixtures

  private val target = pointOf(5, 'e')
  private val wanted: Outstanding = announced(target)(nothing)

  /** `withState`: peers 0 to 3, and a point whose body is wanted. */
  private def withState[A](script: Outstanding => Script[A]): A =
    connected(FetchConfig.default)(script(wanted))

  /** `withClosure`: a held body, whose closure is five jobs of one transaction of 52041 bytes. */
  private val closure: References =
    (0 to 4).toVector.map(n => hashOf(Vector.fill(52041)(n.toByte)) -> size(52041))
  private val held = EbPoint(word(5), nameOf(closure))
  private val holding: Outstanding =
    addPoint(
      held,
      EbProgress.BodyAcquired(FetchOutstanding.jobPool(FetchConfig.default, byOffset(closure)))
    )(nothing)
  private def withClosure[A](script: Script[A]): A = connected(FetchConfig.default)(script)

  /** `oneJobCredit`. */
  private val oneJobCredit: FetchConfig = FetchConfig
    .from(
      FetchConfig.MaxIngressBytes,
      FetchSettings.default.copy(peerCredit = size(65536), bigLedgerPeerCredit = size(65536))
    )
    .fold(invalid => fail(invalid.message), identity)

  /** A big-ledger peer's credit is not an ordinary one's. */
  private val unequal: FetchConfig = FetchConfig
    .from(
      FetchConfig.MaxIngressBytes,
      FetchSettings.default.copy(peerCredit = size(65536), bigLedgerPeerCredit = size(131072))
    )
    .fold(invalid => fail(invalid.message), identity)

  /** `addSizedPoint`: a held body at the slot, with a job for each size. */
  private def addSized(slot: Long, sizes: Long*)(out: Outstanding): (EbPoint, Outstanding) =
    val refs =
      sizes.toVector.zipWithIndex.map((n, i) => hashOf(Vector.fill(n.toInt)(i.toByte)) -> size(n))
    val p = EbPoint(word(slot), nameOf(refs))
    val jobs = LeiosJobPool.of(size(20000), 20000, byOffset(refs))
    (p, addPoint(p, EbProgress.BodyAcquired(jobs))(out))

  /** `reserveOlder`: queued requests of other work, whose credit is held until one is discarded. */
  private def reserveOlder(client: ClientRef[Int], sizes: Long*): Script[List[Key]] =
    sizes.toList.zipWithIndex.traverse((n, id) =>
      enqueue(client, at(0), jobRequest(pointOf(1, 'o'), id, n)).map(admitted)
    )

  private def clientOf(peer: Int): Script[ClientRef[Int]] = facts.map(st =>
    st.sessions.get(peer).fold(fail(s"no session of $peer"))(s => ClientRef(peer, s.invocation))
  )

  /** `withPriorityCredit`: a job of 60000 bytes and a later one of 5000 share a source of 65536,
    * where five older requests of 10000 leave room for the later one only.
    */
  private val (early, withEarly) = addSized(5, 60000)(nothing)
  private val (later, competing) = addSized(6, 5000)(withEarly)
  private def withPriorityCredit[A](script: List[Key] => Script[A]): A =
    connected(oneJobCredit)(
      clientOf(0).flatMap(reserveOlder(_, List.fill(5)(10000L)*)).flatMap(script)
    )
  private val bothFrom0: Offers = closures(early, 0).and(closures(later, 0))

  private def job(p: EbPoint, id: Int = 0): Work[EbPoint] = Work.Job(p, LeiosJobId(id))
  private def peersOf(work: Work[EbPoint]): Script[List[Int]] = ownersOf(work).map(_.map(_.peer))
  private def pressures(reports: Observations): Vector[Set[FetchLimit]] =
    reports.collect { case FetchObservation.PressureChanged(_, limits, _) => limits.toSet }

  /** The request of the key sent and its head overdue ten seconds later. */
  private def stall(key: Key, from: Int, out: Outstanding): Script[Unit] =
    val client = ClientRef(key.peer, key.invocation)
    commit(client, key) >> need(rt.observeSend[Tx](client, at(from))) >> expire(at(from + 10), out)

  // priority barriers

  test("small refunds accumulate for the earlier job") {
    withPriorityCredit(loans =>
      def blocked(current: Outstanding): Script[Outstanding] =
        for
          next <- assign(at(0), bothFrom0, current)
          owners <- List(job(early), job(later)).traverse(ownersOf)
        yield
          assertEquals(owners, List(Nil, Nil))
          next
      for
        initial <- blocked(competing)
        accumulating <- loans.init.foldM(initial)((current, key) =>
          need(rt.discardAttempt[Tx](key)) >> blocked(current)
        )
        _ <- need(rt.discardAttempt[Tx](loans.last))
        _ <- assign(at(0), bothFrom0, accumulating)
        st <- facts
        owners <- List(job(early), job(later)).traverse(ownersOf)
      yield
        assertEquals(owners.map(_.size), List(1, 1))
        // both fit now, and the first command admitted is the earlier large job
        assertEquals(st.ledger.leases.values.toList.map(_.work), List(job(early), job(later)))
        assertEquals(st.ledger.usage(0), usageOf(65000, 0, 2))
    )
  }

  test("a selected barrier also stops smaller jobs in its own EB") {
    val (p, mixed) = addSized(5, 60000, 10000)(nothing)
    // a seed whose first draw is the large job
    val seeded = LazyList
      .from(0)
      .take(100)
      .map(StdGen.mk(_))
      .find(gen =>
        poolAt(p, mixed)
          .pickLeastRequestedExcept(gen, SortedSet.empty)
          .exists(_._1 == LeiosJobId(0))
      )
      .getOrElse(fail("no seed draws the large job"))
    withPriorityCredit(_ =>
      for
        next <- assign(at(0), closures(p, 0), mixed.copy(prng = seeded))
        owners <- List(job(p), job(p, 1)).traverse(ownersOf)
      yield
        assertEquals(owners, List(Nil, Nil))
        assertEquals(multiplicities(p, next), Map(0 -> 0, 1 -> 0))
    )
  }

  test("TX barriers permit bodies but protect even zero-byte later work") {
    val (zero, withZero) = addSized(6, 0)(withEarly)
    val missing = movedTo(early, 7)
    val current = addPoint(missing, EbProgress.NoBody)(withZero)
    withPriorityCredit(_ =>
      for
        _ <- assign(
          at(0),
          closures(early, 0).and(closures(zero, 0)).and(bodies(missing, 0)),
          current
        )
        jobs <- List(job(early), job(zero)).traverse(ownersOf)
        body <- peersOf(Work.Body(missing))
      yield
        assertEquals(jobs, List(Nil, Nil))
        assertEquals(body, List(0))
    )
  }

  test("another source taking the barrier schedules exactly one reconsideration") {
    val offers = closures(early, 0, 1).and(closures(later, 0))
    withPriorityCredit(_ =>
      for
        _ <- takeReady
        first <- assign(at(0), offers, competing)
        rescued <- peersOf(job(early))
        waiting <- peersOf(job(later))
        woken <- takeReady
        again <- takeReady
        second <- assign(at(0), offers, first)
        reconsidered <- peersOf(job(later))
        quiet <- takeReady
        _ <- assign(at(0), offers, second)
        still <- takeReady
      yield
        assertEquals((rescued, waiting), (List(1), Nil))
        assertEquals((woken, again), (true, false))
        assertEquals(reconsidered, List(0))
        assertEquals((quiet, still), (false, false))
    )
  }

  test("unchanged no-progress passes do not notify themselves") {
    withPriorityCredit(_ =>
      for
        _ <- takeReady
        first <- assign(at(0), bothFrom0, competing)
        once <- takeReady
        _ <- assign(at(0), bothFrom0, first)
        twice <- takeReady
        owners <- ownersOf(job(later))
      yield
        assertEquals((once, twice), (false, false))
        assertEquals(owners, Nil)
    )
  }

  test("pruning or loss of focus removes the next pass barrier") {
    val changes = List[Outstanding => Outstanding](
      _.prunedToImmTip(later.slot),
      out =>
        out.copy(elFocus =
          out.elFocus.filterNot((_, focus) => focus == ElectionFocus.Announced(early.hash))
        )
    )
    changes.foreach(change =>
      withPriorityCredit(_ =>
        for
          first <- assign(at(0), bothFrom0, competing)
          _ <- assign(at(0), bothFrom0, change(first))
          owners <- ownersOf(job(later))
        yield assertEquals(owners.size, 1)
      )
    )
  }

  test("replacement invocations do not inherit a source stop") {
    withPriorityCredit(_ =>
      for
        old <- clientOf(0)
        first <- assign(at(0), bothFrom0, competing)
        _ <- need(rt.closeClient[Tx](old))
        fresh <- open(0)
        _ <- need(rt.closeClient[Tx](old))
        _ <- assign(at(0), bothFrom0, first.removePeer(0))
        st <- facts
        owners <- ownersOf(job(early))
      yield
        assertEquals(
          st.ledger.leases.keys.toList.filter(_.peer == 0).map(_.invocation),
          List.fill(2)(fresh.invocation)
        )
        assertEquals(owners.size, 1)
    )
  }

  test("shared command exhaustion stops both request kinds for this pass") {
    // three candidates: a draw of the only one left may leave the generator as it is
    val (p, first) = addSized(5, 20000, 20000, 20000)(nothing)
    val missing = movedTo(p, 6)
    val out = addPoint(missing, EbProgress.NoBody)(first)
    val once = poolAt(p, out)
      .pickLeastRequestedExcept(out.prng, SortedSet.empty)
      .fold(fail("nonempty fixture"))(_._4)
    connected(oneJobCredit)(
      for
        client <- clientOf(0)
        _ <- reserveOlder(client, List.fill(150)(0L)*)
        _ <- takeReady
        next <- assign(at(0), closures(p, 0).and(bodies(missing, 0)), out)
        owners <- ownersOf(Work.Body(missing))
        ready <- takeReady
      yield
        assertEquals(next.prng, once)
        assertEquals(owners, Nil)
        assert(next.requestedJobs.isEmpty)
        assert(!ready)
    )
  }

  /** Bodies of other points reserved at a client. */
  private def reserveBodies(client: ClientRef[Int], points: Seq[EbPoint]): Script[Unit] =
    points.toList.traverse_(p =>
      enqueue(client, at(0), FetchRequest.Body(p, size(1000), maxBound)).map(admitted)
    )

  test("body exhaustion still permits TX work") {
    val (p, first) = addSized(5, 20000)(nothing)
    val missing = List(movedTo(p, 3), movedTo(p, 4))
    val out = missing.foldRight(first)(addPoint(_, EbProgress.NoBody)(_))
    val offers = missing.foldLeft(closures(p, 0))((all, m) => all.and(bodies(m, 0)))
    connected(oneJobCredit)(
      for
        client <- clientOf(0)
        _ <- reserveBodies(client, (100 to 103).map(movedTo(p, _)))
        _ <- assign(at(0), offers, out)
        used <- usage(0)
        owners <- missing.flatTraverse(m => ownersOf(Work.Body(m)))
      yield
        assertEquals(used, usageOf(20000, 4, 5))
        assertEquals(owners, Nil)
    )
  }

  test("zero-byte work can use a source with no free TX bytes") {
    val (zero, first) = addSized(6, 0)(nothing)
    val (large, second) = addSized(5, 20000)(first)
    val offers = closures(zero, 0).and(closures(large, 0))
    List(first -> 1, second -> 0).foreach((current, expected) =>
      connected(oneJobCredit)(
        for
          client <- clientOf(0)
          _ <- reserveOlder(client, 65536)
          _ <- assign(at(0), offers, current)
          owners <- ownersOf(job(zero))
        yield assertEquals(owners.size, expected)
      )
    )
  }

  test("invalid and permanently unfit jobs do not become priority barriers") {
    List(100000L, 500001L).foreach { n =>
      val (bad, first) = addSized(5, n)(nothing)
      val (good, out) = addSized(6, 10000)(first)
      connected(oneJobCredit)(
        for
          _ <- assign(at(0), closures(bad, 0).and(closures(good, 0)), out)
          unfit <- ownersOf(job(bad))
          fit <- ownersOf(job(good))
        yield assertEquals((unfit.size, fit.size), (0, 1))
      )
    }
  }

  /** A map that fails the test if it is read. */
  private def unread[K, V](what: String): Map[K, V] =
    new scala.collection.immutable.AbstractMap[K, V]:
      def get(key: K): Option[V] = fail(what)
      def iterator: Iterator[(K, V)] = fail(what)
      def removed(key: K): Map[K, V] = fail(what)
      def updated[V1 >: V](key: K, value: V1): Map[K, V1] = fail(what)

  test("empty terminal pools skip source ranking without acquisition") {
    val out = addPoint(held, EbProgress.BodyAcquired(LeiosJobPool.empty))(nothing)
    withClosure(
      for
        result <- observed(
          at(0),
          unread("ranked sources for an empty pool"),
          out,
          unread("ranked arrival times for an empty pool")
        )
        leases <- count
      yield
        val (next, reports) = result
        assertEquals(next.prng, out.prng)
        assertEquals(reports, Vector.empty)
        assert(next.requestedJobs.isEmpty)
        assertEquals(leases, 0)
    )
  }

  // what is reported

  test("pressure reports the actual temporary TX refusal") {
    connected(oneJobCredit)(
      for
        result <- observed(at(0), closures(held, 0), holding)
        used <- usage(0)
      yield
        val (assigned, reports) = result
        assertEquals(pressures(reports), Vector(Set(FetchLimit.TransactionCredit)))
        assertEquals(used, usageOf(52041, 0, 1))
        assertEquals(multiplicities(held, assigned).values.sum, 1)
    )
  }

  test("permanently unfit work consumes neither picks nor temporary pressure") {
    val (p, out) = addSized(5, 100000)(nothing)
    connected(oneJobCredit)(
      for
        result <- observed(at(0), closures(p, 0), out)
        leases <- count
      yield
        val (assigned, reports) = result
        assertEquals(pressures(reports), Vector.empty)
        assertEquals(leases, 0)
        assert(assigned.requestedJobs.isEmpty)
        assertEquals(multiplicities(p, assigned), Map(0 -> 0))
    )
  }

  test("body and shared-count pressure come from the reservation decision") {
    def run(reserve: ClientRef[Int] => Script[Unit], offers: Offers, out: Outstanding) =
      withClosure(clientOf(0).flatMap(reserve) >> observed(at(0), offers, out).map(_._2))
    val others = (0 to 149).map(i => movedTo(held, 100L + i))
    val ofBodies = run(
      reserveBodies(_, others.take(4)),
      bodies(held, 0),
      addPoint(held, EbProgress.NoBody)(nothing)
    )
    val ofCommands = run(
      client =>
        others.toList.traverse_(p => enqueue(client, at(0), jobRequest(p, 0, 0)).map(admitted)),
      closures(held, 0),
      holding
    )
    assertEquals(pressures(ofBodies), Vector(Set(FetchLimit.BodyCount)))
    assertEquals(pressures(ofCommands), Vector(Set(FetchLimit.CommandCount)))
  }

  private def admissions(reports: Observations): Vector[(Key, Option[FetchSelection])] =
    reports.collect { case FetchObservation.Admitted(key, _, _, _, _, _, selected) =>
      key -> selected
    }

  test("admission retains the selected EB offer, invocation and score") {
    withClosure(
      for
        first <- clientOf(1)
        result <- observed(at(10), closures(held, 0, 1), holding, Map(1 -> Map(held -> at(3))))
        selected = admissions(result._2)
        _ = assertEquals(selected.size, 5)
        // the session goes: what is formatted later still has the original facts
        _ <- need(rt.closePeer[Tx](1))
      yield selected.foreach { (key, why) =>
        assertEquals(ClientRef(key.peer, key.invocation), first)
        assertEquals(why, Some(FetchSelection(at(10), Score.zero, Some(at(3)))))
      }
    )
  }

  // assignment

  test("untrusted oversized jobs reject without crashing or consuming another EB's credit") {
    val bad = movedTo(held, 4)
    val badJobs =
      LeiosJobPool.of(size(65536), 20000, byOffset(Vector(hashOf(Vector.empty) -> size(100000))))
    val both = addPoint(bad, EbProgress.BodyAcquired(badJobs))(holding)
    connected(oneJobCredit)(
      for
        updated <- assign(at(0), closures(held, 0).and(closures(bad, 0)), both)
        st <- facts
      yield
        assertEquals(st.ledger.usage(0), usageOf(52041, 0, 1))
        assertEquals(st.ledger.leases.values.toList.map(_.work.point), List(held))
        assertEquals(multiplicities(bad, updated), Map(0 -> 0))
    )
  }

  test("local forge acquisition is never requested from upstreams") {
    withState(out =>
      val both = PeerOffer(Some(maxBound), OfferedHalves.BodyAndClosure(size(1000)))
      assign(at(0), offering((0, target) -> both), out.markReceivingFromForge(target)) >>
        facts.map(st => assert(st.attempts.isEmpty))
    )
  }

  test("body and closure timestamps are independent and never renewed") {
    val body = OfferTimes.none.noted(at(1), OfferedHalves.Body(size(10)))
    val both = body.noted(at(4), OfferedHalves.Closure)
    assertEquals(body, OfferTimes(Some(at(1)), None))
    assertEquals(both, OfferTimes(Some(at(1)), Some(at(4))))
    assertEquals(both.noted(at(8), OfferedHalves.BodyAndClosure(size(10))), both)
    assertEquals(
      both.noted(at(0), OfferedHalves.Closure),
      OfferTimes(Some(at(1)), Some(at(0)))
    )
  }

  test("earliest closure offer wins without moving existing queued work") {
    val times: Times = Map(0 -> Map(held -> at(2)), 1 -> Map(held -> at(1)))
    val offers = closures(held, 0, 1)
    withClosure(
      for
        assigned <- assign(at(0), offers, holding, times)
        first <- facts
        _ <- assign(at(1), offers, assigned, times.updated(0, Map(held -> at(0))))
        after <- facts
      yield
        assertEquals(first.ledger.usage(1), usageOf(260205, 0, 5))
        assertEquals(first.ledger.usage(0), Usage.none)
        assertEquals(after.ledger, first.ledger)
        assertEquals(
          after.attempts.toList.map((key, a) => key -> a.request),
          first.attempts.toList.map((key, a) => key -> a.request)
        )
        assertEquals(
          after.sessions.map((peer, s) => peer -> s.queued),
          first.sessions.map((peer, s) => peer -> s.queued)
        )
    )
  }

  /** `penalty`: this many stalls at time 0. */
  private def penalty(n: Int): PeerPenalty =
    Iterator.iterate[PeerPenalty](PeerPenalty.Clear)(_.charge(at(0))).drop(n).next()

  /** Peer 0's closure penalty is one stall at time 0. */
  private val stalledOnce: Script[Unit] = facts.flatMap(st =>
    put(
      st.copy(sessions = st.sessions.updatedWith(0)(_.map(_.copy(closurePenalty = penalty(1)))))
    )
  )

  test("failure evidence outranks an earlier offer for new assignments") {
    val times: Times = Map(0 -> Map(held -> at(0)), 1 -> Map(held -> at(2)))
    withClosure(
      for
        _ <- stalledOnce
        _ <- assign(at(3), closures(held, 0, 1), holding, times)
        used <- usage(1)
      yield assertEquals(used, usageOf(260205, 0, 5))
    )
  }

  test("aging restores the earliest eligible offer on the same idle session") {
    val times: Times = Map(0 -> Map(held -> at(0)), 1 -> Map(held -> at(1)))
    val offers = closures(held, 0, 1)
    withClosure(
      for
        _ <- stalledOnce
        before <- facts
        rank = (now: Int) =>
          FetchDecision
            .closureSources(
              held,
              before.sessions.map((peer, s) => peer -> s.closureScore(at(now))),
              times,
              offers
            )
            .map(_._1)
        _ = assertEquals(rank(300), Vector(1, 0))
        _ = assertEquals(rank(600), Vector(0, 1))
        _ <- assign(at(600), offers, holding, times)
        after <- facts
      yield
        assertEquals(after.ledger.usage(0), usageOf(260205, 0, 5))
        assertEquals(
          after.sessions.map((peer, s) => peer -> s.invocation),
          before.sessions.map((peer, s) => peer -> s.invocation)
        )
    )
  }

  private def firstJobOf(p: EbPoint, out: Outstanding): LeiosJob =
    poolAt(p, out).lookup(LeiosJobId(0)).getOrElse(fail("missing job"))

  test("a full preferred source falls back and retained offers use released capacity") {
    val times: Times = Map(0 -> Map(held -> at(0)), 1 -> Map(held -> at(1)))
    val offers = closures(held, 0, 1)
    val older = FetchRequest.Transactions(
      movedTo(held, 1),
      NonEmptyMap.one(0, firstJobOf(held, holding))
    )
    connected(oneJobCredit)(
      for
        client <- clientOf(0)
        old <- enqueue(client, at(0), older).map(admitted)
        assigned <- assign(at(1), offers, holding, times)
        first <- facts
        _ <- need(rt.discardAttempt[Tx](old))
        _ <- assign(at(2), offers, assigned, times)
        after <- facts
      yield
        assertEquals(first.ledger.usage(1), usageOf(52041, 0, 1))
        assertEquals(first.ledger.leases.size, 2)
        assertEquals(after.ledger.usage(0), usageOf(52041, 0, 1))
        assertEquals(after.ledger.leases.size, 2)
    )
  }

  /** The held point's body asked of peer 0 at 0. */
  private val bodyHead: Script[Key] =
    clientOf(0)
      .flatMap(enqueue(_, at(0), FetchRequest.Body(held, size(1000), maxBound)))
      .map(admitted)

  test("a blocked preferred source cannot stall assignment to another source") {
    withClosure(
      for
        key <- bodyHead
        _ <- stall(key, 0, holding)
        _ <- assign(at(10), closures(held, 0, 1), holding)
        used <- usage(1)
      yield assertEquals(used, usageOf(260205, 0, 5))
    )
  }

  /** `trimToOneJob`. */
  private val oneJobLeft: LeiosJobPool =
    (1 to 4).foldLeft(poolAt(held, holding))((pool, id) => pool.complete(LeiosJobId(id)))
  private val holdingOneJob: Outstanding =
    addPoint(held, EbProgress.BodyAcquired(oneJobLeft))(nothing)
  private val second = movedTo(held, 6)

  test("global EB order and opposing source arrivals preserve scarce cross-EB capacity") {
    val both = addPoint(second, EbProgress.BodyAcquired(oneJobLeft))(holdingOneJob)
    val times: Times = Map(
      0 -> Map(held -> at(2), second -> at(1)),
      1 -> Map(held -> at(1), second -> at(2))
    )
    connected(oneJobCredit)(
      for
        _ <- assign(at(3), closures(held, 0, 1).and(closures(second, 0, 1)), both, times)
        st <- facts
      yield assertEquals(
        st.attempts.toList.map((key, a) => key.peer -> a.work),
        List(0 -> job(second), 1 -> job(held))
      )
    )
  }

  test("EB tier order precedes body work without changing body source order") {
    val both = addPoint(second, EbProgress.NoBody)(holdingOneJob)
    withClosure(
      for
        _ <- assign(at(0), closures(held, 0, 1).and(bodies(second, 0, 1, 2, 3)), both)
        st <- facts
        owners <- peersOf(Work.Body(second))
      yield
        val queued = st
          .sessions(0)
          .queued
          .toList
          .flatMap(c => st.attempts.get(AttemptKey(0, c.invocation, c.ordinal)))
        assertEquals(queued.map(_.work), List(job(held), Work.Body(second)))
        assertEquals(owners, List(0))
    )
  }

  // orders

  test("priority tiers and unknown horizon retain deterministic EB ordering") {
    def slots(horizon: Option[LeiosVotingHorizon]): Vector[Word64] =
      val (certified, high, low) = FetchDecision.priorityTiers(
        horizon,
        Vector(1L, 2L, 9L, 10L)
          .map(movedTo(target, _))
          .map(p => (p, ElectionFocus.Announced(p.hash), p.slot))
      )
      certified ++ high ++ low
    assertEquals(
      slots(Some(LeiosVotingHorizon(word(10), word(2)))),
      Vector(9L, 10L, 2L, 1L).map(word)
    )
    assertEquals(slots(None), Vector(1L, 2L, 9L, 10L).map(word))
  }

  private def ranked(p: EbPoint, stalls: Map[Int, Int], times: Times, offers: Offers): Vector[Int] =
    FetchDecision
      .closureSources(
        p,
        stalls.map((peer, n) => peer -> penalty(n).effectiveScore(at(0))),
        times,
        offers
      )
      .map(_._1)

  test("closure order uses arrival before address and failure before arrival") {
    val times: Times = Map(0 -> Map(target -> at(2)), 1 -> Map(target -> at(1)))
    val offers = closures(target, 0, 1)
    assertEquals(ranked(target, Map(0 -> 0, 1 -> 0), times, offers), Vector(1, 0))
    assertEquals(ranked(target, Map(0 -> 0, 1 -> 1), times, offers), Vector(0, 1))
  }

  test("opposing EB arrivals cannot be represented by one peer ordering") {
    val other = movedTo(target, 99)
    val times: Times = Map(
      0 -> Map(target -> at(2), other -> at(1)),
      1 -> Map(target -> at(1), other -> at(2))
    )
    val offers = closures(target, 0, 1).and(closures(other, 0, 1))
    assertEquals(ranked(target, Map(0 -> 0, 1 -> 0), times, offers), Vector(1, 0))
    assertEquals(ranked(other, Map(0 -> 0, 1 -> 0), times, offers), Vector(0, 1))
  }

  test("known equal times tie by registration and missing metadata remains usable") {
    val times: Times =
      Map(1 -> Map(target -> at(2)), 2 -> Map(target -> at(2)), 3 -> Map(target -> at(0)))
    val offers = closures(target, 0, 1, 2, 3).and(bodies(target, 4))
    assertEquals(
      ranked(target, Map(0 -> 0, 1 -> 0, 2 -> 0, 4 -> 0), times, offers),
      Vector(1, 2, 0)
    )
  }

  // hedging

  test("bodies hedge progressively through four peers only as each source stalls") {
    val offers = bodies(target, 0, 1, 2, 3)
    withState(out =>
      def leasesAfter(now: Int): Script[Int] = assign(at(now), offers, out) >> count
      for
        first <- leasesAfter(0)
        again <- leasesAfter(1)
        _ = assertEquals((first, again), (1, 1))
        _ <- List(0, 1, 2).traverse_(source =>
          for
            st <- facts
            key = st.ledger.leases.keys.toList.filter(_.peer == source) match
              case List(one) => one
              case other     => fail(s"one source body, not $other")
            _ <- stall(key, source * 10, out)
            hedged <- leasesAfter(source * 10 + 10)
            repeated <- leasesAfter(source * 10 + 10)
          yield assertEquals((hedged, repeated), (source + 2, source + 2))
        )
      yield ()
    )
  }

  test("body count across EBs is independent of TX byte credit") {
    val points = (1 to 5).toList.map(movedTo(target, _))
    val out = points.foldLeft(nothing)((o, p) => addPoint(p, EbProgress.NoBody)(o))
    val offers = points.foldLeft[Offers](Map.empty)((all, p) => all.and(bodies(p, 0)))
    withState(_ => assign(at(0), offers, out) >> usage(0).map(assertEquals(_, usageOf(0, 4, 4))))
  }

  test("pending winner suppresses new copies and interrupted winner permits retry") {
    withState(out =>
      for
        _ <- assign(at(0), bodies(target, 0), out)
        st <- facts
        key = st.attempts.keys.toList match
          case List(one) => one
          case other     => fail(s"one request expected, not $other")
        claimed <- need(rt.claimUseful[Tx](key))
        _ <- assign(at(0), bodies(target, 1, 2, 3), out)
        suppressed <- count
        _ <- need(rt.clearUnsubmitted[Tx](key, Work.Body(target)) >> rt.discardAttempt[Tx](key))
        _ <- assign(at(0), bodies(target, 0, 1, 2, 3), out)
        retried <- count
      yield
        assert(claimed)
        assertEquals((suppressed, retried), (1, 1))
    )
  }

  private val unbounded = PeerOffer(None, OfferedHalves.Body(size(10)))
  private val beyond: Word64 => Either[Unit, EbBounds] = _ => Left(())

  test("closure-only offers and missing trusted bounds cannot request a body") {
    withState(out =>
      assign(
        at(0),
        offering((0, target) -> unbounded).and(closures(target, 1)),
        out,
        forecast = beyond
      ) >> count.map(assertEquals(_, 0))
    )
  }

  test("a body offer survives a forecast miss and becomes requestable without another offer") {
    val offers = offering((0, target) -> unbounded)
    withState(out =>
      for
        waiting <- assign(at(0), offers, out, forecast = beyond)
        before <- count
        _ <- assign(at(1), offers, waiting)
        st <- facts
      yield
        assertEquals(before, 0)
        assertEquals(
          st.attempts.values.toList.map(_.request),
          List(FetchRequest.Body(target, size(10), maxBound))
        )
    )
  }

  private val everyPeer: Offers = closures(held, 0, 1, 2, 3)

  test("five full jobs fit a 260205-byte closure, with no eager TX copies") {
    withClosure(
      for
        updated <- assign(at(0), everyPeer, holding)
        st <- facts
      yield
        assertEquals(st.ledger.usage(0), usageOf(260205, 0, 5))
        assertEquals(st.ledger.leases.size, 5)
        assertEquals(updated.requestedJobs.size, 1)
        assertEquals(
          st.attempts.values.toList.map(_.request match
            case FetchRequest.Transactions(_, jobs) => jobs.length
            case FetchRequest.Body(_, _, _)         => fail("unexpected body")),
          List.fill(5)(1)
        )
    )
  }

  test("blocked heads progressively rescue followers without a fixed copy ceiling") {
    val jobs = (0 to 4).toList.map(job(held, _))
    withClosure(
      for
        assigned <- assign(at(0), everyPeer, holding)
        original <- facts
        key = original.attempts.firstKey
        _ <- stall(key, 0, assigned)
        hedged <- assign(at(10), everyPeer, assigned)
        raced <- facts
        _ = assertEquals(raced.ledger.leases.size, 10)
        _ = assertEquals(jobs.map(raced.ledger.copies), List.fill(5)(2))
        _ = assertEquals(
          raced.attempts.collect { case (k, a) if a.clock.head.isDefined => k }.toList,
          List(key)
        )
        rescue = raced.attempts.keys.find(_.peer == 1).getOrElse(fail("missing hedge"))
        _ <- stall(rescue, 10, hedged)
        expanded <- assign(at(20), everyPeer, hedged)
        third <- count
        _ <- assign(at(20), everyPeer, expanded)
        same <- count
        _ = assertEquals((third, same), (15, 15))
        // a reply ends the source's stall though its handling still waits
        client <- clientOf(0)
        _ <- need(rt.completeWire[Tx](client, key, at(20)))
        before <- facts
        _ = assert(!before.blocked(0))
        _ <- need(rt.closePeer[Tx](0))
        _ <- assign(at(21), everyPeer, expanded.removePeer(0))
        recovered <- facts
      yield
        assertEquals(
          recovered.attempts.get(rescue).map(_.clock),
          before.attempts.get(rescue).map(_.clock)
        )
        assertEquals(recovered.ledger.leases.size, 10)
    )
  }

  test("unwanted body head remains guarded and exposes its TX followers") {
    withClosure(
      for
        key <- bodyHead
        client = ClientRef(key.peer, key.invocation)
        _ <- commit(client, key) >> need(rt.observeSend[Tx](client, at(0)))
        assigned <- assign(at(0), closures(held, 0), holding)
        _ <- expire(at(10), assigned)
        _ <- assign(at(10), everyPeer, assigned)
        st <- facts
      yield
        assertEquals(st.ledger.leases.size, 11)
        assertEquals((0 to 4).toList.map(i => st.ledger.copies(job(held, i))), List.fill(5)(2))
    )
  }

  test("body possession and a separate full-closure offer are both required") {
    withClosure(
      for
        _ <- assign(at(0), bodies(held, 0), holding)
        withoutClosure <- count
        _ <- assign(at(0), everyPeer, addPoint(held, EbProgress.NoBody)(nothing))
        withoutBody <- count
      yield assertEquals((withoutClosure, withoutBody), (0, 0))
    )
  }

  // Scarab's own

  test("a pass takes only offers and times that cannot change under it") {
    // `compileErrors` takes literals only
    assertNoDiff(
      compileErrors(
        """def pass(t: FetchTransactions[Script, Int, Int], offers: Offers, times: Times) =
          FetchDecision[Int, Int].assignRequests(
            t, at(0), everywhere, None, times, offers, nothing)"""
      ),
      ""
    )
    assert(
      compileErrors(
        """def pass(
              t: FetchTransactions[Script, Int, Int],
              offers: scala.collection.mutable.Map[Int, Map[EbPoint, PeerOffer]],
              times: Times) =
          FetchDecision[Int, Int].assignRequests(
            t, at(0), everywhere, None, times, offers, nothing)"""
      ).nonEmpty
    )
    assert(
      compileErrors(
        """def pass(
              t: FetchTransactions[Script, Int, Int],
              offers: Map[Int, scala.collection.mutable.Map[EbPoint, PeerOffer]],
              times: Times) =
          FetchDecision[Int, Int].assignRequests(
            t, at(0), everywhere, None, times, offers, nothing)"""
      ).nonEmpty
    )
    assert(
      compileErrors(
        """def pass(
              t: FetchTransactions[Script, Int, Int],
              offers: Offers,
              times: scala.collection.mutable.Map[Int, Map[EbPoint, MonotonicTime]]) =
          FetchDecision[Int, Int].assignRequests(
            t, at(0), everywhere, None, times, offers, nothing)"""
      ).nonEmpty
    )
    assert(
      compileErrors(
        """def pass(
              t: FetchTransactions[Script, Int, Int],
              offers: Offers,
              times: Map[Int, scala.collection.mutable.Map[EbPoint, MonotonicTime]]) =
          FetchDecision[Int, Int].assignRequests(
            t, at(0), everywhere, None, times, offers, nothing)"""
      ).nonEmpty
    )
  }

  test("a further copy says why it was opened, and a first copy says nothing") {
    def causes(reports: Observations): Vector[(Int, HedgeCause)] =
      reports.collect { case FetchObservation.HedgeOpened(key, _, cause) => key.peer -> cause }
    withClosure(
      for
        first <- observed(at(0), everyPeer, holding)
        st <- facts
        head = st.attempts.firstKey
        _ <- stall(head, 0, first._1)
        next <- observed(at(10), everyPeer, first._1)
      yield
        assertEquals(causes(first._2), Vector.empty)
        // the overdue head's own job, and the four that wait behind it
        val byWork = next._2.collect { case FetchObservation.HedgeOpened(_, summary, cause) =>
          summary.work -> cause
        }.toMap
        val ofHead = st.attempts(head).work
        assertEquals(
          byWork,
          (0 to 4)
            .map(job(held, _))
            .map(w =>
              w -> (if w == ofHead then HedgeCause.OwnHeadExpiry else HedgeCause.BlockedFollower)
            )
            .toMap
        )
        assertEquals(causes(next._2).map(_._1), Vector.fill(5)(1))
    )
  }

  test("a pressure is reported once, and once more when it ends") {
    connected(oneJobCredit)(
      for
        first <- observed(at(0), closures(held, 0), holding)
        again <- observed(at(0), closures(held, 0), first._1)
        ended <- observed(at(0), Map.empty, again._1)
      yield
        assertEquals(pressures(first._2), Vector(Set(FetchLimit.TransactionCredit)))
        assertEquals(pressures(again._2), Vector.empty)
        assertEquals(pressures(ended._2), Vector(Set.empty[FetchLimit]))
    )
  }

  test("a refused draw advances the generator, and an unfit job is not drawn again in the pass") {
    // the first job is unfit at any source, the others fit together
    val (p, out) = addSized(5, 100000, 20000, 20000)(nothing)
    connected(oneJobCredit)(
      for
        next <- assign(at(0), closures(p, 0), out)
        used <- usage(0)
      yield
        // the generator after three draws over what the ones before left in the lowest bucket
        val (_, drawn) =
          (1 to 3).foldLeft((SortedSet.empty[Int], out.prng)) { case ((excluded, gen), _) =>
            val (id, _, _, rest) = poolAt(p, out)
              .pickLeastRequestedExcept(gen, excluded)
              .getOrElse(fail("three jobs"))
            (excluded + id.toInt, rest)
          }
        assertEquals(used, usageOf(40000, 0, 2))
        assertEquals(multiplicities(p, next), Map(0 -> 0, 1 -> 1, 2 -> 1))
        assertEquals(next.prng, drawn)
    )
  }

  test("a certified point is served before an earlier announced one") {
    val certified = competing.focusCertifiedEb(election(later), later.hash)
    connected(oneJobCredit)(
      assign(at(0), bothFrom0, certified) >> facts.map(st =>
        assertEquals(st.attempts.values.toList.map(_.work), List(job(later), job(early)))
      )
    )
  }

  /** The generator after one draw over the held closure. */
  private def drawnOnce(out: Outstanding): StdGen =
    poolAt(held, out)
      .pickLeastRequestedExcept(out.prng, SortedSet.empty)
      .fold(fail("five jobs"))(_._4)

  test("a blocked source costs one draw, and a source that has every job costs none") {
    withClosure(
      for
        key <- bodyHead
        _ <- stall(key, 0, holding)
        blocked <- assign(at(10), closures(held, 0), holding)
        taken <- assign(at(10), closures(held, 1), holding)
        repeated <- assign(at(10), closures(held, 1), taken)
      yield
        assertEquals(blocked, holding.copy(prng = drawnOnce(holding)))
        assertNotEquals(taken.prng, holding.prng)
        assertEquals(repeated, taken)
    )
  }

  test("an offer's own bounds go into the request, whatever the forecast says") {
    val own = EbBounds(size(1), size(2), word(3))
    val offers = offering((0, target) -> PeerOffer(Some(own), OfferedHalves.Body(size(10))))
    List(everywhere, beyond).foreach(forecast =>
      withState(out =>
        assign(at(0), offers, out, forecast = forecast) >> facts.map(st =>
          assertEquals(
            st.attempts.values.toList.map(_.request),
            List(FetchRequest.Body(target, size(10), own))
          )
        )
      )
    )
  }

  test("an admission reports the request, its timing and what its peer then holds") {
    val big = 4
    val rtt = RttObservation(FetchTimes.span(0.25), at(1))
    val (p, out) = addSized(5, 20000, 20000)(nothing)
    withClosure(
      for
        _ <- sample(7, Some(rtt))
        client <- need(rt.openClient[Tx](big, IsBigLedgerPeer.BigLedgerPeer, 7))
        _ <- State.modify[World](_.copy(settings = unequal))
        result <- observed(at(2), closures(p, big), out)
        st <- facts
      yield
        val admitted = result._2.collect { case a: FetchObservation.Admitted[Int] => a }
        assertEquals(admitted.size, 2)
        admitted.zipWithIndex.foreach { (a, n) =>
          val attempt = st.attempts(a.key)
          assertEquals(a.key, AttemptKey(big, client.invocation, ordinal(n.toLong)))
          assertEquals(a.request, RequestSummary(ordinal(n.toLong), attempt.work, size(20000)))
          assertEquals(a.serviceRate, unequal.serviceRate)
          assertEquals(a.timing, attempt.clock.snapshot)
          assertEquals(a.timing.source, RttSource.KeepAliveSample)
          assertEquals(a.at, at(2))
          assertEquals(
            a.usage,
            UsageSummary(
              PayloadBytes.of(size(20000L * (n + 1))),
              0,
              PayloadBytes.of(size(131072)),
              unequal.bodies
            )
          )
          assertEquals(a.selected, Some(FetchSelection(at(2), Score.zero, None)))
        }
    )
  }

  // #1688: the decision's half of "no second election for a re-announced endorser block until a
  // peer offers that point". That the voting round opens on the acquisition is the switch's to test.
  test(
    "an endorser block held at one slot is not asked for at another until that point is offered"
  ) {
    val again = movedTo(held, 9)
    val out = announced(again)(
      addPoint(held, EbProgress.BodyAcquired(LeiosJobPool.empty))(nothing)
    )
    withClosure(
      for
        unoffered <- observed(at(0), closures(held, 0, 1).and(bodies(held, 0, 1)), out)
        none <- count
        _ <- assign(at(1), bodies(again, 0, 1), unoffered._1)
        st <- facts
      yield
        assertEquals(unoffered, (out, Vector.empty))
        assertEquals(none, 0)
        assertEquals(
          st.attempts.values.toList.map(_.request),
          List(FetchRequest.Body(again, size(1000), maxBound))
        )
    )
  }

  // #1968, an approved deviation: a peer that lets a body request's deadline pass is charged a
  // body score, and its body requests hold back no peer without one.

  /** `peer`'s request for the body, if it holds one. */
  private def bodyLease(peer: Int, p: EbPoint): Script[Option[Key]] =
    ownersOf(Work.Body(p)).map(_.find(_.peer == peer))

  private def sent(key: Key, now: Int): Script[Unit] =
    val client = ClientRef(key.peer, key.invocation)
    commit(client, key) >> need(rt.observeSend[Tx](client, at(now)))

  private def replied(key: Key, p: EbPoint, now: Int): Script[Unit] =
    val client = ClientRef(key.peer, key.invocation)
    need(
      rt.completeWire[Tx](client, key, at(now)) >>
        rt.finishHandler[Tx](client, key, Work.Body(p), at(now))
    )

  /** The body at `t`: peer 0 offers it alone and is asked; a second later peer 1 offers it too and
    * answers as soon as it is asked; peer 0 answers a second after its deadline. Whether peer 1 was
    * asked a second after its offer, not only once peer 0's deadline passed.
    */
  private def bodyRound(p: EbPoint, t: Int)(out: Outstanding): Script[(Outstanding, Boolean)] =
    for
      first <- assign(at(t), bodies(p, 0), out)
      slow <- bodyLease(0, p).map(_.getOrElse(fail(s"peer 0 not asked for $p")))
      _ <- sent(slow, t)
      offered <- assign(at(t + 1), bodies(p, 0, 1), first)
      early <- bodyLease(1, p)
      _ <- early.traverse_(key => sent(key, t + 1) >> replied(key, p, t + 1))
      answered = early.fold(offered)(_ => offered.acquireEbBody(p, LeiosJobPool.empty))
      _ <- expire(at(t + 10), answered)
      later <- assign(at(t + 10), bodies(p, 0, 1), answered)
      rescue <- bodyLease(1, p)
      _ <- rescue.traverse_(key => sent(key, t + 10) >> replied(key, p, t + 10))
      _ <- replied(slow, p, t + 11)
    yield (later.acquireEbBody(p, LeiosJobPool.empty), early.isDefined)

  test("a peer that lets every body deadline pass holds back another's body once in ten minutes") {
    // ten endorser blocks twenty seconds apart, and one more once the score has faded
    val times = (0 until 10).map(_ * 20).toVector :+ 880
    val points = times.indices.toList.map(i => pointOf(10L + i, ('a' + i).toChar))
    val out = points.foldLeft(nothing)((o, p) => announced(p)(o))
    val asked = connected(FetchConfig.default)(
      points
        .zip(times)
        .foldM((out, Vector.empty[Boolean])) { case ((current, seen), (p, t)) =>
          bodyRound(p, t)(current).map((next, early) => (next, seen :+ early))
        }
        .map(_._2)
    )
    // the reference asks peer 1 for each only once peer 0's deadline has passed
    assertEquals(asked, Vector(false) ++ Vector.fill(9)(true) :+ false)
  }

  test("at any spacing, a body is held back only once the stalling peer's score has faded") {
    // whether each round's body waits for peer 0's deadline: when peer 0 has no body score, which a
    // stall gives it at the deadline and which fades to nothing 600 seconds later
    def model(times: Vector[Int]): Vector[Boolean] =
      times
        .foldLeft((Option.empty[Int], Vector.empty[Boolean])) { case ((charged, seen), t) =>
          val clear = charged.forall(at => t + 1 - at >= 600)
          (if clear then Some(t + 10) else charged, seen :+ !clear)
        }
        ._2
    List(12, 20, 45, 90, 200, 400, 650).foreach { spacing =>
      val times = Vector.tabulate(12)(_ * spacing)
      val points = times.indices.toList.map(i => pointOf(10L + i, ('a' + i).toChar))
      val out = points.foldLeft(nothing)((o, p) => announced(p)(o))
      val asked = connected(FetchConfig.default)(
        points
          .zip(times)
          .foldM((out, Vector.empty[Boolean])) { case ((current, seen), (p, t)) =>
            bodyRound(p, t)(current).map((next, early) => (next, seen :+ early))
          }
          .map(_._2)
      )
      val held = asked.count(!_)
      assertEquals(asked, model(times), s"$spacing seconds apart")
      assert(held <= 1 + times.last / 600, s"$held held back in ${times.last} seconds")
    }
  }

  test("offered at once, a body is asked of a peer without a body score before one with") {
    val (p, q) = (pointOf(10, 'a'), pointOf(11, 'b'))
    val out = announced(q)(announced(p)(nothing))
    connected(FetchConfig.default)(
      for
        charged <- bodyRound(p, 0)(out).map(_._1)
        _ <- assign(at(20), bodies(q, 0, 1), charged)
        owners <- peersOf(Work.Body(q))
      yield
        // the reference asks peer 0, the first in peer order
        assertEquals(owners, List(1))
    )
  }

  test("a copy opened beside a charged peer's live request says so") {
    val (p, q) = (pointOf(10, 'a'), pointOf(11, 'b'))
    val out = announced(q)(announced(p)(nothing))
    connected(FetchConfig.default)(
      for
        charged <- bodyRound(p, 0)(out).map(_._1)
        first <- assign(at(20), bodies(q, 0), charged)
        slow <- bodyLease(0, q).map(_.getOrElse(fail("peer 0 not asked")))
        _ <- sent(slow, 20)
        result <- observed(at(21), bodies(q, 0, 1), first)
      yield assertEquals(
        result._2.collect { case FetchObservation.HedgeOpened(key, summary, cause) =>
          (key.peer, summary.work, cause)
        },
        Vector((1, Work.Body(q), HedgeCause.ChargedBodySource))
      )
    )
  }
