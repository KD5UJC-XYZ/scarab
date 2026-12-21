// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.IO
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.ledger.ConfigProblem
import xyz.kd5ujc.scarab.node.log.{EventKind, Severity, Threshold, TraceOptions}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** An envelope configuration's tracing thresholds under the 11.2 build, as cardano-config resolves
  * its `HermodTracing` (`resolveTracingConfiguration`, cardano-config 6ab54503
  * `src/Cardano/Configuration/File/Tracing.hs`) and trace-dispatcher 2.13.4 reads it
  * (`src/Cardano/Logging/ConfigurationParser.hs`): the root's fallback alone under the options,
  * never the node's defaults, which only a flat file's are merged over.
  */
class EnvelopeTracingSuite extends munit.CatsEffectSuite:
  private val forgeLoop = EventKind.StartLeadershipCheck
  private val notice = Threshold.AtLeast(Severity.Notice)

  private def envelope(hermod: Option[String]): String =
    s"""{"Version": 2, "Configuration": {${hermod.fold("")(h => s""""HermodTracing": $h""")}}}"""

  private def written(dir: Path, name: String, text: String): Path =
    Files.createDirectories(dir.resolve(name).getParent)
    Files.writeString(dir.resolve(name), text)

  private def thresholds(
      build: ReferenceBuild,
      dir: Path,
      text: String
  ): IO[Either[ConfigProblem, Map[EventKind, Threshold]]] =
    val file = written(dir, "config.json", text)
    Main
      .envelopeTracing(build, file, text)
      .fold(IO(fail(s"${build.name}: not read as an envelope")))(_.map(_.left.map(_.problem)))

  private def directory = Files.createTempDirectory("envelope-tracing")

  test("mkConfiguration, the fallback, is the root at Notice and nothing else") {
    assertEquals(TraceOptions.fallback.keySet, EventKind.values.toSet)
    assert(TraceOptions.fallback.values.forall(_ == notice), TraceOptions.fallback)
  }

  test("an envelope without HermodTracing takes the fallback") {
    thresholds(ReferenceBuild.Release11_2, directory, envelope(None))
      .map(assertEquals(_, Right(TraceOptions.fallback)))
  }

  test("inline options are taken over the root's fallback, not the node's defaults") {
    val silenced = """{"Options": {"Forge": {"severity": "Silence"}}}"""
    for
      own <- thresholds(ReferenceBuild.Release11_2, directory, envelope(Some(silenced)))
      // a flat file's empty options are the node's defaults, Forge.Loop at Info; an envelope's
      // are the root's Notice
      empty <- thresholds(
        ReferenceBuild.Release11_2,
        directory,
        envelope(Some("""{"Options": {}}"""))
      )
    yield
      assertEquals(own.map(_(forgeLoop)), Right(Threshold.Silence))
      assertEquals(empty.map(_(forgeLoop)), Right(notice))
      assertEquals(
        TraceOptions.fromConfig(Some("""{"Options": {}}""")).map(_(forgeLoop)),
        Right(Threshold.AtLeast(Severity.Info))
      )
  }

  test("a named file is read against the configuration's directory, and may name the next") {
    val dir = directory
    written(dir, "tracing.json", """{"HermodTracing": "nested/options.json"}""")
    written(dir, "nested/options.json", """{"Options": {"Forge": {"severity": "Silence"}}}""")
    thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""tracing.json"""")))
      .map(read => assertEquals(read.map(_(forgeLoop)), Right(Threshold.Silence)))
  }

  test("a missing file is refused, and so is a fifth redirect") {
    val dir = directory
    written(dir, "loop.json", """{"HermodTracing": "loop.json"}""")
    for
      missing <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""absent.json"""")))
      looped <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""loop.json"""")))
    yield
      missing match
        case Left(ConfigProblem.FileRead(file, _)) => assert(file.endsWith("absent.json"), file)
        case other                                 => fail(s"missing: $other")
      looped match
        case Left(ConfigProblem.TracingRedirects(file)) => assert(file.endsWith("loop.json"), file)
        case other                                      => fail(s"looped: $other")
  }

  test("11.1 and the Leios build read no envelope's tracing") {
    val text = envelope(Some("""{"Options": {}}"""))
    List(ReferenceBuild.Release11_1, ReferenceBuild.Leios).foreach { build =>
      val file = written(directory, "config.json", text)
      assert(Main.envelopeTracing(build, file, text).isEmpty, build.name)
    }
  }
