// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.consensus.leios.fetch

import cats.data.{NonEmptyMap, NonEmptySet, State}
import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  BytesSize,
  EbBounds,
  ElId,
  IsBigLedgerPeer,
  JobCommitment,
  LeiosJob,
  LeiosJobId,
  LeiosJobPool,
  StdGen
}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint, LeiosTxHash}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

import FetchRuntime.given
import FetchRuntimeSuite.*

/** `Test/Consensus/Leios/LeiosFetch/Runtime.hs` of ouroboros-consensus ee9649b0, on the pure
  * transitions: each `atomically` of the reference is one run of a transition, and the readiness
  * flag is the notices told since it was last taken.
  *
  * Not here: "charge and blocked traces replay captured ownership exactly once" needs the traces
  * (S13). The cases whose fixture asks `workStillNeeded` of TX work take its answer as a predicate,
  * but for the one whose subject that answer is, which builds the outstanding state.
  */
class FetchRuntimeSuite extends munit.FunSuite:

  // effective readiness

  test("only a live physical release sets readiness") {
    val (ready, usage) = withClient(client =>
      for
        key <- admit(client, 0)
        _ <- takeReady
        _ <- need(rt.releaseAttempt[Tx](keyOf(99, 99, 99)))
        afterStale <- takeReady
        _ <- need(rt.releaseAttempt[Tx](key))
        _ <- need(rt.releaseAttempt[Tx](key).replicateA_(20))
        afterRelease <- takeReady
        again <- takeReady
        _ <- need(rt.releaseAttempt[Tx](key))
        afterRepeat <- takeReady
        usage <- facts.map(_.ledger.usage(0))
      yield (List(afterStale, afterRelease, again, afterRepeat), usage)
    )
    assertEquals(ready, List(false, true, false, false))
    assertEquals(usage, Usage.none)
  }

  test("pending cleanup distinguishes changed, accepted and obsolete owners") {
    val (ready, last) = withClient(client =>
      val work = bodyWork(0)
      for
        key <- admit(client, 0)
        _ <- takeReady
        _ <- need(rt.clearUnsubmitted[Tx](key, work) >> rt.settleReceipt[Tx](key, work))
        r1 <- takeReady
        c1 <- need(rt.claimUseful[Tx](key))
        _ <- need(rt.clearUnsubmitted[Tx](key, work))
        r2 <- takeReady
        _ <- need(rt.clearUnsubmitted[Tx](key, work))
        r3 <- takeReady
        c2 <- need(rt.claimUseful[Tx](key))
        _ <- need(rt.acceptReply[Tx](key, work))
        r4 <- takeReady
        _ <- need(rt.clearUnsubmitted[Tx](key, work) >> rt.acceptReply[Tx](key, work))
        r5 <- takeReady
        _ <- need(rt.settleReceipt[Tx](key, work))
        r6 <- takeReady
        _ <- need(rt.settleReceipt[Tx](key, work))
        r7 <- takeReady
        token <- claimReceivedBody(work.point).map(_.getOrElse(fail("local claim")))
        r8 <- takeReady
        _ <- need(rt.clearUnsubmitted[Tx](key, work) >> rt.settleReceipt[Tx](key, work))
        r9 <- takeReady
        _ <- need(rt.settleLocalBody[Tx](work.point, token))
        r10 <- takeReady
        replacement <- claimReceivedBody(work.point).map(_.getOrElse(fail("replacement")))
        _ <- takeReady
        _ <- need(
          rt.settleLocalBody[Tx](work.point, token) >> rt.settleReceipt[Tx](key, work) >>
            rt.clearUnsubmitted[Tx](key, work)
        )
        r11 <- takeReady
        held <- facts.map(_.pending.get(work))
        _ <- need(rt.settleLocalBody[Tx](work.point, replacement))
        r12 <- takeReady
      yield (
        List(c1, c2, r1, r2, r3, r4, r5, r6, r7, r8, r9, r10, r11, r12),
        held == Some(PendingClaim(PendingOwner.Local(replacement), Acceptance.Submitting))
      )
    )
    assertEquals(
      ready,
      List(true, true, false, true, false, true, false, true, false, true, false, true, false, true)
    )
    assert(last)
  }

  test("forge ownership notifies only on set membership changes") {
    val ready = withClient(_ =>
      val point = bodyWork(0).point
      for
        _ <- takeReady
        _ <- need(rt.releaseLocalForge[Tx](point))
        r1 <- takeReady
        _ <- need(rt.claimLocalForge[Tx](point))
        r2 <- takeReady
        _ <- need(rt.claimLocalForge[Tx](point))
        r3 <- takeReady
        _ <- need(rt.releaseLocalForge[Tx](point))
        r4 <- takeReady
        _ <- need(rt.releaseLocalForge[Tx](point))
        r5 <- takeReady
      yield List(r1, r2, r3, r4, r5)
    )
    assertEquals(ready, List(false, true, false, true, false))
  }

  test("commit is quiet while send, decode exit and terminal receipt still wake") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- takeReady
        committed <- need(rt.commitRequest[Tx](client, key))
        r1 <- takeReady
        d1 <- facts.map(_.nextDeadline)
        _ <- need(rt.observeSend[Tx](client, at(0)))
        r2 <- takeReady
        original <- facts.map(_.nextDeadline)
        _ <- need(
          rt.publishInput[Tx](client, InputPublication.Publishing) >>
            rt.publishInput[Tx](client, InputPublication.Publishing)
        )
        r3 <- takeReady
        d2 <- facts.map(_.nextDeadline)
        _ <- need(rt.publishInput[Tx](client, InputPublication.Waiting))
        r4 <- takeReady
        d3 <- facts.map(_.nextDeadline)
        _ <- need(rt.publishInput[Tx](client, InputPublication.Waiting))
        r5 <- takeReady
        _ <- need(rt.expireHeads[Tx](at(100000), _ => true))
        blockedBefore <- facts.map(_.blocked(0))
        _ <- need(rt.completeWire[Tx](client, key, at(100)))
        r6 <- takeReady
        current <- facts
      yield
        assert(committed)
        assertEquals(List(r1, r2, r3, r4, r5, r6), List(false, true, false, true, false, true))
        assertEquals(d1, None)
        assert(original.isDefined, "send return must activate the original deadline")
        assertEquals(d2, None)
        assertEquals(d3, original)
        assert(blockedBefore)
        assert(!current.blocked(0))
        assertEquals(current.attempts.get(key).flatMap(_.clock.receipt), Some(at(100)))
    )
  }

  test("obsolete callbacks neither alter nor wake a replacement invocation") {
    withClient(old =>
      val work = bodyWork(0)
      for
        key <- admit(old, 0)
        _ <- need(rt.closeClient[Tx](old))
        fresh <- open(0)
        next <- admit(fresh, 0)
        claimed <- need(rt.claimUseful[Tx](next))
        _ <- takeReady
        _ <- need(
          rt.releaseAttempt[Tx](key) >> rt.acceptReply[Tx](key, work) >>
            rt.clearUnsubmitted[Tx](key, work) >> rt.settleReceipt[Tx](key, work) >>
            rt.observeSend[Tx](old, at(100000)) >> rt.completeWire[Tx](old, key, at(100000)) >>
            rt.publishInput[Tx](old, InputPublication.Waiting) >>
            rt.finishHandler[Tx](old, key, work, at(100000)) >> rt.closeClient[Tx](old)
        )
        woken <- takeReady
        current <- facts
      yield
        assert(claimed)
        assert(!woken)
        assert(current.ledger.leases.contains(next))
        assertEquals(
          current.pending.get(work),
          Some(PendingClaim(PendingOwner.Network(next), Acceptance.Submitting))
        )
    )
  }

  test("explicit admission distinguishes credit, eligibility, protocol and lifetime refusals") {
    withClient(client =>
      def job(id: Int, bytes: Long) = jobRequest(bodyWork(0).point, id, bytes)
      def reject(request: FetchRequest, expected: AdmissionRejection): Script[Unit] =
        for
          before <- facts
          result <- enqueue(client, at(0), request)
          after <- facts
        yield
          assertEquals(result, Left(expected))
          assertEquals(after.ledger, before.ledger)
          assertEquals(after.attempts.keySet, before.attempts.keySet)
          assertEquals(
            after.sessions.get(0).map(_.nextOrdinal),
            before.sessions.get(0).map(_.nextOrdinal)
          )
          assertEquals(after.sessions.get(0).map(_.queued), before.sessions.get(0).map(_.queued))
      for
        primary <- enqueue(client, at(0), job(0, 262144)).map(admitted)
        _ <- reject(job(0, 262144), AdmissionRejection.WorkIneligible)
        _ <- reject(
          job(1, 1),
          AdmissionRejection.ReservationRejected(AdmissionError.TransactionCreditLimit)
        )
        _ <- reject(
          job(1, 262145),
          AdmissionRejection.ReservationRejected(AdmissionError.RequestExceedsCredit)
        )
        _ <- reject(job(1, 500001), AdmissionRejection.ProtocolInvalid)
        _ <- enqueue(client, at(0), job(1, 0)).map(admitted)
        _ <- enqueue(client, at(0), bodyRequest(0))
        usage <- facts.map(_.ledger.usage(0))
        _ <- need(
          commitTx(client, primary) >> rt.observeSend[Tx](client, at(0)) >>
            rt.expireHeads[Tx](at(100000), _ => true)
        )
        _ <- reject(job(2, 0), AdmissionRejection.SourceBlocked)
        _ <- need(rt.closeClient[Tx](client))
        closed <- enqueue(client, at(101000), job(2, 0))
      yield
        assertEquals(usage, usageOf(262144, 1, 3))
        assertEquals(closed, Left(AdmissionRejection.SourceClosed))
    )
    // A runtime of its own, open when its client opens and closing after.
    val whileClosing = (for
      original <- open(0)
      _ <- closing
      result <- enqueue(original, at(0), jobRequest(bodyWork(0).point, 0, 0))
    yield result).runA(World.initial).value
    assertEquals(whileClosing, Left(AdmissionRejection.SourceClosed))
  }

  test("explicit body and shared count refusals consume no credit or ordinal") {
    withClient(client =>
      for
        keys <- (0 to 3).toList.traverse(slot =>
          enqueue(client, at(0), bodyRequest(slot.toLong)).map(admitted)
        )
        fifth <- enqueue(client, at(0), bodyRequest(4))
        _ <- (0 to 145).toList.traverse_(id =>
          enqueue(client, at(0), jobRequest(bodyWork(0).point, id, 0)).map(admitted)
        )
        before <- facts.map(_.ledger.usage(0))
        counted <- enqueue(client, at(0), bodyRequest(4))
        _ <- need(rt.discardAttempt[Tx](keys.head))
        replacement <- enqueue(client, at(0), bodyRequest(4)).map(admitted)
        after <- facts.map(_.ledger.usage(0))
      yield
        assertEquals(
          fifth,
          Left(AdmissionRejection.ReservationRejected(AdmissionError.BodyCountLimit))
        )
        assertEquals(before, usageOf(0, 4, 150))
        assertEquals(
          counted,
          Left(AdmissionRejection.ReservationRejected(AdmissionError.RequestCountLimit))
        )
        assertEquals(replacement.ordinal, ordinal(150))
        assertEquals(after, usageOf(0, 4, 150))
    )
  }

  test("send classification agrees with the prior global rule across peer FIFOs") {
    for
      phase <- 0 to 2
      pipeline <- List(false, true)
    do
      withClient(client =>
        for
          other <- open(1)
          a <- admit(client, 0)
          b <- admit(client, 1)
          follower <- admit(client, 2)
          c <- admit(other, 3)
          _ <- need(
            commitTx(client, a) >> rt.observeSend[Tx](client, at(0)) >> commitTx(client, b) >>
              commitTx(other, c) >> rt.observeSend[Tx](other, at(0)) >>
              commitTx(client, follower).whenA(pipeline) >>
              rt.completeWire[Tx](client, a, at(100)).whenA(phase >= 1) >>
              rt.finishHandler[Tx](client, a, bodyWork(0), at(200)).whenA(phase >= 2)
          )
          before <- facts
          reference = before.attempts.exists((key, attempt) =>
            key != b && key.peer == b.peer && key.invocation == b.invocation &&
              attempt.commitment == Commitment.Committed &&
              attempt.settlement == Settlement.Open && attempt.clock.receipt.isEmpty
          )
          _ <- need(rt.observeSend[Tx](client, at(300)))
          after <- facts
        yield
          assertEquals(
            reference,
            phase == 0 || pipeline,
            "fixture covers cold and continuous cases"
          )
          assertEquals(
            after.attempts.get(b).flatMap(_.clock.sendReturn),
            Some(
              SendReturn(
                at(300),
                if reference then Pipelining.Continuous else Pipelining.Interrupted
              )
            )
          )
      )
  }

  test("each fast reply retains and removes only its own late-send descriptor") {
    withClient(client =>
      val keys = facts.map(_.attempts.keySet.toList)
      for
        other <- open(1)
        a <- admit(client, 0)
        b <- admit(other, 1)
        _ <- need(
          List((client, a, bodyWork(0)), (other, b, bodyWork(1))).traverse_((owner, key, work) =>
            commitTx(owner, key) >> rt.installReceiver[Tx](owner, key) >>
              rt.completeWire[Tx](owner, key, at(100)) >> checked(rt.claimUseful[Tx](key)) >>
              rt.acceptReply[Tx](key, work) >> rt.settleReceipt[Tx](key, work) >>
              rt.finishHandler[Tx](owner, key, work, at(200))
          )
        )
        k1 <- keys
        st <- facts
        _ <- need(rt.observeSend[Tx](client, at(300)))
        k2 <- keys
        _ <- need(rt.observeSend[Tx](other, at(400)))
        k3 <- keys
        c <- admit(client, 2)
        _ <- need(
          commitTx(client, c) >> rt.observeSend[Tx](client, at(500)) >>
            rt.completeWire[Tx](client, c, at(600)) >>
            rt.finishHandler[Tx](client, c, bodyWork(2), at(700))
        )
        k4 <- keys
      yield
        assertEquals(k1, List(a, b))
        assert(st.pending.isEmpty)
        assert(st.ledger.leases.isEmpty)
        assertEquals(k2, List(b))
        assertEquals(k3, Nil)
        assertEquals(k4, Nil)
    )
  }

  test("late network callbacks preserve replacement and unrelated local owners") {
    withClient(old =>
      for
        a <- admit(old, 0)
        claimed <- need(rt.claimUseful[Tx](a))
        _ <- need(
          rt.closeClient[Tx](old) >> rt.acceptReply[Tx](a, bodyWork(0)) >>
            rt.clearUnsubmitted[Tx](a, bodyWork(0))
        )
        accepted <- facts.map(_.pending.get(bodyWork(0)))
        _ <- need(rt.settleReceipt[Tx](a, bodyWork(0)))
        fresh <- open(0)
        b <- admit(fresh, 0)
        claimedAgain <- need(rt.claimUseful[Tx](b))
        local <- claimReceivedBody(bodyWork(1).point).map(_.getOrElse(fail("local claim")))
        _ <- need(
          rt.acceptReply[Tx](a, bodyWork(0)) >> rt.clearUnsubmitted[Tx](a, bodyWork(0)) >>
            rt.settleReceipt[Tx](a, bodyWork(0)) >>
            rt.finishHandler[Tx](old, a, bodyWork(0), at(1000))
        )
        st <- facts
        _ <- need(
          rt.settleLocalBody[Tx](bodyWork(1).point, local) >>
            rt.clearUnsubmitted[Tx](b, bodyWork(0))
        )
        emptied <- facts.map(_.pending.isEmpty)
      yield
        assert(claimed && claimedAgain)
        assertEquals(accepted, Some(PendingClaim(PendingOwner.Network(a), Acceptance.Accepted)))
        assertEquals(
          st.pending.toList,
          List(
            bodyWork(0) -> PendingClaim(PendingOwner.Network(b), Acceptance.Submitting),
            bodyWork(1) -> PendingClaim(PendingOwner.Local(local), Acceptance.Submitting)
          )
        )
        assert(st.ledger.leases.contains(b))
        assert(emptied)
    )
  }

  test("discard leaves other peer queues and replacement invocations intact") {
    withClient(old =>
      for
        other <- open(1)
        a <- admit(old, 0)
        b <- admit(other, 1)
        keep <- admit(old, 2)
        _ <- need(rt.discardAttempt[Tx](a))
        fromOld <- need(rt.takeRequest[Tx](old))
        fromOther <- need(rt.takeRequest[Tx](other))
        _ <- need(rt.closeClient[Tx](old))
        fresh <- open(0)
        c <- admit(fresh, 0)
        _ <- need(rt.discardAttempt[Tx](a))
        fromFresh <- need(rt.takeRequest[Tx](fresh))
        st <- facts
      yield
        assertEquals(fromOld.map(_._1), Some(keep))
        assertEquals(fromOther.map(_._1), Some(b))
        assertEquals(fromFresh.map(_._1), Some(c))
        assert(st.ledger.leases.contains(c))
        assert(st.ledger.leases.contains(b))
    )
  }

  test("admission freezes connection RTT while FIFO activation follows handler completion") {
    withClient(original =>
      def clock(key: Key)(st: RuntimeState[Reader, Int]): RequestClock =
        st.attempts.get(key).map(_.clock).getOrElse(fail(s"no attempt $key"))
      val req = bodyRequest(2)
      for
        _ <- sample(1, Some(RttObservation(TimeSpan.of(100.millis), at(0))))
        client <- need(
          rt.closeClient[Tx](original) >>
            rt.openClient[Tx](0, IsBigLedgerPeer.NotBigLedgerPeer, 1)
        )
        first <- admit(client, 1)
        _ <- need(commitTx(client, first) >> rt.observeSend[Tx](client, at(0)))
        _ <- sample(1, Some(RttObservation(TimeSpan.of(200.millis), at(1000))))
        second <- enqueue(client, at(1000), req).map(admitted)
        _ <- need(commitTx(client, second) >> rt.observeSend[Tx](client, at(1000)))
        before <- facts
        _ <- need(rt.completeWire[Tx](client, first, at(2000)))
        handling <- facts
        _ <- need(rt.finishHandler[Tx](client, first, bodyWork(1), at(3000)))
        after <- facts
        replacement <- need(
          rt.closeClient[Tx](client) >> rt.openClient[Tx](0, IsBigLedgerPeer.NotBigLedgerPeer, 0)
        )
        stale <- enqueue(client, at(4000), req)
        fresh <- enqueue(replacement, at(4000), req).map(admitted)
        current <- facts
      yield
        assertEquals(clock(first)(before).snapshot.roundTrip, TimeSpan.of(150.millis))
        assertEquals(clock(second)(before).snapshot.roundTrip, TimeSpan.of(300.millis))
        assertEquals(clock(first)(before).snapshot.source, RttSource.KeepAliveSample)
        assertEquals(clock(second)(before).head, None)
        assertEquals(clock(second)(handling).head, None)
        assertEquals(
          clock(second)(after).head,
          Some(HeadActivation(Some(at(2000)), Some(at(3000))))
        )
        assertEquals(clock(second)(after).snapshot, clock(second)(before).snapshot)
        assertEquals(stale, Left(AdmissionRejection.SourceClosed))
        assertEquals(clock(fresh)(current).snapshot.roundTrip, TimeSpan.of(500.millis))
        assertEquals(clock(fresh)(current).snapshot.source, RttSource.MissingRtt)
        assertNotEquals(fresh, second, "replacement has a distinct physical identity")
    )
  }

  test("known forge ownership keeps physical leases without charging redundant TX stalls") {
    withTxHeads((_, point, keys) =>
      for
        _ <- need(rt.claimLocalForge[Tx](point))
        initial <- facts
      yield
        val (expired, charges) = expireHeadsObserved(at(10000), stillNeeded)(initial)
        assertEquals(charges, Nil)
        assertEquals(keys.map(expired.ledger.leases.contains), keys.as(true))
    )
  }

  test("small jobs share peer credit across EBs and activate only the FIFO head") {
    withClient(client =>
      def request(id: Int) = jobRequest(point(5L + id % 2), id, 20000)
      def active(keys: List[Key])(st: RuntimeState[Reader, Int]) =
        keys.filter(key => st.attempts.get(key).flatMap(_.clock.deadline).isDefined)
      for
        offered <- (0 to 13).toList.traverse(id => enqueue(client, at(0), request(id)))
        keys = offered.flatMap(_.toOption)
        _ <- keys.traverse_(key => need(commitTx(client, key) >> rt.observeSend[Tx](client, at(0))))
        state <- facts
        _ <- need(rt.completeWire[Tx](client, keys.head, at(100)))
        arrived <- facts
        _ <- need(
          rt.finishHandler[Tx](client, keys.head, RuntimeState.workOf(request(0)), at(100))
        )
        finished <- facts
        replacement <- enqueue(client, at(100), request(13))
      yield
        assertEquals(keys.length, 13)
        assert(offered.last.isLeft)
        assertEquals(state.ledger.usage(0), usageOf(260000, 0, 13))
        assertEquals(active(keys)(state), keys.take(1))
        assertEquals(arrived.ledger.usage(0), usageOf(260000, 0, 13))
        assertEquals(finished.ledger.usage(0), usageOf(240000, 0, 12))
        assertEquals(active(keys)(finished), keys.slice(1, 2))
        assert(replacement.isRight, "settled credit admits the next whole job")
    )
  }

  test("zero-byte jobs are bounded by the command count despite free byte credit") {
    withClient(client =>
      for
        admitted <- (0 to 199).toList.traverse(id =>
          enqueue(client, at(0), jobRequest(bodyWork(0).point, id, 0, offset = 0))
        )
        st <- facts
      yield
        assertEquals(admitted.count(_.isRight), 150)
        assertEquals(st.ledger.usage(0), usageOf(0, 0, 150))
        assertEquals(st.ledger.leases.size, 150)
    )
  }

  test("old network or local cleanup cannot erase a transferred replacement owner") {
    withClient(client =>
      val work = bodyWork(0)
      for
        key <- admit(client, 0)
        claimed <- need(rt.claimUseful[Tx](key))
        token <- need(rt.transferBodyClaim[Tx](key)).map(_.getOrElse(fail("transfer")))
        _ <- need(
          rt.clearUnsubmitted[Tx](key, work) >> rt.settleReceipt[Tx](key, work) >>
            rt.closePeer[Tx](0)
        )
        held <- facts.map(_.pending.get(work))
        _ <- need(rt.settleLocalBody[Tx](work.point, token))
        replacement <- claimReceivedBody(work.point).map(_.getOrElse(fail("replacement")))
        _ <- need(rt.settleLocalBody[Tx](work.point, token))
        kept <- facts.map(_.pending.get(work))
        _ <- need(rt.settleLocalBody[Tx](work.point, replacement))
        emptied <- facts.map(_.pending.isEmpty)
      yield
        assert(claimed)
        assertEquals(held, Some(PendingClaim(PendingOwner.Local(token), Acceptance.Submitting)))
        assertNotEquals(replacement, token, "owner identities must never repeat")
        assertEquals(
          kept,
          Some(PendingClaim(PendingOwner.Local(replacement), Acceptance.Submitting))
        )
        assert(emptied)
    )
  }

  test("local pending owner survives peer removal and blocks another writer") {
    withClient(client =>
      val work = bodyWork(0)
      for
        key <- admit(client, 0)
        token <- claimReceivedBody(work.point).map(_.getOrElse(fail("local claim")))
        claimed <- need(rt.claimUseful[Tx](key))
        _ <- need(
          rt.closePeer[Tx](0) >> rt.closePeer[Tx](0) >> rt.clearUnsubmitted[Tx](key, work)
        )
        afterRemoval <- facts
        _ <- need(rt.settleLocalBody[Tx](work.point, token))
        emptied <- facts.map(_.pending.isEmpty)
      yield
        assert(!claimed)
        assertEquals(
          afterRemoval.pending.get(work),
          Some(PendingClaim(PendingOwner.Local(token), Acceptance.Submitting))
        )
        assert(!afterRemoval.workEligible(work))
        assert(emptied)
    )
  }

  test("progressive admission is authoritative for both body and TX copies") {
    List(true, false).foreach(body =>
      withProgressiveWork(body)((clients, req) =>
        def admitCopy(n: Int) = enqueue(clients(n), at(n * 10000L), req)
        def requireCopy(n: Int) = admitCopy(n).map(admitted)
        def refused(ns: Range) = ns.toList.traverse(admitCopy).map(_.forall(_.isLeft))
        def expireCopy(n: Int, key: Key) = need(
          commitTx(clients(n), key) >> rt.observeSend[Tx](clients(n), at(n * 10000L)) >>
            rt.expireHeads[Tx](at((n + 1) * 10000L), stillNeeded).void
        )
        val work = RuntimeState.workOf(req)
        for
          a <- requireCopy(0)
          r1 <- refused(1 to 3)
          _ <- expireCopy(0, a)
          b <- requireCopy(1)
          r2 <- refused(2 to 3)
          _ <- expireCopy(1, b)
          c <- requireCopy(2)
          r3 <- refused(3 to 3)
          _ <- expireCopy(2, c)
          d <- requireCopy(3)
          state <- facts
          _ <- need(rt.closePeer[Tx](3))
          after <- facts
          _ <- need(rt.closePeer[Tx](0) >> rt.closePeer[Tx](1) >> rt.closePeer[Tx](2))
          remaining <- facts
          fresh <- open(0)
          key <- enqueue(fresh, at(50000), req)
        yield
          assert(r1 && r2 && r3, s"body: $body")
          assertEquals(state.workOwners(work).length, 4)
          assert(!state.workEligible(work))
          assert(after.workEligible(work))
          assert(!after.ledger.leases.contains(d))
          assert(remaining.workEligible(work))
          assert(key.isRight, "all prior copies retired permits a new primary")
      )
    )
  }

  test("queued body and TX followers can be rescued without their own timer") {
    List(true, false).foreach(body =>
      withProgressiveWork(body)((clients, req) =>
        val first = clients(0)
        for
          blocker <- enqueue(first, at(0), bodyRequest(0)).map(admitted)
          _ <- need(commitTx(first, blocker) >> rt.observeSend[Tx](first, at(0)))
          follower <- enqueue(first, at(0), req).map(admitted)
          copy <- enqueue(clients(1), at(0), req)
          _ <- need(rt.expireHeads[Tx](at(10000), stillNeeded))
          state <- facts
          rescue <- enqueue(clients(1), at(10000), req)
        yield
          assert(copy.isLeft)
          assertEquals(state.attempts.get(follower).map(_.clock.head), Some(None))
          assertEquals(score(state), 0.0)
          assert(rescue.isRight, "blocked follower is eligible")
      )
    )
  }

  test("terminal receipt and local work do not count as a stalled copy") {
    List(true, false).foreach(body =>
      withProgressiveWork(body)((clients, req) =>
        val (first, second, third) = (clients(0), clients(1), clients(2))
        val work = RuntimeState.workOf(req)
        for
          a <- enqueue(first, at(0), req).map(admitted)
          _ <- need(
            commitTx(first, a) >> rt.observeSend[Tx](first, at(0)) >>
              rt.expireHeads[Tx](at(10000), stillNeeded)
          )
          b <- enqueue(second, at(10000), req).map(admitted)
          _ <- need(
            commitTx(second, b) >> rt.observeSend[Tx](second, at(10000)) >>
              rt.expireHeads[Tx](at(20000), stillNeeded) >>
              rt.completeWire[Tx](first, a, at(20000))
          )
          terminal <- enqueue(third, at(20000), req)
          _ <- need(
            checked(rt.claimUseful[Tx](a)) >> rt.acceptReply[Tx](a, work) >>
              rt.finishHandler[Tx](first, a, work, at(20000)) >> rt.closeClient[Tx](first)
          )
          accepted <- enqueue(third, at(20000), req)
          _ <- need(rt.settleReceipt[Tx](a, work))
          replacement <- enqueue(third, at(20000), req)
        yield
          assert(terminal.isLeft && accepted.isLeft)
          assert(replacement.isRight, "unconfirmed receipt permits further recovery")
      )
    )
  }

  test("TX head charges once, followers wait, and later cross-EB expiry charges again") {
    withTxHeads((client, point, keys) =>
      val (a, b) = (keys(0), keys(1))
      for
        before <- facts
        failed = expireHeads(at(10000), stillNeeded)(before)
        _ <- put(failed)
        _ <- need(
          rt.completeWire[Tx](client, a, at(10000)) >>
            rt.finishHandler[Tx](client, a, Work.Job(point, LeiosJobId(0)), at(10000))
        )
        recovered <- facts
      yield
        assertEquals(score(failed), 1.0)
        assert(failed.blocked(0))
        assertEquals(score(expireHeads(at(20000), stillNeeded)(failed)), 1.0)
        assertEquals(score(recovered), 1.0)
        val again = expireHeads(at(20000), stillNeeded)(recovered)
        assert(
          (score(again) - (1 + math.pow(2, -10.0 / 600))).abs < 1e-12,
          "the previous stall ages before the next charge"
        )
        assertEquals(
          again.attempts.get(b).map(_.work),
          Some(Work.Job(slot(point, 6), LeiosJobId(0)))
        )
    )
  }

  test("exact charge observations identify only the qualifying immutable head") {
    withTxHeads((_, point, keys) =>
      facts.map(before =>
        val (expired, charges) = expireHeadsObserved(at(10000), stillNeeded)(before)
        assertEquals(charges.map(_.attempt), keys.take(1))
        assertEquals(charges.map(_.at), List(at(10000)))
        assertEquals(charges.map(_.before.savedScore.toDouble), List(0.0))
        assertEquals(charges.map(_.after.savedScore.toDouble), List(1.0))
        assertEquals(charges.map(_.work), List(Work.Job(point, LeiosJobId(0))))
        assertEquals(expireHeadsObserved(at(20000), stillNeeded)(expired)._2, Nil)
        // A later observation does not replace the evidence captured.
        assertEquals(score(expireHeads(at(30000), stillNeeded)(expired)), 1.0)
        assertEquals(charges.map(_.after.savedScore.toDouble), List(1.0))
        assertEquals(
          expireHeadsObserved(at(10000), stillNeeded)(acceptedElsewhere(before, point))._2,
          Nil
        )
      )
    )
  }

  test("obsolete and unfocused TX heads keep physical debt without a failure penalty") {
    withTxHeads((_, first, _) =>
      facts.map(before =>
        val pool = LeiosJobPool.of(
          bytes(65536),
          128,
          SortedMap(0 -> (LeiosTxHash.fromBytes(Bytes(Vector.fill(32)(0.toByte))), bytes(1000)))
        )
        val out = List(first, slot(first, 6)).foldLeft(
          FetchOutstanding.empty[Int](StdGen.mk(0), Word64.fromUnsigned(0))
        )((o, p) =>
          o.recordReferencedPoint(p, None)
            .acquireEbBody(p, pool)
            .focusElectionIfUnfocused(ElId(p.slot, Bytes(Vector.fill(28)(0.toByte))), p.hash)
        )
        assertEquals(score(expireHeads(at(10000), out.stillNeeds)(before)), 1.0, "still needed")
        List(
          "completed" -> out.copy(ebState = out.ebState - first),
          "pruned" -> out.copy(ebState = out.ebState.empty),
          "unfocused" -> out.copy(elFocus = out.elFocus.empty),
          "all jobs completed" -> out.abandonClosure(first)
        ).foreach { (label, current) =>
          val (expired, charges) = expireHeadsObserved(at(10000), current.stillNeeds)(before)
          assertEquals(charges, Nil, label)
          assertEquals(score(expired), 0.0, label)
          assert(expired.blocked(0), s"$label keeps FIFO debt")
          assertEquals(expired.ledger, before.ledger, label)
        }
      )
    )
  }

  test("forgiving a live session's score does not unblock its physical head") {
    withTxHeads((client, point, _) =>
      for
        before <- facts
        expired = expireHeads(at(10000), stillNeeded)(before)
        _ <- put(expired)
        fresh <- enqueue(
          client,
          at(610000),
          FetchRequest.Body(slot(point, 99), bytes(1000), EbBounds.zero)
        )
      yield
        val session = expired.sessions(0)
        assert(session.closureScore(at(609000)).toDouble > 0, "evidence lasts until the boundary")
        assertEquals(session.closureScore(at(610000)), Score.zero)
        assert(expired.blocked(0))
        assert(fresh.isLeft)
    )
  }

  test("another complete pending copy suppresses a failure charge") {
    withTxHeads((_, point, _) =>
      facts.map(before =>
        val expired = expireHeads(at(10000), stillNeeded)(acceptedElsewhere(before, point))
        assertEquals(score(expired), 0.0)
        assert(expired.blocked(0))
      )
    )
  }

  test("TX input publication and original receipt protect scoring from local delay") {
    withTxHeads((client, point, keys) =>
      for
        _ <- need(rt.publishInput[Tx](client, InputPublication.Publishing))
        protectedState <- facts
        _ <- need(
          rt.publishInput[Tx](client, InputPublication.Waiting) >>
            rt.completeWire[Tx](client, keys.head, at(100))
        )
        received <- facts
        _ <- need(
          rt.finishHandler[Tx](client, keys.head, Work.Job(point, LeiosJobId(0)), at(20000))
        )
        ready <- facts
      yield
        assertEquals(score(expireHeads(at(10000), stillNeeded)(protectedState)), 0.0)
        assertEquals(score(expireHeads(at(10000), stillNeeded)(received)), 0.0)
        assertEquals(score(expireHeads(at(20000), stillNeeded)(ready)), 0.0)
    )
  }

  test("removal/reconnect clears evidence and old callbacks cannot penalize replacement") {
    withTxHeads((old, _, keys) =>
      for
        before <- facts
        _ <- put(expireHeads(at(10000), stillNeeded)(before))
        _ <- need(
          rt.closePeer[Tx](0) >> rt.openClient[Tx](0, IsBigLedgerPeer.NotBigLedgerPeer, 0) >>
            rt.completeWire[Tx](old, keys.head, at(30000)) >>
            rt.observeSend[Tx](old, at(30000)) >> rt.closeClient[Tx](old)
        )
        fresh <- facts
      yield
        assertEquals(score(fresh), 0.0)
        assertEquals(fresh.sessions.size, 1)
    )
  }

  test("body expiry never earns a closure-service penalty") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(commitTx(client, key) >> rt.observeSend[Tx](client, at(0)))
        before <- facts
      yield
        val expired = expireHeads(at(10000), noWork)(before)
        assertEquals(score(expired), 0.0)
        assert(expired.blocked(0))
    )
  }

  test("fast reply reconciles send return without retaining a lease") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(
          commitTx(client, key) >> rt.installReceiver[Tx](client, key) >>
            rt.completeWire[Tx](client, key, at(50)) >> checked(rt.claimUseful[Tx](key)) >>
            rt.acceptReply[Tx](key, bodyWork(0)) >>
            rt.finishHandler[Tx](client, key, bodyWork(0), at(70))
        )
        before <- facts
        _ <- need(rt.observeSend[Tx](client, at(100)))
        after <- facts
        _ <- need(rt.settleReceipt[Tx](key, bodyWork(0)))
        settled <- facts
      yield
        assertEquals(before.attempts.size, 1)
        assertEquals(before.ledger.leases.size, 0)
        assertEquals(after.attempts.size, 0)
        assertEquals(after.pending.size, 1)
        assertEquals(settled.pending.size, 0)
    )
  }

  test("blocked local handler gives successor no running timer") {
    withClient(client =>
      for
        a <- admit(client, 0)
        b <- admit(client, 1)
        _ <- need(
          commitTx(client, a) >> rt.observeSend[Tx](client, at(0)) >> commitTx(client, b) >>
            rt.observeSend[Tx](client, at(10)) >> rt.completeWire[Tx](client, a, at(200))
        )
        busy <- facts
        _ <- need(rt.finishHandler[Tx](client, a, bodyWork(0), at(700)))
        ready <- facts
      yield
        assertEquals(busy.nextDeadline, None)
        assert(!expireHeads(at(10000), noWork)(busy).blocked(0), "follower not expired")
        assertEquals(ready.nextDeadline, Some(at(1200)))
    )
  }

  test("bounded input publication protects expiry without renewing it") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(
          commitTx(client, key) >> rt.observeSend[Tx](client, at(0)) >>
            rt.publishInput[Tx](client, InputPublication.Publishing)
        )
        protectedState <- facts
        _ <- need(rt.publishInput[Tx](client, InputPublication.Waiting))
        resumed <- facts
      yield
        assertEquals(protectedState.nextDeadline, None)
        assert(!expireHeads(at(2000), noWork)(protectedState).blocked(0), "publication protected")
        assert(expireHeads(at(2000), noWork)(resumed).blocked(0), "original deadline expires")
    )
  }

  test("old callbacks cannot affect replacement invocation") {
    withClient(old =>
      for
        key <- admit(old, 0)
        _ <- need(rt.closePeer[Tx](0))
        fresh <- open(0)
        freshKey <- admit(fresh, 0)
        _ <- need(
          rt.finishHandler[Tx](old, key, bodyWork(0), at(100000)) >>
            rt.completeWire[Tx](old, key, at(100000)) >> rt.observeSend[Tx](old, at(100000)) >>
            rt.closeClient[Tx](old)
        )
        st <- facts
      yield
        assert(st.ledger.leases.contains(freshKey))
        assertEquals(st.attempts.size, 1)
    )
  }

  test("sibling removal cannot erase a submitting handler's claim") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(
          commitTx(client, key) >> rt.installReceiver[Tx](client, key) >>
            rt.completeWire[Tx](client, key, at(100)) >> checked(rt.claimUseful[Tx](key)) >>
            rt.closePeer[Tx](0) >> rt.acceptReply[Tx](key, bodyWork(0)) >>
            rt.finishHandler[Tx](client, key, bodyWork(0), at(200))
        )
        held <- facts.map(_.pending.values.toList)
        _ <- need(rt.settleReceipt[Tx](key, bodyWork(0)))
        emptied <- facts.map(_.pending.isEmpty)
      yield
        assertEquals(held, List(PendingClaim(PendingOwner.Network(key), Acceptance.Accepted)))
        assert(emptied)
    )
  }

  test("submitting claims survive repeated removal until their owner cleans up") {
    withClient(client =>
      for
        a <- admit(client, 0)
        b <- admit(client, 1)
        _ <- need(
          checked(rt.claimUseful[Tx](a)) >> checked(rt.claimUseful[Tx](b)) >>
            rt.acceptReply[Tx](a, bodyWork(0)) >> rt.closePeer[Tx](0) >> rt.closePeer[Tx](0)
        )
        both <- facts.map(_.pending.size)
        _ <- need(rt.clearUnsubmitted[Tx](b, bodyWork(1)))
        st <- facts
        _ <- need(rt.settleReceipt[Tx](a, bodyWork(0)))
        emptied <- facts.map(_.pending.isEmpty)
      yield
        assertEquals(both, 2)
        assertEquals(
          st.pending.values.toList,
          List(PendingClaim(PendingOwner.Network(a), Acceptance.Accepted))
        )
        assert(st.ledger.leases.isEmpty)
        assert(emptied)
    )
  }

  // Beyond the reference's cases: the faults it throws, which leave the facts as they were.

  test("a send return while the handler holds the reply activates no head") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(
          commitTx(client, key) >> rt.completeWire[Tx](client, key, at(50)) >>
            rt.observeSend[Tx](client, at(100))
        )
        busy <- facts
        _ <- need(rt.finishHandler[Tx](client, key, bodyWork(0), at(150)))
        finished <- facts
      yield
        assertEquals(busy.attempts.get(key).map(_.clock.head), Some(None))
        assertEquals(finished.attempts.get(key), None, "settled after its send returned")
    )
  }

  test("a request for a point forged here is not committed") {
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(rt.claimLocalForge[Tx](bodyWork(0).point))
        forged <- need(rt.commitRequest[Tx](client, key))
        _ <- need(rt.releaseLocalForge[Tx](bodyWork(0).point))
        released <- need(rt.commitRequest[Tx](client, key))
        again <- need(rt.commitRequest[Tx](client, key))
      yield assertEquals(List(forged, released, again), List(false, true, false))
    )
  }

  // `Ownership.hs:593-607` at ee9649b0: "queued forge suppresses both body and TX dispatch".
  test("queued forge suppresses both body and TX dispatch") {
    val (body, transactions, committed) = withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(rt.claimLocalForge[Tx](bodyWork(0).point))
        st <- facts
        committed <- need(rt.commitRequest[Tx](client, key))
      yield (
        st.workEligible(bodyWork(0)),
        st.workEligible(Work.Job(point(0), LeiosJobId(0))),
        committed
      )
    )
    assertEquals((body, transactions, committed), (false, false, false))
  }

  // `withLeiosFetchWorkers` (`Kernel.hs:656` at ee9649b0) clears the forge claims directly.
  test("the forge claims all go at once, waking nobody, and none to clear writes nothing") {
    withClient(_ =>
      for
        _ <- need(rt.claimLocalForge[Tx](bodyWork(0).point))
        _ <- need(rt.claimLocalForge[Tx](bodyWork(1).point))
        _ <- takeReady
        _ <- need(rt.clearLocalForges[Tx])
        cleared <- facts
        woken <- takeReady
        _ <- need(rt.clearLocalForges[Tx])
        again <- facts
      yield
        assertEquals(cleared.localForges.toList, Nil)
        assert(!woken, "clearing the claims woke the coordinator")
        assert(again eq cleared, "clearing no claims wrote the facts")
    )
  }

  test("a request done with before it was taken is skipped") {
    withClient(client =>
      for
        a <- admit(client, 0)
        b <- admit(client, 1)
        _ <- need(
          commitTx(client, a) >> rt.installReceiver[Tx](client, a) >>
            rt.completeWire[Tx](client, a, at(50)) >>
            rt.finishHandler[Tx](client, a, bodyWork(0), at(60)) >>
            rt.observeSend[Tx](client, at(100))
        )
        gone <- facts.map(_.attempts.contains(a))
        taken <- need(rt.takeRequest[Tx](client))
        empty <- need(rt.takeRequest[Tx](client))
      yield
        assert(!gone)
        assertEquals(taken.map(_._1), Some(b))
        assertEquals(empty, None)
    )
  }

  test("only an admitted request reads its session's round trip") {
    withClient(client =>
      def unread(client: ClientRef[Int], request: FetchRequest) =
        rt.enqueueRequest[Tx](client, at(0), _ => fail("a refusal read a round trip"), request)
      val full = AdmissionRejection.ReservationRejected(AdmissionError.BodyCountLimit)
      for
        admissions <- (1 to 4).toList.traverse(admit(client, _))
        exhausted <- need(unread(client, bodyRequest(5)))
        _ <- facts.flatMap(st => put(st.copy(localForges = st.localForges + bodyWork(6).point)))
        ineligible <- need(unread(client, bodyRequest(6)))
        _ <- commit(client, admissions.head) >> need(rt.observeSend[Tx](client, at(0)))
        _ <- facts.map(expireHeads(at(10000), _ => true)).flatMap(put)
        blocked <- need(unread(client, bodyRequest(5)))
        _ <- need(rt.closeClient[Tx](client))
        closed <- need(unread(client, bodyRequest(5)))
      yield
        assertEquals(exhausted, Left(full))
        assertEquals(ineligible, Left(AdmissionRejection.WorkIneligible))
        assertEquals(blocked, Left(AdmissionRejection.SourceBlocked))
        assertEquals(closed, Left(AdmissionRejection.SourceClosed))
    )
  }

  test("a fault of the caller leaves the facts as they were") {
    withClient(client =>
      for
        before <- facts
        twice <- atomically(rt.openClient[Tx](0, IsBigLedgerPeer.NotBigLedgerPeer, 0))
        geometry <- atomically(
          rt.enqueueRequest[Tx](
            client,
            at(0),
            _ => None,
            FetchRequest.Transactions(
              bodyWork(0).point,
              NonEmptyMap.of(0 -> job(0, 1), 1 -> job(1, 1))
            )
          )
        )
        missing <- atomically(rt.installReceiver[Tx](client, keyOf(0, 0, 7)))
        after <- facts
        _ <- need(rt.closeClient[Tx](client))
        gone <- atomically(rt.takeRequest[Tx](client))
        _ <- closing
        refused <- atomically(rt.openClient[Tx](1, IsBigLedgerPeer.NotBigLedgerPeer, 0))
      yield
        assertEquals(twice.void, Left(RuntimeError.SessionExists))
        assertEquals(geometry.void, Left(RuntimeError.InvalidRequestGeometry))
        assertEquals(missing, Left(RuntimeError.ClientClosed))
        assertEquals(after, before)
        assertEquals(gone.void, Left(RuntimeError.ClientClosed))
        assertEquals(refused.void, Left(RuntimeError.ClientClosed))
    )
  }

  // #1968, an approved deviation: a body request's stall is charged to its peer's body score.

  test("an overdue body head charges the body score, once, on a job's own conditions") {
    val wanted: Work[EbPoint] => Boolean = _ => true
    withClient(client =>
      for
        key <- admit(client, 0)
        _ <- need(commitTx(client, key) >> rt.observeSend[Tx](client, at(0)))
        before <- facts
      yield
        val (expired, charges) = expireHeadsObserved(at(10000), wanted)(before)
        val session = expired.sessions(0)
        assertEquals(charges.map(_.attempt), List(key))
        assertEquals(charges.map(_.work), List(bodyWork(0)))
        assertEquals(charges.map(_.after.savedScore.toDouble), List(1.0))
        assertEquals(session.bodyScore(at(10000)).toDouble, 1.0)
        assertEquals(session.bodyStanding(at(10000)), BodyStanding.Charged)
        assertEquals(session.closureScore(at(10000)), Score.zero, "the closure score is a job's")
        assertEquals(expireHeadsObserved(at(20000), wanted)(expired)._2, Nil, "charged once")
        assertEquals(session.bodyStanding(at(610000)), BodyStanding.Clear, "faded")
        List(
          "not needed" -> (noWork, before),
          "forged here" -> (wanted, before.copy(localForges = before.localForges + point(0))),
          "pending" -> (
            wanted,
            before.copy(pending =
              before.pending.updated(
                bodyWork(0),
                PendingClaim(PendingOwner.Network(keyOf(1, 99, 0)), Acceptance.Accepted)
              )
            )
          )
        ).foreach { case (label, (rule, st)) =>
          val (after, none) = expireHeadsObserved(at(10000), rule)(st)
          assertEquals(none, Nil, label)
          assertEquals(after.sessions(0).bodyScore(at(10000)), Score.zero, label)
          assert(after.blocked(0), s"$label: the head is overdue all the same")
        }
    )
  }

  test("a peer without a body score may copy a body beside a charged peer's live request") {
    withProgressiveWork(body = true)((clients, req) =>
      val work = RuntimeState.workOf(req)
      val wanted: Work[EbPoint] => Boolean = _ => true
      for
        slow <- enqueue(clients(0), at(0), req).map(admitted)
        _ <- need(commitTx(clients(0), slow) >> rt.observeSend[Tx](clients(0), at(0)))
        _ <- need(rt.expireHeads[Tx](at(10000), wanted))
        late <- facts.map(_.attempts(slow))
        _ <- need(
          rt.completeWire[Tx](clients(0), slow, at(11000)) >>
            rt.finishHandler[Tx](clients(0), slow, late.work, at(11000))
        )
        // peer 0, charged and not blocked, holds the next copy
        again <- enqueue(clients(0), at(12000), req).map(admitted)
        held <- facts
        clear <- enqueue(clients(1), at(12000), req)
        doubled <- facts
        charged <- enqueue(clients(2), at(12000), req)
      yield
        assert(!held.blocked(0), "peer 0 is not blocked")
        assert(!held.workEligible(work), "the reference's rule refuses the copy")
        assert(held.workEligibleFor(held.sessions(1), work, at(12000)), "Scarab's admits it")
        assert(clear.isRight, s"a peer without a body score is admitted: $clear")
        assertEquals(doubled.workOwners(work).map(_.peer), List(0, 1))
        // peer 1 is neither blocked nor charged, so no further copy goes beside it
        assertEquals(charged, Left(AdmissionRejection.WorkIneligible))
        assertEquals(again.peer, 0)
    )
  }

object FetchRuntimeSuite:
  /** Which round-trip sample a session reads: a key of the world's samples. */
  type Reader = Int
  type Key = AttemptKey[Int]
  type Tx[A] = FetchRuntime.Transact[Reader, Int, A]

  val rt: FetchRuntime[Reader, Int] = FetchRuntime[Reader, Int]
  val config: FetchConfig = FetchConfig.default

  def env(admission: Admission, settings: FetchConfig = config): RuntimeEnv =
    RuntimeEnv(settings, admission)

  /** The facts, the samples each reader gives, whether the runtime closes, the readiness flag, set
    * by a notice and cleared when taken, and the configuration.
    */
  final case class World(
      state: RuntimeState[Reader, Int],
      samples: Map[Reader, Option[RttObservation]],
      admission: Admission,
      ready: Boolean,
      settings: FetchConfig
  )

  object World:
    val initial: World = World(RuntimeState.empty, Map.empty, Admission.Open, false, config)

  type Script[A] = State[World, A]

  /** One `atomically`: the transition's run, its notice raising the flag; a fault changes nothing.
    */
  def atomically[A](tx: Tx[A]): Script[Either[RuntimeError, A]] = State(world =>
    tx.run(env(world.admission, world.settings), world.state) match
      case Left(error) => (world, Left(error))
      case Right((notice, state, value)) =>
        (
          world.copy(state = state, ready = world.ready || notice == RuntimeNotice.Notify),
          Right(value)
        )
  )

  def need[A](tx: Tx[A]): Script[A] =
    atomically(tx).map(_.fold(error => munit.Assertions.fail(s"runtime fault: $error"), identity))

  /** `takeRuntimeReady`. */
  val takeReady: Script[Boolean] = State(world => (world.copy(ready = false), world.ready))
  val facts: Script[RuntimeState[Reader, Int]] = State.inspect(_.state)
  def put(state: RuntimeState[Reader, Int]): Script[Unit] = State.modify(_.copy(state = state))
  val closing: Script[Unit] = State.modify(_.copy(admission = Admission.Closing))
  def sample(reader: Reader, rtt: Option[RttObservation]): Script[Unit] =
    State.modify(world => world.copy(samples = world.samples.updated(reader, rtt)))

  def open(peer: Int, reader: Reader = 0): Script[ClientRef[Int]] =
    need(rt.openClient[Tx](peer, IsBigLedgerPeer.NotBigLedgerPeer, reader))

  /** `enqueueRequest`, the session's sample read as the reference reads it in the transaction. */
  def enqueue(
      client: ClientRef[Int],
      now: MonotonicTime,
      request: FetchRequest
  ): Script[Either[AdmissionRejection, Key]] =
    sampled.flatMap(read => need(rt.enqueueRequest[Tx](client, now, read, request)))

  /** What each session's reader gives now (`connectionRtt`). */
  val sampled: Script[Reader => Option[RttObservation]] =
    State.inspect(world => world.samples.get(_).flatten)

  def admitted(result: Either[AdmissionRejection, Key]): Key =
    result.fold(reason => munit.Assertions.fail(s"admission rejected: $reason"), identity)

  /** `admit`: a body of 1000 bytes at the slot. */
  def admit(client: ClientRef[Int], slot: Int): Script[Key] =
    enqueue(client, at(0), bodyRequest(slot)).map(admitted)

  def commit(client: ClientRef[Int], key: Key): Script[Unit] = need(commitTx(client, key))

  /** `commitRequest client key >>= check`, inside a transaction. */
  def commitTx(client: ClientRef[Int], key: Key): Tx[Unit] = checked(
    rt.commitRequest[Tx](client, key)
  )

  /** `check`: a test's transaction that would retry forever fails instead. */
  def checked(tx: Tx[Boolean]): Tx[Unit] =
    tx.map(ok => munit.Assertions.assert(ok, "check retries"))

  /** `expireHeadsObserved`: the transition run on a state, not written back. */
  def expireHeadsObserved(now: MonotonicTime, needed: Work[EbPoint] => Boolean)(
      st: RuntimeState[Reader, Int]
  ): (RuntimeState[Reader, Int], List[PenaltyCharge[Int]]) =
    rt.expireHeads[Tx](now, needed)
      .run(env(Admission.Open), st)
      .fold(
        error => munit.Assertions.fail(s"runtime fault: $error"),
        (_, after, charges) => (after, charges)
      )

  /** `expireHeads`. */
  def expireHeads(now: MonotonicTime, needed: Work[EbPoint] => Boolean)(
      st: RuntimeState[Reader, Int]
  ): RuntimeState[Reader, Int] = expireHeadsObserved(now, needed)(st)._1

  /** `claimReceivedBody`: the work's existing owner's claim moved to a local owner, or a
    * short-lived connection's.
    */
  def claimReceivedBody(point: EbPoint): Script[Option[LocalToken]] =
    def transfer(key: Key): Script[Option[LocalToken]] =
      need(rt.claimUseful[Tx](key)).flatMap(claimed =>
        if claimed then need(rt.transferBodyClaim[Tx](key)) else none[LocalToken].pure[Script]
      )
    val work = Work.Body(point)
    State
      .get[World]
      .flatMap(world =>
        val st = world.state
        if st.pending.contains(work) || st.localForges.contains(point) then
          none[LocalToken].pure[Script]
        else
          st.workOwners(work) match
            case key :: _                                    => transfer(key)
            case Nil if world.admission == Admission.Closing => none[LocalToken].pure[Script]
            case Nil =>
              val peer = Iterator.from(1).map(-_).find(n => !st.sessions.contains(n)).getOrElse(-1)
              for
                client <- open(peer)
                result <- enqueue(client, at(0), FetchRequest.Body(point, bytes(0), EbBounds.zero))
                token <- result.fold(_ => none[LocalToken].pure[Script], transfer)
                _ <- need(rt.closeClient[Tx](client))
              yield token
      )

  /** `withClient`: peer 0's client, no sample. */
  def withClient[A](script: ClientRef[Int] => Script[A]): A =
    open(0).flatMap(script).runA(World.initial).value

  /** The state with job 0 of the endorser block accepted from another peer's request. */
  def acceptedElsewhere(st: RuntimeState[Reader, Int], p: EbPoint): RuntimeState[Reader, Int] =
    st.copy(pending =
      st.pending.empty.updated(
        Work.Job(p, LeiosJobId(0)),
        PendingClaim(PendingOwner.Network(keyOf(1, 99, 0)), Acceptance.Accepted)
      )
    )

  /** `withTxHeads`: job 0 of two endorser blocks, at slots 5 and 6, committed and sent at 0. */
  def withTxHeads[A](script: (ClientRef[Int], EbPoint, List[Key]) => Script[A]): A =
    withClient(client =>
      val first = point(5)
      for
        keys <- List(first, point(6)).traverse(p =>
          enqueue(client, at(0), jobRequest(p, 0, 1000, offset = 0))
            .map(admitted)
            .flatTap(key => commit(client, key) >> need(rt.observeSend[Tx](client, at(0))))
        )
        result <- script(client, first, keys)
      yield result
    )

  /** `withProgressiveWork`: peers 0 to 3, and the request for a body, or for its job 0. */
  def withProgressiveWork[A](
      body: Boolean
  )(script: (Vector[ClientRef[Int]], FetchRequest) => Script[A]): A =
    withClient(first =>
      val request =
        if body then FetchRequest.Body(point(1), bytes(1000), EbBounds.zero)
        else jobRequest(point(1), 0, 1000, offset = 0)
      (1 to 3).toList
        .traverse(open(_))
        .flatMap(others => script((first :: others).toVector, request))
    )

  /** What the fixtures' `workStillNeeded` answers: each holds its TX jobs as needed. */
  val stillNeeded: Work[EbPoint] => Boolean =
    case Work.Job(_, _) => true
    case Work.Body(_)   => false

  /** `workStillNeeded` of an empty outstanding state. */
  val noWork: Work[EbPoint] => Boolean = _ => false

  /** `score`: peer 0's closure score at time 0. */
  def score(st: RuntimeState[Reader, Int]): Double =
    st.sessions.get(0).fold(0.0)(_.closurePenalty.effectiveScore(at(0)).toDouble)

  def at(ms: Long): MonotonicTime = MonotonicTime.of(ms.millis)
  def bytes(n: Long): BytesSize = BytesSize.wrap(n)
  def ordinal(n: Long): Ordinal = Ordinal(Word64.fromUnsigned(n))

  def keyOf(peer: Int, invocation: Int, number: Int): Key =
    AttemptKey(
      peer,
      (1 to invocation).foldLeft(Invocation.first)((i, _) => i.next),
      ordinal(number.toLong)
    )

  private val hash: EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(0.toByte)))
  def point(slot: Long): EbPoint = EbPoint(Word64.fromUnsigned(slot), hash)
  def slot(p: EbPoint, n: Long): EbPoint = p.copy(slot = Word64.fromUnsigned(n))
  def bodyWork(slot: Long): Work[EbPoint] = Work.Body(point(slot))
  def bodyRequest(slot: Long): FetchRequest =
    FetchRequest.Body(point(slot), bytes(1000), EbBounds.zero)

  def job(offset: Int, size: Long): LeiosJob =
    LeiosJob(NonEmptySet.one(offset), bytes(size), JobCommitment.of(Nil))

  def jobRequest(p: EbPoint, id: Int, size: Long, offset: Int = -1): FetchRequest =
    FetchRequest.Transactions(p, NonEmptyMap.one(id, job(if offset < 0 then id else offset, size)))

  def usageOf(transactionBytes: Long, bodyRequests: Int, requestCount: Int): Usage =
    Usage(PayloadBytes.of(bytes(transactionBytes)), bodyRequests, requestCount)
