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

  test("revalidateUntilTimeout's loop: chunks of its step size, the prefix reached on a timeout") {
    val items = Vector.range(0, 250)
    def folded(ttl: FiniteDuration) =
      TimeBoundedLoop
        .foldChunksOrTimeout[Timed, Vector[Vector[Int]], Int](
          ttl,
          100,
          (acc, chunk) => step(10.millis, acc :+ chunk)
        )(Vector.empty, items)
        .runA(Duration.Zero)
        .value
    val whole = folded(1.second)
    assertEquals(whole.value._1.map(_.size), Vector(100, 100, 50))
    assertEquals((whole.value._2, whole.steps, whole.done), (Vector.empty, 3, Done.EndReached))
    // Read at 0, 10 and 20 ms. All items have been folded when the clock reaches 30 ms.
    val cut = folded(25.millis)
    assertEquals(cut.value._1.flatten, items)
    assertEquals(cut.done, Done.EndReached)
    val none = folded(Duration.Zero)
    assertEquals(
      (none.value._1, none.value._2, none.steps, none.done),
      (Vector.empty, items, 0, Done.TimeoutReached)
    )
  }

  test("a timeout leaves the items after the prefix reached") {
    val fold = TimeBoundedLoop.foldChunksOrTimeout[Timed, Int, Int](
      15.millis,
      2,
      (acc, chunk) => step(10.millis, acc + chunk.sum)
    )(0, Vector(1, 2, 3, 4, 5, 6))
    // Steps at 0 and 10 ms. At 20 ms the budget is spent with [5, 6] left.
    assertEquals(fold.runA(Duration.Zero).value, Result((10, Vector(5, 6)), 2, Done.TimeoutReached))
  }

  test("a loop of a million steps does not grow the stack") {
    TimeBoundedLoop
      .iterateUntilOrTimeout[IO, Int](1.hour, _ >= 1000000, n => IO.pure(n + 1))(0)
      .map(r => assertEquals(r, Result(1000000, 1000000, Done.EndReached)))
  }
