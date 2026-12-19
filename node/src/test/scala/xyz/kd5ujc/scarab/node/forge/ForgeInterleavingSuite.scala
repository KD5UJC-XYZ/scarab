// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.effect.{Deferred, IO, Ref, Resource}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import java.time.Instant
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.crypto.kes.Sum6KesSigning
import xyz.kd5ujc.scarab.ledger.{ClockProblem, ForgeError, Header}
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.node.Fatal

/** The interleavings of the scheduled forger's fibers (#1101, §7), each driven to the point where
  * it can fall by holding a fiber at one of the forger's points ([[Forger.Point]]) until the test
  * releases it, on the test clock: the KES key at a period boundary during assembly, two fibers on
  * one slot, the KES key's expiry in each order, an epoch's last slot across the boundary, forging
  * in slot order, and a clock that never waits.
  */
class ForgeInterleavingSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ScheduleFixture:

  /** A point a fiber waits at: `reached` once it gets there, until the test completes `release`. */
  private final case class Hold(reached: Deferred[IO, Unit], release: Deferred[IO, Unit]):
    def at: IO[Unit] = reached.complete(()).void *> release.get
    def free: IO[Unit] = release.complete(()).void

  private def holds(points: Forger.Point*): IO[Map[Forger.Point, Hold]] =
    points.toList
      .traverse(p => (Deferred[IO, Unit], Deferred[IO, Unit]).mapN((r, f) => p -> Hold(r, f)))
      .map(_.toMap)

  /** What the scheduled forger did in a run: its events, the time of each held line, and its
    * counters of each epoch.
    */
  private final case class Ran(
      events: Vector[ForgeEvent],
      stamped: Vector[(Instant, ForgeEvent)],
      stats: Map[BigInt, ForgeEpochStats]
  )

  /** A run under way: the harness, the forger's outcome once it ends, the pool, and what a reload
    * finds (the pool's own credentials at first).
    */
  private final case class Run(
      h: Harness,
      ended: IO[Either[Fatal, Unit]],
      pool: Pool,
      reading: Ref[IO, HotKeySource.Read[IO]]
  ):
    /** A SIGHUP that finds `found`. */
    def reload(found: HotKeySource.Read[IO]): IO[Unit] =
      reading.set(found) *> h.forger.reload.flatMap(
        _.fold(f => IO.raiseError(new AssertionError(f.message)), IO.pure)
      )

  /** [[runningIn]] with the body given the harness and the forger's outcome. */
  private def running(
      seed: Int,
      from: BigInt,
      held: Map[Forger.Point, Hold],
      kesStart: Int = 50,
      epoch: BigInt = 5,
      source: Option[HotKeySource[IO]] = None,
      shift: Option[Ref[IO, Long]] = None,
      observe: Harness => Forger.Point => IO[Unit] = _ => _ => IO.unit,
      bound: FiniteDuration = Bound,
      forecastWindow: BigInt = 1000000
  )(body: (Harness, IO[Either[Fatal, Unit]]) => IO[Unit]): IO[Ran] =
    runningIn(
      seed,
      from,
      held,
      kesStart,
      epoch,
      source,
      shift,
      observe,
      bound = bound,
      forecastWindow = forecastWindow
    )(r => body(r.h, r.ended))

  /** The longest a run may take on the test clock: past it, the run fails rather than waits. */
  private val Bound: FiniteDuration = 5.minutes

  /** The pool of `seed` alone, forging from slot `from` on the test clock, with `held` points and
    * `observe` called at every point; `body` drives the run and ends it. The run is bounded on the
    * test clock (`bound`): a point or a settlement that never comes fails the test rather than
    * hangs it, and the forger is cancelled and every hold released whatever the body did.
    */
  private def runningIn(
      seed: Int,
      from: BigInt,
      held: Map[Forger.Point, Hold],
      kesStart: Int = 50,
      epoch: BigInt = 5,
      source: Option[HotKeySource[IO]] = None,
      shift: Option[Ref[IO, Long]] = None,
      observe: Harness => Forger.Point => IO[Unit] = _ => _ => IO.unit,
      enabled: Boolean = true,
      bound: FiniteDuration = Bound,
      rulesPause: Header => IO[Unit] = _ => IO.unit,
      forecastWindow: BigInt = 1000000,
      known: BigInt => Boolean = _ => true
  )(body: Run => IO[Unit]): IO[Ran] =
    TestControl.executeEmbed(
      withHandle {
        for
          self <- Deferred[IO, Harness]
          p = pool(kesStart, seed)
          reading <- Ref.of[IO, HotKeySource.Read[IO]](found(p, seed))
          offset = ((from - 5000) * 1000).toLong
          h <- harness(
            p,
            ledgerIn(epoch, Vector(p -> BigInt(1000000))),
            live = true,
            offsetMillis = offset,
            unbounded = true,
            known = Some(known),
            source = source.orElse(Some(keysFrom(reading))),
            clock = shift.map(s =>
              (s.get, IO.realTimeInstant).mapN((back, t) =>
                t.plusSeconds(5000).plusMillis(offset + back)
              )
            ),
            enabled = enabled,
            rulesPause = rulesPause,
            forecastWindow = forecastWindow,
            pause = Some(point =>
              self.get.flatMap(observe(_)(point)) *> held.get(point).fold(IO.unit)(_.at)
            )
          )
          _ <- self.complete(h)
          fiber <- h.forger.run.start
          _ <- body(Run(h, fiber.join.flatMap(_.embedNever), p, reading))
            .timeout(bound)
            .guarantee(fiber.cancel *> held.values.toList.traverse_(_.free))
          events <- h.seen
          stamped <- h.stamped.get
          stats <- h.forger.stats.byEpoch
        yield Ran(events, stamped, stats.toMap)
      }
    )

  private def forged(r: Ran, slot: BigInt): Option[ForgeEvent.Forged] =
    r.events.collectFirst { case f: ForgeEvent.Forged if f.slot == slot => f }

  private def index(r: Ran)(p: ForgeEvent => Boolean): Int = r.events.indexWhere(p)

  private def endedAt(slot: BigInt): ForgeEvent => Boolean =
    e => endedIn(Vector(e)).contains(slot)

  test(
    "a KES boundary during assembly: the block of a period's last slot is signed in its period"
  ) {
    val s = BigInt(5099)
    val seed = seedLeading(Vector(s))
    for
      written <- Ref.of[IO, Vector[Int]](Vector.empty)
      counting = new HotKeySource[IO]:
        def read =
          HotKeySource.reading(
            IO.pure(Left(xyz.kd5ujc.scarab.ledger.ForgeError.KesUpdateInterrupted))
          )
        def persist(key: Sum6KesSigning.SigningKey) =
          written.update(_ :+ key.period).as(Persisted.Written(WriteProtocol.Exchanged))
      held <- holds(Forger.Point.Signing(s))
      waiting <- Ref.of[IO, Option[BigInt]](None)
      ran <- running(seed, s - 2, held, source = Some(counting)) { (h, _) =>
        for
          _ <- held(Forger.Point.Signing(s)).reached.get
          // the clock goes into the next period while the forge waits to sign
          _ <- h.clocked(s + 2)
          mark <- h.forger.settledThrough.get
          _ <- waiting.set(Some(mark))
          _ <- held(Forger.Point.Signing(s)).free
          _ <- h.settled(s + 2)
        yield ()
      }
      mark <- waiting.get
      writes <- written.get
    yield
      // the slot driver could not settle the slot before its result: it stayed before it
      assertEquals(mark, Some(s - 1))
      val block = forged(ran, s)
      assertEquals(block.map(_.kesPeriod), Some(BigInt(50)), "signed in its own period")
      assertEquals(block.map(_.relativeKesPeriod), Some(0))
      // the key moved to the next period only after the slot was settled, and was written once
      val evolved = index(ran) {
        case ForgeEvent.KesEvolved(period, _) => period == 51
        case _                                => false
      }
      assert(evolved > index(ran)(endedAt(s)), s"the key moved before $s was settled")
      assertEquals(writes.count(_ == 1), 1, s"written back once at period 51: $writes")
  }

  test(
    "two fibers, one slot: a fork that ends the lead before the onset, the forge's claim first"
  ) {
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    val stranger = pool(kesStart = 50, seed = 77)
    val unstaked = mirrorState(ledgerIn(5, Vector(stranger -> BigInt(1000000))))
    for
      held <- holds(Forger.Point.Rechecked(s))
      ran <- running(seed, s - 2, held) { (h, _) =>
        for
          _ <- held(Forger.Point.Rechecked(s)).reached.get
          _ <- h.ref.set(VolatileChain.genesis(geometry.k.toInt, unstaked))
          _ <- held(Forger.Point.Rechecked(s)).free
          _ <- h.settled(s + 1)
        yield ()
      }
    yield oneNotLed(ran, s)
  }

  test("two fibers, one slot: the same fork, the slot driver reaching the slot first") {
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    val stranger = pool(kesStart = 50, seed = 77)
    val unstaked = mirrorState(ledgerIn(5, Vector(stranger -> BigInt(1000000))))
    for
      held <- holds(Forger.Point.Waking(s))
      ran <- running(seed, s - 2, held) { (h, _) =>
        for
          // the forging fiber is about to claim the slot; the fork comes, and the slot driver
          // settles the slot before the forging fiber goes on, which then leaves it
          _ <- held(Forger.Point.Waking(s)).reached.get
          _ <- h.ref.set(VolatileChain.genesis(geometry.k.toInt, unstaked))
          _ <- h.settled(s)
          _ <- held(Forger.Point.Waking(s)).free
          _ <- h.settled(s + 1)
        yield ()
      }
    yield oneNotLed(ran, s)
  }

  private def oneNotLed(ran: Ran, s: BigInt)(using munit.Location): Unit =
    assertEquals(endedIn(ran.events).filter(_ == s), Vector(s), "one outcome for the slot")
    assert(ran.events.contains(ForgeEvent.Loop(ForgeTrace.NodeNotLeader(s))), ran.events.toString)
    assertEquals(forged(ran, s), None, "no block")
    val epoch = ran.stats.getOrElse(5, ForgeEpochStats())
    val ended = endedIn(ran.events).filter(geometry.epochOf(_) == 5)
    // counted once: every slot ended is checked once, and the slot is one of those not led
    assertEquals(epoch.slotsChecked, ended.size.toLong)
    assertEquals(
      epoch.notLeader,
      ran.events.count {
        case ForgeEvent.Loop(ForgeTrace.NodeNotLeader(_)) => true
        case _                                            => false
      }.toLong
    )

  test(
    "the slot driver's claim first: the forging fiber, waking for the slot, finds it and forges it"
  ) {
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    for
      held <- holds(Forger.Point.Waking(s), Forger.Point.Deciding(s))
      ran <- running(seed, s - 2, held) { (h, _) =>
        for
          _ <- held(Forger.Point.Waking(s)).reached.get
          _ <- held(Forger.Point.Deciding(s)).reached.get
          _ <- held(Forger.Point.Deciding(s)).free
          // the slot driver has handed the slot over by the time the forging fiber claims
          _ <- h.forger.claimed.discrete.find(_.owned.contains(s)).compile.drain
          _ <- held(Forger.Point.Waking(s)).free
          _ <- h.settled(s + 1)
        yield ()
      }
    yield
      assertEquals(endedIn(ran.events).filter(_ == s), Vector(s))
      assert(forged(ran, s).nonEmpty, "the slot handed over is forged")
  }

  // the certificate's window is periods 0 to 61; slot 6200 is the first of period 62
  private val expiry = BigInt(6200)
  private lazy val expiring = seedLeading(Vector(expiry, expiry + 1, expiry + 2))

  private def poisonedOnce(ran: Ran)(using munit.Location): Unit =
    val errors = ran.events.collect { case ForgeEvent.Loop(t: ForgeTrace.ForgeStateUpdateError) =>
      t
    }
    assert(errors.nonEmpty, ran.events.toString)
    errors.head.error match
      case KesEvolutionError.CouldNotEvolve(_, target) =>
        assertEquals(target, BigInt(62))
        assertEquals(errors.head.slot, expiry, "in the first slot whose checks reach the key")
      case other => fail(s"the first failure is not KESCouldNotEvolve: $other")
    assert(
      errors.tail.forall(_.error match
        case KesEvolutionError.KeyAlreadyPoisoned(_, _) => true
        case KesEvolutionError.CouldNotEvolve(_, _)     => false),
      errors.toString
    )
    assertEquals(errors.map(_.error.info).distinct.size, 1, "one recorded result")

  test("a KES expiry boundary, the slot driver's update first") {
    // the expiry's first slot is led, but no forge moves the key into a period the clock has not
    // reached: the slot driver's update at the onset is the first, and ends the slot with its start
    // and the key's failure, none of a forge's steps
    for
      held <- holds()
      ran <- running(expiring, expiry - 2, held, kesStart = 0, epoch = 6) { (h, _) =>
        h.settled(expiry + 2)
      }
    yield
      poisonedOnce(ran)
      assertEquals(
        ran.events.collect { case ForgeEvent.Loop(t) if t.slot == expiry => t.productPrefix },
        Vector("StartLeadershipCheck", "ForgeStateUpdateError"),
        "the expiry slot's lines"
      )
      // each slot counted once
      assertEquals(
        ran.stats.getOrElse(6, ForgeEpochStats()).slotsChecked,
        endedIn(ran.events).count(geometry.epochOf(_) == 6).toLong
      )
  }

  /** The slot driver held before its update of the slot before the expiry until the clock is in the
    * expiry's slot: the forging fiber, waiting for the slot driver's mark, wakes for the slot late,
    * in its period, and claims it before the slot driver has updated the key there.
    */
  private def lateWake(h: Harness, held: Map[Forger.Point, Hold]): IO[Unit] =
    held(Forger.Point.Updating(expiry - 1)).reached.get *> h.clocked(expiry) *>
      held(Forger.Point.Updating(expiry - 1)).free

  test("a KES expiry boundary, a forge's update first") {
    for
      held <- holds(Forger.Point.Updating(expiry - 1), Forger.Point.Updating(expiry))
      ran <- running(expiring, expiry - 2, held, kesStart = 0, epoch = 6) { (h, _) =>
        for
          _ <- lateWake(h, held)
          _ <- held(Forger.Point.Updating(expiry)).reached.get
          // the forge claimed late ends before the slot driver goes on to the key
          result <- h.forger.claimed.discrete
            .map(_.owned.get(expiry))
            .collectFirst { case Some(Forger.Claim.Forging(result)) => result }
            .compile
            .lastOrError
          _ <- result.get
          _ <- held(Forger.Point.Updating(expiry)).free
          _ <- h.settled(expiry + 2)
        yield ()
      }
    yield
      poisonedOnce(ran)
      assert(
        ran.events.contains(ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(expiry))),
        "the forge reached the key first"
      )
  }

  test(
    "a KES expiry boundary, a forge claimed late refused before the key: each slot started once"
  ) {
    // the ledger view of no slot can be forecast from the chain's origin (`noLedgerView`): the forge
    // of the expiry's first slot, claimed on a late wake, ends before the KES check, and the slot
    // driver's update poisons the key; the next slots, not led, end in the slot driver, each with
    // its own `startLeadershipCheck` (#1742)
    val seed = seedLeading(Vector(expiry), Vector(expiry + 1, expiry + 2))
    for
      held <- holds(Forger.Point.Updating(expiry - 1), Forger.Point.Updating(expiry))
      ran <- running(seed, expiry - 2, held, kesStart = 0, epoch = 6, forecastWindow = 100) {
        (h, _) =>
          for
            _ <- lateWake(h, held)
            _ <- held(Forger.Point.Updating(expiry)).reached.get
            // the forge claimed late ends before the slot driver goes on to the key
            result <- h.forger.claimed.discrete
              .map(_.owned.get(expiry))
              .collectFirst { case Some(Forger.Claim.Forging(result)) => result }
              .compile
              .lastOrError
            _ <- result.get
            _ <- held(Forger.Point.Updating(expiry)).free
            _ <- h.settled(expiry + 2)
          yield ()
      }
    yield
      val period = ran.events.collect {
        case ForgeEvent.Loop(t) if t.slot >= expiry => t.slot -> t.productPrefix
      }
      assertEquals(
        period.filter(_._2 == "StartLeadershipCheck").map(_._1),
        Vector(expiry, expiry + 1, expiry + 2),
        period.toString
      )
      assertEquals(
        period.filter(_._2 == "NoLedgerView").map(_._1),
        Vector(expiry, expiry + 1, expiry + 2),
        "each slot refused before the key"
      )
      // the forging fiber's refusal of the period's first slot, before the key, writes no KES
      // state: the reference writes it only once the slot's checks reach the forge state's update
      // (`Block/Forging.hs` 213-226 at ouroboros-consensus d6856cd1; #1742)
      val first = ran.events.indexOf(ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(expiry)))
      val refusal = ran.events.indexWhere {
        case ForgeEvent.Loop(t: ForgeTrace.NoLedgerView) => t.slot == expiry
        case _                                           => false
      }
      assert(0 <= first && first < refusal, ran.events.toString)
      // to the next slot's start: a state written after the refusal would be the slot's too
      val next = ran.events.indexWhere(
        {
          case ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(other)) => other != expiry
          case _                                                       => false
        },
        refusal
      )
      assertEquals(
        ran.events.slice(first, if next < 0 then ran.events.size else next).collect {
          case e: ForgeEvent.StateInfo                                  => e
          case e @ ForgeEvent.Loop(_: ForgeTrace.ForgeStateUpdateError) => e
        },
        Vector.empty,
        "no KES state in the slot refused before the key"
      )
      assertEquals(
        ran.stats.getOrElse(6, ForgeEpochStats()).slotsChecked,
        endedIn(ran.events).count(geometry.epochOf(_) == 6).toLong,
        "each slot counted once"
      )
  }

  test("a KES expiry boundary, the slot driver waiting on the reservation of that slot's forge") {
    for
      held <- holds(
        Forger.Point.Updating(expiry - 1),
        Forger.Point.Updating(expiry),
        Forger.Point.Reserved(expiry)
      )
      ran <- running(expiring, expiry - 2, held, kesStart = 0, epoch = 6) { (h, _) =>
        for
          _ <- lateWake(h, held)
          // the forge claimed late holds the reservation; the slot driver goes on to the key
          _ <- held(Forger.Point.Reserved(expiry)).reached.get
          _ <- held(Forger.Point.Updating(expiry)).reached.get
          _ <- held(Forger.Point.Updating(expiry)).free
          // the clock passes the slot's onset: the slot driver waits on the reservation
          _ <- h.clocked(expiry + 1)
          _ <- held(Forger.Point.Reserved(expiry)).free
          _ <- h.settled(expiry + 2)
        yield ()
      }
    yield poisonedOnce(ran)
  }

  test("an epoch's last slot forged across the boundary: forgeEpoch comes after it and counts it") {
    val s = BigInt(5999)
    val seed = seedLeading(Vector(s))
    for
      held <- holds(Forger.Point.Signing(s))
      ran <- running(seed, s - 2, held) { (h, _) =>
        held(Forger.Point.Signing(s)).reached.get *> h.clocked(s + 2) *>
          held(Forger.Point.Signing(s)).free *> h.settled(s + 2)
      }
    yield
      val summary = index(ran) {
        case ForgeEvent.EpochSummary(epoch, _) => epoch == 5
        case _                                 => false
      }
      assert(summary > index(ran)(endedAt(s)), "the summary after the slot's outcome")
      val stats = ran.events.collectFirst { case ForgeEvent.EpochSummary(e, st) if e == 5 => st }
      assertEquals(
        stats.map(_.forged),
        Some(ran.events.count {
          case f: ForgeEvent.Forged => f.epoch == 5
          case _                    => false
        }.toLong)
      )
      assert(forged(ran, s).nonEmpty, "the last slot's block is counted")
  }

  /** When `t`'s forge starts, the mark it found: every slot before `t` must be settled. */
  private def markAt(
      t: BigInt,
      seen: Ref[IO, Option[BigInt]]
  ): Harness => Forger.Point => IO[Unit] =
    h => {
      case Forger.Point.Context(slot) if slot == t =>
        h.forger.settledThrough.get.flatMap(m => seen.set(Some(m)))
      case _ => IO.unit
    }

  test(
    "forging follows slot order: a slot the driver hands over late is forged before a later one"
  ) {
    // the slot driver is suspended while it decides s, the last slot of period 50, as t's wake
    // (the first slot of period 51) comes; s is then forged first, with the key of period 50
    val s = BigInt(5099)
    val t = BigInt(5100)
    val seed = seedLeading(Vector(s, t))
    for
      seen <- Ref.of[IO, Option[BigInt]](None)
      held <- holds(Forger.Point.Waking(s), Forger.Point.Deciding(s))
      ran <- running(seed, s - 2, held, observe = markAt(t, seen)) { (h, _) =>
        for
          _ <- held(Forger.Point.Waking(s)).reached.get
          _ <- held(Forger.Point.Deciding(s)).reached.get
          _ <- h.clocked(t)
          _ <- held(Forger.Point.Deciding(s)).free
          _ <- held(Forger.Point.Waking(s)).free
          _ <- h.settled(t)
        yield ()
      }
      mark <- seen.get
    yield inOrder(ran, s, t, mark)
  }

  test("two consecutive led slots across a KES boundary: each signed in its own period, in order") {
    val s = BigInt(5099)
    val t = BigInt(5100)
    val seed = seedLeading(Vector(s, t))
    for
      seen <- Ref.of[IO, Option[BigInt]](None)
      held <- holds()
      ran <- running(seed, s - 2, held, observe = markAt(t, seen))((h, _) => h.settled(t))
      mark <- seen.get
    yield inOrder(ran, s, t, mark)
  }

  private def inOrder(ran: Ran, s: BigInt, t: BigInt, mark: Option[BigInt])(using
      munit.Location
  ): Unit =
    assertEquals(forged(ran, s).map(_.kesPeriod), Some(BigInt(50)))
    assertEquals(forged(ran, t).map(_.kesPeriod), Some(BigInt(51)))
    assert(mark.exists(_ >= s), s"t's forge started with the mark at $mark, before s was settled")
    val evolved = index(ran) {
      case ForgeEvent.KesEvolved(period, _) => period == 51
      case _                                => false
    }
    assert(evolved > index(ran)(endedAt(s)), "the key reached period 51 only after s")

  test("a led slot passed over by its time is still forged when the slot driver hands it over") {
    // the forge of s holds the key past s + 1's onset; then the forging fiber's clock reads past
    // s + 1's time (a late timer) before the clock fiber has published s + 2: the forging fiber
    // passes s + 1 over, and the slot driver, taking s + 1 as the latest slot, hands it over
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s, s + 1))
    for
      shift <- Ref.of[IO, Long](0L)
      held <- holds(Forger.Point.Signing(s))
      ran <- running(seed, s - 2, held, shift = Some(shift)) { (h, _) =>
        for
          _ <- held(Forger.Point.Signing(s)).reached.get
          _ <- h.clocked(s + 1)
          _ <- shift.set(geometry.slotLengthMillis)
          _ <- held(Forger.Point.Signing(s)).free
          _ <- h.settled(s + 1)
        yield ()
      }
    yield
      assertEquals(endedIn(ran.events).filter(e => e == s || e == s + 1), Vector(s, s + 1))
      assert(forged(ran, s + 1).nonEmpty, "the slot handed over is forged")
  }

  test("the clock never waits: with the slot driver blocked it publishes every slot on time") {
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    for
      published <- fs2.concurrent.SignallingRef.of[IO, Vector[(BigInt, Instant)]](Vector.empty)
      held <- holds(Forger.Point.Signing(s))
      ran <- running(seed, s - 2, held) { (h, _) =>
        for
          watcher <- h.forger.clockSlot.discrete
            .collect { case Some(slot) => slot }
            .evalMap(slot => IO.realTimeInstant.flatMap(at => published.update(_ :+ (slot -> at))))
            .compile
            .drain
            .start
          _ <- held(Forger.Point.Signing(s)).reached.get
          _ <- published.discrete.find(_.exists(_._1 >= s + 3)).compile.drain
          _ <- watcher.cancel
          _ <- held(Forger.Point.Signing(s)).free
          _ <- h.settled(s + 3)
        yield ()
      }
      times <- published.get
    yield
      // one publication per slot, each a slot's length after the one before
      val slots = times.map(_._1)
      assertEquals(slots, (slots.head to s + 3).toVector)
      times.sliding(2).foreach {
        case Vector((_, a), (_, b)) =>
          assertEquals(java.time.Duration.between(a, b).toMillis, geometry.slotLengthMillis)
        case _ => ()
      }
      // the slots that passed while the driver waited get no line and no count
      val ended = endedIn(ran.events)
      assert(!ended.contains(s + 1) && !ended.contains(s + 2), ended.toString)
      assertEquals(ran.stats.getOrElse(5, ForgeEpochStats()).slotsChecked, ended.size.toLong)
  }

  test(
    "the clock never waits: a clock moved back past 20 s stops the node with the driver blocked"
  ) {
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    for
      shift <- Ref.of[IO, Long](0L)
      outcome <- Ref.of[IO, Option[Either[Fatal, Unit]]](None)
      held <- holds(Forger.Point.Signing(s))
      _ <- running(seed, s - 2, held, shift = Some(shift)) { (h, ended) =>
        for
          _ <- held(Forger.Point.Signing(s)).reached.get
          _ <- h.clocked(s + 1)
          _ <- shift.set(-30000L)
          result <- ended
          _ <- outcome.set(Some(result))
        yield ()
      }
      result <- outcome.get
    yield result match
      case Some(Left(Fatal.Internal(ClockProblem.SystemClockMovedBack(last, now)))) =>
        assert(now < last, s"$now is not before $last")
      case other => fail(s"expected the node to stop on the clock: $other")
  }

  // ---- the review's interleavings (#1101)

  test(
    "a forging claim made while the slot driver read forging disabled is awaited and published"
  ) {
    // forging is off; the slot driver reads it so for s and is suspended; a reload turns it on and
    // the forging fiber claims s; the slot driver, resumed, must wait for that forge, not pass s.
    // The slot after s, not led, ends in the slot driver
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s), Vector(s + 1))
    for
      held <- holds(Forger.Point.Disabled(s))
      ran <- runningIn(seed, s - 2, held, enabled = false) { r =>
        for
          _ <- held(Forger.Point.Disabled(s)).reached.get
          _ <- r.reload(found(r.pool, seed))
          _ <- r.h.forger.claimed.discrete.find(_.owned.contains(s)).compile.drain
          _ <- held(Forger.Point.Disabled(s)).free
          _ <- r.h.settled(s + 1)
        yield ()
      }
    yield
      assertEquals(endedIn(ran.events).filter(_ == s), Vector(s), "the forge's outcome, once")
      assert(forged(ran, s).nonEmpty, "its block, published")
      // each slot's start line once, the forge's for s, and the KES state once in each slot
      assertEquals(
        ran.events.collect { case ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(slot)) =>
          slot
        },
        Vector(s, s + 1),
        "the slots' start lines"
      )
      assertEquals(ran.events.count(_.isInstanceOf[ForgeEvent.StateInfo]), 2, "the KES state")
      assertEquals(
        ran.events.collect { case ForgeEvent.Loop(ForgeTrace.NodeNotLeader(slot)) => slot },
        Vector(s + 1)
      )
      assertEquals(
        ran.stats.getOrElse(5, ForgeEpochStats()).slotsChecked,
        endedIn(ran.events).count(geometry.epochOf(_) == 5).toLong,
        "each slot counted once"
      )
  }

  test("the same across a KES boundary: the key does not move on before the claimed slot signs") {
    // s is the last slot of period 50; its forge waits before it reserves the key until the clock
    // is in period 51, and must still sign with the key of period 50
    val s = BigInt(5099)
    val seed = seedLeading(Vector(s))
    for
      held <- holds(Forger.Point.Disabled(s), Forger.Point.Context(s))
      ran <- runningIn(seed, s - 2, held, enabled = false) { r =>
        for
          _ <- held(Forger.Point.Disabled(s)).reached.get
          _ <- r.reload(found(r.pool, seed))
          _ <- held(Forger.Point.Context(s)).reached.get
          _ <- held(Forger.Point.Disabled(s)).free
          _ <- r.h.clocked(s + 1)
          _ <- held(Forger.Point.Context(s)).free
          _ <- r.h.settled(s + 1)
        yield ()
      }
    yield
      assertEquals(forged(ran, s).map(_.kesPeriod), Some(BigInt(50)), "signed in its period")
      assert(!ran.events.exists(_.isInstanceOf[ForgeEvent.Failed]), ran.events.toString)
  }

  test("a clock moved back during the early wait: the block is handed over at the onset by it") {
    // the block is built ahead of its slot; the wall clock then moves back ten seconds, within the
    // twenty the clock allows: the handover waits until the wall clock reaches the slot's onset
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    for
      shift <- Ref.of[IO, Long](0L)
      held <- holds(Forger.Point.Waiting(s))
      ran <- running(seed, s - 2, held, shift = Some(shift)) { (h, _) =>
        // the forge has read the clock and set its timer for the onset, 50 ms on
        held(Forger.Point.Waiting(s)).reached.get *> shift.set(-10000L) *>
          held(Forger.Point.Waiting(s)).free *> h.settled(s)
      }
    yield
      val adopted = ran.stamped.collect {
        case (at, ForgeEvent.Loop(ForgeTrace.AdoptedBlock(slot, _, _, _))) if slot == s => at
      }
      assertEquals(adopted.size, 1, ran.stamped.toString)
      assert(!adopted.head.isBefore(geometry.slotStart(s)), s"handed over at ${adopted.head}")
  }

  private def credentialsReplaced(ran: Ran, s: BigInt)(using munit.Location): Unit =
    assertEquals(forged(ran, s), None, "no block of replaced credentials is handed over")
    // the slot checked, the key's state written and the slot found led, as the reference's forging
    // thread of the replaced credentials writes them before the reload ends it in the forge that
    // follows; nothing of the block it signed
    val start = ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(s))
    ran.events.drop(ran.events.indexOf(start)) match
      case Vector(
            `start`,
            ForgeEvent.Loop(ForgeTrace.BlockContext(_, _, _)),
            ForgeEvent.Loop(ForgeTrace.LedgerState(_, _)),
            ForgeEvent.Loop(ForgeTrace.LedgerView(_)),
            ForgeEvent.StateInfo(_),
            ForgeEvent.Loop(ForgeTrace.NodeIsLeader(_)),
            ForgeEvent.Discarded(slot, DiscardReason.Credentials, Some(_)),
            _*
          ) if slot == s =>
        ()
      case other => fail(s"the slot's lines: start to nodeIsLeader, then the discard; got $other")
    assertEquals(
      ran.events.collect { case ForgeEvent.Loop(t) if t.slot == s => t }.lastOption,
      Some(ForgeTrace.NodeIsLeader(s)),
      "the slot's last forge-loop line"
    )
    val stats = ran.stats.getOrElse(geometry.epochOf(s), ForgeEpochStats())
    assertEquals(
      stats.slotsChecked,
      ran.events.count {
        case ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(slot)) =>
          geometry.epochOf(slot) == geometry.epochOf(s)
        case _ => false
      }.toLong,
      "every slot checked is counted, this one with them"
    )
    assertEquals(
      stats.leaderSlots,
      ran.events.count {
        case ForgeEvent.Loop(ForgeTrace.NodeIsLeader(slot)) =>
          geometry.epochOf(slot) == geometry.epochOf(s)
        case _ => false
      }.toLong,
      "every slot led is counted, this one with them"
    )
    // the reference's ForgingStats over the lines published: the slot not led after s follows a
    // slot led, and misses none
    assert(
      ran.events.contains(ForgeEvent.Loop(ForgeTrace.NodeNotLeader(s + 1))),
      "the next slot is not led"
    )
    assertEquals(
      ran.events
        .collect { case ForgeEvent.Loop(t) => t }
        .foldLeft(ForgingStats())(_.step(_))
        .slotsMissed,
      BigInt(0),
      "no slot missed"
    )

  test(
    "a slot handed over keeps its admission when the published slot goes back after an unknown " +
      "spell; the reissue then starts again from the file, as the reference's reload does"
  ) {
    // 5100, the first slot of period 51, is handed over at its onset, and its forge is held before
    // the key. The clock then finds 5101 unknown, and after its backoff reads the wall clock moved
    // back two minutes: it publishes 5041, below 5100. A reload installs another KES key under a
    // certificate from period 50 (counter 0), taken at relative period 0; the forge goes on, admitted
    // at 5100 when it was handed over, and moves the key to 5100's period, as the per-slot decision
    // of 5100, under way, would; a slot later the same key's certificate issued again (counter 1),
    // the clock still in period 50, is taken with the key read from the file, as the reference's
    // reload makes its hot key afresh (#1101, the KES row of 2026-11-18)
    val s = BigInt(5100)
    val seed = seedLeading(Vector(s))
    val other = seed + 200
    for
      shift <- Ref.of[IO, Long](0L)
      held <- holds(Forger.Point.Context(s))
      ran <- runningIn(
        seed,
        s - 2,
        held,
        shift = Some(shift),
        known = slot => slot <= s || slot >= s + 1000
      ) { r =>
        for
          _ <- held(Forger.Point.Context(s)).reached.get
          _ <- r.h.events.discrete
            .find(_.exists {
              case ForgeEvent.Clock(_: ClockTrace.CurrentSlotUnknown) => true
              case _                                                  => false
            })
            .compile
            .drain
          _ <- shift.set(-120000L)
          _ <- r.h.forger.clockSlot.discrete.find(_.exists(_ < s)).compile.drain
          _ <- r.reload(certifiedFor(r.pool, other, counter = 0))
          _ <- held(Forger.Point.Context(s)).free
          back <- r.h.forger.clockSlot.get
          _ <- r.h.clocked(back.getOrElse(s) + 1)
          _ <- r.reload(certifiedFor(r.pool, other))
          _ <- r.h.settled(s)
        yield ()
      }
    yield
      assertEquals(
        ran.events.collect { case r: ForgeEvent.KesReloadRefused => r },
        Vector.empty,
        "the reissue is not refused"
      )
      assertEquals(ran.events.count(_.isInstanceOf[ForgeEvent.KesReloaded]), 2, "both reloads")
      assertEquals(forged(ran, s).map(_.opCertCounter), Some(BigInt(0)), "signed under the first")
  }

  test(
    "a forge waiting for its admission is admitted by the slot driver's take of its slot; the " +
      "reissue then starts again from the file, as the reference's reload does"
  ) {
    // 5101 is led and claimed at its wake; the wall clock jumps 60 ms ahead, into 5101, before the
    // claim's attempt reads it, while the clock fiber, on its monotonic timer, has not published
    // 5101: the attempt is the slot's forge, not admitted, and is held before the key. The clock
    // fiber publishes 5101 and the slot driver takes it and awaits the claim; the clock then finds
    // 5102 unknown, and after its backoff reads the wall clock moved back two minutes and publishes
    // 5041. A reload installs another KES key under a certificate from period 50 (counter 0), taken
    // at relative period 0; the forge goes on and, not admitted, ends with the key unmoved, waits
    // for its admission, which the slot driver's take has given, and, made again, moves the key to
    // 5101's period, as the per-slot decision of 5101 would. A slot later that key's certificate
    // issued again (counter 1), the clock still in period 50, is taken with the key read from the
    // file, as the reference's reload makes its hot key afresh (#1101, the KES row of 2026-11-18),
    // and the slot is settled before the clock comes back to it
    val s = BigInt(5101)
    val seed = seedLeading(Vector(s))
    val other = seed + 200
    for
      shift <- Ref.of[IO, Long](0L)
      settledAt <- Ref.of[IO, Option[BigInt]](None)
      held <- holds(Forger.Point.Woke(s), Forger.Point.Context(s))
      ran <- runningIn(
        seed,
        s - 2,
        held,
        shift = Some(shift),
        known = slot => slot <= s || slot >= s + 1000
      ) { r =>
        for
          _ <- held(Forger.Point.Woke(s)).reached.get
          _ <- shift.set(60L)
          _ <- held(Forger.Point.Woke(s)).free
          _ <- held(Forger.Point.Context(s)).reached.get
          _ <- r.h.events.discrete
            .find(_.exists {
              case ForgeEvent.Clock(_: ClockTrace.CurrentSlotUnknown) => true
              case _                                                  => false
            })
            .compile
            .drain
          _ <- shift.set(-120000L)
          _ <- r.h.forger.clockSlot.discrete.find(_.exists(_ < s - 1)).compile.drain
          _ <- r.reload(certifiedFor(r.pool, other, counter = 0))
          _ <- held(Forger.Point.Context(s)).free
          back <- r.h.forger.clockSlot.get
          _ <- r.h.clocked(back.getOrElse(s) + 1)
          _ <- r.reload(certifiedFor(r.pool, other))
          _ <- r.h.settled(s)
          _ <- r.h.forger.clockSlot.get.flatMap(settledAt.set)
        yield ()
      }
      published <- settledAt.get
    yield
      assertEquals(
        ran.events.collect { case r: ForgeEvent.KesReloadRefused => r },
        Vector.empty,
        "the reissue is not refused"
      )
      assertEquals(ran.events.count(_.isInstanceOf[ForgeEvent.KesReloaded]), 2, "both reloads")
      assertEquals(forged(ran, s).map(_.opCertCounter), Some(BigInt(0)), "signed under the first")
      assert(published.exists(_ < s - 1), s"5101 settled once the clock had published $published")
  }

  test("credentials replaced after an early block is signed and checked, before its handover") {
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s), idle = Vector(s + 1))
    for
      held <- holds(Forger.Point.Handing(s))
      ran <- runningIn(seed, s - 2, held) { r =>
        for
          _ <- held(Forger.Point.Handing(s)).reached.get
          _ <- r.reload(HotKeySource.Read.Absent(java.nio.file.Path.of("kes.skey")))
          _ <- held(Forger.Point.Handing(s)).free
          _ <- r.h.settled(s)
          _ <- r.reload(found(r.pool, seed))
          _ <- r.h.settled(s + 1)
        yield ()
      }
    yield credentialsReplaced(ran, s)
  }

  test(
    "forging disabled after an early block's slot has begun, before the block is checked again"
  ) {
    // the reload lands between the slot's onset and the forger's last check of the block built
    // early: the block is discarded and, forging disabled, the slot is not forged again
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s), idle = Vector(s + 1))
    for
      held <- holds(Forger.Point.Begun(s))
      ran <- runningIn(seed, s - 2, held) { r =>
        for
          _ <- held(Forger.Point.Begun(s)).reached.get
          _ <- r.reload(HotKeySource.Read.Absent(java.nio.file.Path.of("kes.skey")))
          _ <- held(Forger.Point.Begun(s)).free
          _ <- r.h.settled(s)
          _ <- r.reload(found(r.pool, seed))
          _ <- r.h.settled(s + 1)
        yield ()
      }
    yield credentialsReplaced(ran, s)
  }

  test("forging disabled once an early block's slot has begun by a wall clock moved forward") {
    // the early wait has read the clock and set its timer for the onset, 50 ms on; the wall clock
    // then moves into the slot and a reload disables forging before the timer fires: the change
    // that wakes the wait is the onset's check's, and the slot keeps its lines as there
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s), idle = Vector(s + 1))
    for
      shift <- Ref.of[IO, Long](0L)
      held <- holds(Forger.Point.Waiting(s))
      ran <- runningIn(seed, s - 2, held, shift = Some(shift)) { r =>
        for
          _ <- held(Forger.Point.Waiting(s)).reached.get
          _ <- shift.set(100L)
          _ <- r.reload(HotKeySource.Read.Absent(java.nio.file.Path.of("kes.skey")))
          _ <- held(Forger.Point.Waiting(s)).free
          _ <- r.h.settled(s)
          _ <- r.reload(found(r.pool, seed))
          _ <- r.h.settled(s + 1)
        yield ()
      }
    yield credentialsReplaced(ran, s)
  }

  test("credentials replaced after a block forged at once is signed, before its handover") {
    // the forging fiber wakes for s only once the clock is in s: the slot is forged at once
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s), idle = Vector(s + 1))
    for
      held <- holds(Forger.Point.Waking(s), Forger.Point.Handing(s))
      ran <- runningIn(seed, s - 2, held) { r =>
        for
          _ <- held(Forger.Point.Waking(s)).reached.get
          _ <- r.h.clocked(s)
          _ <- held(Forger.Point.Waking(s)).free
          _ <- held(Forger.Point.Handing(s)).reached.get
          _ <- r.reload(certifiedFor(r.pool, seed + 100))
          _ <- held(Forger.Point.Handing(s)).free
          _ <- r.h.settled(s + 1)
        yield ()
      }
    yield credentialsReplaced(ran, s)
  }

  test("a run whose settlement never comes fails within its bound on the test clock") {
    val seed = seedLeading(Vector(BigInt(5003)))
    for
      held <- holds()
      result <- running(seed, 5001, held, bound = 30.seconds)((h, _) =>
        h.settled(BigInt(10000000))
      ).attempt
    yield assert(
      result.left.exists(_.isInstanceOf[java.util.concurrent.TimeoutException]),
      result.toString
    )
  }

  /** A key source whose `read`, the reload's first act under the key's lock, says so (`reached`)
    * and then waits for `go` before it finds the KES key file absent.
    */
  private def gated(reached: Deferred[IO, Unit], go: Deferred[IO, Unit]): HotKeySource[IO] =
    new HotKeySource[IO]:
      def read: Resource[IO, Either[ForgeError, HotKeySource.Reading[IO]]] =
        Resource
          .eval(reached.complete(()) *> go.get)
          .as(Right(HotKeySource.Reading.Absent(java.nio.file.Path.of("kes.skey"))))
      def persist(key: Sum6KesSigning.SigningKey) = IO.pure(Persisted.Unchanged)

  test(
    "forging disabled between the slot driver's take of a slot and its decision: a claim is awaited"
  ) {
    // s is the first slot of epoch 6 and of KES period 60. The slot driver is held before its
    // update of s - 1 until the clock is in s, so that the forging fiber wakes for s late, in its
    // period. The slot driver takes s with forging on (it reaches its update of s), the forging
    // fiber then claims s, and a reload that disables forging, holding the key's lock, makes the
    // driver's update of the period find no credentials: it decides s `Decision.Disabled`, and must
    // await the forge claimed before it, which reaches the key once the reload is done
    val s = BigInt(6000)
    val seed = seedLeading(Vector(s))
    for
      readReached <- Deferred[IO, Unit]
      go <- Deferred[IO, Unit]
      held <- holds(
        Forger.Point.Updating(s - 1),
        Forger.Point.Updating(s),
        Forger.Point.Waking(s),
        Forger.Point.Context(s)
      )
      ran <- runningIn(seed, s - 2, held, epoch = 6, source = Some(gated(readReached, go))) { r =>
        for
          _ <- held(Forger.Point.Updating(s - 1)).reached.get
          _ <- r.h.clocked(s)
          reload <- r.h.forger.reload.start
          _ <- readReached.get
          _ <- held(Forger.Point.Updating(s - 1)).free
          _ <- held(Forger.Point.Updating(s)).reached.get
          _ <- held(Forger.Point.Updating(s)).free
          _ <- held(Forger.Point.Waking(s)).reached.get
          _ <- held(Forger.Point.Waking(s)).free
          _ <- r.h.forger.claimed.discrete
            .find(_.owned.get(s).exists {
              case Forger.Claim.Forging(_)                           => true
              case Forger.Claim.Handed(_, _) | Forger.Claim.Driver() => false
            })
            .compile
            .drain
          _ <- held(Forger.Point.Context(s)).reached.get
          _ <- go.complete(())
          _ <- reload.joinWithNever
          _ <- held(Forger.Point.Context(s)).free
          _ <- r.h.settled(s)
        yield ()
      }
    yield
      // the forge, which found forging disabled when it reached the key, ended the slot; its lines
      // are published, so its claim was awaited, not passed over
      assert(
        ran.events.contains(ForgeEvent.Loop(ForgeTrace.StartLeadershipCheck(s))),
        ran.events.toString
      )
      assert(
        ran.events.contains(ForgeEvent.BlockForgingUpdate(BlockForgingState.DisabledBlockForging)),
        "the reload disabled forging"
      )
  }

  test(
    "a reload during a handover's adoption completes only after the adoption, under the key's lock"
  ) {
    // the early block of s is checked and handed over; its adoption is held in the block rules, a
    // reload is sent and the clock moves a slot on (every fiber that can run has run); the reload
    // must still be waiting for the key's lock, and finds the block adopted when it completes
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    for
      inAdoption <- Deferred[IO, Unit]
      adopt <- Deferred[IO, Unit]
      readReached <- Deferred[IO, Unit]
      go <- Deferred[IO, Unit]
      atReload <- Deferred[IO, Option[BigInt]]
      reloadEarly <- Ref.of[IO, Boolean](true)
      held <- holds()
      ran <- runningIn(
        seed,
        s - 2,
        held,
        source = Some(gated(readReached, go)),
        rulesPause = header => (inAdoption.complete(()) *> adopt.get).whenA(header.slot == s)
      ) { r =>
        for
          _ <- inAdoption.get
          reload <- (r.h.forger.reload *> r.h.chain.flatMap(c =>
            atReload.complete(c.blocks.map(_._1.slot).find(_ == s))
          )).start
          _ <- r.h.clocked(s + 1)
          early <- readReached.tryGet.map(_.isDefined)
          _ <- reloadEarly.set(early)
          _ <- go.complete(())
          _ <- adopt.complete(())
          _ <- reload.joinWithNever
          _ <- r.h.settled(s)
        yield ()
      }
      early <- reloadEarly.get
      seen <- atReload.get
    yield
      assert(!early, "the reload got the key's lock while the handover's adoption was under way")
      assertEquals(seen, Some(s), "the block was adopted before the reload completed")
      assert(forged(ran, s).nonEmpty, "the block, published")
  }

  test(
    "a forged block's adoption held past the next slot's onset: one adoptionPending line while the forge waits, then the verdict"
  ) {
    // the block of s is handed over and its adoption held in the block rules; at the onset of s + 1
    // the timer beside the wait offers its line and counts it, while the forge still waits and the
    // node runs on; released, the block is adopted, its trace follows and the gauge is back at zero
    val s = BigInt(5003)
    val seed = seedLeading(Vector(s))
    def pendingFor(e: ForgeEvent): Boolean = e match
      case ForgeEvent.AdoptionPending(`s`, _, _) => true
      case _                                     => false
    for
      inAdoption <- Deferred[IO, Unit]
      adopt <- Deferred[IO, Unit]
      during <- Deferred[IO, (AdoptionPending.View, BigInt, Boolean)]
      after <- Deferred[IO, AdoptionPending.View]
      held <- holds()
      ran <- runningIn(
        seed,
        s - 2,
        held,
        rulesPause = header => (inAdoption.complete(()) *> adopt.get).whenA(header.slot == s)
      ) { r =>
        for
          _ <- inAdoption.get
          _ <- r.h.events.discrete.find(_.exists(pendingFor)).compile.drain
          view <- r.h.forger.adoptionView
          settledThrough <- r.h.forger.settledThrough.get
          onChain <- r.h.chain.map(_.blocks.exists(_._1.slot == s))
          _ <- during.complete((view, settledThrough, onChain))
          _ <- adopt.complete(())
          _ <- r.h.settled(s)
          _ <- r.h.forger.adoptionView.flatMap(after.complete)
        yield ()
      }
      (view, settledThrough, onChain) <- during.get
      cleared <- after.get
    yield
      assertEquals(view.crossings, 1L, "counted once at the threshold")
      assertEquals(view.pending, 1.second, "waited from the handover at the onset of s")
      assert(
        settledThrough < s,
        s"the slot was settled while its adoption was held: $settledThrough"
      )
      assert(!onChain, "the block was adopted while its adoption was held")
      assertEquals(ran.events.count(pendingFor), 1, "one line per block")
      val warned = index(ran)(pendingFor)
      val adopted = index(ran) {
        case ForgeEvent.Loop(t: ForgeTrace.AdoptedBlock) => t.slot == s
        case _                                           => false
      }
      assert(
        warned >= 0 && adopted > warned,
        s"the verdict's trace follows the line: ${ran.events}"
      )
      assertEquals(cleared, AdoptionPending.View(1L, Duration.Zero))
  }
