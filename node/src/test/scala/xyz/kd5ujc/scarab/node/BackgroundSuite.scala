// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{Deferred, IO}
import cats.effect.testkit.TestControl
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.consensus.Background
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** The loops beside the node end with a value (FIB-2, #1160): a failure is handed to the owner, not
  * lost with the fiber, and a release is no failure.
  */
class BackgroundSuite extends FailsOnUncaught:
  private case object Boom extends RuntimeException("boom")

  test("a loop that fails gives its failure to its owner") {
    Background
      .ending(IO.raiseError[Nothing](Boom))
      .use(_.get.timeout(10.seconds))
      .map(cause => assertEquals(cause, Boom))
  }

  test("the release cancels the loop and leaves no failure") {
    for
      started <- Deferred[IO, Unit]
      cancelled <- Deferred[IO, Unit]
      ended <- Background
        .ending((started.complete(()) *> IO.never[Nothing]).onCancel(cancelled.complete(()).void))
        .use(ended => started.get.timeout(10.seconds).as(ended))
      _ <- cancelled.get.timeout(10.seconds)
      left <- ended.tryGet
    yield assertEquals(left, None)
  }

  test("a stall watchdog whose report fails reaches the fatal sink as a defect") {
    TestControl.executeEmbed(
      for
        dog <- StallWatchdog.create[IO](BigInt(100), 10.minutes, None, _ => IO.raiseError(Boom))
        _ <- dog.announced(BigInt(5000))
        reported <- Deferred[IO, Fatal]
        fatal <- Main
          .lasting(fault => reported.complete(fault).void)(dog.run(1.minute))
          .use(_ => reported.get)
      yield assertEquals(fatal, Fatal.Defect(Boom))
    )
  }

  test("a loop that runs until its release reports nothing to the fatal sink") {
    for
      started <- Deferred[IO, Unit]
      reported <- Deferred[IO, Fatal]
      _ <- Main
        .lasting(fault => reported.complete(fault).void)(started.complete(()) *> IO.never[Nothing])
        .use(_ => started.get.timeout(10.seconds))
      left <- reported.tryGet
    yield assertEquals(left, None)
  }
