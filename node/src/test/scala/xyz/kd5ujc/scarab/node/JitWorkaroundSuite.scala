// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.node.JitWorkaround.{Jvm, Merges}
import xyz.kd5ujc.scarab.node.log.NodeEvent

/** The start-up warning of a JVM without the JIT workaround of #1521 ([[JitWorkaround]]). */
class JitWorkaroundSuite extends CatsEffectSuite:
  private def jvm(feature: Int, merges: Merges) =
    Jvm("OpenJDK 64-Bit Server VM", s"$feature.0.1+1", feature, merges)

  test("a JVM of an affected release warns unless the option is off") {
    List(23, 25, 28).foreach { feature =>
      assertEquals(JitWorkaround.assess(jvm(feature, Merges.Off)), None)
      List(Merges.On, Merges.Hidden).foreach { merges =>
        val affected = jvm(feature, merges)
        assertEquals(
          JitWorkaround.assess(affected),
          Some(NodeEvent.JitWorkaroundMissing(affected))
        )
      }
    }
  }

  test("a JVM from before the fault does not warn") {
    Merges.values.foreach(m => assertEquals(JitWorkaround.assess(jvm(21, m)), None))
  }

  test("the build's own JVM has the workaround, and says so") {
    JitWorkaround
      .running[IO]
      .map(running =>
        assertEquals((running.merges, JitWorkaround.assess(running)), (Merges.Off, None))
      )
  }
