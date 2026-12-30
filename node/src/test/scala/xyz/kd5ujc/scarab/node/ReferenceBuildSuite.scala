// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.node.tools.{LedgerSnapshotExportCommand, LedgerSnapshotImportCommand}
import xyz.kd5ujc.scarab.protocol.{
  ReferenceBuild,
  ReferenceBuildNotYet,
  StateLayout,
  UnknownReferenceBuild
}
import xyz.kd5ujc.scarab.storage.haskell.state.ReferenceLayout

/** `--reference-build` (#826): the closed list of builds, the flag strings, the pins and the
  * startup refusal of a build not implemented yet.
  */
class ReferenceBuildSuite extends FunSuite:
  test(
    "configuration defaults follow the selected build through file, directory and absent config setup"
  ) {
    val dir = Path.of("fixtures", "preview", "genesis")
    List(
      ReferenceBuild.Release11_1 -> BigInt(600),
      ReferenceBuild.Release11_2 -> BigInt(21600),
      ReferenceBuild.Leios -> BigInt(21600)
    )
      .foreach { (build, maximum) =>
        val options = Main
          .parse(
            List(
              "follow",
              "--genesis-dir",
              dir.toString,
              "--peer",
              "127.0.0.1:3001",
              "--reference-build",
              build.name
            )
          )
          .fold(e => fail(e.message), identity)
        val directory = Main.nodeSetup(options).fold(e => fail(e.message), identity)
        val configured = Main
          .nodeSetup(options.copy(configFile = Some(dir.resolve("config.json"))))
          .fold(e => fail(e.message), identity)
        val absent = NodeSetup
          .fromFiles(build) { name =>
            Option.when(!NodeSetup.ConfigNames.contains(name) && Files.exists(dir.resolve(name)))(
              Files.readAllBytes(dir.resolve(name))
            )
          }
          .fold(e => fail(e.message), identity)
        List(directory, configured, absent).foreach { setup =>
          assertEquals(
            setup.config.settings.ledgerDb.snapshots.maximumDelaySeconds,
            maximum,
            build.name
          )
        }
        val preliminary = NodeSetup
          .readConfig(build)(dir.resolve("config.json"))
          .fold(e => fail(e.message), identity)
        assertEquals(
          preliminary.settings.ledgerDb.snapshots.maximumDelaySeconds,
          maximum,
          build.name
        )
      }
  }

  test("every build prints as its flag string and parses back; any other text is a typed error") {
    ReferenceBuild.values.foreach(b => assertEquals(ReferenceBuild.parse(b.name), Right(b)))
    assertEquals(
      ReferenceBuild.values.map(_.name).toVector,
      Vector("11.1", "11.2", "leios-rc-2026w51", "12.0")
    )
    // none of these is a flag value; nor are the Leios build's former names: leios-rc-2026w49 and
    // leios-rc-2026w50, read from files as the build they became (#1799, #1865), and leios-b004fe0c
    // and leios-rc-2026w47, whose layout no build reads since rc-2026w49 (#1365, #1573)
    Vector(
      "11.1.3",
      "11.1.0",
      "11.2.1",
      "11.2.0",
      "11",
      "",
      " 11.1",
      "11.1 ",
      "mainline",
      "Leios",
      "leios ",
      "leios-b9c1dbea",
      "leios-b004fe0c",
      "leios-rc-2026w47",
      "leios-rc-2026w49"
    )
      .foreach(text => assertEquals(ReferenceBuild.parse(text), Left(UnknownReferenceBuild(text))))
    assertEquals(ReferenceBuild.Default, ReferenceBuild.Release11_1)
  }

  test("an alias is a flag value for its build, never a name a file records") {
    assertEquals(ReferenceBuild.aliases, Map("leios" -> ReferenceBuild.Leios))
    assertEquals(ReferenceBuild.parse("leios"), Right(ReferenceBuild.Leios))
    ReferenceBuild.aliases.foreach { (alias, b) =>
      assertEquals(ReferenceBuild.parse(alias), Right(b))
      // what the node records and logs is the value's own name
      assertEquals(ReferenceBuild.recorded(alias), Left(UnknownReferenceBuild(alias)))
      assert(!ReferenceBuild.values.exists(_.name == alias), alias)
      assert(!ReferenceBuild.renamed.contains(alias), alias)
      // a release line's name (`11.3`, or a patch-level `11.3.1`) stands for that line, never for another build
      assert(!alias.matches("[0-9]+(\\.[0-9]+)+"), alias)
    }
    assert(
      ReferenceBuildFlag.Help.endsWith("; leios: the same as " + ReferenceBuild.Leios.name),
      ReferenceBuildFlag.Help
    )
  }

  test("a name a file records is a current name or a former one, read as the value it became") {
    ReferenceBuild.values.foreach(b => assertEquals(ReferenceBuild.recorded(b.name), Right(b)))
    // rc-2026w50 and rc-2026w51 kept rc-2026w49's layout (#1799, #1865), so the former names are
    // read as the Leios build; rc-2026w49 changed the layout before it (#1573), so the names before
    // that are unknown, never read in the new layout
    assertEquals(
      ReferenceBuild.renamed,
      Map("leios-rc-2026w49" -> ReferenceBuild.Leios, "leios-rc-2026w50" -> ReferenceBuild.Leios)
    )
    assertEquals(ReferenceBuild.recorded("leios-rc-2026w49"), Right(ReferenceBuild.Leios))
    assertEquals(ReferenceBuild.recorded("leios-rc-2026w50"), Right(ReferenceBuild.Leios))
    Vector("leios-b004fe0c", "leios-rc-2026w47", "leios-0123abcd").foreach(text =>
      assertEquals(ReferenceBuild.recorded(text), Left(UnknownReferenceBuild(text)))
    )
    // a former name keeps the layout of the value it became, so its snapshots stay readable
    ReferenceBuild.renamed.values.foreach(b => assertEquals(StateLayout.of(b), StateLayout.Leios))
  }

  test(
    "a stable and a pre-release line and an unstable Leios build; only the unstable one wants the flag"
  ) {
    assertEquals(ReferenceBuild.Release11_1.stability, ReferenceBuild.Stability.Stable)
    assertEquals(ReferenceBuild.Release11_2.stability, ReferenceBuild.Stability.PreRelease)
    assert(!ReferenceBuildFlag.warns(ReferenceBuild.Release11_2, false))
    assertEquals(ReferenceBuild.Release12_0.stability, ReferenceBuild.Stability.PreRelease)
    assert(!ReferenceBuildFlag.warns(ReferenceBuild.Release12_0, false))
    assertEquals(ReferenceBuild.Leios.stability, ReferenceBuild.Stability.Unstable)
    assert(!ReferenceBuildFlag.warns(ReferenceBuild.Release11_1, false))
    assert(!ReferenceBuildFlag.warns(ReferenceBuild.Release11_1, true))
    assert(ReferenceBuildFlag.warns(ReferenceBuild.Leios, false))
    assert(!ReferenceBuildFlag.warns(ReferenceBuild.Leios, true))
    assertEquals(
      ReferenceBuild.Release11_1.describe,
      "11.1 (stable, cardano-node 11.1.3)"
    )
    assertEquals(
      ReferenceBuild.Release11_2.describe,
      "11.2 (pre-release, cardano-node 11.2.4)"
    )
    assertEquals(
      ReferenceBuild.Leios.describe,
      "leios-rc-2026w51 (unstable, cardano-node 644be620)"
    )
    assertEquals(
      ReferenceBuild.Release12_0.describe,
      "12.0 (pre-release, cardano-node 12.0.0)"
    )
  }

  test(
    "the W49 reference build selects the W49 scheduler, 11.1 ordinary egress, 11.2 and 12.0 batches"
  ) {
    assertEquals(ReferenceBuild.Leios.egress, ReferenceBuild.Egress.W49)
    assertEquals(ReferenceBuild.Release11_1.egress, ReferenceBuild.Egress.Ordinary)
    assertEquals(ReferenceBuild.Release11_2.egress, ReferenceBuild.Egress.Batched)
    assertEquals(ReferenceBuild.Release12_0.egress, ReferenceBuild.Egress.Batched)
  }

  test("the 12.0 configuration takes any value of the Leios keys its node does not read") {
    // neither key is in cardano-node d9ee5c7a, whose flat reader is
    // `cardano-node/src/Cardano/Node/Configuration/POM.hs:354-443`
    val default =
      NodeConfig.parse(ReferenceBuild.Release12_0)("{}").map(_.settings.leios)
    assert(default.isRight)
    for
      key <- Vector("LeiosAdaptiveEndorsements", "EgressBudgetMbps")
      value <- Vector("false", "[]", "\"x\"", "null", "{\"Enabled\":1}")
    do
      val text = s"""{"$key":$value}"""
      assertEquals(
        NodeConfig
          .parse(ReferenceBuild.Release12_0)(text)
          .map(c => (c.settings.leios, c.ignoredKeys)),
        default.map((_, List(key))),
        text
      )
    Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach {
      build =>
        Vector("""{"LeiosAdaptiveEndorsements":false}""", """{"EgressBudgetMbps":"x"}""").foreach(
          text => assert(NodeConfig.parse(build)(text).isLeft, s"${build.name}: $text")
        )
    }
  }

  test("each build's pins are registered in docs/data/reference-pins.json, naming this source") {
    val source = "protocol/src/main/scala/xyz/kd5ujc/scarab/protocol/ReferenceBuild.scala"
    val pins = parser
      .parse(Files.readString(Path.of("docs/data/reference-pins.json")))
      .flatMap(_.hcursor.downField("pins").as[Vector[io.circe.Json]])
      .fold(e => fail(e.getMessage), identity)
    def registered(repository: String, field: String, value: String): Unit =
      val found = pins.filter(p =>
        p.hcursor.get[String]("repository").contains(repository) &&
          p.hcursor.get[String](field).contains(value)
      )
      assert(found.nonEmpty, s"$repository $field $value is not registered")
      assert(
        found.exists(
          _.hcursor.get[Vector[String]]("dependents").exists(_.contains(source))
        ),
        s"$repository $value does not list $source"
      )
    val release = ReferenceBuild.Release11_1.pins
    registered("IntersectMBO/cardano-node", "version", release.node)
    registered("IntersectMBO/cardano-ledger", "revision", release.ledger)
    registered("IntersectMBO/cardano-ledger", "revision", release.binary)
    registered("IntersectMBO/ouroboros-consensus", "revision", release.consensus)
    val next = ReferenceBuild.Release11_2.pins
    registered("IntersectMBO/cardano-node", "version", next.node)
    registered("IntersectMBO/cardano-ledger", "revision", next.ledger)
    registered("IntersectMBO/cardano-ledger", "revision", next.binary)
    registered("IntersectMBO/ouroboros-consensus", "revision", next.consensus)
    val latest = ReferenceBuild.Release12_0.pins
    registered("IntersectMBO/cardano-node", "version", latest.node)
    registered("IntersectMBO/cardano-ledger", "revision", latest.ledger)
    registered("IntersectMBO/cardano-ledger", "revision", latest.binary)
    registered("IntersectMBO/ouroboros-consensus", "revision", latest.consensus)
    val leios = ReferenceBuild.Leios.pins
    registered("IntersectMBO/cardano-node", "revision", leios.node)
    registered("IntersectMBO/cardano-ledger", "revision", leios.ledger)
    registered("IntersectMBO/cardano-ledger", "revision", leios.binary)
    registered("IntersectMBO/ouroboros-consensus", "revision", leios.consensus)
    // the Leios build is named by the release it is pinned at (#1365)
    assertEquals(ReferenceBuild.Leios.name, "leios-rc-2026w51")
    assertEquals(
      leios,
      ReferenceBuild.Pins(
        "644be6202a64dda12d2d622b90a712af0aeccc6d",
        "8261c3ff482d0c081d332144a2f8d90ddda480d1",
        "8261c3ff482d0c081d332144a2f8d90ddda480d1",
        "ee9649b0d1e10ad522f925ea2f7ec4150e454e88"
      )
    )
  }

  test("every build's layout is read and written, and only by the builds that write it") {
    assertEquals(StateLayout.of(ReferenceBuild.Release11_1), StateLayout.Node11_1)
    assertEquals(StateLayout.of(ReferenceBuild.Leios), StateLayout.Leios)
    assertEquals(StateLayout.of(ReferenceBuild.Release11_2), StateLayout.Node11_2)
    assertEquals(ReferenceBuildFlag.layout(ReferenceBuild.Leios).layout, StateLayout.Leios)
    assertEquals(ReferenceBuildFlag.layout(ReferenceBuild.Release11_2).layout, StateLayout.Node11_2)
    assert(ReferenceLayout.Release11_1.reads(ReferenceBuild.Release11_1))
    assert(!ReferenceLayout.Release11_1.reads(ReferenceBuild.Leios))
    assert(!ReferenceLayout.Release11_1.reads(ReferenceBuild.Release11_2))
    val leios = ReferenceLayout.of(ReferenceBuild.Leios)
    assertEquals(
      (leios.reads(ReferenceBuild.Leios), leios.reads(ReferenceBuild.Release11_2)),
      (true, false)
    )
    assertEquals(
      ReferenceBuild.values.toVector.map(b =>
        b -> ReferenceLayout.of(ReferenceBuild.Release11_2).reads(b)
      ),
      Vector(
        ReferenceBuild.Release11_1 -> false,
        ReferenceBuild.Release11_2 -> true,
        ReferenceBuild.Leios -> false,
        ReferenceBuild.Release12_0 -> false
      )
    )
    assertEquals(StateLayout.of(ReferenceBuild.Release12_0), StateLayout.Node12)
    assertEquals(
      ReferenceBuild.values.toVector
        .filter(ReferenceLayout.of(ReferenceBuild.Release12_0).reads),
      Vector(ReferenceBuild.Release12_0)
    )
  }

  private val follow = List("follow", "--genesis-dir", "/g", "--peer", "127.0.0.1:3001")

  test("follow takes --reference-build, 11.1 without it, and refuses an unknown one by type") {
    assertEquals(Main.parse(follow).map(_.referenceBuild), Right(ReferenceBuild.Release11_1))
    assertEquals(
      Main.parse(follow ++ List("--reference-build", "leios-rc-2026w51")).map(_.referenceBuild),
      Right(ReferenceBuild.Leios)
    )
    assertEquals(
      Main.parse(follow ++ List("--reference-build", "11.2")).map(_.referenceBuild),
      Right(ReferenceBuild.Release11_2)
    )
    Main.parse(follow ++ List("--reference-build", "11.1.3")).map(_.referenceBuild) match
      case Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.ReferenceBuildUnknown(e), _))) =>
        assertEquals(e, UnknownReferenceBuild("11.1.3"))
      case other => fail(s"not refused as an unknown build: $other")
    assert(
      (Main
        .parse(follow ++ List("--reference-build", "11.1", "--reference-build", "11.1"))) match {
        case Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.DuplicateFlag(_), _))) => true
        case _                                                                             => false
      }
    )
  }

  /** The builds a command runs under: every one but those whose rules are not followed yet. */
  private val admitted: Vector[ReferenceBuild] =
    ReferenceBuild.values.toVector.filter(ReferenceBuildNotYet.admitted(_).isRight)

  test("a build whose rules are not followed yet is refused by every command, by type (#1979)") {
    assertEquals(
      ReferenceBuild.values.toVector.filterNot(admitted.contains),
      Vector(ReferenceBuild.Release12_0)
    )
    val build = List("--reference-build", "12.0")
    val importing =
      List("--haskell-ledger", "/l", "--db", "/d", "--genesis-dir", "/g", "--no-verify-ancillary")
    List(
      "run" -> Main.parse("run" :: follow.drop(1) ++ build).map(_ => ()),
      "follow" -> Main.parse(follow ++ build).map(_ => ()),
      "import-ledger-snapshot" ->
        LedgerSnapshotImportCommand.parse(importing ++ build).map(_ => ()),
      "export-ledger-snapshot" ->
        LedgerSnapshotExportCommand
          .parse(List("--db", "/d", "--out", "/o") ++ build)
          .map(_ => ())
    ).foreach { (command, parsed) =>
      parsed match
        case Left(ConfigError(ConfigProblem.ReferenceBuildNotYet(e))) =>
          assertEquals(e, ReferenceBuildNotYet.Rules(ReferenceBuild.Release12_0), command)
        case other => fail(s"$command: not refused as a build not followed yet: $other")
    }
    assert(ReferenceBuildFlag.Help.contains("refused: not implemented yet"))
  }

  test("the ledger of every setup follows the rules of the build it is given (#832)") {
    val config = Path.of("fixtures", "preview", "genesis", "config.json").toString
    admitted.foreach { build =>
      val options = Main
        .parse(
          List(
            "follow",
            "--config",
            config,
            "--peer",
            "127.0.0.1:9",
            "--reference-build",
            build.name
          )
        )
        .fold(e => fail(e.message), identity)
      val setup = Main.nodeSetup(options).fold(e => fail(e.message), identity)
      assertEquals(setup.globals.referenceBuild, build)
      // the tools that read a configuration themselves (`LeiosCheckMain`, the snapshot commands)
      val directory = NodeSetup
        .fromDirectory(build)(Path.of("fixtures", "preview", "genesis"))
        .fold(e => fail(e.message), identity)
      assertEquals(directory.globals.referenceBuild, build, build.name)
    }
  }

  test(
    "the tools' setup under 11.2: a chain that starts in Byron or in a later era, in its layout"
  ) {
    // preprod starts in Byron: the genesis state is Byron's, and the 11.2 layout is the state's;
    // preview starts in Alonzo: its start translates from Byron, and the 11.2 build's consensus
    // seeds its stake snapshots (`seedInitialStakeSnapshots`, `InitialStakeSnapshots`)
    Vector("preprod", "preview").foreach { network =>
      val setup = NodeSetup
        .fromDirectory(ReferenceBuild.Release11_2)(Path.of("fixtures", network, "genesis"))
        .fold(e => fail(e.message), identity)
      assertEquals(setup.globals.referenceBuild, ReferenceBuild.Release11_2, network)
      assertEquals(setup.layout, StateLayout.Node11_2, network)
    }
  }

  test("the help says the value has to be the build the network runs, and lists every build") {
    assert(ReferenceBuildFlag.Help.contains("the cardano-node build the network runs"))
    assert(ReferenceBuildFlag.Help.contains("follow other rules than its peers"))
    ReferenceBuild.values.foreach(b => assert(ReferenceBuildFlag.Help.contains(b.name), b.name))
    Main.parse(List("help")) match
      case Left(ConfigError(ConfigProblem.WithUsage(_, usage))) =>
        assert(usage.contains("[--reference-build <build>]"))
        assert(usage.contains(ReferenceBuildFlag.Help))
      case other => fail(s"no usage: $other")
  }

  test("import-ledger-snapshot takes the build that wrote its input database") {
    val required = List(
      "--haskell-ledger",
      "/l",
      "--db",
      "/d",
      "--genesis-dir",
      "/g",
      "--no-verify-ancillary"
    )
    assertEquals(
      LedgerSnapshotImportCommand.parse(required).map(_.build),
      Right(ReferenceBuild.Release11_1)
    )
    assertEquals(
      LedgerSnapshotImportCommand
        .parse(required ++ List("--reference-build", "leios-rc-2026w51"))
        .map(_.build),
      Right(ReferenceBuild.Leios)
    )
    assertEquals(
      LedgerSnapshotImportCommand
        .parse(required ++ List("--reference-build", "11.2"))
        .map(_.build),
      Right(ReferenceBuild.Release11_2)
    )
    assert(LedgerSnapshotImportCommand.parse(required ++ List("--reference-build", "x")) match {
      case Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.ReferenceBuildUnknown(_), _))) =>
        true
      case _ => false
    })
  }
