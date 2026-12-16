// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO}
import cats.effect.testkit.TestControl
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.Background
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The loops beside the node end with a value (FIB-2, #1160): a failure is handed to the owner, not
  * lost with the fiber.
  */
class BackgroundSuite extends FailsOnUncaught:
  private case object Boom extends RuntimeException("boom")

  test("a loop that fails gives its failure to its owner") {
    Background
      .ending(IO.raiseError[Nothing](Boom))
      .use(_.timeout(10.seconds))
      .map(cause => assertEquals(cause, Boom))
  }

  test("the release cancels the loop, which is no failure") {
    for
      started <- Deferred[IO, Unit]
      cancelled <- Deferred[IO, Unit]
      _ <- Background
        .ending((started.complete(()) *> IO.never[Nothing]).onCancel(cancelled.complete(()).void))
        .use(_ => started.get.timeout(10.seconds))
      _ <- cancelled.get.timeout(10.seconds)
    yield ()
  }

  test("a stall watchdog whose report fails ends its loop with that failure, not unseen") {
    TestControl.executeEmbed(
      for
        dog <- StallWatchdog.create[IO](BigInt(100), 10.minutes, None, _ => IO.raiseError(Boom))
        _ <- dog.announced(BigInt(5000))
        cause <- Background.ending(dog.run(1.minute)).use(identity)
      yield assertEquals(cause, Boom)
    )
  }
