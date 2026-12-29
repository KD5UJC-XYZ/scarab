// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import munit.CatsEffectSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.JitWorkaround.{Jvm, Merges, Policy}
import xyz.kd5ujc.scarab.node.log.NodeEvent

/** The start-up refusal and warning of a JVM without the JIT workaround of #1521
  * ([[JitWorkaround]]).
  */
class JitWorkaroundSuite extends CatsEffectSuite:
  private def jvm(feature: Int, merges: Merges) =
    Jvm("OpenJDK 64-Bit Server VM", s"$feature.0.1+1", feature, merges)

  private def warned(jvm: Jvm) = Right(Some(NodeEvent.JitWorkaroundMissing(jvm)))

  test("a JVM of an affected release known to lack the option is refused, or warned of if asked") {
    List(23, 25, 28).foreach { feature =>
      List(Merges.On, Merges.Locked).foreach { merges =>
        val affected = jvm(feature, merges)
        assertEquals(
          JitWorkaround.assess(affected, Policy.Required),
          Left(
            ConfigError(
              ConfigProblem
                .JitWorkaroundMissing(affected.name, affected.version, JitWorkaround.Options)
            )
          )
        )
        assertEquals(JitWorkaround.assess(affected, Policy.Optional), warned(affected))
      }
    }
  }

  test("a JVM of an affected release that does not say is warned of, one with the option is not") {
    for
      feature <- List(23, 25, 28)
      policy <- Policy.values
    do
      val silent = jvm(feature, Merges.NotReported)
      assertEquals(JitWorkaround.assess(silent, policy), warned(silent))
      assertEquals(JitWorkaround.assess(jvm(feature, Merges.Off), policy), Right(None))
  }

  test("a JVM from before the fault is neither refused nor warned of") {
    for
      merges <- Merges.values
      policy <- Policy.values
    do assertEquals(JitWorkaround.assess(jvm(21, merges), policy), Right(None))
  }

  // a missing module, whose error munit does not contain, is a case of JitWorkaroundStartSuite
  test("the option's value is read, and no failure to read it is raised") {
    List(Some("true"), Some("false"), None).foreach { unlocked =>
      assertEquals(JitWorkaround.merges(Some("true"), unlocked), Merges.On)
      assertEquals(JitWorkaround.merges(Some("false"), unlocked), Merges.Off)
    }
    List(Some("neither"), None).foreach { reduces =>
      assertEquals(JitWorkaround.merges(reduces, Some("false")), Merges.Locked)
      List(Some("true"), Some("neither"), None).foreach(unlocked =>
        assertEquals(JitWorkaround.merges(reduces, unlocked), Merges.NotReported)
      )
    }
    List(
      new IllegalArgumentException("no such option"),
      new UnsupportedOperationException("not this JVM")
    ).foreach { failure =>
      assertEquals(JitWorkaround.merges(throw failure, Some("false")), Merges.Locked)
      assertEquals(JitWorkaround.merges(throw failure, throw failure), Merges.NotReported)
    }
  }

  test("the build's own JVM has the workaround, and says so") {
    JitWorkaround
      .running[IO]
      .map(running =>
        assertEquals(
          (running.merges, JitWorkaround.assess(running, Policy.Required)),
          (Merges.Off, Right(None))
        )
      )
  }
