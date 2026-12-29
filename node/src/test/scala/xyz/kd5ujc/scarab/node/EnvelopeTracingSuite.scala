// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.effect.{IO, Resource}
import fs2.io.file.{Files as Fs2Files, Path as Fs2Path}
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

  /** A directory of its own for each test, deleted with what the test wrote in it. */
  private val directory = ResourceFunFixture(
    Resource.make(IO.blocking(Files.createTempDirectory("envelope-tracing")))(dir =>
      Fs2Files[IO].deleteRecursively(Fs2Path.fromNioPath(dir))
    )
  )

  /** The `Protocol` section of cardano-node 11.2.4's `configuration/cardano/mainnet-config.json`,
    * which every envelope needs for the reader to pass it (`ByronGenesisFile` is required).
    */
  private val protocol =
    """"Protocol": {"AlonzoGenesisFile": "mainnet-alonzo-genesis.json",
      |"AlonzoGenesisHash": "7e94a15f55d1e82d10f09203fa1d40f8eede58fd8066542cf6566008068ed874",
      |"ByronGenesisFile": "mainnet-byron-genesis.json",
      |"ByronGenesisHash": "5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb",
      |"ConwayGenesisFile": "mainnet-conway-genesis.json",
      |"ConwayGenesisHash": "15a199f895e461ec0ffc6dd4e4028af28a492ab4e806d39cb674c88f7643ef62",
      |"ShelleyGenesisFile": "mainnet-shelley-genesis.json",
      |"ShelleyGenesisHash": "1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81"}""".stripMargin

  /** An envelope of format `version` whose `Configuration` holds the protocol and `rest`. */
  private def document(version: Int, rest: Option[String]): String =
    s"""{"Version": $version, "Configuration": {$protocol${rest.fold("")(r => s", $r")}}}"""

  private def envelope(hermod: Option[String]): String =
    document(2, hermod.map(h => s""""HermodTracing": $h"""))

  test("the test envelope is one the reader passes") {
    assertEquals(
      xyz.kd5ujc.scarab.ledger.json.NativeJson
        .decodeStrict(xyz.kd5ujc.scarab.codec.Bytes.fromArray(envelope(None).getBytes("UTF-8")))
        .left
        .map(_.message)
        .flatMap(
          cardanoconfig.Envelope
            .tracingSource(cardanoconfig.ConfigFormat.V2, "config.json", _)
            .left
            .map(_.message)
        ),
      Right(None)
    )
  }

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
      .envelopeTracing(build, file, text.getBytes("UTF-8"))
      .fold(IO(fail(s"${build.name}: not read as an envelope")))(_.map(_.left.map(_.problem)))

  private def silenced(read: Either[ConfigProblem, Map[EventKind, Threshold]]): Unit =
    assertEquals(read.map(_(forgeLoop)), Right(Threshold.Silence))

  test("mkConfiguration, the fallback, is the root at Notice and nothing else") {
    assertEquals(TraceOptions.fallback.keySet, EventKind.values.toSet)
    assert(TraceOptions.fallback.values.forall(_ == notice), TraceOptions.fallback)
  }

  directory.test("an envelope without HermodTracing takes the fallback") { dir =>
    thresholds(ReferenceBuild.Release11_2, dir, envelope(None))
      .map(assertEquals(_, Right(TraceOptions.fallback)))
  }

  directory.test("12.0 takes the options of its envelope of format 5, inline and in a named file") {
    dir =>
      val dijkstra = """"DijkstraGenesisFile": "mainnet-dijkstra-genesis.json",
        |"DijkstraGenesisHash": "f1d98b8cc0e1f7bbd628c5cb5f7accf8f3c6496027d4d71e5d85374cbdd15ee3",
        |""".stripMargin
      val silencing = """{"Options": {"Forge": {"severity": "Silence"}}}"""
      written(dir, "tracing.json", silencing)
      def traced(hermod: String) = document(5, Some(s""""HermodTracing": $hermod"""))
        .replace(""""Protocol": {""", s""""Protocol": {$dijkstra""")
      val build = ReferenceBuild.Release12_0
      for
        inline <- thresholds(build, dir, traced(silencing))
        inFile <- thresholds(build, dir, traced(""""tracing.json""""))
        // of a repeated key the last counts, as in the reading of the configuration
        repeated <- thresholds(
          build,
          dir,
          traced(s"""{"Options": {}}, "HermodTracing": $silencing""")
        )
        // the reader refuses a document of format 5 under 11.2, so nothing is traced from it
        older <- thresholds(ReferenceBuild.Release11_2, dir, traced(silencing))
      yield
        silenced(inline)
        silenced(inFile)
        silenced(repeated)
        assertEquals(older, Right(TraceOptions.fallback))
  }

  directory.test("inline options are taken over the root's fallback, not the node's defaults") {
    dir =>
      val silencing = """{"Options": {"Forge": {"severity": "Silence"}}}"""
      for
        own <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(silencing)))
        // a flat file's empty options are the node's defaults, Forge.Loop at Info; an envelope's
        // are the root's Notice
        empty <- thresholds(
          ReferenceBuild.Release11_2,
          dir,
          envelope(Some("""{"Options": {}}"""))
        )
      yield
        silenced(own)
        assertEquals(empty.map(_(forgeLoop)), Right(notice))
        assertEquals(
          TraceOptions
            .fromConfig(Some("""{"Options": {}}"""), ReferenceBuild.Release11_2)
            .map(_(forgeLoop)),
          Right(Threshold.AtLeast(Severity.Info))
        )
  }

  directory.test(
    "legacy TraceOptions under Configuration are migrated into HermodTracing and taken from there"
  ) { dir =>
    val legacy =
      document(2, Some(""""TraceOptions": {"Forge": {"severity": "Silence"}}"""))
    thresholds(ReferenceBuild.Release11_2, dir, legacy).map(silenced)
  }

  directory.test("TraceOptions within HermodTracing are read, as parseAsOuter reads them") { dir =>
    val outer = """{"TraceOptions": {"Forge": {"severity": "Silence"}}}"""
    for
      inline <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(outer)))
      _ = written(dir, "tracing.json", s"""{"HermodTracing": $outer}""")
      inFile <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""tracing.json"""")))
    yield
      silenced(inline)
      silenced(inFile)
  }

  directory.test(
    "a document the reader refuses is not traced from: its tracing file is not opened"
  ) { dir =>
    val newer = document(99, Some(""""HermodTracing": "absent.json""""))
    thresholds(ReferenceBuild.Release11_2, dir, newer)
      .map(assertEquals(_, Right(TraceOptions.fallback)))
  }

  directory.test(
    "a named file is read against the configuration's directory, and may name the next"
  ) { dir =>
    written(dir, "tracing.json", """{"HermodTracing": "nested/options.json"}""")
    written(dir, "nested/options.json", """{"Options": {"Forge": {"severity": "Silence"}}}""")
    thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""tracing.json""""))).map(silenced)
  }

  directory.test(
    "the named file is canonicalised: its redirect is read beside the file a link points to"
  ) { dir =>
    written(dir, "profiles/base.json", """{"HermodTracing": "options.json"}""")
    written(dir, "profiles/options.json", """{"Options": {"Forge": {"severity": "Silence"}}}""")
    Files.createSymbolicLink(dir.resolve("tracing.json"), dir.resolve("profiles/base.json"))
    thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""tracing.json""""))).map(silenced)
  }

  directory.test(
    "a missing directory before .. is kept as written, as canonicalizePath keeps it: no file is named"
  ) { dir =>
    written(dir, "options.json", """{"Options": {"Forge": {"severity": "Silence"}}}""")
    thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""missing/../options.json"""")))
      .map {
        case Left(ConfigProblem.FileRead(file, _)) =>
          assert(file.endsWith("missing/../options.json"), file)
        case other => fail(s"missing/..: $other")
      }
  }

  directory.test("a . after the file is dropped, as canonicalizePath's simplification drops it") {
    dir =>
      written(dir, "options.json", """{"Options": {"Forge": {"severity": "Silence"}}}""")
      thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""options.json/."""")))
        .map(silenced)
  }

  test("an absolute path under a missing top directory drops its . components too") {
    Main
      .envelopeTracing(
        ReferenceBuild.Release11_2,
        Path.of("/config.json"),
        envelope(Some(""""/scarab-absent-volume/./trace.json"""")).getBytes("UTF-8")
      )
      .fold(IO(fail("not read as an envelope")))(_.map(_.left.map(_.problem)))
      .map {
        case Left(ConfigProblem.FileRead(file, _)) =>
          assertEquals(file, "/scarab-absent-volume/trace.json")
        case other => fail(s"absent volume: $other")
      }
  }

  directory.test("four redirects are followed and a fifth is refused; a missing file is refused") {
    dir =>
      // hop0 names hop1, ..., hop4 names hop5: four redirects reach hop4's options, five hop5's
      def chain(prefix: String, hops: Int): Unit =
        (0 until hops).foreach(i =>
          written(dir, s"$prefix$i.json", s"""{"HermodTracing": "$prefix${i + 1}.json"}""")
        )
        written(dir, s"$prefix$hops.json", """{"Options": {"Forge": {"severity": "Silence"}}}""")
      chain("four", 4)
      chain("five", 5)
      for
        four <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""four0.json"""")))
        five <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""five0.json"""")))
        missing <- thresholds(ReferenceBuild.Release11_2, dir, envelope(Some(""""absent.json"""")))
      yield
        silenced(four)
        five match
          case Left(ConfigProblem.TracingRedirects(file)) =>
            assert(file.endsWith("five4.json"), file)
          case other => fail(s"five redirects: $other")
        missing match
          case Left(ConfigProblem.FileRead(file, _)) => assert(file.endsWith("absent.json"), file)
          case other                                 => fail(s"missing: $other")
  }

  directory.test("11.1 and the Leios build read no envelope's tracing") { dir =>
    val text = envelope(Some("""{"Options": {}}"""))
    val file = written(dir, "config.json", text)
    List(ReferenceBuild.Release11_1, ReferenceBuild.Leios).foreach { build =>
      assert(Main.envelopeTracing(build, file, text.getBytes("UTF-8")).isEmpty, build.name)
    }
  }
