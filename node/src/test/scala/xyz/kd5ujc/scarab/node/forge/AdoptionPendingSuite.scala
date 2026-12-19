// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.forge

import cats.Id
import cats.effect.{Deferred, IO, Outcome}
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import fs2.concurrent.SignallingRef
import java.time.Instant
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.consensus.{BlockNoVerdict, BlockRef}
import xyz.kd5ujc.scarab.ledger.{BlockFailure, ValidationError}
import xyz.kd5ujc.scarab.node.Follower
import xyz.kd5ujc.scarab.node.metrics.{Catalogue, Collectors, Metrics}
import xyz.kd5ujc.scarab.protocol.ChainSync

/** The timer beside the forged block's wait for chain selection's verdict ([[AdoptionPending]], ADR
  * 0029's amendment of 2026-12-16, section 2), on the test clock: the line, the counter and the
  * gauge at the threshold while the wait goes on; none for a verdict before it; the gauge back to
  * zero at every outcome; a timer that runs only after the verdict records nothing; and a verdict
  * that lands between the timer's `modify` and its offer, held there by the timer's hook.
  */
class AdoptionPendingSuite extends xyz.kd5ujc.scarab.network.FailsOnUncaught:

  /** One slot: the block's slot starts at the test clock's origin, the next one second later. */
  private val threshold = Instant.EPOCH.plusSeconds(1)
  private val block = AdoptionPending.Block(BigInt(42), Bytes(Vector.fill(32)(0xab.toByte)))

  /** A point the timer or the waiting fiber stops at: `reached` once it gets there, until the test
    * completes `release`; a point not held passes.
    */
  private final case class Hold(reached: Deferred[IO, Unit], release: Deferred[IO, Unit]):
    def at: IO[Unit] = reached.complete(()).void *> release.get
    def free: IO[Unit] = release.complete(()).void

  private object Hold:
    def make: IO[Hold] = (Deferred[IO, Unit], Deferred[IO, Unit]).mapN(Hold(_, _))

  /** A watcher on the test clock, its events, and its points: `held` stop there until freed, every
    * other point is only signalled.
    */
  private final case class Watch(
      pending: AdoptionPending[IO],
      events: SignallingRef[IO, Vector[ForgeEvent]],
      points: Map[Forger.Point, Hold]
  ):
    def lines: IO[Vector[ForgeEvent]] = events.get

    /** Until the timer has offered a line. */
    def offered: IO[Unit] = events.discrete.find(_.nonEmpty).compile.drain

    def reached(point: Forger.Point): IO[Unit] = points(point).reached.get
    def free(point: Forger.Point): IO[Unit] = points(point).free

  private val slot = block.slot
  private val Due = Forger.Point.AdoptionDue(slot)
  private val Crossed = Forger.Point.AdoptionCrossed(slot)
  private val Ended = Forger.Point.AdoptionEnded(slot)

  private def watching(
      held: Set[Forger.Point],
      now: IO[Instant] = IO.realTimeInstant
  ): IO[Watch] =
    for
      events <- SignallingRef.of[IO, Vector[ForgeEvent]](Vector.empty)
      points <- List(Due, Crossed, Ended).traverse(p => Hold.make.map(p -> _)).map(_.toMap)
      sink = new ForgeEvents[IO]:
        def emit(e: ForgeEvent) = events.update(_ :+ e)
      pending <- AdoptionPending.create[IO](
        sink,
        now,
        p => points.get(p).fold(IO.unit)(h => if held(p) then h.at else h.reached.complete(()).void)
      )
    yield Watch(pending, events, points)

  /** `body`, on the test clock, with every hold freed at its end whatever it did. */
  private def controlled[A](held: Set[Forger.Point])(body: Watch => IO[A]): IO[A] =
    TestControl.executeEmbed(
      watching(held).flatMap(w => body(w).guarantee(w.points.values.toList.traverse_(_.free)))
    )

  private def pendingLine(waited: FiniteDuration): ForgeEvent =
    ForgeEvent.AdoptionPending(block.slot, block.hash, waited)

  test(
    "with chain selection held, the line, the counter and the gauge come at the threshold and the wait goes on"
  ) {
    for
      result <- controlled(Set.empty) { w =>
        for
          verdict <- Deferred[IO, Unit]
          ended <- Deferred[IO, Unit]
          waiting <- w.pending
            .watch(block, threshold)(verdict.get)
            .guarantee(ended.complete(()).void)
            .start
          _ <- w.offered
          at <- w.pending.view
          lines <- w.lines
          stillWaiting <- ended.tryGet.map(_.isEmpty)
          // released: the verdict comes, and the gauge goes back to zero
          _ <- verdict.complete(())
          _ <- waiting.joinWithNever
          after <- w.pending.view
          linesAfter <- w.lines
        yield (at, lines, stillWaiting, after, linesAfter)
      }
      (at, lines, stillWaiting, after, linesAfter) = result
    yield
      assertEquals(lines, Vector(pendingLine(1.second)))
      assertEquals(at, AdoptionPending.View(1L, 1.second))
      assert(stillWaiting, "the wait ended at the threshold")
      assertEquals(after, AdoptionPending.View(1L, Duration.Zero))
      assertEquals(linesAfter, lines, "one line per block")
  }

  test(
    "a wall clock set back while the timer sleeps: the timer sleeps on, and a verdict before the onset on the clock is not counted"
  ) {
    // the clock goes back 600 ms half a second in, so at one second of the test clock it reads
    // 400 ms, before the threshold; the verdict comes at 1.2 s, when it reads 600 ms
    for
      back <- IO.ref(Duration.Zero)
      verdict <- Deferred[IO, Unit]
      clock = IO.realTimeInstant.flatMap(t => back.get.map(b => t.minusNanos(b.toNanos)))
      control <- TestControl.execute(
        watching(Set.empty, clock).flatMap(w =>
          w.pending.watch(block, threshold)(verdict.get) *> (w.pending.view, w.lines).tupled
        )
      )
      _ <- control.tick
      _ <- control.advanceAndTick(500.millis)
      _ <- back.set(600.millis)
      _ <- control.advanceAndTick(500.millis)
      _ <- control.advanceAndTick(200.millis)
      _ <- verdict.complete(())
      _ <- control.tick
      result <- control.results
    yield assertEquals(
      result,
      Some(
        Outcome.succeeded[Id, Throwable, (AdoptionPending.View, Vector[ForgeEvent])](
          (AdoptionPending.View(0L, Duration.Zero), Vector.empty)
        )
      )
    )
  }

  test("a verdict before the threshold offers no line and counts nothing") {
    for result <- controlled(Set.empty) { w =>
        w.pending.watch(block, threshold)(IO.unit) *> (w.pending.view, w.lines).tupled
      }
    yield assertEquals(result, (AdoptionPending.View(0L, Duration.Zero), Vector.empty))
  }

  /** The outcomes of a submission: the four verdicts the forger traces, a failure and a
    * cancellation.
    */
  private val outcomes: List[(String, IO[Follower.Adoption])] =
    val point = ChainSync.Point.Origin
    List(
      "adopted" -> IO.pure(Follower.Adoption.Adopted(BlockRef(block.slot, block.hash, BigInt(7)))),
      "not adopted" -> IO.pure(
        Follower.Adoption.Lost(Follower.AdoptionLoss.SelectionPrefersTip(point))
      ),
      "invalid" -> IO.pure(
        Follower.Adoption.Invalid(ValidationError(point, BlockFailure.HeaderDiffers))
      ),
      "no verdict" -> IO.pure(
        Follower.Adoption.NoVerdict(BlockNoVerdict.Defect(new IllegalStateException("no verdict")))
      ),
      "a failure" -> IO.raiseError[Follower.Adoption](new IllegalStateException("failed")),
      "a cancellation" -> IO.canceled *> IO.never[Follower.Adoption]
    )

  outcomes.foreach { (name, outcome) =>
    test(s"a wait found pending and then ended by $name leaves the gauge at zero") {
      for
        result <- controlled(Set.empty) { w =>
          for
            verdict <- Deferred[IO, Unit]
            waiting <- w.pending.watch(block, threshold)(verdict.get *> outcome).attempt.start
            _ <- w.offered
            crossed <- w.pending.view
            _ <- verdict.complete(())
            _ <- waiting.join
            after <- w.pending.view
          yield (crossed, after)
        }
        (crossed, after) = result
      yield
        assertEquals(crossed, AdoptionPending.View(1L, 1.second))
        assertEquals(after, AdoptionPending.View(1L, Duration.Zero))
    }
  }

  test("a timer runnable at the threshold that runs only after the verdict records nothing") {
    for result <- controlled(Set(Due)) { w =>
        for
          verdict <- Deferred[IO, Unit]
          waiting <- w.pending.watch(block, threshold)(verdict.get).start
          // the timer is due, and held before its `modify`; the verdict lands meanwhile
          _ <- w.reached(Due)
          _ <- verdict.complete(())
          _ <- w.reached(Ended)
          _ <- w.free(Due)
          _ <- waiting.joinWithNever
          view <- w.pending.view
          lines <- w.lines
        yield (view, lines)
      }
    yield assertEquals(result, (AdoptionPending.View(0L, Duration.Zero), Vector.empty))
  }

  test(
    "a verdict between the timer's modify and its offer: counted once, the gauge at zero, one line"
  ) {
    for
      result <- controlled(Set(Crossed)) { w =>
        for
          verdict <- Deferred[IO, Unit]
          waiting <- w.pending.watch(block, threshold)(verdict.get).start
          // the timer has moved the wait to crossed and is held before its offer
          _ <- w.reached(Crossed)
          crossed <- w.pending.view
          _ <- verdict.complete(())
          // the outcome's `modify` has run; the wait's end waits for the timer's region
          _ <- w.reached(Ended)
          ended <- w.pending.view
          before <- w.lines
          _ <- w.free(Crossed)
          _ <- waiting.joinWithNever
          view <- w.pending.view
          lines <- w.lines
        yield (crossed, ended, before, view, lines)
      }
      (crossed, ended, before, view, lines) = result
    yield
      assertEquals(crossed, AdoptionPending.View(1L, 1.second))
      assertEquals(ended, AdoptionPending.View(1L, Duration.Zero))
      assertEquals(before, Vector.empty, "the line is offered after the timer's release")
      assertEquals(view, AdoptionPending.View(1L, Duration.Zero))
      assertEquals(lines, Vector(pendingLine(1.second)))
  }

  test("the next block's wait is counted on its own, and a stale timer does not touch it") {
    val next = AdoptionPending.Block(BigInt(43), Bytes(Vector.fill(32)(0xcd.toByte)))
    for
      result <- controlled(Set.empty) { w =>
        for
          first <- Deferred[IO, Unit]
          waiting <- w.pending.watch(block, threshold)(first.get).start
          _ <- w.offered
          _ <- first.complete(()) *> waiting.joinWithNever
          second <- Deferred[IO, Unit]
          waitingNext <- w.pending.watch(next, threshold.plusSeconds(1))(second.get).start
          _ <- w.events.discrete.find(_.size == 2).compile.drain
          crossed <- w.pending.view
          _ <- second.complete(()) *> waitingNext.joinWithNever
          view <- w.pending.view
          lines <- w.lines
        yield (crossed, view, lines)
      }
      (crossed, view, lines) = result
    yield
      assertEquals(crossed, AdoptionPending.View(2L, 1.second))
      assertEquals(view, AdoptionPending.View(2L, Duration.Zero))
      assertEquals(
        lines,
        Vector(pendingLine(1.second), ForgeEvent.AdoptionPending(next.slot, next.hash, 1.second))
      )
  }

  test(
    "at a scrape, the counter and the gauge by name: set at the threshold, the gauge back to 0 at the outcome"
  ) {
    val total = "scarab_forge_adoption_pending_total"
    val seconds = "scarab_forge_adoption_pending_seconds"
    def value(text: String, name: String): Option[Double] =
      text.linesIterator.collectFirst {
        case line if line.startsWith(name + " ") => line.drop(name.length + 1).trim.toDouble
      }
    for result <- controlled(Set.empty) { w =>
        for
          metrics <- Metrics.create[IO](Catalogue.all)
          scrape = {
            given Metrics[IO] = metrics
            metrics.scrape(List(Collectors.adoptionPending(w.pending.view)))
          }
          before <- scrape
          verdict <- Deferred[IO, Unit]
          waiting <- w.pending.watch(block, threshold)(verdict.get).start
          _ <- w.offered
          crossed <- scrape
          _ <- verdict.complete(()) *> waiting.joinWithNever
          after <- scrape
        yield List(before, crossed, after).map(t => (value(t, total), value(t, seconds)))
      }
    yield assertEquals(
      result,
      List((Some(0.0), Some(0.0)), (Some(1.0), Some(1.0)), (Some(1.0), Some(0.0)))
    )
  }
