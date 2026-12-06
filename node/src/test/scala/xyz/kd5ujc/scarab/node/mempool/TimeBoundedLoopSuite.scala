// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.effect.IO
import cats.effect.testkit.TestControl
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.FailsOnUncaught
import xyz.kd5ujc.scarab.node.mempool.TimeBoundedLoop.{Done, Result}

/** The properties of `Ouroboros/Consensus/Util/TimeBoundedLoop.hs` (ouroboros-consensus d6856cd1),
  * run on the runtime's simulated clock.
  */
class TimeBoundedLoopSuite extends FailsOnUncaught:
  private def simulated[A](io: IO[A]): IO[A] = TestControl.executeEmbed(io)

  test("an end that holds of the initial state returns it at once (propIterImmediateEndOnInit)") {
    simulated(
      TimeBoundedLoop.iterateUntilOrTimeout[IO, Int](1.second, _ => true, n => IO.pure(n + 1))(7)
    ).map(r => assertEquals(r, Result(7, 0, Done.EndReached)))
  }

  test(
    "the timeout overruns the budget by at most one step (propIterTimeoutOverrunBoundedByOneStep)"
  ) {
    for
      (budget, stepTook) <- IO.pure((100.millis, 30.millis))
      result <- simulated(
        for
          start <- IO.monotonic
          r <- TimeBoundedLoop.iterateUntilOrTimeout[IO, Unit](
            budget,
            _ => false,
            _ => IO.sleep(stepTook)
          )(())
          end <- IO.monotonic
        yield (r, end - start)
      )
    yield
      val (r, took) = result
      assertEquals(r.done, Done.TimeoutReached)
      assert(took >= budget && took <= budget + stepTook, took.toString)
      // checked before each step: the fourth starts at 90 ms, within the budget, and ends at 120
      assertEquals(r.steps, 4)
  }

  test("a fold over no element ends at once (propFoldEmptyListTerminates)") {
    simulated(
      TimeBoundedLoop.foldOrTimeout[IO, Int, Int](1.second, (acc, x) => IO.pure(acc + x))(5, Nil)
    ).map(r => assertEquals(r, (5, Nil, 0, Done.EndReached)))
  }

  test("a fold's steps are the elements consumed, and it ends exactly when all are (propFold*)") {
    val xs = List.range(1, 21)
    for
      whole <- simulated(
        TimeBoundedLoop.foldOrTimeout[IO, Int, Int](1.second, (acc, x) => IO.pure(acc + x))(0, xs)
      )
      cut <- simulated(
        TimeBoundedLoop.foldOrTimeout[IO, Int, Int](
          50.millis,
          (acc, x) => IO.sleep(10.millis).as(acc + x)
        )(0, xs)
      )
    yield
      // the fold is foldl when it reaches the end (propFoldJustFoldl)
      assertEquals(whole, (xs.sum, Nil, xs.size, Done.EndReached))
      val (sum, left, steps, done) = cut
      assertEquals(done, Done.TimeoutReached)
      assertEquals(steps, xs.size - left.size)
      assertEquals(sum, xs.take(steps).sum)
      assertEquals(left, xs.drop(steps))
  }

  test("revalidateUntilTimeout's loop: chunks of its step size, the prefix reached on a timeout") {
    val items = Vector.range(0, 250)
    def folded(ttl: FiniteDuration, took: FiniteDuration) = simulated(
      TimeBoundedLoop.foldChunksOrTimeout[IO, Vector[Vector[Int]], Int](
        ttl,
        100,
        (acc, chunk) => IO.sleep(took).as(acc :+ chunk)
      )(Vector.empty, items)
    )
    for
      whole <- folded(1.second, 10.millis)
      cut <- folded(25.millis, 10.millis)
      none <- folded(Duration.Zero, 10.millis)
    yield
      assertEquals(whole.value._1.map(_.size), Vector(100, 100, 50))
      assertEquals((whole.value._2, whole.steps, whole.done), (Vector.empty, 3, Done.EndReached))
      // read at 0, 10 and 20 ms, under the budget; at 30 ms it is spent: three steps, all reached
      assertEquals(cut.value._1.flatten, items)
      assertEquals(cut.done, Done.EndReached)
      // a budget spent before the first reading: no step, the whole list left
      assertEquals(
        (none.value._1, none.value._2, none.steps, none.done),
        (Vector.empty, items, 0, Done.TimeoutReached)
      )
  }

  test("a timeout leaves the items after the prefix reached") {
    simulated(
      TimeBoundedLoop.foldChunksOrTimeout[IO, Int, Int](
        15.millis,
        2,
        (acc, chunk) => IO.sleep(10.millis).as(acc + chunk.sum)
      )(
        0,
        Vector(1, 2, 3, 4, 5, 6)
      )
    ).map(r =>
      // steps at 0 and 10 ms; at 20 ms the budget is spent: [1, 2] and [3, 4] folded, [5, 6] left
      assertEquals(r, Result((10, Vector(5, 6)), 2, Done.TimeoutReached))
    )
  }

  test("a loop of a million steps does not grow the stack") {
    TimeBoundedLoop
      .iterateUntilOrTimeout[IO, Int](1.hour, _ >= 1000000, n => IO.pure(n + 1))(0)
      .map(r => assertEquals(r, Result(1000000, 1000000, Done.EndReached)))
  }
