// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.data.NonEmptyVector
import cats.effect.{IO, Ref}
import cats.effect.std.AtomicCell
import cats.mtl.Handle
import cats.syntax.all.*
import java.nio.charset.StandardCharsets.US_ASCII
import java.util.Base64
import scala.collection.immutable.SortedSet
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.leios.{
  AnnouncementFields,
  AnnouncingHeader,
  ElId,
  ElState,
  IsBigLedgerPeer,
  LeiosClaim,
  LeiosJobId,
  OfferedHalves,
  PeerOffer,
  StdGen
}
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  AlreadyEmitted,
  ArrivalBytes,
  AttemptKey,
  ClientRef,
  EbProgress,
  ElectionFocus,
  FetchOutstanding,
  FetchRequest,
  MonotonicTime,
  Work,
  WorkCapacities,
  WorkCapacity
}
import xyz.kd5ujc.scarab.crypto.bls.BlsFixtures.rbHash
import xyz.kd5ujc.scarab.crypto.bls.RbHash
import xyz.kd5ujc.scarab.network.{FailsOnUncaught, Settled}
import xyz.kd5ujc.scarab.node.{
  LeiosAnnouncementToFocus,
  LeiosCentral,
  LeiosClaims,
  LeiosFetchRig,
  LeiosNotifyRelaySuite
}
import xyz.kd5ujc.scarab.protocol.{EbHash, EbPoint}
import xyz.kd5ujc.scarab.storage.LeiosStoreError

import MemoryLeiosWriter.Write
import RepliesFixture.*

/** The node's part of the fetch: the cases of `Test/Consensus/Leios/LeiosFetch/Ownership.hs`
  * (ouroboros-consensus ee9649b0) on accepted announcements, the node's own endorser blocks and the
  * delivery of verified claims, and Scarab's own on the order in which its queues, its workers and
  * the node's announcement state take a step.
  *
  * An announcement is accepted as the node accepts it, by [[LeiosCentral.announced]], and the store
  * keeps what it is given ([[MemoryLeiosWriter]]).
  */
class FetchKernelSuite extends FailsOnUncaught:
  import FetchKernelSuite.*

  private def simulated(name: String)(scenario: IO[Unit] ?=> IO[Unit])(using munit.Location): Unit =
    test(name)(settling(scenario))

  private def settling(scenario: IO[Unit] ?=> IO[Unit]): IO[Unit] =
    Settled(settle => scenario(using settle))

  private def settled(using settle: IO[Unit]): IO[Unit] = settle

  /** A scenario under each of many orders of the runnable fibers. */
  private def interleaved(name: String)(scenario: IO[Unit] ?=> IO[Unit])(using
      munit.Location
  ): Unit =
    test(name)(
      (1 to 40).toList.traverse_(seed =>
        Settled.seeded(Base64.getEncoder.encodeToString(s"$seed".getBytes(US_ASCII)))(settle =>
          scenario(using settle)
        )
      )
    )

  // `ElectionId (leiosClaimSlot claim) (announcementElectee announcement)` (`Kernel.hs:793-796` at
  // ouroboros-consensus ee9649b0), whatever slot the announcement's own election names
  test("a claim's slot and its announcement's electee name the election focused") {
    val pool = Bytes(Vector.fill(28)(5.toByte))
    val announcement =
      AnnouncementFields(ElId(slot(99), pool), fixture.point.hash, fixture.size)
    assertEquals(
      FetchKernel
        .focused(
          FetchOutstanding.empty[Long](StdGen.mk(0), slot(0)),
          LeiosClaim(slot(10), rbHash(1)),
          announcement
        )
        .elFocus
        .keySet
        .toVector,
      Vector(ElId(slot(10), pool))
    )
  }

  // `announcementRetention` (`Ownership.hs:1313-1327` at ee9649b0)
  simulated("announcement processing does not evict a retained body")(
    for
      r <- rig()
      _ <- r.ctx.cache.insertBody(fixture.point, fixture.eb)
      _ <- r.live(
        (1 to 129).toVector.traverse_(n =>
          r.heard(Announced(fixture.point.copy(slot = slot(5L + n), hash = otherHash(77)), n))
            .map(assertEquals(_, Right(())))
        ) *> settled *> r.focused.map(focus => assertEquals(focus.size, 129))
      )
      observed <- r.ctx.cache.classifyTxs(fixture.point, fixture.refs.take(1))
    yield assertEquals(observed, ArrivalBytes.good(fixture.refs(0)._2))
  )

  // `peerDeath` (`Ownership.hs:415-433` at ee9649b0)
  simulated("accepted metadata survives caller death before activation")(
    for
      r <- rig()
      accepted <- IO.deferred[Either[Admission.Unadmitted, Unit]]
      caller <- (r.heard(first).flatMap(accepted.complete) *> IO.never[Unit]).start
      _ <- accepted.get.map(assertEquals(_, Right(())))
      _ <- caller.cancel
      // the repeat is seen, and queues nothing
      _ <- r.heard(first).map(assertEquals(_, Right(())))
      _ <- r.live(settled *> r.focused.map(assertEquals(_, Set(first.point))))
      tracked <- r.ctx.outstanding.read.map(_.ebState.keySet.toSet)
    yield assertEquals(tracked, Set(first.point))
  )

  // `fullAdmission` (`Ownership.hs:435-456` at ee9649b0)
  simulated("full metadata admission rolls back global acceptance")(
    for
      r <- rig(capacities = WorkCapacities.default.copy(metadata = WorkCapacity.Bodies))
      queued = (0 until WorkCapacity.Bodies.entries).toVector.map(at)
      next = at(queued.size)
      _ <- queued.traverse_(r.heard)
      waiting <- r.heard(next).start
      _ <- settled
      seen <- r.seen(next)
      _ <- waiting.cancel
      admitted <- r.live(settled *> r.heard(next) *> r.seen(next))
    yield
      assertEquals(seen, false)
      assertEquals(admitted, true)
  )

  // `fullForgedAdmission` (`Ownership.hs:461-517` at ee9649b0)
  test("full forged admission rolls back acceptance, metadata and forge claims")(
    settling(
      for
        gate <- hold
        r <- rig(landing = {
          case Write.Body(_)   => gate.pass
          case Write.Txs(_, _) => IO.unit
        })
        firstFour = (0 to 3).toVector.map(at)
        fifth = at(4)
        _ <- r.live(
          for
            _ <- firstFour.traverse_(r.forge(_))
            _ <- settled
            waiting <- r.forge(fifth).start
            _ <- settled
            accepted <- r.seen(fifth)
            claims <- r.claimed
            focus <- r.focused
            _ <- waiting.cancel
            _ <- gate.release
            _ <- r.forge(fifth) *> r.ctx.awaitNotes(10)
            acceptedThen <- r.seen(fifth)
            writes <- r.writer.writes
          yield
            assertEquals(accepted, false)
            assertEquals(claims, firstFour.map(_.point).toSet)
            assertEquals(focus, firstFour.map(_.point).toSet)
            assertEquals(acceptedThen, true)
            assertEquals(writes, (firstFour :+ fifth).map(a => Write.Body(a.point)))
        )
        claims <- r.claimed
      yield assertEquals(claims, Set.empty[EbPoint])
    )
  )

  // `forgeJoin` (`Ownership.hs:519-574` at ee9649b0)
  simulated(
    "forge callbacks return after admission, share payload work and preserve accepted announcements"
  )(
    for
      gate <- hold
      r <- rig(landing = _ => gate.pass)
      second = first.copy(branch = 1)
      other = Announced(EbPoint(slot(6), otherHash(7)), 2)
      _ <- r.live(
        for
          _ <- r.heard(first) *> settled
          _ <- r.forge(first)
          _ <- gate.awaitHeld(1)
          before <- r.ctx.notes
          _ <- r.forge(second)
          // The store's write is held; unrelated metadata still registers.
          _ <- r.heard(other) *> settled
          focus <- r.focused
          _ <- gate.release
          _ <- r.ctx.awaitNotes(2)
          // Retained positive completion prevents another submission.
          _ <- r.forge(first) *> settled
        yield
          assertEquals(before, Vector.empty[Note])
          assertEquals(focus, Set(first.point, other.point))
      )
      writes <- r.writer.writes
      notes <- r.ctx.notes
      accepted <- Vector(first, second).traverse(r.seen)
    yield
      assertEquals(writes, Vector(Write.Body(first.point)))
      assertEquals(notes, Vector(Note.Body(first.point), Note.Closure(first.point)))
      assertEquals(accepted, Vector(true, true))
  )

  // `incompleteForgedReceipt` (`Ownership.hs:836-881` at ee9649b0)
  simulated("incomplete forged receipt preserves its supervised cause and releases owners")(
    for
      r <- rig(confirming = _ => SortedSet(0))
      _ <- r.forge(first)
      ended <- r.running(IO.never[Unit])
      out <- r.ctx.outstanding.read
      facts <- r.ctx.facts.facts
      notes <- r.ctx.notes
      located <- r.ctx.cache.insertBody(first.point, forged.body)
    yield
      assertEquals(
        ended,
        Left(Fault.Storage(LeiosStoreError.ForgedWriteIncomplete(first.point, 2, 1)))
      )
      assertEquals(notes, Vector.empty[Note])
      assertEquals(out.coverage.isEmpty, true)
      assertEquals(facts.pending.isEmpty, true)
      assertEquals(facts.localForges.isEmpty, true)
      assertEquals(located._2.isEmpty, true, "nothing was located in the cache")
  )

  // `earlyDrain` (`Ownership.hs:576-591` at ee9649b0)
  simulated("work admitted before activation drains during normal close")(
    for
      r <- rig()
      _ <- r.forge(first)
      _ <- r.live(IO.unit)
      notes <- r.ctx.notes
    yield assertEquals(notes, Vector(Note.Body(first.point), Note.Closure(first.point)))
  )

  // `queuedSuppression` (`Ownership.hs:593-607` at ee9649b0), the claim made by the admission
  simulated("queued forge suppresses both body and TX dispatch")(
    for
      r <- rig()
      result <- needed(
        r.ctx
          .client(peer)
          .use(client =>
            for
              key <- r.ctx.facts
                .enqueue(client, MonotonicTime.of(Duration.Zero), fixture.request())
                .map(_.getOrElse(fail("expected queued body")))
              _ <- r.forge(Announced(fixture.point, 0))
              state <- r.ctx.facts.facts
              committed <- r.ctx.facts.commitRequest(client, key)
            yield (
              state.workEligible(Work.Body(fixture.point)),
              state.workEligible(Work.Job(fixture.point, LeiosJobId(0))),
              committed
            )
          )
      )
    yield assertEquals(result, (false, false, false))
  )

  // `failedStartup` (`Ownership.hs:899-915` at ee9649b0)
  simulated("failed startup clears forge claims admitted before workers start")(
    for
      r <- rig()
      _ <- r.forge(first)
      before <- r.claimed
      result <- r.running(IO.raiseError[Unit](OwnershipSuite.Startup)).attempt
      after <- r.claimed
    yield
      assertEquals(before, Set(first.point))
      assertEquals(result, Left(OwnershipSuite.Startup))
      assertEquals(after, Set.empty[EbPoint])
  )

  // `retiredBeforeActivation` (`Ownership.hs:917-948` at ee9649b0)
  simulated("retirement before worker activation does not recreate state or submit payloads")(
    for
      r <- rig()
      _ <- r.forge(first)
      _ <- r.kernel.prunedToImmTip(slot(6))
      // A new callback at an already retired point cannot recreate payload work.
      _ <- r.live(
        settled *> r.forge(first) *> r.claimed.map(assertEquals(_, Set.empty[EbPoint]))
      )
      out <- r.ctx.outstanding.read
      writes <- r.writer.writes
      notes <- r.ctx.notes
      // the cache points nowhere at a retired point
      located <- r.ctx.cache.insertBody(first.point, forged.body) *>
        r.ctx.cache.classifyTxs(first.point, forgedBlock.refs)
    yield
      assertEquals(writes, Vector.empty[Write])
      assertEquals(out.ebState.isEmpty, true)
      assertEquals(notes, Vector.empty[Note])
      assertEquals(located, ArrivalBytes.evicted(forgedBlock.closure))
  )

  // `certifiedNotifications` (`Ownership.hs:977-992` at ee9649b0)
  simulated("a queued initial claim is focused once and pruning alone does not resume consumption")(
    for
      r <- rig()
      claims <- Claims.create
      _ <- claims.publish(first)
      _ <- r
        .focusing(claims.consume)
        .background
        .surround(
          for
            _ <- settled
            before <- r.focused
            _ <- r.kernel.prunedToImmTip(slot(6))
            _ <- settled
            passes <- claims.passes
            after <- r.ctx.outstanding.read
          yield
            assertEquals(before, Set(first.point))
            assertEquals(passes, 2, "the second still waits")
            assertEquals(after.ebState.isEmpty, true)
            assertEquals(after.elFocus.isEmpty, true)
        )
    yield ()
  )

  // `delayedCertifiedNotification` (`Ownership.hs:994-1031` at ee9649b0)
  simulated("a queued retired claim cannot restore work or start body preparation")(
    for
      r <- rig()
      claims <- Claims.create
      source = fixture.at(15)
      // Even a live newer point holding the same transactions cannot revive the retired target.
      _ <- r.ctx.cache.insertBody(source.point, source.eb)
      _ <- claims.publish(Announced(fixture.point, 0))
      _ <- r.kernel.prunedToImmTip(slot(6))
      _ <- r.live(r.focusing(claims.consume).background.surround(settled))
      out <- r.ctx.outstanding.read
      writes <- r.writer.writes
      notes <- r.ctx.notes
    yield
      assertEquals(out.ebState.isEmpty, true)
      assertEquals(out.elFocus.isEmpty, true)
      assertEquals(writes, Vector.empty[Write])
      assertEquals(notes, Vector.empty[Note])
  )

  // `certifiedFenceEquality` (`Ownership.hs:1033-1051` at ee9649b0)
  simulated("a queued claim exactly at the fetch pruning fence remains admissible")(
    for
      r <- rig()
      claims <- Claims.create
      _ <- r.kernel.prunedToImmTip(first.point.slot)
      _ <- claims.publish(first)
      _ <- r.live(r.focusing(claims.consume).background.surround(settled))
      out <- r.ctx.outstanding.read
      notes <- r.ctx.notes
    yield
      assertEquals(out.prunedSlot, first.point.slot)
      assertEquals(out.isFocused(first.point), true)
      assertEquals(out.ebState.contains(first.point), true)
      assertEquals(notes, Vector.empty[Note])
  )

  // `certifiedClaimOrder` (`Ownership.hs:1053-1088` at ee9649b0)
  List(true -> "in one batch", false -> "across batches").foreach { (together, batches) =>
    simulated(s"ordered claims $batches override an ordinary announcement")(
      for
        r <- rig()
        claims <- Claims.create
        second = Announced(first.point.copy(hash = otherHash(7)), 1)
        ordinary = Announced(first.point.copy(hash = otherHash(8)), 2)
        _ <- r.live(
          for
            _ <- r.heard(ordinary) *> settled
            initial <- r.focused
            _ <- if together then claims.publish(first, second) else claims.publish(first)
            _ <- r
              .focusing(claims.consume)
              .background
              .surround(
                settled *>
                  (r.focused.map(assertEquals(_, Set(first.point))) *>
                    claims.publish(second) *> settled).unlessA(together)
              )
          yield assertEquals(initial, Set(ordinary.point))
        )
        out <- r.ctx.outstanding.read
        focus <- r.focused
        notes <- r.ctx.notes
      yield
        assertEquals(focus, Set(second.point))
        assertEquals(
          out.ebState.keySet.toSet,
          Set(first.point, second.point, ordinary.point)
        )
        assertEquals(notes, Vector.empty[Note])
    )
  }

  // `certifiedWhileClosing` (`Ownership.hs:1090-1116` at ee9649b0)
  simulated("a closed body owner does not block claim delivery or submit body work")(
    for
      r <- rig()
      _ <- r.live(IO.unit)
      closing <- r.ctx.facts.closing
      claims <- Claims.create
      _ <- claims.publish(first)
      _ <- r.focusing(claims.consume).background.surround(settled)
      focus <- r.focused
      writes <- r.writer.writes
    yield
      assertEquals(closing, true)
      assertEquals(focus, Set(first.point))
      assertEquals(writes, Vector.empty[Write])
  )

  // `certifiedDequeueFailure` (`Ownership.hs:1118-1143` at ee9649b0); that the node stops is its
  // caller's
  simulated("a failure after a real dequeue ends the focuser with it")(
    for
      r <- rig()
      claims <- Claims.create
      _ <- claims.publish(first)
      result <- r.focusing(claims.consume *> IO.raiseError(OwnershipSuite.Startup)).attempt
      left <- claims.waiting
      out <- r.ctx.outstanding.read
    yield
      assertEquals(result.left.toOption, Some(OwnershipSuite.Startup))
      assertEquals(left, Vector.empty[(LeiosClaim, AnnouncementFields)])
      assertEquals(out.ebState.isEmpty, true)
  )

  // `certifiedShutdown` (`Ownership.hs:1145-1186` at ee9649b0)
  List(
    false -> "its first claim",
    true -> "the outstanding lock and leaves pending input"
  ).foreach { (holdLock, waited) =>
    simulated(s"shutdown joins a focuser waiting for $waited")(
      for
        r <- rig()
        claims <- Claims.create
        next = at(1)
        _ <- claims.publish(first).whenA(holdLock)
        gate <- hold
        holder <- r.ctx.outstanding
          .evalUpdate(o => gate.pass.as(o))
          .whenA(holdLock)
          .start
        _ <- gate.awaitHeld(1).whenA(holdLock)
        focuser <- r.focusing(claims.consume).start
        _ <- settled *> claims.publish(next).whenA(holdLock)
        // joins it: it would hang on the lock otherwise
        _ <- focuser.cancel
        _ <- gate.release *> holder.joinWithNever
        out <- r.ctx.outstanding.read
        left <- claims.waiting
      yield
        assertEquals(out.ebState.isEmpty, true)
        assertEquals(left, if holdLock then Vector(claimOf(next)) else Vector.empty)
    )
  }

  // The order of the queue is the order of the elections' focus (`Kernel.hs:569-592,620-636` at
  // ee9649b0): the forge's own endorser block does not go before one announced earlier.
  interleaved("an announcement queued before the forge's keeps the election's focus")(
    for
      r <- rig()
      earlier = Announced(first.point.copy(hash = otherHash(7)), 1)
      _ <- r.heard(earlier) *> r.forge(first)
      _ <- r.live(r.ctx.awaitNotes(2))
      focus <- r.focused
      out <- r.ctx.outstanding.read
    yield
      assertEquals(focus, Set(earlier.point))
      assertEquals(out.ebState.keySet.toSet, Set(earlier.point, first.point))
  )

  simulated("nothing that comes of a forged block is seen before its announcement is published")(
    for
      r <- rig()
      publishing <- hold
      _ <- r.live(
        for
          forging <- r.forge(first, publishing.pass).start
          _ <- publishing.awaitHeld(1) *> settled
          claims <- r.claimed
          focus <- r.focused
          writes <- r.writer.writes
          _ <- publishing.release *> forging.joinWithNever *> r.ctx.awaitNotes(2)
        yield
          assertEquals(claims, Set(first.point))
          assertEquals(focus, Set.empty[EbPoint])
          assertEquals(writes, Vector.empty[Write])
      )
    yield ()
  )

  simulated("a forged block's claim goes once its write is settled, and not before")(
    for
      gate <- hold
      r <- rig(landing = _ => gate.pass)
      _ <- r.live(
        for
          _ <- r.forge(first) *> gate.awaitHeld(1) *> settled
          held <- r.claimed
          writing <- r.ctx.progress(first.point)
          _ <- gate.release *> r.ctx.awaitNotes(2) *> settled
          after <- r.claimed
        yield
          assertEquals(held, Set(first.point))
          assertEquals(writing, Some(EbProgress.ReceivingFromForge(AlreadyEmitted.Nothing)))
          assertEquals(after, Set.empty[EbPoint])
      )
    yield ()
  )

  simulated("a closing node accepts no announcement and no forged block")(
    for
      r <- rig()
      _ <- r.live(IO.unit)
      heard <- r.heard(first)
      forging <- r.forge(first)
      seen <- r.seen(first)
      claims <- r.claimed
    yield
      assertEquals(heard, Left(Admission.Unadmitted.Closing))
      assertEquals(forging, Left(Admission.Unadmitted.Closing))
      assertEquals(seen, false)
      assertEquals(claims, Set.empty[EbPoint])
  )

  // `submitForge` waits for the metadata (`Kernel.hs:661-664` at ee9649b0)
  simulated("a forged block is written once its announcement is registered")(
    for
      r <- rig()
      registering <- hold
      asked <- IO.ref(0)
      kernel = r.ctx.kernel(asked.getAndUpdate(_ + 1).flatMap(n => registering.pass.whenA(n == 0)))
      _ <- r
        .copy(kernel = kernel)
        .live(
          for
            _ <- kernel.admitForged(rb(0), first.toFocus, forged)
            _ <- registering.awaitHeld(1) *> settled
            before <- r.writer.writes
            tracked <- r.ctx.progress(first.point)
            _ <- registering.release *> r.ctx.awaitNotes(2)
          yield
            assertEquals(before, Vector.empty[Write])
            assertEquals(tracked, None)
        )
    yield ()
  )

  // the announcement is focused before the write is submitted (`registerAnnouncement`, `Kernel.hs:569-592`,
  // and `submitForge`, 661-673, at ee9649b0), whatever the write then reports
  simulated("an unavailable local forge focuses its election as its announcement does")(
    for
      heard <- rig()
      _ <- heard.live(heard.heard(first) *> settled)
      announced <- heard.ctx.outstanding.read
      r <- rig(passed = _ == first.point)
      _ <- r.live(r.forge(first) *> settled)
      out <- r.ctx.outstanding.read
      writes <- r.writer.writes
      notes <- r.ctx.notes
    yield
      assertEquals(writes, Vector(Write.Body(first.point)))
      assertEquals(notes, Vector.empty[Note])
      assertEquals(
        out.pointFocus(first.point),
        Some(ElectionFocus.Announced(first.point.hash))
      )
      assertEquals(out.elFocus, announced.elFocus)
  )

  // `registerAnnouncement` (`Kernel.hs:569-592` at ee9649b0)
  simulated("the second announcement of an election is not tracked")(
    for
      r <- rig()
      second = Announced(first.point.copy(hash = otherHash(7)), 1)
      _ <- r.live(
        Vector(first, second).traverse_(a => r.kernel.admitAnnouncement(rb(a.branch), a.toFocus)) *>
          settled
      )
      out <- r.ctx.outstanding.read
    yield assertEquals(out.ebState.keySet.toSet, Set(first.point))
  )

  simulated("nothing more is accepted while what was admitted drains")(
    for
      gate <- hold
      r <- rig(landing = _ => gate.pass)
      _ <- r.forge(first)
      draining <- r.live(IO.unit).start
      _ <- gate.awaitHeld(1) *> settled
      heard <- r.heard(at(1))
      _ <- gate.release *> draining.joinWithNever
      notes <- r.ctx.notes
    yield
      assertEquals(heard, Left(Admission.Unadmitted.Closing))
      assertEquals(notes, Vector(Note.Body(first.point), Note.Closure(first.point)))
  )

  simulated("the coordinator is woken by an announcement registered, and by claims focused")(
    for
      r <- rig()
      claims <- Claims.create
      _ <- r.heard(first)
      accepted <- r.ready
      (registered, focused) <- r.live(
        for
          _ <- settled
          registered <- r.ready
          _ <- claims.publish(first)
          _ <- r.focusing(claims.consume).background.surround(settled)
          focused <- r.ready
        yield (registered, focused)
      )
    yield assertEquals((accepted, registered, focused), (true, true, true))
  )

  // `assignRequests` admits each request in a transaction of its own, which looks at the closing
  // (`Runtime.hs:330` at ee9649b0).
  simulated("a scope that closes while the decision runs gets no request from it")(
    for
      r <- rig()
      _ <- r.heard(first)
      planning <- hold
      offered <- r.live(
        settled *> r.offering(first.point) { _ =>
          for
            deciding <- needed(r.kernel.decide(planning.pass.as(None), everything)).start
            _ <- planning.awaitHeld(1)
            _ <- r.ctx.facts.close
            _ <- planning.release *> deciding.joinWithNever
            facts <- r.ctx.facts.facts
          yield facts.ledger.leases.isEmpty
        }
      )
    yield assertEquals(offered, true)
  )

  // the hedge comes at the head's own deadline, with no signal
  test("the decision runs at the signal, and again when a request is overdue")(
    Settled.advanced((_, advance) =>
      for
        r <- rig()
        _ <- r.heard(first)
        body = FetchRequest.Body(first.point, forgedBlock.size, unbounded)
        _ <- r.live(
          r.offering(first.point, peer) { one =>
            r.offering(first.point, otherPeer) { two =>
              needed(r.kernel.decideForever(IO.none, everything)).background.surround(
                for
                  winner <- IO.race(r.taken(one), r.taken(two))
                  (client, other, (key, request)) = winner
                    .fold((one, two, _), (two, one, _))
                  at <- IO.monotonic
                  _ <- r.ctx.facts.commitRequest(client, key).map(assertEquals(_, true))
                  _ <- r.ctx.facts.observeSend(client, MonotonicTime.of(at))
                  due <- r.ctx.facts.nextDeadline
                  hedging <- (r.taken(other), IO.monotonic).tupled.start
                  // wakes the loop between two of its half-second fallbacks
                  _ <- advance(130.millis) *> r.ctx.facts.readiness.signal *> advance(5.seconds)
                  ((_, hedged), hedgedAt) <- hedging.joinWithNever
                yield
                  assertEquals(request, body)
                  assertEquals(at, Duration.Zero)
                  assertEquals(hedged, body)
                  assertEquals(due, Some(MonotonicTime.of(hedgedAt)))
              )
            }
          }
        )
      yield ()
    )
  )

  test("a decision that fails ends the loop with its fault")(
    Settled.timed(_ =>
      rig().flatMap(r =>
        needed(
          r.kernel.decideForever(IO.raiseError(OwnershipSuite.Startup), everything)
        ).attempt.map(ended => assertEquals(ended.left.toOption, Some(OwnershipSuite.Startup)))
      )
    )
  )

object FetchKernelSuite:
  val rb: Int => RbHash = n =>
    RbHash.fromBytes(padded(n)).getOrElse(munit.Assertions.fail("not a hash of 32 bytes"))

  private def padded(n: Int): Bytes =
    Bytes.fromArray(BigInt(n).toByteArray.reverse.padTo(32, 0.toByte))

  def otherHash(n: Byte): EbHash = EbHash.fromBytes(Bytes(Vector.fill(32)(n)))

  /** An endorser block announced by the header of hash `branch` (`validAt`, `Ownership.hs:126-160`
    * at ee9649b0). Two of one slot are of one election.
    */
  final case class Announced(point: EbPoint, branch: Int):
    def fields: AnnouncementFields =
      AnnouncementFields(ElId(point.slot, electee), point.hash, forgedBlock.size)
    def header: AnnouncingHeader =
      AnnouncingHeader(LeiosFetchRig.header.copy(hash = rb(branch).bytes), fields)
    def toFocus: LeiosAnnouncementToFocus = LeiosAnnouncementToFocus(fields, None)

  /** The node's own endorser block, as announced in slot `5 + n`. */
  def at(n: Int): Announced = Announced(forged.point.copy(slot = slot(5L + n)), n)
  val first: Announced = at(0)

  def claimOf(a: Announced): (LeiosClaim, AnnouncementFields) =
    (LeiosClaim(a.point.slot, rb(a.branch)), a.fields)

  /** Every endorser block may be fetched, and none is too late to vote on. */
  val everything: IO[FetchKernel.Forecasts[Unit]] =
    IO.pure(FetchKernel.Forecasts(_ => Right(unbounded), _ => None))

  /** The queue of verified claims, and how many times its one consumer asked for a batch. */
  final class Claims(queue: LeiosClaims[IO], asked: Ref[IO, Int]):
    def publish(claims: Announced*): IO[Unit] =
      claims.toVector.map(claimOf).traverse_(queue.established(_, _))
    def consume: IO[NonEmptyVector[(LeiosClaim, AnnouncementFields)]] =
      asked.update(_ + 1) *> queue.consume
    def passes: IO[Int] = asked.get
    def waiting: IO[Vector[(LeiosClaim, AnnouncementFields)]] = queue.queued

  object Claims:
    def create: IO[Claims] = (LeiosClaims.empty[IO], IO.ref(0)).mapN(new Claims(_, _))

  /** A node's kernel that tracks nothing yet, its announcement state, and its writer. */
  def rig(
      capacities: WorkCapacities = WorkCapacities.default,
      landing: Write => IO[Unit] = _ => IO.unit,
      confirming: SortedSet[Int] => SortedSet[Int] = identity,
      passed: EbPoint => Boolean = _ => false
  ): IO[Rig] =
    for
      writer <- MemoryLeiosWriter
        .create(landing = landing, confirming = confirming, passed = passed)
      ctx <- contextOf[Int](writer, Vector.empty, identity, capacities)
      central <- AtomicCell[IO].of(LeiosCentral.empty[IO])
    yield Rig(ctx, ctx.kernel(central.update(identity)), central, writer)

  final case class Rig(
      ctx: Context,
      kernel: FetchKernel[IO, Int, Fault],
      central: AtomicCell[IO, LeiosCentral[IO]],
      writer: MemoryLeiosWriter
  ):
    /** An announcement from a peer accepted (`accept`, `Ownership.hs:310-320` at ee9649b0). */
    def heard(a: Announced): IO[Either[Admission.Unadmitted, Unit]] =
      accepted(a, IO.unit) {
        case Some(ElState.OneAnnouncement(_)) => kernel.admitAnnouncement(rb(a.branch), a.toFocus)
        case Some(ElState.TwoAnnouncements(_, _)) | None => IO.pure(Admission.Admitted())
      }

    /** The node's own block accepted (`onForgedLeiosEb`), `publishing` run as its announcement is
      * published.
      */
    def forge(
        a: Announced,
        publishing: IO[Unit] = IO.unit
    ): IO[Either[Admission.Unadmitted, Unit]] =
      accepted(a, publishing)(_ => kernel.admitForged(rb(a.branch), a.toFocus, forged))

    private def accepted(a: Announced, publishing: IO[Unit])(
        admit: Option[ElState[AnnouncingHeader]] => IO[Admission[IO]]
    ): IO[Either[Admission.Unadmitted, Unit]] =
      LeiosCentral.announced(central, LeiosNotifyRelaySuite.never, a.header, admit, publishing)

    def seen(a: Announced): IO[Boolean] =
      central.get.map(_.selfPeer.hasAnnouncement(a.point.slot, rb(a.branch).bytes))

    /** The points that have their election's focus. */
    def focused: IO[Set[EbPoint]] =
      ctx.outstanding.read.map(o => o.ebState.keySet.toSet.filter(o.isFocused))

    /** The points the node's own forge claims. */
    def claimed: IO[Set[EbPoint]] = ctx.facts.facts.map(_.localForges.toSet)

    def running[A](action: IO[A]): IO[Either[Fault, A]] =
      Handle
        .allow[Fault](kernel.withWorkers(action).map(_.asRight[Fault]))
        .rescue(fault => IO.pure(fault.asLeft[A]))

    /** [[running]] of a case in which the node does not fail. */
    def live[A](action: IO[A]): IO[A] = running(action).flatMap(
      _.fold(fault => IO.raiseError(new AssertionError(s"the node failed: $fault")), IO.pure)
    )

    def focusing(consume: IO[NonEmptyVector[(LeiosClaim, AnnouncementFields)]]): IO[Nothing] =
      kernel.focusForever(consume)

    /** `use` with the client of a registered peer that offers the body at `point`. */
    def offering[A](point: EbPoint, from: Int = peer)(use: ClientRef[Int] => IO[A]): IO[A] =
      needed(
        ctx.facts.register(_ => None, _ => from, IsBigLedgerPeer.NotBigLedgerPeer) *>
          ctx
            .client(from)
            .use(client =>
              IO.monotonic.flatMap(now =>
                ctx.facts.changePeer(from)((known, _) =>
                  (
                    known.offered(
                      MonotonicTime.of(now),
                      point,
                      PeerOffer(Some(unbounded), OfferedHalves.Body(forgedBlock.size))
                    ),
                    (),
                    Readiness.Notice.Notify
                  )
                )
              ) *> use(client)
            )
      )

    /** `kernelReady`: takes the signal if it is given, with no timer. */
    def ready: IO[Boolean] =
      ctx.facts.readiness
        .waitForWakeup(Some(MonotonicTime.of(Duration.Zero)))
        .map(_ == Readiness.WakeReason.Signalled)

    def taken(client: ClientRef[Int]): IO[(AttemptKey[Int], FetchRequest)] =
      needed(ctx.facts.next(client)(FetchFactsSuite.asRequest)).flatMap {
        case FetchFacts.Next.Job(request) => IO.pure(request)
        case FetchFacts.Next.Stop()       => IO.raiseError(new AssertionError("told to stop"))
      }
