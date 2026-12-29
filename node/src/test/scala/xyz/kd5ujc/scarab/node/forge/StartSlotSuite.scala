// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Id
import cats.effect.{IO, Ref}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import java.time.{Duration as JDuration, Instant}
import org.scalacheck.Gen
import org.scalacheck.rng.Seed
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.VolatileChain
import xyz.kd5ujc.scarab.ledger.EraDefaultReaders.*
import xyz.kd5ujc.scarab.ledger.{Block, ByronSpan, Header}
import xyz.kd5ujc.scarab.node.StartFloor
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** A forger signs no block for the slot the node started in, nor for an earlier one, whatever the
  * leader schedule, the tip and the clock do after the start; the next slot it leads is forged as
  * before (an approved Deviation, #1970). A start at a slot's onset is in that slot. A start read
  * on a clock that was ahead holds the slots up to it back, said with both readings, and the node
  * serves on; a start read before the storage stage costs no slot that begins during it. The forger
  * is the per-slot decision ([[Forger.step]]) on a clock the test sets, or the running loop on the
  * test clock, its pool with all the stake.
  */
class StartSlotSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught with ScheduleFixture:

  /** The slots of the runs: KES period 50 of a certificate that starts there. */
  private val First = 5000
  private val Last = 5030

  private def at(slot: BigInt, millis: Int): Instant = geometry.slotStart(slot).plusMillis(millis)

  private def floorAt(instant: Instant): StartFloor = StartFloor.read[Id](instant)

  /** `slot` as the forecast check passes it. */
  private def forecastable(slot: BigInt): Forecastable =
    Forecastable.check(None, BigInt(1000000), slot).fold(e => fail(e.toString), identity)

  test("a slot may be signed exactly when it begins after the start; at an onset, not that slot") {
    val cases = Gen
      .listOfN(400, Gen.zip(Gen.choose(-3000, 40000), Gen.choose(0, 40)))
      .apply(Gen.Parameters.default, Seed(1970L))
      .getOrElse(fail("no cases generated"))
    cases.foreach { (startMillis, slot) =>
      val start = Instant.EPOCH.plusMillis(startMillis.toLong)
      val signable = Signable.of(floorAt(start), geometry, forecastable(slot)).isDefined
      assertEquals(
        signable,
        geometry.slotStart(slot).isAfter(start),
        s"slot $slot, started at $startMillis ms"
      )
      // once the system has started, that is every slot after the one the start falls in
      if startMillis >= 0 then
        assertEquals(
          signable,
          BigInt(slot) > geometry.slotAt(start),
          s"slot $slot, $startMillis ms"
        )
    }
    // the onset itself is in the slot: started at slot 7's first instant, 7 is not signed, 8 is
    assertEquals(Signable.of(floorAt(at(7, 0)), geometry, forecastable(7)).map(_.slot), None)
    assertEquals(
      Signable.of(floorAt(at(7, 0)), geometry, forecastable(8)).map(_.slot),
      Some(BigInt(8))
    )
    // started a millisecond before it, slot 7 is signed
    assertEquals(
      Signable.of(floorAt(at(7, 0).minusMillis(1)), geometry, forecastable(7)).map(_.slot),
      Some(BigInt(7))
    )
    // a start before the system start bounds nothing
    assertEquals(
      Signable.of(floorAt(Instant.EPOCH.minusMillis(1)), geometry, forecastable(0)).map(_.slot),
      Some(BigInt(0))
    )
  }

  test("across the end of Byron's 20 s slots, a slot is placed by its own era's onset") {
    // two Byron epochs of ten 20 s slots, then the one-second Shelley slots: slot 19, the last
    // Byron slot, begins 380 s after the system start, slot 20, the first Shelley slot, at 400 s
    val byron = geometry.copy(byron = ByronSpan(2, 10, 20000))
    val second = (s: Long) => Instant.EPOCH.plusMillis(s)
    assertEquals(byron.slotStart(19), second(380000))
    assertEquals(byron.slotStart(20), second(400000))
    assertEquals(byron.slotStart(21), second(401000))
    def signs(startMillis: Long, slot: Int): Boolean =
      Signable.of(floorAt(second(startMillis)), byron, forecastable(slot)).isDefined
    // started a millisecond before the last Byron slot's onset, it is signed
    assertEquals(signs(379999, 19), true)
    // started within it, ten seconds in or a millisecond before its end: not it, the next one
    for start <- List(380000L, 390000L, 399999L) do
      assertEquals(signs(start, 19), false, s"slot 19, started at $start ms")
      assertEquals(signs(start, 20), true, s"slot 20, started at $start ms")
    // started at the first Shelley slot's onset or within it: not it, the next one
    for start <- List(400000L, 400500L, 400999L) do
      assertEquals(signs(start, 20), false, s"slot 20, started at $start ms")
      assertEquals(signs(start, 21), true, s"slot 21, started at $start ms")
  }

  /** What a test does to the forger after its start: set the wall clock, decide a slot, or roll the
    * chain back to its origin.
    */
  private enum Step:
    case Clock(slot: Int, millis: Int)
    case Decide(slot: Int)
    case Rollback

  /** A run: the slot the forger starts in and how far into it, whether the pool leads every slot
    * (or about half), and what happens next.
    */
  private final case class Run(start: Int, millis: Int, everyOne: Boolean, steps: Vector[Step])

  private val runs: Vector[Run] =
    val step = Gen.frequency(
      3 -> Gen.zip(Gen.choose(First - 5, Last), Gen.choose(0, 999)).map(Step.Clock(_, _)),
      6 -> Gen.choose(First, Last).map(Step.Decide(_)),
      1 -> Gen.const(Step.Rollback)
    )
    val run = for
      start <- Gen.choose(First + 2, Last - 8)
      millis <- Gen.frequency(1 -> Gen.const(0), 4 -> Gen.choose(1, 999))
      everyOne <- Gen.oneOf(true, false)
      // the slots up to the start and a few after it, in order, then steps of any kind
      ordered = (start - 2 to start + 3).toVector.map(Step.Decide(_))
      rest <- Gen.listOfN(14, step)
    yield Run(start, millis, everyOne, ordered ++ rest)
    (0 until 10).toVector.map(n =>
      run.apply(Gen.Parameters.default, Seed(1970L + n)).getOrElse(fail(s"run $n not generated"))
    )

  /** The events of `r`, the node started at its start on a clock the steps set, the slots the
    * forger was about to sign a header for with the KES key, as it does so, and the slot of each
    * block it forged as its signed header bytes hold it.
    */
  private def ran(r: Run): IO[(Vector[ForgeEvent], Vector[BigInt], Vector[BigInt])] =
    val p = pool(kesStart = 50)
    val ledger = ledgerIn(0, Vector(p -> BigInt(1000000)))
    withHandle {
      for
        wall <- Ref.of[IO, Instant](at(r.start, r.millis))
        kesSigned <- Ref.of[IO, Vector[BigInt]](Vector.empty)
        h <- harness(
          p,
          ledger,
          clock = Some(wall.get),
          started = Started.Now,
          praos = if r.everyOne then everySlot else config,
          pause = Some {
            case Forger.Point.KesSign(slot) => kesSigned.update(_ :+ slot)
            case _                          => IO.unit
          }
        )
        _ <- r.steps.traverse_ {
          case Step.Clock(slot, millis) => wall.set(at(slot, millis))
          case Step.Decide(slot) =>
            h.forger.step(slot).flatMap(_.fold(f => IO.raiseError(new AssertionError(f)), IO.pure))
          case Step.Rollback =>
            h.ref.set(VolatileChain.genesis(geometry.k.toInt, mirrorState(ledger)))
        }
        events <- h.seen
        signed <- kesSigned.get
        raws <- h.raws.get
      yield (
        events,
        signed,
        events.collect { case f: ForgeEvent.Forged => headerSlot(raws(f.hash)) }
      )
    }

  /** The slot of the block `raw` as its header body, the bytes the KES key signed, holds it. */
  private def headerSlot(raw: Bytes): BigInt =
    Block.decodeShelley(raw).map(_.header) match
      case Right(h: Header.Shelley) => h.slot
      case other                    => fail(s"not a Shelley-based block: $other")

  test(
    "over seeded runs, nothing is signed for a slot at or before the start, and led ones say so"
  ) {
    runs.traverse(r => ran(r).tupleLeft(r)).map { results =>
      results.foreach { case (r, (events, signed, headed)) =>
        val forged = events.collect { case f: ForgeEvent.Forged => f.slot }
        val skipped = events.collect { case ForgeEvent.StartSlotSkipped(slot, _, _) => slot }
        val led = events.collect { case ForgeEvent.Loop(t: ForgeTrace.NodeIsLeader) => t.slot }
        // the KES key is never asked to sign for such a slot
        assertEquals(
          signed.filter(_ <= r.start),
          Vector.empty,
          s"$r: signed at or before the start"
        )
        assertEquals(
          forged.filter(_ <= r.start),
          Vector.empty,
          s"$r: forged at or before the start"
        )
        // the slot in the bytes the key signed is the permit's: after the start, the one forged
        assertEquals(headed.filter(_ <= r.start), Vector.empty, s"$r: a signed header at or before")
        assertEquals(headed, forged, s"$r: the signed headers' slots")
        assertEquals(skipped.filter(_ > r.start), Vector.empty, s"$r: skipped after the start")
        assertEquals(skipped, led.filter(_ <= r.start), s"$r: one line per led slot not forged")
      }
      // the runs reach what they are for: led slots skipped, and later ones signed and forged
      assert(results.exists(_._2._1.exists(_.isInstanceOf[ForgeEvent.StartSlotSkipped])), "no skip")
      assert(results.exists(_._2._1.exists(_.isInstanceOf[ForgeEvent.Forged])), "nothing forged")
      assert(results.exists(_._2._2.nonEmpty), "nothing signed")
      assert(results.exists(_._2._3.nonEmpty), "no signed header decoded")
    }
  }

  test("started within a slot the pool leads: no block for it, the next led slot forged, adopted") {
    val p = pool(kesStart = 50)
    val start = BigInt(First + 4)
    withHandle {
      for
        wall <- Ref.of[IO, Instant](at(start, 600))
        h <- harness(
          p,
          ledgerIn(0, Vector(p -> BigInt(1000000))),
          clock = Some(wall.get),
          started = Started.Now,
          praos = everySlot
        )
        _ <- h.forger.step(start)
        _ <- wall.set(at(start + 1, 0))
        _ <- h.forger.step(start + 1)
        events <- h.seen
        chain <- h.chain
      yield
        assertEquals(
          events.collect { case ForgeEvent.StartSlotSkipped(slot, _, _) => slot },
          Vector(start)
        )
        assertEquals(events.collect { case f: ForgeEvent.Forged => f.slot }, Vector(start + 1))
        assertEquals(chain.tipRef.map(_.slot), Some(start + 1))
        assertEquals(namesInEvents(events, start).lastOption, Some("NodeIsLeader"))
    }
  }

  test(
    "a clock moved back after the start, or a reload in the start slot, does not lower the floor"
  ) {
    val p = pool(kesStart = 50)
    val start = BigInt(First + 6)
    withHandle {
      for
        reading <- Ref.of[IO, HotKeySource.Read[IO]](found(p, 1))
        wall <- Ref.of[IO, Instant](at(start, 200))
        h <- harness(
          p,
          ledgerIn(0, Vector(p -> BigInt(1000000))),
          clock = Some(wall.get),
          started = Started.Now,
          praos = everySlot,
          source = Some(keysFrom(reading))
        )
        // a SIGHUP in the start slot: the reload's credentials begin at the start slot
        reloaded <- h.forger.reload
        // the clock moved back three slots
        _ <- wall.set(at(start - 3, 100))
        _ <- (start - 3 to start).toList.traverse_(h.forger.step(_))
        events <- h.seen
      yield
        assertEquals(reloaded, Right(()))
        assert(events.exists(_.isInstanceOf[ForgeEvent.KesReloaded]), "the reload installed keys")
        assertEquals(events.collect { case f: ForgeEvent.Forged => f.slot }, Vector.empty)
        assertEquals(
          events.collect { case ForgeEvent.StartSlotSkipped(slot, _, _) => slot },
          (start - 3 to start).toVector
        )
    }
  }

  test(
    "under every build the running forger, started within a slot it leads, forges from the next"
  ) {
    val p = pool(kesStart = 50)
    ReferenceBuild.values.toList
      .traverse(build =>
        TestControl.executeEmbed(withHandle {
          for
            // the test clock 300 ms into slot 5000 when the forger is made, the slot driver and the
            // forging fiber (ahead of the onset under the release builds) running
            h <- harness(
              p,
              ledgerIn(5, Vector(p -> BigInt(1000000))),
              live = true,
              offsetMillis = 300,
              unbounded = true,
              started = Started.Now,
              praos = everySlot,
              build = build
            )
            fiber <- h.forger.run.start
            _ <- h.settled(First + 3).timeout(2.minutes).guarantee(fiber.cancel)
            events <- h.seen
          yield build -> events
        })
      )
      .map(_.foreach { (build, events) =>
        assertEquals(
          events.collect { case ForgeEvent.StartSlotSkipped(slot, _, _) => slot },
          Vector(BigInt(First)),
          s"$build: the start slot skipped, once"
        )
        assertEquals(
          events.collect { case f: ForgeEvent.Forged => f.slot },
          (First + 1 to First + 3).toVector.map(BigInt(_)),
          s"$build: every later slot forged"
        )
      })
  }

  /** The running forger from slot 5000, 300 ms into it, on a clock `shift` moves; the node's start
    * read on that clock `ahead` seconds fast, before `stage`, and the forger made after it: what it
    * said and forged until slot `through` is settled, and whether its run ended.
    */
  private def started(
      ahead: Int,
      through: BigInt,
      stage: Ref[IO, JDuration] => IO[Unit]
  ): IO[(Vector[ForgeEvent], Option[Either[xyz.kd5ujc.scarab.node.Fatal, Unit]])] =
    val p = pool(kesStart = 50)
    TestControl.executeEmbed(withHandle {
      for
        shift <- Ref.of[IO, JDuration](JDuration.ofSeconds(ahead.toLong).plusMillis(300))
        clock = (IO.realTimeInstant, shift.get).mapN((t, d) => t.plusSeconds(5000).plus(d))
        floor <- StartFloor.read(clock)
        _ <- stage(shift)
        h <- harness(
          p,
          ledgerIn(5, Vector(p -> BigInt(1000000))),
          live = true,
          clock = Some(clock),
          unbounded = true,
          started = Started.At(floor),
          praos = everySlot
        )
        fiber <- h.forger.run.start
        ended <- IO.race(h.settled(through), fiber.joinWithNever).timeout(2.minutes)
        _ <- fiber.cancel
        events <- h.seen
      yield events -> ended.toOption
    })

  test(
    "a start read on a clock 30 s ahead, put right before the forger runs: the slots up to it are " +
      "skipped with both readings, the node serving on, and the next ones forged"
  ) {
    val reached = BigInt(First + 30)
    started(30, reached + 2, _.set(JDuration.ofMillis(300))).map { (events, ended) =>
      assertEquals(ended, None, "the forger runs on: nothing stops the node")
      val skipped = events.collect { case ForgeEvent.StartSlotSkipped(slot, started, now) =>
        (slot, started, now)
      }
      assertEquals(skipped.map(_._1), (First to First + 30).toVector.map(BigInt(_)))
      // each says the start and the clock's reading, which is behind it: the start was ahead
      skipped.foreach { (slot, started, now) =>
        assertEquals(started, at(reached, 300), s"slot $slot: the start")
        assert(started.isAfter(now), s"slot $slot: read at $now, not behind the start")
      }
      assertEquals(
        events.collect { case ForgeEvent.Clock(t: ClockTrace.SystemClockMovedBack) => t },
        Vector.empty,
        "the clock fiber sees no clock moved back"
      )
      assertEquals(
        events.collect { case f: ForgeEvent.Forged => f.slot },
        Vector(reached + 1, reached + 2)
      )
    }
  }

  test("a start read before a storage stage that ends in the next slot: that slot is forged") {
    // the start 300 ms into slot 5000; the storage stage ends 300 ms into slot 5001
    started(0, BigInt(First + 3), _.set(JDuration.ofMillis(1300))).map { (events, ended) =>
      assertEquals(ended, None)
      assertEquals(
        events.collect { case ForgeEvent.StartSlotSkipped(slot, _, _) => slot },
        Vector.empty,
        "no slot the stage began is skipped"
      )
      assertEquals(
        events.collect { case f: ForgeEvent.Forged => f.slot },
        (First + 1 to First + 3).toVector.map(BigInt(_))
      )
    }
  }

  /** The names of the loop's traces of `slot` among `events`, in order. */
  private def namesInEvents(events: Vector[ForgeEvent], slot: BigInt): Vector[String] =
    events.collect { case ForgeEvent.Loop(t) if t.slot == slot => t.productPrefix }
