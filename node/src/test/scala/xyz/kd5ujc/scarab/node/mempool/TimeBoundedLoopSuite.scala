// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.Applicative
import cats.data.State
import cats.effect.{Clock, IO}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.mempool.TimeBoundedLoop.{Done, Result}

/** The properties of `Ouroboros/Consensus/Util/TimeBoundedLoop.hs` (ouroboros-consensus d6856cd1),
  * with a monotonic clock advanced by the work each step performs.
  */
class TimeBoundedLoopSuite extends FailsOnUncaught:
  private type Timed[A] = State[FiniteDuration, A]

  private given Clock[Timed] with
    def applicative: Applicative[Timed] = summon[Applicative[Timed]]
    def monotonic: Timed[FiniteDuration] = State.get
    def realTime: Timed[FiniteDuration] = State.get

  private def step[A](cost: FiniteDuration, result: A): Timed[A] =
    State(t => (t + cost, result))

  test("an end that holds of the initial state returns it at once (propIterImmediateEndOnInit)") {
    val loop = TimeBoundedLoop.iterateUntilOrTimeout[Timed, Int](
      1.second,
      _ => true,
      n => step(1.millis, n + 1)
    )(7)
    assertEquals(loop.runA(Duration.Zero).value, Result(7, 0, Done.EndReached))
  }

  test(
    "the timeout overruns the budget by at most one step (propIterTimeoutOverrunBoundedByOneStep)"
  ) {
    val budget = 100.millis
    val stepTook = 30.millis
    val loop = TimeBoundedLoop.iterateUntilOrTimeout[Timed, Unit](
      budget,
      _ => false,
      _ => step(stepTook, ())
    )(())
    val (took, result) = loop.run(Duration.Zero).value
    assertEquals(result.done, Done.TimeoutReached)
    assert(took >= budget && took <= budget + stepTook, took.toString)
    // Checked before each step: the fourth starts at 90 ms, within the budget, and ends at 120.
    assertEquals(result.steps, 4)
    assertEquals(took, 120.millis)
  }

  test("a fold over no element ends at once (propFoldEmptyListTerminates)") {
    val fold = TimeBoundedLoop.foldOrTimeout[Timed, Int, Int](
      1.second,
      (acc, x) => step(1.millis, acc + x)
    )(5, Nil)
    assertEquals(fold.runA(Duration.Zero).value, (5, Nil, 0, Done.EndReached))
  }

  test("a fold's steps are the elements consumed, and it ends exactly when all are (propFold*)") {
    val xs = List.range(1, 21)
    def folded(budget: FiniteDuration) =
      TimeBoundedLoop
        .foldOrTimeout[Timed, Int, Int](budget, (acc, x) => step(10.millis, acc + x))(0, xs)
        .runA(Duration.Zero)
        .value
    assertEquals(folded(1.second), (xs.sum, Nil, xs.size, Done.EndReached))
    val (sum, left, steps, done) = folded(50.millis)
    assertEquals(done, Done.TimeoutReached)
    assertEquals(steps, 5)
    assertEquals(steps, xs.size - left.size)
    assertEquals(sum, xs.take(steps).sum)
    assertEquals(left, xs.drop(steps))
  }

  test("a loop of a million steps does not grow the stack") {
    TimeBoundedLoop
      .iterateUntilOrTimeout[IO, Int](1.hour, _ >= 1000000, n => IO.pure(n + 1))(0)
      .map(r => assertEquals(r, Result(1000000, 1000000, Done.EndReached)))
  }
