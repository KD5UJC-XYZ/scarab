// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.mempool

import cats.effect.IO
import munit.CatsEffectSuite

/** How [[MempoolTimeMain]] runs its rounds beside a load. Times are not asserted. */
class MempoolTimeSuite extends CatsEffectSuite:
  private case object Broken extends RuntimeException("a load that fails")

  test("a load that fails fails the measurement, its rounds unfinished") {
    MempoolTimeMain.beside(IO.raiseError(Broken))(IO.never[Int]).attempt.assertEquals(Left(Broken))
  }

  test("the rounds' result ends the load") {
    MempoolTimeMain.beside(IO.never)(IO.pure(1)).assertEquals(1)
  }
