// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.parser
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.rules.{GenesisStartError, TickFailure}
import xyz.kd5ujc.scarab.node.tools.LedgerSnapshotImportCommand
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
    // 11.2's setup is refused for want of its layout (the test below); its configuration is read
    assertEquals(
      NodeSetup
        .readConfig(ReferenceBuild.Release11_2)(dir.resolve("config.json"))
        .map(_.settings.ledgerDb.snapshots.maximumDelaySeconds),
      Right(BigInt(21600))
    )
    List(ReferenceBuild.Release11_1 -> BigInt(600), ReferenceBuild.Leios -> BigInt(21600))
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
      Vector("11.1", "11.2", "leios-rc-2026w50")
    )
    // none of these is a flag value; nor are the Leios build's former names: leios-rc-2026w49, read
    // from files as the build it became (#1799), and leios-b004fe0c and leios-rc-2026w47, whose
    // layout no build reads since rc-2026w49 (#1365, #1573)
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
    // rc-2026w50 kept rc-2026w49's layout (#1799), so the former name is read as the Leios build;
    // rc-2026w49 changed the layout before it (#1573), so the names before that are unknown, never
    // read in the new layout
    assertEquals(ReferenceBuild.renamed, Map("leios-rc-2026w49" -> ReferenceBuild.Leios))
    assertEquals(ReferenceBuild.recorded("leios-rc-2026w49"), Right(ReferenceBuild.Leios))
    Vector("leios-b004fe0c", "leios-rc-2026w47", "leios-0123abcd").foreach(text =>
      assertEquals(ReferenceBuild.recorded(text), Left(UnknownReferenceBuild(text)))
    )
    // a former name keeps the layout of the value it became, so its snapshots stay readable
    ReferenceBuild.renamed.values.foreach(b =>
      assertEquals(StateLayout.of(b), Right(StateLayout.Leios))
    )
  }

  test(
    "a stable and a pre-release line and an unstable Leios build; only the unstable one wants the flag"
  ) {
    assertEquals(ReferenceBuild.Release11_1.stability, ReferenceBuild.Stability.Stable)
    assertEquals(ReferenceBuild.Release11_2.stability, ReferenceBuild.Stability.PreRelease)
    assert(!ReferenceBuildFlag.warns(ReferenceBuild.Release11_2, false))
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
      "leios-rc-2026w50 (unstable, cardano-node abef1282)"
    )
  }

  test(
    "the W49 reference build selects the W49 scheduler and the release lines use ordinary egress"
  ) {
    assertEquals(ReferenceBuild.Leios.egress, ReferenceBuild.Egress.W49)
    assertEquals(ReferenceBuild.Release11_1.egress, ReferenceBuild.Egress.Ordinary)
    assertEquals(ReferenceBuild.Release11_2.egress, ReferenceBuild.Egress.Ordinary)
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
    val leios = ReferenceBuild.Leios.pins
    registered("IntersectMBO/cardano-node", "revision", leios.node)
    registered("IntersectMBO/cardano-ledger", "revision", leios.ledger)
    registered("IntersectMBO/cardano-ledger", "revision", leios.binary)
    registered("IntersectMBO/ouroboros-consensus", "revision", leios.consensus)
    // the Leios build is named by the release it is pinned at (#1365)
    assertEquals(ReferenceBuild.Leios.name, "leios-rc-2026w50")
    assertEquals(
      leios,
      ReferenceBuild.Pins(
        "abef1282d116c90edf22b16b859412eb19dc345d",
        "df9c580532e62a0a5dc819656586865c7c55819f",
        "df9c580532e62a0a5dc819656586865c7c55819f",
        "e77b540d075d2876ab73eabf35e51c44f4f221b6"
      )
    )
  }

  test(
    "every build's layout is read and written; 11.2's rules are not followed, so follow refuses it"
  ) {
    assertEquals(StateLayout.of(ReferenceBuild.Release11_1), Right(StateLayout.Node11_1))
    assertEquals(StateLayout.of(ReferenceBuild.Leios), Right(StateLayout.Leios))
    assertEquals(StateLayout.of(ReferenceBuild.Release11_2), Right(StateLayout.Node11_2))
    val rulesNotYet = ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2)
    assertEquals(StateLayout.followed(ReferenceBuild.Release11_2), Left(rulesNotYet))
    assertEquals(StateLayout.followed(ReferenceBuild.Release11_1), Right(StateLayout.Node11_1))
    assertEquals(StateLayout.followed(ReferenceBuild.Leios), Right(StateLayout.Leios))
    assertEquals(
      ReferenceBuildFlag.layout(ReferenceBuild.Leios).map(_.layout),
      Right(StateLayout.Leios)
    )
    assertEquals(
      ReferenceBuildFlag.layout(ReferenceBuild.Release11_2).map(_.layout),
      Right(StateLayout.Node11_2)
    )
    assertEquals(
      ReferenceBuildFlag.follows(ReferenceBuild.Release11_2).map(_.build),
      Left(ConfigError(ConfigProblem.ReferenceBuildNotYet(rulesNotYet)))
    )
    assertEquals(
      ReferenceBuildFlag.follows(ReferenceBuild.Release11_1).map(_.build),
      Right(ReferenceBuild.Release11_1)
    )
    // the Leios build's Dijkstra runs on the era rules (#54)
    assertEquals(
      ReferenceBuildFlag.follows(ReferenceBuild.Leios).map(_.build),
      Right(ReferenceBuild.Leios)
    )
    assert(ReferenceLayout.Release11_1.reads(ReferenceBuild.Release11_1))
    assert(!ReferenceLayout.Release11_1.reads(ReferenceBuild.Leios))
    assert(!ReferenceLayout.Release11_1.reads(ReferenceBuild.Release11_2))
    assertEquals(
      ReferenceLayout
        .of(ReferenceBuild.Leios)
        .map(l => (l.reads(ReferenceBuild.Leios), l.reads(ReferenceBuild.Release11_2))),
      Right((true, false))
    )
    assertEquals(
      ReferenceLayout
        .of(ReferenceBuild.Release11_2)
        .map(l => ReferenceBuild.values.toVector.map(b => b -> l.reads(b))),
      Right(
        Vector(
          ReferenceBuild.Release11_1 -> false,
          ReferenceBuild.Release11_2 -> true,
          ReferenceBuild.Leios -> false
        )
      )
    )
  }

  private val follow = List("follow", "--genesis-dir", "/g", "--peer", "127.0.0.1:3001")

  test("follow takes --reference-build, 11.1 without it, and refuses an unknown one by type") {
    assertEquals(Main.parse(follow).map(_.referenceBuild), Right(ReferenceBuild.Release11_1))
    assertEquals(
      Main.parse(follow ++ List("--reference-build", "leios-rc-2026w50")).map(_.referenceBuild),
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

  test("the ledger of every setup follows the rules of the build it is given (#832)") {
    val config = Path.of("fixtures", "preview", "genesis", "config.json").toString
    ReferenceBuild.values.filter(b => StateLayout.followed(b).isRight).foreach { build =>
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
    "run and follow refuse 11.2 before its genesis is read: its rules are not followed (#1002)"
  ) {
    val refused = Left(
      ConfigError(
        ConfigProblem.ReferenceBuildNotYet(ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2))
      )
    )
    val config = Path.of("fixtures", "preview", "genesis", "config.json").toString
    val follow = Main
      .parse(
        List("follow", "--genesis-dir", "fixtures/preview/genesis", "--peer", "127.0.0.1:3001") ++
          List("--reference-build", "11.2")
      )
      .fold(e => fail(e.message), identity)
    assertEquals(Main.nodeSetup(follow).map(_.globals.referenceBuild), refused)
    val run = Main
      .parse(
        List("run", "--config", config, "--topology", "t.json", "--database-path", "db") ++
          List("--socket-path", "node.socket", "--reference-build", "11.2")
      )
      .fold(e => fail(e.message), identity)
    assertEquals(Main.nodeSetup(run).map(_.globals.referenceBuild), refused)
  }

  test(
    "the tools' setup under 11.2: a chain that starts in Byron in its layout, one in a later era not"
  ) {
    // preprod starts in Byron: the genesis state is Byron's, and the 11.2 layout is the state's
    val preprod = NodeSetup
      .fromDirectory(ReferenceBuild.Release11_2)(Path.of("fixtures", "preprod", "genesis"))
      .fold(e => fail(e.message), identity)
    assertEquals(preprod.globals.referenceBuild, ReferenceBuild.Release11_2)
    assertEquals(preprod.layout, StateLayout.Node11_2)
    // preview starts in Alonzo: its start translates from Byron under the rules of 11.2, which
    // seed the stake snapshots as 11.1's do not (`seedInitialStakeSnapshots`)
    assertEquals(
      NodeSetup
        .fromDirectory(ReferenceBuild.Release11_2)(Path.of("fixtures", "preview", "genesis"))
        .map(_.globals.referenceBuild),
      Left(
        ConfigError(
          ConfigProblem.GenesisStart(
            GenesisStartError.Translation(
              TickFailure.LayoutNotYet(ReferenceBuildNotYet.Rules(ReferenceBuild.Release11_2))
            )
          )
        )
      )
    )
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
        .parse(required ++ List("--reference-build", "leios-rc-2026w50"))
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
