// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.leiosfetch

import cats.effect.{Deferred, IO, Outcome}
import cats.effect.testkit.TestControl
import cats.effect.unsafe.IORuntimeConfig
import cats.syntax.all.*
import java.nio.charset.StandardCharsets
import java.util.Base64
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.leios.fetch.{
  Expiry,
  MonotonicTime,
  Pipelining,
  RequestClock,
  RttSource,
  TimeSpan,
  TimingSnapshot
}
import xyz.kd5ujc.scarab.network.FailsOnUncaught

import Readiness.{Notice, WakeReason}

/** `Test/Consensus/Leios/LeiosFetch/Wait.hs` of ouroboros-consensus ee9649b0, on the virtual clock:
  * the test gives the signals between two steps of the clock, where the reference's producer
  * sleeps. Its first two cases ("no-op runtime release floods do not create planning wakeups",
  * "real runtime credit release wakes before the fixed deadline") drive the wait through the
  * request runtime, and `FetchFactsSuite` runs them.
  */
class ReadinessSuite extends FailsOnUncaught:
  import ReadinessSuite.*

  /** The result of a program that has ended, with no timer of its left. */
  private def ended[A](control: TestControl[A])(using munit.Location): IO[A] =
    for
      result <- control.results
      left <- control.nextInterval
      value <- result match
        case Some(Outcome.Succeeded(value)) => IO.pure(value)
        case other => IO.raiseError(new AssertionError(s"the wait did not end: $other"))
    yield
      assertEquals(left, Duration.Zero, "a timer outlives the wait")
      value

  /** Moves the clock from timer to timer until the program ends, and no further, so that a timer it
    * left is still there for [[ended]] to find.
    */
  private def run(control: TestControl[?]): IO[Unit] =
    control.tick >> control.results
      .map(_.isEmpty)
      .ifM(
        control.nextInterval.flatMap(next =>
          IO.raiseWhen(next == Duration.Zero)(new AssertionError("the wait never ends")) >>
            control.advance(next) >> run(control)
        ),
        IO.unit
      )

  private def running(control: TestControl[?])(using munit.Location): IO[Unit] =
    control.results.map(result => assertEquals(result.isEmpty, true))

  /** A wait alone, with the signal given `signalled` after it starts, if it is. */
  private def wait(
      deadline: Option[FiniteDuration],
      signalled: Option[FiniteDuration]
  ): IO[(FiniteDuration, WakeReason)] =
    for
      ready <- Readiness.create[IO]
      control <- TestControl.execute(observedWait(ready, deadline))
      _ <- control.tick
      _ <- signalled.traverse_(after => control.advanceAndTick(after) >> ready.signal)
      _ <- run(control)
      result <- ended(control)
    yield result

  // The reference explores the schedules of `IOSimPOR`. Here each seed is another order of the
  // fibers' steps, two operations long. That some seeds set a timer and some do not shows
  // that the signal falls on both sides of the look that decides it; that none is left set, that
  // the one set is cancelled when the signal wins.
  test("readiness racing timer registration is neither lost nor leaked") {
    val race = for
      counter <- TimerCounter.create
      ready <- Readiness.create[IO](using counter)
      result <- observedWait(ready, Some(200.millis)).background
        .use(joined => ready.signal >> joined.flatMap(_.embedNever))
      created <- counter.created
      outstanding <- counter.outstanding
    yield (result, created, outstanding)
    (1L to 400L).toList
      .traverse(seed =>
        for
          control <- TestControl.execute(race, EveryStep, Some(seedOf(seed)))
          _ <- control.tick
          (result, created, outstanding) <- ended(control)
        yield
          assertEquals(result, (Duration.Zero, WakeReason.Signalled), s"seed $seed")
          assertEquals(outstanding, 0, s"seed $seed: a timer outlives the wait")
          created
      )
      .map(created => assertEquals(created.toSet, Set(0, 1)))
  }

  test("readiness at 100ms wakes before the deadline and fallback") {
    val clock = initialClock
    wait(Some(200.millis), Some(100.millis)).map { result =>
      assertEquals(result, (100.millis, WakeReason.Signalled))
      assertEquals(clock.expire(MonotonicTime.of(100.millis)), None)
      assertEquals(clock.deadline, Some(MonotonicTime.of(200.millis)))
    }
  }

  test("legacy parking consumes readiness without an idle timer") {
    for
      counter <- TimerCounter.create
      ready <- Readiness.create[IO](using counter)
      control <- TestControl.execute(
        for
          _ <- ready.await
          now <- IO.monotonic
          _ <- ready.signal
          woken <- ready.waitForWakeup(None)
        yield (now, woken)
      )
      _ <- control.tick
      _ <- control.advanceAndTick(100.millis)
      _ <- running(control)
      _ <- ready.signal
      _ <- control.tick
      result <- ended(control)
      created <- counter.created
    yield
      assertEquals(result, (100.millis, WakeReason.Signalled))
      assertEquals(created, 0)
  }

  test("deadline at 150ms wakes before the idle fallback") {
    wait(Some(150.millis), None).map(assertEquals(_, (150.millis, WakeReason.DeadlineDue)))
  }

  test("idle fallback wakes at 500ms in SI seconds") {
    wait(None, None).map(assertEquals(_, (500.millis, WakeReason.Idle)))
  }

  test("a distant deadline arms only the bounded idle fallback") {
    for
      ready <- Readiness.create[IO]
      distant = MonotonicTime.of(Duration.Zero) + TimeSpan.picoseconds(BigInt(10).pow(24))
      control <- TestControl.execute(ready.waitForWakeup(Some(distant)).product(IO.monotonic))
      _ <- control.tick
      armed <- control.nextInterval
      _ <- run(control)
      result <- ended(control)
    yield
      assertEquals(armed, 500.millis)
      assertEquals(result, (WakeReason.Idle, 500.millis))
  }

  test("already-ready notifications coalesce without allocating a timer") {
    val program = (ready: Readiness[IO]) =>
      for
        _ <- ready.signal.replicateA_(1000)
        first <- observedWait(ready, None)
        second <- observedWait(ready, None)
      yield (first, second)
    for
      control <- TestControl.execute(Readiness.create[IO].flatMap(program))
      _ <- run(control)
      result <- ended(control)
      counter <- TimerCounter.create
      counted <- Readiness
        .create[IO](using counter)
        .flatMap(ready => TestControl.execute(program(ready)))
      _ <- counted.tick
      created <- counter.created
    yield
      assertEquals(
        result,
        ((Duration.Zero, WakeReason.Signalled), (500.millis, WakeReason.Idle))
      )
      assertEquals(created, 1) // Only the second, idle wait needs a registration.
  }

  test("readiness wins over an already-due deadline without allocating a timer") {
    for
      counter <- TimerCounter.create
      ready <- Readiness.create[IO](using counter)
      _ <- ready.signal
      control <- TestControl.execute(
        observedWait(ready, Some(Duration.Zero)).product(observedWait(ready, Some(Duration.Zero)))
      )
      _ <- control.tick
      (first, second) <- ended(control)
      created <- counter.created
    yield
      assertEquals(first, (Duration.Zero, WakeReason.Signalled))
      // Beyond the reference's case: the deadline alone needs no timer either.
      assertEquals(second, (Duration.Zero, WakeReason.DeadlineDue))
      assertEquals(created, 0)
  }

  test("deadline wins a tie with the fallback") {
    wait(Some(500.millis), None).map(assertEquals(_, (500.millis, WakeReason.DeadlineDue)))
  }

  test("readiness during planning remains pending for the next wait") {
    for
      ready <- Readiness.create[IO]
      _ <- ready.signal
      planned <- Deferred[IO, Unit]
      control <- TestControl.execute(
        for
          first <- observedWait(ready, None)
          _ <- planned.get
          second <- observedWait(ready, None)
          third <- observedWait(ready, None)
        yield (first, second, third)
      )
      _ <- control.tick
      _ <- control.advanceAndTick(10.millis)
      _ <- ready.signal
      _ <- control.advanceAndTick(10.millis)
      _ <- planned.complete(())
      _ <- run(control)
      result <- ended(control)
    yield assertEquals(
      result,
      (
        (Duration.Zero, WakeReason.Signalled),
        (20.millis, WakeReason.Signalled),
        (520.millis, WakeReason.Idle)
      )
    )
  }

  test("replacing the selected deadline cancels the obsolete timer") {
    for
      ready <- Readiness.create[IO]
      control <- TestControl.execute(
        for
          first <- ready.waitForWakeup(Some(MonotonicTime.of(200.millis)))
          second <- ready.waitForWakeup(Some(MonotonicTime.of(400.millis)))
          now <- IO.monotonic
        yield (now, first, second)
      )
      _ <- control.tick
      obsolete <- control.nextInterval
      _ <- control.advanceAndTick(100.millis)
      _ <- ready.signal
      _ <- control.tick
      replacement <- control.nextInterval
      _ <- control.advanceAndTick(replacement)
      result <- ended(control)
    yield
      assertEquals(obsolete, 200.millis)
      // Not the hundred milliseconds that were left of the first: that timer is gone.
      assertEquals(replacement, 300.millis)
      assertEquals(result, (400.millis, WakeReason.Signalled, WakeReason.DeadlineDue))
  }

  test("readiness flooding does not postpone the absolute deadline") {
    def plan(
        ready: Readiness[IO],
        clock: RequestClock
    ): IO[(FiniteDuration, Option[MonotonicTime])] =
      ready.waitForWakeup(deadlineOf(clock)) >> IO.monotonic.flatMap(now =>
        clock.expire(MonotonicTime.of(now)) match
          case Some(fired) => IO.pure((now, deadlineOf(fired)))
          case None        => plan(ready, clock)
      )
    for
      ready <- Readiness.create[IO]
      control <- TestControl.execute(plan(ready, initialClock))
      _ <- control.tick
      _ <- (control.advanceAndTick(5.millis) >> ready.signal >> control.tick).replicateA_(100)
      result <- ended(control)
    yield assertEquals(result, (200.millis, None))
  }

  test("handled timing-ledger deadline is not rearmed in a busy loop") {
    val clock = initialClock
    for
      ready <- Readiness.create[IO]
      control <- TestControl.execute(
        for
          first <- ready.waitForWakeup(deadlineOf(clock))
          now <- IO.monotonic
          // The clock as the expiry left it, which says by itself whether it is still to wait for.
          next = clock.expire(MonotonicTime.of(now)).getOrElse(clock)
          second <- ready.waitForWakeup(deadlineOf(next)).product(IO.monotonic)
        yield (first, next.expiry, second)
      )
      _ <- run(control)
      result <- ended(control)
    yield assertEquals(
      result,
      (WakeReason.DeadlineDue, Expiry.Fired, (WakeReason.Idle, 700.millis))
    )
  }

  test("readiness winner cancels its pending timer before returning") {
    for
      ready <- Readiness.create[IO]
      control <- TestControl.execute(observedWait(ready, Some(400.millis)))
      _ <- control.tick
      armed <- control.nextInterval
      _ <- control.advanceAndTick(100.millis)
      _ <- ready.signal
      _ <- control.tick
      (now, _) <- ended(control)
    yield
      assertEquals(armed, 400.millis)
      assertEquals(now, 100.millis)
  }

  test("deadline and fallback winners leave no outstanding timers") {
    List(None, Some(150.millis)).traverse_(deadline =>
      for
        ready <- Readiness.create[IO]
        control <- TestControl.execute(observedWait(ready, deadline))
        _ <- control.tick
        armed <- control.nextInterval
        _ <- control.advanceAndTick(armed)
        (now, _) <- ended(control)
      yield
        assertEquals(armed, deadline.getOrElse(500.millis))
        assertEquals(now, armed)
    )
  }

  test("shutdown cancels the timer owned by the interrupted waiter") {
    for
      ready <- Readiness.create[IO]
      shutdown <- Deferred[IO, Unit]
      control <- TestControl.execute(
        ready
          .waitForWakeup(Some(MonotonicTime.of(400.millis)))
          .background
          .use(_ => shutdown.get) >> IO.monotonic
      )
      _ <- control.tick
      armed <- control.nextInterval
      _ <- control.advanceAndTick(100.millis)
      _ <- shutdown.complete(())
      _ <- control.tick
      now <- ended(control)
      // The waiter took nothing with it: a signal after it is there for the next wait.
      _ <- ready.signal
      next <- TestControl.executeEmbed(observedWait(ready, None))
    yield
      assertEquals(armed, 400.millis)
      assertEquals(now, 100.millis)
      assertEquals(next, (Duration.Zero, WakeReason.Signalled))
  }

  // `chooseInt (1, 499)`: every value of it.
  test("generated early readiness wakes at its publication time") {
    (1 to 499).toList.traverse_(ms =>
      wait(None, Some(ms.millis)).map(assertEquals(_, (ms.millis, WakeReason.Signalled)))
    )
  }

  // `DeadlineWake`: "Timer resolution can wake it early; the caller rechecks the actual time."
  test("a timer that ends early wakes the wait for its deadline") {
    for
      early <- Deferred[IO, Unit]
      counter <- TimerCounter.endingFirst(early.get)
      ready <- Readiness.create[IO](using counter)
      control <- TestControl.execute(observedWait(ready, Some(200.millis)))
      _ <- control.tick
      _ <- control.advanceAndTick(150.millis)
      _ <- early.complete(())
      _ <- control.tick
      result <- ended(control)
      armed <- counter.armed
    yield
      assertEquals(result, (150.millis, WakeReason.DeadlineDue))
      assertEquals(armed, List(200.millis))
  }

  // `withTimerAt` reads the clock again when it sets the timer, and sets none for a target it passed.
  // The timers here never end: the signal ends a wait that set one.
  test("the timer is set for the time left when it is set") {
    List(
      150.millis -> (List(50.millis), (150.millis, WakeReason.Signalled)),
      250.millis -> (Nil, (250.millis, WakeReason.DeadlineDue))
    ).traverse_ { case (held, (expectedTimers, expected)) =>
      for
        released <- Deferred[IO, Unit]
        counter <- TimerCounter.holdingFirstRead(released.get)
        ready <- Readiness.create[IO](using counter)
        control <- TestControl.execute(observedWait(ready, Some(200.millis)))
        _ <- control.tick
        _ <- control.advanceAndTick(held)
        _ <- released.complete(())
        _ <- control.tick
        armed <- counter.armed
        _ <- ready.signal >> control.tick
        result <- ended(control)
      yield
        assertEquals(armed, expectedTimers, s"held for $held")
        assertEquals(result, expected, s"held for $held")
    }
  }

  // The reference takes the signal in the transaction that returns the reason; an exception can
  // reach the coordinator only after that transaction, when it has the reason. Here a waiter
  // cancelled with one signal given, and no second one, returned it or left it: with `IO`'s own
  // instance, and with one whose `map` is a `flatMap`, so that every step after the take could
  // see the cancellation. The next wait has a deadline that is due, so that it sets no timer.
  test("a cancelled wait either returned the signal or left it") {
    def cancelled(
        ready: Readiness[IO],
        waiting: IO[WakeReason],
        before: Boolean
    ): IO[(Option[WakeReason], (FiniteDuration, WakeReason))] =
      for
        _ <- ready.signal.whenA(before)
        waiter <- waiting.start
        _ <- ready.signal.whenA(!before)
        _ <- waiter.cancel
        outcome <- waiter.join
        returned <- outcome.fold(IO.none, IO.raiseError, _.map(Some(_)))
        next <- observedWait(ready, Some(Duration.Zero))
      yield (returned, next)
    val waits = List[(String, Readiness[IO] => IO[WakeReason])](
      "a wait with a deadline" -> (_.waitForWakeup(Some(MonotonicTime.of(200.millis)))),
      "a wait without one" -> (_.waitForWakeup(None)),
      "await" -> (_.await.as(WakeReason.Signalled))
    )
    val instances = List[(String, IO[Readiness[IO]])](
      "IO" -> Readiness.create[IO],
      "map as flatMap" -> TimerCounter.create.flatMap(counter =>
        Readiness.create[IO](using counter)
      )
    )
    (for
      (instance, created) <- instances
      (name, waiting) <- waits
      before <- List(true, false)
      seed <- 1L to 200L
    yield (s"$name on $instance", created, waiting, before, seed))
      .traverse((name, created, waiting, before, seed) =>
        for
          ready <- created
          control <- TestControl.execute(
            cancelled(ready, waiting(ready), before),
            EveryStep,
            Some(seedOf(seed))
          )
          _ <- run(control)
          result <- ended(control)
        yield
          assert(
            result == (Some(WakeReason.Signalled), (Duration.Zero, WakeReason.DeadlineDue)) ||
              result == (None, (Duration.Zero, WakeReason.Signalled)),
            s"$name, seed $seed, given before the wait: $before: $result"
          )
          result._1.isDefined
      )
      .map(returned => assertEquals(returned.toSet, Set(true, false)))
  }

  // The reference changes the state and notifies in one transaction: a producer cancelled at any
  // step has published its change and its signal, or neither.
  test(
    "a producer cancelled while it publishes gives the signal for its change, or changes nothing"
  ) {
    def cancelledProducer(notice: Notice, seed: Long) =
      for
        ready <- Readiness.create[IO]
        state <- IO.ref(0)
        control <- TestControl.execute(
          for
            producer <- ready.publish(state)(_ => (1, ((), notice))).start
            _ <- producer.cancel
            woken <- observedWait(ready, Some(Duration.Zero))
            seen <- state.get
          yield (seen, woken._2),
          EveryStep,
          Some(seedOf(seed))
        )
        _ <- run(control)
        result <- ended(control)
      yield result
    List(Notice.Notify -> WakeReason.Signalled, Notice.Quiet -> WakeReason.DeadlineDue)
      .traverse_((notice, published) =>
        (1L to 200L).toList
          .traverse(seed =>
            cancelledProducer(notice, seed).map { result =>
              assert(
                result == (1, published) || result == (0, WakeReason.DeadlineDue),
                s"$notice, seed $seed: $result"
              )
              result._1
            }
          )
          .map(seen => assertEquals(seen.toSet, Set(0, 1), notice))
      )
  }

  test("a change that fails is published with its signal or not at all") {
    val refused = new IllegalStateException("change refused")
    for
      ready <- Readiness.create[IO]
      state <- IO.ref(0)
      raised <- ready.publish(state)(_ => throw refused).attempt
      seen <- state.get
      woken <- TestControl.executeEmbed(observedWait(ready, Some(Duration.Zero)))
    yield
      assertEquals(raised, Left(refused))
      assertEquals((seen, woken), (0, (Duration.Zero, WakeReason.DeadlineDue)))
  }

  test("two changes notify if either does") {
    assertEquals(
      for
        a <- Notice.values.toList
        b <- Notice.values.toList
      yield (a, b) -> (a |+| b),
      List(
        (Notice.Notify, Notice.Notify) -> Notice.Notify,
        (Notice.Notify, Notice.Quiet) -> Notice.Notify,
        (Notice.Quiet, Notice.Notify) -> Notice.Notify,
        (Notice.Quiet, Notice.Quiet) -> Notice.Quiet
      )
    )
  }

  // `withTimerAt` reads the clock and registers the timer in one action: a timer that starts late
  // is set for what is left when it starts, or ends at once.
  test("a timer that starts late is set for the time left then") {
    List(
      150.millis -> (List(50.millis), (150.millis, WakeReason.Signalled)),
      250.millis -> (Nil, (250.millis, WakeReason.DeadlineDue))
    ).traverse_ { case (held, (expectedTimers, expected)) =>
      for
        released <- Deferred[IO, Unit]
        counter <- TimerCounter.holdingFirstStart(released.get)
        ready <- Readiness.create[IO](using counter)
        control <- TestControl.execute(observedWait(ready, Some(200.millis)))
        _ <- control.tick
        _ <- control.advanceAndTick(held)
        _ <- released.complete(())
        _ <- control.tick
        armed <- counter.armed
        _ <- ready.signal >> control.tick
        result <- ended(control)
      yield
        assertEquals(armed, expectedTimers, s"started after $held")
        assertEquals(result, expected, s"started after $held")
    }
  }

  // `registerDelayCancellable` raises in the waiter if the timer cannot be set.
  test("a timer that cannot be set ends the wait with its error") {
    val refused = new IllegalStateException("timer refused")
    for
      counter <- TimerCounter.endingFirst(IO.raiseError(refused))
      ready <- Readiness.create[IO](using counter)
      control <- TestControl.execute(ready.waitForWakeup(Some(MonotonicTime.of(200.millis))))
      _ <- control.tick
      result <- control.results
      left <- control.nextInterval
    yield
      assertEquals(
        result,
        Some(Outcome.Errored[cats.Id, Throwable, WakeReason](refused))
      )
      assertEquals(left, Duration.Zero)
  }

  // The reference has one coordinator; this is what "one signal" means with two.
  test("a signal wakes one of two waiters, and the other goes on to its own deadline") {
    (1L to 100L).toList.traverse_(seed =>
      for
        ready <- Readiness.create[IO]
        control <- TestControl.execute(
          IO.both(observedWait(ready, Some(200.millis)), observedWait(ready, Some(200.millis))),
          EveryStep,
          Some(seedOf(seed))
        )
        _ <- control.tick
        _ <- control.advanceAndTick(100.millis)
        _ <- ready.signal
        _ <- run(control)
        (a, b) <- ended(control)
      yield assertEquals(
        Set(a, b),
        Set((100.millis, WakeReason.Signalled), (200.millis, WakeReason.DeadlineDue))
      )
    )
  }

  test("only a signalled wait took the signal") {
    assertEquals(
      WakeReason.values.toList.map(reason => reason -> reason.tookSignal),
      List(
        WakeReason.Signalled -> true,
        WakeReason.DeadlineDue -> false,
        WakeReason.Idle -> false
      )
    )
  }

object ReadinessSuite:
  /** A runtime whose fibers yield every other step, the most often there is. */
  private val EveryStep: IORuntimeConfig = IORuntimeConfig(1, 2)

  /** `TestControl`'s seed, the Base64 of a number's digits. */
  private def seedOf(n: Long): String =
    Base64.getEncoder.encodeToString(n.toString.getBytes(StandardCharsets.UTF_8))

  /** `observedWait`: what ended the wait, and when. */
  private def observedWait(
      ready: Readiness[IO],
      deadline: Option[FiniteDuration]
  ): IO[(FiniteDuration, WakeReason)] =
    ready.waitForWakeup(deadline.map(MonotonicTime.of)).flatMap(r => IO.monotonic.tupleRight(r))

  /** `clockDeadline`: a clock whose expiry was dealt with has no deadline to wait for. */
  private def deadlineOf(clock: RequestClock): Option[MonotonicTime] = clock.expiry match
    case Expiry.Fired   => None
    case Expiry.Pending => clock.deadline

  /** `initialClock`: overdue at 200 ms. */
  private val initialClock: RequestClock = RequestClock
    .of(
      TimingSnapshot(
        TimeSpan.of(100.millis),
        TimeSpan.of(50.millis),
        TimeSpan.of(100.millis),
        RttSource.KeepAliveSample
      )
    )
    .sent(MonotonicTime.of(Duration.Zero), Pipelining.Continuous)
    .activate(None, None)
