// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import io.circe.{parser, Json, JsonObject}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.consensus.ForkTrigger
import xyz.kd5ujc.scarab.ledger.ConfigProblem
import xyz.kd5ujc.scarab.network.{HotBundle, LeiosProtocols}
import xyz.kd5ujc.scarab.protocol.{Era, NtnVersion, ReferenceBuild}

/** What the builds before 12.0 required, offered and reached when 12.0 was added (#1979): the
  * tables were read from the code at 5651e4c29, before it, and hold them there.
  */
class EarlierBuildsSuite extends FunSuite:
  import ReferenceBuild.{Leios, Release11_1, Release11_2, Release12_0}

  private val earlier = Vector(Release11_1, Release11_2, Leios)

  /** The private Dijkstra devnet of `build`: the two Dijkstra genesis files differ in the number of
    * PlutusV4 cost parameters.
    */
  private def genesis(build: ReferenceBuild): Path =
    val devnet = build match
      case Release11_1 | Release11_2 => "dijkstra-devnet"
      case Leios | Release12_0       => "dijkstra-devnet-w49"
    Path.of("fixtures", devnet, "genesis")

  /** That devnet's flat configuration, which names every genesis file, with
    * `ExperimentalHardForksEnabled` and `ExperimentalProtocolsEnabled` as `experimental`.
    */
  private def configuration(build: ReferenceBuild, experimental: Boolean): JsonObject =
    parser
      .parse(Files.readString(genesis(build).resolve("config.json")))
      .toOption
      .flatMap(_.asObject)
      .getOrElse(fail("not an object"))
      .add("ExperimentalHardForksEnabled", Json.fromBoolean(experimental))
      .add("ExperimentalProtocolsEnabled", Json.fromBoolean(experimental))

  private def text(o: JsonObject): String = Json.fromJsonObject(o).noSpaces

  private def rows[A](of: (ReferenceBuild, Boolean) => A): Vector[(ReferenceBuild, A, A)] =
    earlier.map(build => (build, of(build, false), of(build, true)))

  test("the keys --config must name, without and with experimental hard forks") {
    def required(build: ReferenceBuild, experimental: Boolean): Set[String] =
      val whole = configuration(build, experimental)
      assert(NodeConfig.parse(build)(text(whole), strict = true).isRight, build.name)
      whole.keys
        .filter(key =>
          NodeConfig.parse(build)(text(whole.remove(key)), strict = true).left.map(_.problem) match
            case Left(ConfigProblem.MissingField("configuration", _)) => true
            case Left(other) => fail(s"${build.name} without $key: ${other.message}")
            case Right(_)    => false
        )
        .toSet
    val always = Set(
      "ByronGenesisFile",
      "ShelleyGenesisFile",
      "AlonzoGenesisFile",
      "ConwayGenesisFile",
      "LastKnownBlockVersion-Major",
      "LastKnownBlockVersion-Minor",
      "LastKnownBlockVersion-Alt"
    )
    assertEquals(
      rows(required),
      earlier.map(build => (build, always, always + "DijkstraGenesisFile"))
    )
  }

  test("a genesis directory's configuration may leave every key out, the Dijkstra genesis too") {
    assertEquals(
      rows((build, experimental) =>
        val empty = JsonObject("ExperimentalHardForksEnabled" -> Json.fromBoolean(experimental))
        NodeConfig.parse(build)(text(empty)).map(_.files.dijkstra).left.map(_.problem)
      ),
      earlier.map(build => (build, Right(None), Right(None)))
    )
  }

  test("the handshake versions offered, without and with experimental protocols") {
    def offered(build: ReferenceBuild, experimental: Boolean): (Vector[Int], Vector[Int]) =
      val settings = NodeConfig
        .parse(build)(text(configuration(build, experimental)), strict = true)
        .fold(e => fail(e.message), _.settings)
      val table = HotBundle.of(build).versions
      (
        NtnVersion.upTo(settings.maxNtnVersion(table)).map(_.number),
        settings.ntcVersionOffer(build).versions.map(_.number)
      )
    val (to23, to24) = ((16 to 23).toVector, (16 to 24).toVector)
    assertEquals(
      rows(offered),
      Vector(
        (Release11_1, (Vector(14, 15), to23), (Vector(14, 15, 16), to23)),
        (Release11_2, (Vector(14, 15), to23), (Vector(14, 15, 16), to23)),
        (Leios, (Vector(14, 15), to23), (Vector(14, 15, 16, 17), to24))
      )
    )
  }

  test("the versions a connection has the Leios mini-protocols at") {
    val versions = (14 to 17).toVector
    assertEquals(
      earlier.map(build =>
        (build, versions.filter(HotBundle.of(build).leiosAt(_) == LeiosProtocols.NotifyAndFetch))
      ),
      Vector((Release11_1, Vector.empty), (Release11_2, Vector.empty), (Leios, Vector(16, 17)))
    )
  }

  test(
    "the greatest major version and Dijkstra's trigger, without and with experimental hard forks"
  ) {
    def reached(build: ReferenceBuild, experimental: Boolean): (Int, Option[ForkTrigger]) =
      val forks = NodeSetup
        .fromFiles(build)(name =>
          val file = genesis(build).resolve(name)
          if name == "config.json" then
            Some(text(configuration(build, experimental)).getBytes("UTF-8"))
          else Option.when(Files.exists(file))(Files.readAllBytes(file))
        )
        .fold(e => fail(e.message), _.praos.forks)
      (forks.maxMajorProtVer, forks.trigger(Era.Dijkstra))
    assertEquals(
      rows(reached),
      Vector(
        (Release11_1, (11, None), (11, None)),
        (Release11_2, (11, None), (11, None)),
        (Leios, (11, None), (12, Some(ForkTrigger.AtEpoch(BigInt(1)))))
      )
    )
  }
