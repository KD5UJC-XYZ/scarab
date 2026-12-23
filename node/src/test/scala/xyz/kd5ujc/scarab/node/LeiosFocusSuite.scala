// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO, Ref}
import cats.effect.kernel.Outcome
import cats.effect.std.AtomicCell
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.fetch.ElectionFocus
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  BytesSize,
  ElId,
  LeiosClaim,
  LeiosOutstanding,
  StdGen
}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.rbHash
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.protocol.LeiosWord.Word64

/** The claims chain selection newly establishes and their queue ([[LeiosClaims]], `checkLeiosCert`
  * with `NewLeiosValidClaims` at ouroboros-consensus ee9649b0), and the Recovery Path that consumes
  * them ([[LeiosFocus]], `leiosFetchCertificateFocuser`, `MiniProtocol/LeiosFetch/Kernel.hs`
  * 764-796): the cases of the group "verified claim delivery" of
  * `Test/Consensus/Leios/LeiosFetch/Ownership.hs` (lines 378-397, bodies 950-1186) that the node's
  * focuser has the parts for, whole. The two cases of a fetch runtime that closes and of a writer
  * (`delayedCertifiedNotification`, `certifiedWhileClosing`) are not ported: the node has neither
  * part yet (#1688).
  */
class LeiosFocusSuite extends FailsOnUncaught:
  private def slot(n: Long): Word64 = Word64.fromUnsigned(n)
  private val pool = Bytes(Vector.fill(28)(5.toByte))
  private def eb(n: Int): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(n.toByte)))

  // a claim at `at` of the endorser block `ebHash` that the block at `at` announced
  // (`claimEvent`, `Ownership.hs` 952-958)
  private def claimEvent(at: Long, ebHash: Int, rb: Int = 1): (LeiosClaim, AnnouncementFields) =
    LeiosClaim(slot(at), rbHash(rb)) ->
      AnnouncementFields(ElId(slot(at), pool), eb(ebHash), BytesSize.wrap(1000))
  private def point(at: Long, ebHash: Int): EbPoint = EbPoint(slot(at), eb(ebHash))
  private def focused(o: LeiosOutstanding[Long], p: EbPoint): Boolean =
    o.pointFocus(p) == Some(ElectionFocus.Certified(p.hash))
  private val emptyOutstanding = LeiosOutstanding.empty[Long](StdGen.mk(0), slot(0))

  private def establish(claims: LeiosClaims[IO], event: (LeiosClaim, AnnouncementFields)) =
    claims.established(event._1, event._2)
  private def record(claims: LeiosClaims[IO], event: (LeiosClaim, AnnouncementFields)) =
    establish(claims, event).void

  test("a claim is queued once, only when it is inserted, and consumed in the order queued"):
    for
      claims <- LeiosClaims.empty[IO]
      first <- establish(claims, claimEvent(10, 1, rb = 1))
      repeated <- establish(claims, claimEvent(10, 1, rb = 1))
      _ <- record(claims, claimEvent(12, 2, rb = 2))
      _ <- claims.pruned(slot(11))
      // below the fence: not inserted, and so not queued
      fenced <- establish(claims, claimEvent(10, 3, rb = 3))
      batch <- claims.consume
      after <- claims.queued
    yield
      assert(first.isDefined)
      assertEquals(repeated, None)
      assertEquals(fenced, None)
      assertEquals(batch.toVector, Vector(claimEvent(10, 1, rb = 1), claimEvent(12, 2, rb = 2)))
      assertEquals(after, Vector.empty)

  test("the consumer waits for a claim and takes what is queued then"):
    for
      claims <- LeiosClaims.empty[IO]
      control <- TestControl.execute(claims.consume)
      _ <- control.tickAll
      waiting <- control.results
      _ <- record(claims, claimEvent(10, 1))
      _ <- control.tickAll
      taken <- control.results
    yield
      assertEquals(waiting, None)
      assertEquals(
        taken.map(_.fold(none, _ => none, batch => Some(batch.toVector))),
        Some(Some(Vector(claimEvent(10, 1))))
      )

  test("a queued initial claim is focused once and pruning alone does not resume consumption"):
    // `certifiedNotifications` (`Ownership.hs` 977-992)
    for
      claims <- LeiosClaims.empty[IO]
      outstanding <- AtomicCell[IO].of(emptyOutstanding)
      attempts <- Ref.of[IO, Int](0)
      woken <- Ref.of[IO, Int](0)
      _ <- record(claims, claimEvent(10, 1))
      control <- TestControl.execute(
        LeiosFocus.run(attempts.update(_ + 1) *> claims.consume, outstanding, woken.update(_ + 1))
      )
      _ <- control.tickAll
      passed <- attempts.get
      before <- outstanding.get
      _ <- outstanding.update(_.prunedToImmTip(slot(11))) *> claims.pruned(slot(11))
      _ <- control.tickAll
      resumed <- attempts.get
      wakes <- woken.get
      after <- outstanding.get
    yield
      // the second attempt shows the first batch was processed
      assertEquals(passed, 2)
      assert(focused(before, point(10, 1)), "queued initial event was ignored")
      assertEquals(resumed, 2)
      // the decision woken once, for the one pass
      assertEquals(wakes, 1)
      assert(after.ebState.isEmpty && after.elFocus.isEmpty)

  test("a queued claim exactly at the fetch pruning fence remains admissible"):
    // `certifiedFenceEquality` (`Ownership.hs` 1033-1051)
    for
      claims <- LeiosClaims.empty[IO]
      outstanding <- AtomicCell[IO].of(emptyOutstanding.prunedToImmTip(slot(10)))
      _ <- record(claims, claimEvent(10, 1))
      _ <- LeiosFocus.pass(claims.consume, outstanding, IO.unit)
      out <- outstanding.get
    yield
      assertEquals(out.outstandingPrunedSlot, slot(10))
      assert(focused(out, point(10, 1)))
      assert(out.ebState.contains(point(10, 1)))

  // `certifiedClaimOrder` (`Ownership.hs` 1053-1088): an ordinary announcement focuses its
  // election first; two verified claims of that election, in one batch or in two, each move the
  // focus, the later winning, and both endorser blocks stay tracked
  private def claimOrder(together: Boolean): IO[Unit] =
    val first = claimEvent(10, 1, rb = 1)
    val second = claimEvent(10, 7, rb = 2)
    val ordinary = AnnouncementFields(ElId(slot(10), pool), eb(8), BytesSize.wrap(1000))
    for
      claims <- LeiosClaims.empty[IO]
      outstanding <- AtomicCell[IO].of(emptyOutstanding.announced(ordinary, None)._1)
      initial <- outstanding.get
      _ <- record(claims, first)
      _ <- record(claims, second).whenA(together)
      _ <- LeiosFocus.pass(claims.consume, outstanding, IO.unit)
      firstOut <- outstanding.get
      _ <- (record(claims, second) *> LeiosFocus.pass(claims.consume, outstanding, IO.unit))
        .unlessA(together)
      out <- outstanding.get
    yield
      assertEquals(initial.pointFocus(ordinary.point), Some(ElectionFocus.Announced(eb(8))))
      if !together then
        assert(
          focused(firstOut, point(10, 1)),
          "first verified claim did not override the ordinary focus"
        )
      assert(focused(out, point(10, 7)) && !focused(out, point(10, 1)))
      assert(out.ebState.contains(point(10, 1)) && out.ebState.contains(point(10, 7)))

  test("ordered claims in one batch override an ordinary announcement"):
    claimOrder(together = true)

  test("ordered claims across batches override an ordinary announcement"):
    claimOrder(together = false)

  test("the claim's slot and its announcement's electee name the election focused"):
    // `focus` (`Kernel.hs` 792-796): `ElectionId (leiosClaimSlot claim) (announcementElectee ann)`,
    // whatever slot the announcement's own election names
    val (claim, ann) = claimEvent(10, 1)
    val elsewhere = ann.copy(election = ElId(slot(99), pool))
    assertEquals(
      LeiosFocus.focused(emptyOutstanding, claim, elsewhere).elFocus.keySet.toVector,
      Vector(ElId(slot(10), pool))
    )

  test("failure after a real dequeue reaches the focuser's owner"):
    // `certifiedDequeueFailure` (`Ownership.hs` 1118-1143): the focuser forked and linked as the
    // node forks it, its owner blocked until the failure reaches it (`forkLinkedThread`, then
    // `atomically retry`); a failure that never reaches it leaves nothing to run, which the test's
    // clock reports at once
    val boom = new RuntimeException("verified-claim failure after dequeue")
    val owned =
      for
        claims <- LeiosClaims.empty[IO]
        outstanding <- AtomicCell[IO].of(emptyOutstanding)
        dequeued <- Ref.of[IO, Boolean](false)
        _ <- record(claims, claimEvent(10, 1))
        owner <- Deferred[IO, Throwable]
        cause <- LeiosFocus
          .linked(
            claims.consume *> dequeued.set(true) *> IO.raiseError(boom),
            outstanding,
            IO.unit,
            owner.complete(_).void
          )
          .surround(owner.get)
        reached <- dequeued.get
        out <- outstanding.get
      yield (cause, reached, out)
    TestControl.executeEmbed(owned).attempt.map {
      case Right((cause, reached, out)) =>
        assertEquals(cause, boom)
        assert(reached)
        assert(out.ebState.isEmpty)
      case Left(_: TestControl.NonTerminationException) =>
        fail("the focuser's failure never reached its owner")
      case Left(other) => fail(s"the owner failed otherwise: $other")
    }

  test("shutdown joins a focuser waiting for its first claim"):
    // `certifiedShutdown False` (`Ownership.hs` 1145-1186)
    for
      claims <- LeiosClaims.empty[IO]
      outstanding <- AtomicCell[IO].of(emptyOutstanding)
      entered <- Deferred[IO, Unit]
      stopped <- Ref.of[IO, Boolean](false)
      focuser <- LeiosFocus
        .run(entered.complete(()) *> claims.consume, outstanding, IO.unit)
        .guarantee(stopped.set(true))
        .start
      _ <- entered.get
      running <- stopped.get
      _ <- focuser.cancel
      outcome <- focuser.join
      joined <- stopped.get
      out <- outstanding.get
      remaining <- claims.queued
    yield
      assert(!running, "consumer stopped before shutdown")
      assertEquals(outcome, Outcome.canceled[IO, Throwable, Unit])
      assert(joined)
      assert(out.ebState.isEmpty)
      assertEquals(remaining, Vector.empty)

  test("shutdown joins a focuser waiting for the outstanding lock and leaves pending input"):
    // `certifiedShutdown True` (`Ownership.hs` 1145-1186): the batch dequeued is lost with the
    // focuser, as the reference's is; a claim queued after it stays for the next consumer
    val pending = claimEvent(11, 2, rb = 2)
    for
      claims <- LeiosClaims.empty[IO]
      outstanding <- AtomicCell[IO].of(emptyOutstanding)
      holding <- Deferred[IO, Unit]
      release <- Deferred[IO, Unit]
      dequeued <- Deferred[IO, Unit]
      stopped <- Ref.of[IO, Boolean](false)
      holder <- outstanding.evalUpdate(o => holding.complete(()) *> release.get.as(o)).start
      _ <- holding.get
      _ <- record(claims, claimEvent(10, 1))
      focuser <- LeiosFocus
        .run(claims.consume.flatTap(_ => dequeued.complete(())), outstanding, IO.unit)
        .guarantee(stopped.set(true))
        .start
      _ <- dequeued.get
      running <- stopped.get
      _ <- record(claims, pending)
      _ <- focuser.cancel
      outcome <- focuser.join
      joined <- stopped.get
      _ <- release.complete(())
      _ <- holder.joinWithNever
      out <- outstanding.get
      remaining <- claims.queued
    yield
      assert(!running, "consumer stopped before shutdown")
      assertEquals(outcome, Outcome.canceled[IO, Throwable, Unit])
      assert(joined)
      assert(out.ebState.isEmpty)
      assertEquals(remaining, Vector(pending))
