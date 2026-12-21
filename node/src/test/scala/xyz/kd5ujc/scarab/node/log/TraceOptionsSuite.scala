// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.log

import io.circe.Json
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.{Command, Main}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The thresholds a configuration file's `TraceOptions` sets under `run`, as cardano-node reads
  * them (hermod-tracing 3d7aeb85 `ConfigurationParser.hs`, cardano-node 11.1.3
  * `DefaultTraceConfig.hs`).
  */
class TraceOptionsSuite extends munit.FunSuite:
  private def thresholds(config: String): Map[EventKind, Threshold] =
    TraceOptions
      .fromConfig(Some(config), ReferenceBuild.Release11_1)
      .fold(e => fail(e.message), identity)

  private val forgeLoop = EventKind.StartLeadershipCheck
  private val scarabOwn = EventKind.Started
  private val shutdown = EventKind.ShutdownArmedAt

  test(
    "empty TraceOptions are cardano-node's defaults: Forge.Loop and ChainDB at Info, Resources silent, else Notice"
  ) {
    val set = thresholds("""{"Protocol": "Cardano", "TraceOptions": {}}""")
    assertEquals(set(forgeLoop), Threshold.AtLeast(Severity.Info))
    assertEquals(set(shutdown), Threshold.AtLeast(Severity.Notice))
    assertEquals(set(scarabOwn), Threshold.AtLeast(Severity.Notice))
    assertEquals(set.keySet, EventKind.values.toSet)
    // the rows of a block's way and of Resources (`DefaultTraceConfig.hs` 25-56)
    assertEquals(set(EventKind.AddedToCurrentChain), Threshold.AtLeast(Severity.Info))
    assertEquals(set(EventKind.DownloadedHeader), Threshold.AtLeast(Severity.Warning))
    assertEquals(set(EventKind.SendFetchRequest), Threshold.AtLeast(Severity.Notice))
    assertEquals(set(EventKind.ResourceStats), Threshold.Silence)
  }

  test(
    "a file's options replace the defaults whole, and the longest namespace that sets one wins"
  ) {
    val set = thresholds(
      """{"TraceOptions": {"": {"severity": "Debug"}, "Forge.Loop": {"severity": "Silence"},
        |  "Shutdown.ArmedAt": {"severity": "Error"}, "Shutdown": {"severity": "Info"}}}""".stripMargin
    )
    assertEquals(set(forgeLoop), Threshold.Silence)
    assertEquals(set(shutdown), Threshold.AtLeast(Severity.Error))
    assertEquals(set(EventKind.RequestingShutdown), Threshold.AtLeast(Severity.Info))
    assertEquals(set(scarabOwn), Threshold.AtLeast(Severity.Debug))
  }

  test("options that set no severity leave the root at Notice, without the defaults' Info") {
    val set = thresholds("""{"TraceOptions": {"Forge.Loop": {"detail": "DDetailed"}}}""")
    assertEquals(set(forgeLoop), Threshold.AtLeast(Severity.Notice))
  }

  test("a file without tracing options is refused, as the reference refuses to start") {
    assertEquals(
      TraceOptions.fromConfig(Some("""{"Protocol": "Cardano"}"""), ReferenceBuild.Release11_1),
      Left(ConfigError(ConfigProblem.MissingField("configuration", "TraceOptions")))
    )
  }

  test("the options may be HermodTracing's or Options, the reference's other forms") {
    val silent = Threshold.Silence
    assertEquals(
      thresholds("""{"HermodTracing": {"Options": {"Forge": {"severity": "Silence"}}}}""")(
        forgeLoop
      ),
      silent
    )
    assertEquals(
      thresholds("""{"Options": {"Forge": {"severity": "Silence"}}}""")(forgeLoop),
      silent
    )
  }

  test("_root_ is the root, and its severity wins over the empty key's") {
    assertEquals(
      thresholds("""{"TraceOptions": {"_root_": {"severity": "Warning"}}}""")(scarabOwn),
      Threshold.AtLeast(Severity.Warning)
    )
    assertEquals(
      thresholds(
        """{"TraceOptions": {"": {"severity": "Debug"}, "_root_": {"severity": "Error"}}}"""
      )(scarabOwn),
      Threshold.AtLeast(Severity.Error)
    )
  }

  test("a null severity is none, and the parent's threshold holds, as the reference reads it") {
    val set = thresholds(
      """{"TraceOptions": {"": {"severity": "Error"}, "Shutdown": {"severity": null}}}"""
    )
    assertEquals(set(shutdown), Threshold.AtLeast(Severity.Error))
    assertEquals(set(EventKind.RequestingShutdown), Threshold.AtLeast(Severity.Error))
  }

  test("a key's empty names are kept: Shutdown. is not Shutdown, nor . the root") {
    val set = thresholds(
      """{"TraceOptions": {"Shutdown.": {"severity": "Silence"}, ".": {"severity": "Silence"}}}"""
    )
    assertEquals(set(shutdown), Threshold.AtLeast(Severity.Notice))
    assertEquals(set(scarabOwn), Threshold.AtLeast(Severity.Notice))
  }

  test("an unknown severity and options that are not objects are refused") {
    assertEquals(
      TraceOptions.fromConfig(
        Some("""{"TraceOptions": {"": {"severity": "Loud"}}}"""),
        ReferenceBuild.Release11_1
      ),
      Left(
        ConfigError(
          ConfigProblem.Selection(
            "TraceOptions..severity",
            "\"Loud\"",
            Severity.values.map(_.toString).toSet + "Silence"
          )
        )
      )
    )
    assertEquals(
      TraceOptions.fromConfig(Some("""{"TraceOptions": []}"""), ReferenceBuild.Release11_1),
      Left(ConfigError(ConfigProblem.ExpectedObject("TraceOptions", Json.arr())))
    )
  }

  test(
    "options that cannot be read give way to the next form, as the reference's parser tries it"
  ) {
    assertEquals(
      thresholds(
        """{"TraceOptions": [], "Options": {"Forge": {"severity": "Silence"}}}"""
      )(forgeLoop),
      Threshold.Silence
    )
  }

  test("no file, or one that is not a JSON object, sets the defaults, for the start to report") {
    val defaults =
      TraceOptions.fromConfig(Some("""{"TraceOptions": {}}"""), ReferenceBuild.Release11_1)
    assertEquals(TraceOptions.fromConfig(Some("{"), ReferenceBuild.Release11_1), defaults)
    assertEquals(TraceOptions.fromConfig(None, ReferenceBuild.Release11_1), defaults)
  }

  test(
    "a --log-severity rule wins over the file's thresholds, which leave the error stream alone"
  ) {
    val settings = LogSettings(
      stderr = Some(Format.Human),
      severity = Map((Sink.Stdout, Scope.Of(forgeLoop)) -> Threshold.AtLeast(Severity.Debug)),
      defaults =
        LogDefaults.Reference(Map(forgeLoop -> Threshold.Silence, scarabOwn -> Threshold.Silence))
    )
    assertEquals(settings.threshold(Sink.Stdout, forgeLoop), Threshold.AtLeast(Severity.Debug))
    assertEquals(settings.threshold(Sink.Stdout, scarabOwn), Threshold.Silence)
    assertEquals(
      settings.threshold(Sink.Stderr, scarabOwn),
      LogSettings.defaultThreshold(Sink.Stderr, scarabOwn)
    )
  }

  test(
    "a debug state answered in an older layout is Scarab's own Net line, let through by run's and follow's defaults"
  ) {
    val kind = EventKind.DebugStateInOlderLayout
    assertEquals(ReferenceName.namespace(kind), "Scarab.Net.DebugStateInOlderLayout")
    val run =
      TraceOptions.fromConfig(None, ReferenceBuild.Release11_1).fold(e => fail(e.message), identity)
    assertEquals(run(kind), Threshold.AtLeast(Severity.Notice))
    assert(
      LogSettings(stdout = Some(Format.Cardano), defaults = LogDefaults.Reference(run)).admits(kind)
    )
    assert(LogSettings().admits(kind))
    // a file that silences Scarab's own lines silences it too
    assertEquals(
      thresholds(
        """{"TraceOptions": {"": {"severity": "Notice"}, "Scarab": {"severity": "Silence"}}}"""
      )(kind),
      Threshold.Silence
    )
  }

  test("run writes stdout in the reference's format unless --log-stdout says otherwise") {
    def stdout(args: String*) =
      Main.parse(args.toList).fold(e => fail(e.message), o => (o.command, o.log.stdout))
    assertEquals(stdout("run", "--config", "c.json"), (Command.Run, Some(Format.Cardano)))
    assertEquals(
      stdout("run", "--config", "c.json", "--log-stdout", "json"),
      (Command.Run, Some(Format.Json))
    )
    assertEquals(
      stdout("follow", "--config", "c.json", "--topology", "t.json"),
      (Command.Follow, Some(Format.Json))
    )
  }

  test(
    "TraceOptions within HermodTracing are read under the builds whose trace-dispatcher reads them, 2.13.4's, not 11.1.3's 2.13.0"
  ) {
    val outer = """{"HermodTracing": {"TraceOptions": {"Forge": {"severity": "Silence"}}}}"""
    List(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        TraceOptions.fromConfig(Some(outer), build).map(_(forgeLoop)),
        Right(Threshold.Silence),
        build.name
      )
    )
    // refused for a missing field; which key it names is not the reference's choice (#222)
    TraceOptions.fromConfig(Some(outer), ReferenceBuild.Release11_1) match
      case Left(ConfigError(ConfigProblem.MissingField(_, _))) => ()
      case other                                               => fail(s"11.1: $other")
  }
