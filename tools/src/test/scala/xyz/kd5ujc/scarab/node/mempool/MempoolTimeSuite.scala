// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.effect.{Deferred, IO}
import xyz.kd5ujc.scarab.network.FailsOnUncaught

/** How [[MempoolTimeMain]] runs its rounds beside a load. Times are not asserted. */
class MempoolTimeSuite extends FailsOnUncaught:
  private case object Broken extends RuntimeException("a load that fails")

  test("a load that fails fails the measurement, its rounds unfinished") {
    MempoolTimeMain.beside(IO.raiseError(Broken))(IO.never[Int]).attempt.assertEquals(Left(Broken))
  }

  test("the rounds' result ends the load") {
    for
      started <- Deferred[IO, Unit]
      ended <- Deferred[IO, Unit]
      load = (started.complete(()) *> IO.never[Nothing]).onCancel(ended.complete(()).void)
      result <- MempoolTimeMain.beside(load)(started.get.as(1))
      over <- ended.tryGet
    yield
      assertEquals(result, 1)
      assertEquals(over, Some(()))
  }
