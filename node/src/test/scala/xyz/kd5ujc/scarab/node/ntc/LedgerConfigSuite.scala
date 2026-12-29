// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import io.circe.{Decoder, HCursor, Json, JsonObject, parser}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor}
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.protocol.{NtcVersion, ReferenceBuild}
import xyz.kd5ujc.scarab.protocol.ChainSync.Point
import xyz.kd5ujc.scarab.storage.haskell.state.{HaskellState, ReferenceLayout}

/** `DebugLedgerConfig` against cardano-node's own answers, recorded from a node started on each
  * genesis directory. The answer is the configuration's, whatever the state; below node-to-client
  * version 20 the query is refused (`QueryVersion3`).
  *
  * Of cardano-node 11.1.3 (`fixtures/ntc-golden/debug-ledger-config.json`): the configuration of
  * the Conway devnet and of the eras capture, whose eras are entered at configured epochs, and
  * those of preview, preprod and mainnet, whose eras (on preview, Babbage and Conway) are entered
  * by protocol version, mainnet's without the network magic and with AVVM balances, which the
  * reference's ledger configuration leaves out.
  *
  * Of cardano-node 11.2.4 (`fixtures/ntc-golden/debug-ledger-config-11.2.4.json`), which offers
  * version 23 only: the same five directories, and two of them with a Dijkstra genesis configured,
  * with and without the epoch of the fork into Dijkstra, beside 11.1.3's answers on the same two.
  * The 11.2 build answers 11.2.4's bytes at version 23 and 11.1.3's at 20 to 22.
  */
class LedgerConfigSuite extends FunSuite:
  private def fixture(name: String): HCursor = parser
    .parse(Files.readString(Path.of("fixtures/ntc-golden", name)))
    .fold(e => fail(e.message), identity)
    .hcursor

  private def rows[A: Decoder](c: HCursor, name: String): Vector[A] =
    c.get[Vector[A]](name).fold(e => fail(s"$name: $e"), identity)

  private given Decoder[Bytes] = Decoder[String].emap(Bytes.fromHex(_).left.map(_.message))

  private final case class Case(
      genesis: String,
      refused: Vector[Int],
      answered: Vector[Int],
      result: Bytes
  ) derives Decoder

  /** An 11.2.4 answer on a directory as it is: its size and SHA-256, and of the first its bytes. */
  private final case class Digest(
      genesis: String,
      refused: Vector[Int],
      answered: Vector[Int],
      size: Int,
      sha256: Bytes,
      result: Option[Bytes]
  ) derives Decoder

  /** The answers of both nodes on a directory with `config` laid over its configuration and
    * `dijkstra` as its Dijkstra genesis.
    */
  private final case class Configured(
      genesis: String,
      config: JsonObject,
      dijkstra: Json,
      answered: Vector[Int],
      result: Bytes,
      olderAnswered: Vector[Int],
      olderResult: Bytes
  ) derives Decoder

  private val cases = rows[Case](fixture("debug-ledger-config.json"), "cases")

  private val golden11_2 = fixture("debug-ledger-config-11.2.4.json")
  private val digests = rows[Digest](golden11_2, "directories")
  private val configured = rows[Configured](golden11_2, "configured")

  private def hex(h: String): Bytes = Bytes.fromHex(h).fold(e => fail(e.message), identity)

  /** Where two encodings first differ, with the bytes around it. */
  private def firstDifference(got: Bytes, expected: Bytes): String =
    val at = got.toArray.zip(expected.toArray).indexWhere(_ != _) match
      case -1 => got.size.min(expected.size)
      case i  => i
    def around(b: Bytes) = b.slice((at - 16).max(0), at + 32).hex
    s"length ${got.size} against ${expected.size}; first difference at byte $at: ${around(got)} against ${around(expected)}"

  private def same(got: Bytes, expected: Bytes, label: String): Unit =
    assert(got == expected, s"$label: ${firstDifference(got, expected)}")

  private def started(build: ReferenceBuild, genesis: String): NodeSetup =
    NodeSetup.fromDirectory(build)(Path.of(genesis)).fold(e => fail(e.message), identity)

  /** The setup of the directory `genesis` with `config` laid over its configuration and `dijkstra`
    * as its Dijkstra genesis, as the recording started the reference nodes.
    */
  private def started(
      build: ReferenceBuild,
      genesis: String,
      config: JsonObject,
      dijkstra: Json
  ): NodeSetup =
    val dir = Path.of(genesis)
    val overlay = Json.fromJsonObject(
      config.add("DijkstraGenesisFile", Json.fromString("dijkstra-genesis.json"))
    )
    NodeSetup
      .fromFiles(build) {
        case "dijkstra-genesis.json" => Some(dijkstra.noSpaces.getBytes(UTF_8))
        case name =>
          Option.when(Files.exists(dir.resolve(name))) {
            val file = Files.readAllBytes(dir.resolve(name))
            if name != "configuration.yaml" then file
            else
              parser
                .parse(String(file, UTF_8))
                .fold(e => fail(e.message), _.deepMerge(overlay).noSpaces.getBytes(UTF_8))
          }
      }
      .fold(e => fail(e.message), identity)

  /** The answer of a node started as `setup` to the query sent over a connection at `version`. */
  private def asked(
      setup: NodeSetup,
      build: ReferenceBuild,
      version: NtcVersion
  ): Either[NtcQuery.Error, Either[Unanswered, Bytes]] =
    val env = QueryEnv(
      setup.geometry.systemStart,
      setup.geometry,
      setup.praos.forks,
      EraHistory.ByronParams(50, 1000, 5),
      setup.globals.maxSupply,
      setup.genesis.raw,
      setup.mirrorEnv().ledger,
      networkMagic = setup.genesis.networkMagic.toLong,
      ledgerConfig = LedgerConfig.answer(setup.ledgerConfig),
      reference = ReferenceLayout.of(build)
    )
    val view = QueryView(Point.Origin, None, setup.mirrorStart)
    NtcQuery
      .decode(hex("8104"), env.layout, version)
      .map(q => QueryAnswers.answerOrWhy(env, view, Map.empty, q, version))

  private def answerAt(setup: NodeSetup, build: ReferenceBuild, version: NtcVersion): Bytes =
    asked(setup, build, version) match
      case Right(Right(bytes)) => bytes
      case other               => fail(s"no answer at $version: $other")

  private def assertRefusedBelow20(setup: NodeSetup, build: ReferenceBuild): Unit =
    NtcVersion.All
      .filter(_.number < 20)
      .foreach(version =>
        assertEquals(
          asked(setup, build, version),
          Left(
            NtcQuery.Error
              .RequiresQueryVersion(NtcQuery.DebugLedgerConfig, QueryVersion.QueryVersion3)
          ),
          s"$version"
        )
      )

  private val from20 = NtcVersion.All.filter(_.number >= 20)

  test("the fixture has the five genesis directories, refused below 20 and answered from 20") {
    assertEquals(
      cases.map(_.genesis),
      Vector(
        "fixtures/devnet/lsq/genesis",
        "fixtures/eras/genesis",
        "fixtures/preview/genesis",
        "fixtures/preprod/genesis",
        "fixtures/mainnet/genesis"
      )
    )
    cases.foreach { c =>
      assertEquals(c.refused, Vector(16, 19), c.genesis)
      assertEquals(c.answered, Vector(20, 21, 22, 23), c.genesis)
    }
  }

  test("the 11.2.4 fixture has the same directories and two configured, answered at 23 only") {
    assertEquals(digests.map(_.genesis), cases.map(_.genesis))
    digests.foreach { d =>
      assertEquals(d.refused, Vector(16, 19, 20, 21, 22), d.genesis)
      assertEquals(d.answered, Vector(23), d.genesis)
    }
    assertEquals(digests.flatMap(_.result).size, 1)
    assertEquals(configured.map(_.genesis), cases.take(2).map(_.genesis))
    configured.foreach { c =>
      assertEquals(c.answered, Vector(23), c.genesis)
      assertEquals(c.olderAnswered, Vector(20, 21, 22, 23), c.genesis)
    }
  }

  cases.foreach { c =>
    test(s"${c.genesis}: DebugLedgerConfig is refused below version 20 and cardano-node 11.1.3's") {
      val build = ReferenceBuild.Release11_1
      val setup = started(build, c.genesis)
      assertRefusedBelow20(setup, build)
      from20.foreach(v => same(answerAt(setup, build, v), c.result, s"$v"))
    }
  }

  digests.zip(cases).foreach { (d, older) =>
    test(s"${d.genesis}: under the 11.2 build, 11.2.4's answer at V23 and 11.1.3's below it") {
      val build = ReferenceBuild.Release11_2
      val setup = started(build, d.genesis)
      assertRefusedBelow20(setup, build)
      from20
        .filter(_ != NtcVersion.V23)
        .foreach(v => same(answerAt(setup, build, v), older.result, s"$v"))
      val latest = answerAt(setup, build, NtcVersion.V23)
      d.result.foreach(same(latest, _, "V23"))
      assertEquals(latest.size, d.size)
      assertEquals(
        Bytes.fromArray(MessageDigest.getInstance("SHA-256").digest(latest.toArray)),
        d.sha256
      )
    }
  }

  configured.foreach { c =>
    val label = s"${c.genesis} with a Dijkstra genesis and ${c.config.keys.mkString(", ")}"

    test(s"$label: under the 11.2 build, 11.2.4's answer at V23 and 11.1.3's below it") {
      val build = ReferenceBuild.Release11_2
      val setup = started(build, c.genesis, c.config, c.dijkstra)
      from20.foreach(v =>
        same(
          answerAt(setup, build, v),
          if v == NtcVersion.V23 then c.result else c.olderResult,
          s"$v"
        )
      )
    }

    test(s"$label: under the 11.1 build, 11.1.3's answer at every version") {
      val build = ReferenceBuild.Release11_1
      val setup = started(build, c.genesis, c.config, c.dijkstra)
      from20.foreach(v => same(answerAt(setup, build, v), c.olderResult, s"$v"))
    }
  }

  // cardano-node 11.2.4 reads the epoch and the genesis file with `ExperimentalHardForksEnabled`
  // only (`Configuration/POM.hs:361, 686-688`): started so, it answered the bytes of the directory
  // as it is
  test("without ExperimentalHardForksEnabled a Dijkstra genesis and fork epoch change no answer") {
    val build = ReferenceBuild.Release11_2
    configured
      .find(_.config.contains("TestDijkstraHardForkAtEpoch"))
      .fold(fail("no case with the epoch")) { c =>
        val setup =
          started(build, c.genesis, c.config.remove("ExperimentalHardForksEnabled"), c.dijkstra)
        val expected = digests
          .find(_.genesis == c.genesis)
          .flatMap(_.result)
          .getOrElse(fail(s"no recorded bytes of ${c.genesis}"))
        same(answerAt(setup, build, NtcVersion.V23), expected, "V23")
      }
  }

  // cardano-node 12.0.0 answered so on a devnet: the shape's Dijkstra entry has a fifth item, 90
  // (`Shelley/Eras.hs:325`, `Peras/Params.hs:244-245`, ouroboros-consensus ea09ca5b)
  test("the 12.0 build's shape gives Dijkstra, and no other era, a Peras round length of 90") {
    val build = ReferenceBuild.Release12_0
    val setup = started(build, "fixtures/dijkstra-devnet-w49/genesis")
    val config = Cbor
      .decode(answerAt(setup, build, NtcVersion.V23), HaskellState.limits)
      .fold(e => fail(e.message), identity)
    val eras = config.items
      .flatMap(_.nextOption())
      .flatMap(_.items)
      .fold(fail("no shape"))(_.toVector)
      .map(_.items.fold(fail("no parameters"))(_.toVector))
    assertEquals(eras.map(_.length), Vector.fill(7)(4) :+ 5)
    assertEquals(eras.last.last.original.hex, "185a")
  }

  // the form itself is held to the upstream golden in `W49ConsensusGoldenSuite`; this is the answer
  // to the query at each version, with the epoch the configuration sets for the fork into Dijkstra
  test("the Leios build answers the same bytes at every version, the configured fork in them") {
    val build = ReferenceBuild.Leios
    val setup = started(build, "fixtures/dijkstra-devnet-w49/genesis")
    val answers = from20.map(answerAt(setup, build, _))
    assertEquals(answers.map(_.hex).distinct.size, 1)
    answers.foreach { bytes =>
      val config =
        Cbor.decode(bytes, HaskellState.limits).fold(e => fail(e.message), identity)
      // the eras' configurations, Conway's, its trigger
      val trigger = Vector(1, 6, 12).foldLeft(config)((node, i) =>
        node.items.flatMap(_.drop(i).nextOption()).getOrElse(fail(s"no child $i"))
      )
      assertEquals(trigger.original.hex, "820101")
    }
  }
