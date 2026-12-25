// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.network

import cats.{Id, Monad}
import cats.effect.{Deferred, IO, Outcome, Resource}
import cats.effect.kernel.testkit.TestContext
import cats.effect.std.Queue
import cats.effect.unsafe.{IORuntime, IORuntimeConfig, Scheduler}
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.concurrent.duration.{Duration, FiniteDuration}

/** A test whose steps wait for the other fibers to have done all they can (issue 870).
  *
  * `body` runs on a simulated runtime (the one of `TestControl`) and is given `settle`, which
  * returns once every fiber of the test is blocked: on a queue, a `Deferred`, a lock or a timer
  * that has not fired. That is the state a sleep in a test hopes to have reached; here it is
  * reached, whatever the load of the machine. [[apply]] does not move the simulated clock: a step
  * that needs a timer to fire is not settled, and the test fails with the state it had instead of
  * waiting. [[timed]] moves it to the next timer when every fiber is blocked and none waits in
  * `settle`, for code under test that polls or times out on its own clock.
  *
  * Every fiber runs on the thread that drives the simulation, a task at a time. A fiber that never
  * waits (a loop that only computes) would keep that thread for ever: once [[StepLimit]] tasks (or
  * the limit of [[limited]]) have run without every fiber being blocked, the test fails, prints its
  * seed, and cancels `body`. Its cleanup runs at most as many tasks between two moves of the clock,
  * and the simulation is then left: nothing runs its tasks any more. A cleanup that does not end
  * within those bounds after `body` has ended (a fiber that outlives the test, such as a ticker it
  * started) fails the test too.
  *
  * A fiber of `body` that ends with an error nobody observed fails the test, as [[FailsOnUncaught]]
  * does on the real runtime. Each run orders the runnable fibers by a seed of its own, which a
  * failure prints so that [[seeded]] replays it. `body` may do blocking work that completes (file
  * I/O), but must not wait for anything outside the simulation (a socket, another thread): every
  * fiber would be blocked, and the test would fail as stuck.
  */
object Settled:

  /** The most tasks a step of a test runs before every fiber is blocked: 30 times the largest step
    * of the suites, 167,052 tasks (`FortyBearersSuite`, issue 1110). The count of a seed's run does
    * not depend on the load of the machine.
    */
  val StepLimit: Long = 5000000L

  /** The most times the cleanup of a test moves the clock to its next timer; the suites move it at
    * most once (issue 1110).
    */
  val CleanupMoves: Int = 10000

  /** Why a run under [[Settled]] failed: a value a test can match, carried by [[Failed]] (TST-4).
    */
  enum Failure:
    /** A step ran `steps` tasks and some fiber was still runnable: a fiber never waits. */
    case NeverWaits(steps: Long)

    /** After a body that succeeded, the cleanup still had work after `steps` tasks a step or
      * `moves` moves of the clock: a fiber outlives the test.
      */
    case OutlivesTest(steps: Long, moves: Int)

    /** A fiber ended with an error that nobody observed. */
    case UncaughtFiber(cause: Throwable)

    /** Every fiber is blocked, the body has not ended and no step waits in `settle` (under
      * [[timed]], no timer is set either).
      */
    case Stuck(timed: Boolean)

    /** The body neither returned nor raised: it was cancelled. */
    case NoResult(outcome: Outcome[Id, Throwable, ?])

    def message: String = this match
      case NeverWaits(steps) =>
        s"the test ran $steps tasks without every fiber blocked: a fiber never waits"
      case OutlivesTest(steps, moves) =>
        s"the test's cleanup did not end within $steps tasks a step and $moves moves of the " +
          "clock: a fiber outlives the test"
      case UncaughtFiber(cause) => s"the runtime reported an uncaught fiber failure: $cause"
      case Stuck(timed) =>
        "the test neither ended nor settled: every fiber is blocked" +
          (if timed then " and no timer is set" else "")
      case NoResult(outcome) => s"the test ended without a result: $outcome"

    def thrown: Option[Throwable] = this match
      case UncaughtFiber(cause)                                        => Some(cause)
      case NeverWaits(_) | OutlivesTest(_, _) | Stuck(_) | NoResult(_) => None

  /** A run's failure as munit reports it: an `AssertionError` with the [[Failure]] it carries. */
  final class Failed(val failure: Failure)
      extends AssertionError(failure.message, failure.thrown.orNull)

  def apply[A](body: IO[Unit] => IO[A]): IO[A] =
    run(None, timed = false, StepLimit)((settle, _) => body(settle))

  /** As [[apply]], with a step limit of the test's own: a test whose steps are small fails sooner
    * when a fiber never waits.
    */
  def limited[A](steps: Long)(body: IO[Unit] => IO[A]): IO[A] =
    run(None, timed = false, steps)((settle, _) => body(settle))

  /** As [[apply]], with the scheduling `seed` of `TestControl`: each seed orders the runnable
    * fibers differently, and replays that order on every run.
    */
  def seeded[A](seed: String)(body: IO[Unit] => IO[A]): IO[A] =
    run(Some(seed), timed = false, StepLimit)((settle, _) => body(settle))

  /** As [[seeded]], with every fiber giving way every other step, the most often there is, so that
    * the orders `seed` draws from hold what two fibers do in every interleaving of their steps.
    */
  def everyStep[A](seed: String)(body: IO[Unit] => IO[A]): IO[A] =
    run(Some(seed), timed = false, StepLimit, IORuntimeConfig(1, 2))((settle, _) => body(settle))

  /** As [[apply]], and the simulated clock moves to the next timer whenever every fiber is blocked
    * and none waits in `settle`.
    */
  def timed[A](body: IO[Unit] => IO[A]): IO[A] =
    run(None, timed = true, StepLimit)((settle, _) => body(settle))

  /** As [[timed]], with the scheduling `seed` of [[seeded]]. */
  def seededTimed[A](seed: String)(body: IO[Unit] => IO[A]): IO[A] =
    run(Some(seed), timed = true, StepLimit)((settle, _) => body(settle))

  /** As [[apply]], and `body` is given `advance` too, which moves the simulated clock by what it is
    * asked for once every fiber is blocked, and returns when every fiber has done all it can by
    * then. Timers on the way fire at their own times. Nothing else moves the clock, so a test says
    * how much time passes, and where; fibers that advance it together add up.
    */
  def advanced[A](body: (IO[Unit], FiniteDuration => IO[Unit]) => IO[A]): IO[A] =
    run(None, timed = false, StepLimit)(body)

  /** `read` once `settle` has returned, when every fiber has done all it can: it must then satisfy
    * `ok`, or the test fails with what it read.
    */
  def observed[A](settle: IO[Unit], what: String)(read: IO[A])(ok: A => Boolean): IO[A] =
    settle *> read.flatMap(a =>
      if ok(a) then IO.pure(a) else IO.raiseError(new AssertionError(s"not $what once settled: $a"))
    )

  /** The runtime that `TestControl.execute` builds, made here to read the failures it is asked to
    * report: the simulation, and where the outcome of `program` will be.
    */
  private def simulated[A](
      seed: Option[String],
      config: IORuntimeConfig,
      program: IO[A]
  ): IO[(TestContext, IORuntime, AtomicReference[Option[Outcome[Id, Throwable, A]]])] =
    IO {
      val ctx = seed.fold(TestContext())(TestContext(_))
      val scheduler = new Scheduler:
        def sleep(delay: FiniteDuration, task: Runnable): Runnable =
          val cancel = ctx.schedule(delay, task)
          () => cancel()
        def nowMillis(): Long = ctx.now().toMillis
        def monotonicNanos(): Long = ctx.now().toNanos
      val runtime = IORuntime(ctx, ctx.deriveBlocking(), scheduler, () => (), config)
      val results = new AtomicReference[Option[Outcome[Id, Throwable, A]]](None)
      program.unsafeRunAsyncOutcome(outcome => results.set(Some(outcome)))(using runtime)
      (ctx, runtime, results)
    }

  /** Runs the simulation's runnable tasks until none is left, at most `steps` of them: whether none
    * was left.
    */
  private def quiesce(ctx: TestContext, steps: Long): Boolean =
    @tailrec
    def loop(ran: Long): Boolean =
      if !ctx.tickOne() then true
      else if ran + 1 >= steps then false
      else loop(ran + 1)
    loop(0)

  /** As `TestContext.tickAll`, which runs every task and moves the clock to every timer, with at
    * most `steps` tasks between two moves of the clock and [[CleanupMoves]] moves: whether no task
    * was left.
    */
  private def drain(ctx: TestContext, steps: Long): Boolean =
    @tailrec
    def loop(moves: Int): Boolean =
      if !quiesce(ctx, steps) then false
      else
        val next = ctx.nextInterval()
        if next <= Duration.Zero then true
        else if moves >= CleanupMoves then false
        else
          ctx.advance(next)
          loop(moves + 1)
    loop(0)

  /** A step of the body that waits, answered once every fiber is blocked and `after` has passed. */
  final private case class Checkpoint(ack: Deferred[IO, Unit], after: FiniteDuration)

  private def run[A](
      seed: Option[String],
      timed: Boolean,
      steps: Long,
      config: IORuntimeConfig = IORuntimeConfig()
  )(
      body: (IO[Unit], FiniteDuration => IO[Unit]) => IO[A]
  ): IO[A] =
    for
      checkpoints <- Queue.unbounded[IO, Checkpoint]
      stop <- Deferred[IO, Unit]
      reached = (after: FiniteDuration) =>
        Deferred[IO, Unit].flatMap(ack => checkpoints.offer(Checkpoint(ack, after)) *> ack.get)
      simulation <- simulated(
        seed,
        config,
        IO.race(body(reached(Duration.Zero), reached), stop.get)
      )
      (ctx, runtime, results) = simulation
      result <- Resource
        .makeCase(IO.unit) { (_, exit) =>
          (stop.complete(()).void *> IO(drain(ctx, steps)) <* IO(runtime.shutdown())).flatMap {
            case false if exit == Resource.ExitCase.Succeeded =>
              IO.raiseError(Failed(Failure.OutlivesTest(steps, CleanupMoves)))
            case _ => IO.unit
          }
        }
        .use { _ =>
          val uncaught: IO[Unit] = IO(ctx.state.lastReportedFailure).flatMap {
            case Some(cause) =>
              IO.raiseError(Failed(Failure.UncaughtFiber(cause)))
            case None => IO.unit
          }
          val ended: IO[Option[A]] = IO(results.get).flatMap {
            case Some(Outcome.Succeeded(Left(a))) => IO.pure(Some(a))
            case Some(Outcome.Errored(cause))     => IO.raiseError(cause)
            case None                             => IO.pure(None)
            case Some(other)                      => IO.raiseError(Failed(Failure.NoResult(other)))
          }
          val ran: IO[Unit] = IO(quiesce(ctx, steps)).flatMap(settled =>
            if settled then IO.unit
            else IO.raiseError(Failed(Failure.NeverWaits(steps)))
          )
          val stuck = Failed(Failure.Stuck(timed))
          Monad[IO].tailRecM(Option.empty[Checkpoint]) { under =>
            ran *> uncaught *> under.fold(checkpoints.tryTake)(c => IO.pure(Some(c))).flatMap {
              case Some(Checkpoint(ack, after)) if after <= Duration.Zero =>
                ack.complete(()).as(Left(None))
              case Some(Checkpoint(ack, after)) =>
                IO {
                  val timer = ctx.nextInterval()
                  val step = if timer > Duration.Zero then timer.min(after) else after
                  ctx.advance(step)
                  Left(Some(Checkpoint(ack, after - step)))
                }
              case None =>
                ended.flatMap {
                  case Some(a) => IO.pure(Right(a))
                  case None if timed =>
                    IO(ctx.nextInterval()).flatMap(next =>
                      if next > Duration.Zero then IO(ctx.advance(next)).as(Left(None))
                      else IO.raiseError(stuck)
                    )
                  case None => IO.raiseError(stuck)
                }
            }
          }
        }
        .onError(_ => IO(System.err.println(s"Settled: the failed run's seed is ${ctx.seed}")))
    yield result
