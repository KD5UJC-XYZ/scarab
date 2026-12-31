// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.syntax.all.*
import io.circe.{parser, Json}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.ledger.ConfigProblem
import xyz.kd5ujc.scarab.ledger.json.JsonKind
import xyz.kd5ujc.scarab.network.{ChainSyncRuntime, DiffTime, HotBundle, ProtocolDeadline}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** What the `11.2` and `12.0` builds alone read of the network's settings (#1002), and the keys
  * cardano-node 12.0.0 retired (#1979).
  */
class NetworkSettingsSuite extends FunSuite:
  import ReferenceBuild.{Leios, Release11_1, Release11_2, Release12_0}

  private val earlier = Vector(Release11_1, Release11_2, Leios)

  /** The builds whose node reads the network's settings, and those that list them as not read. */
  private val reading = Vector(Release11_2, Release12_0)
  private val ignoring = Vector(Release11_1, Leios)

  private def read(build: ReferenceBuild)(keys: (String, Json)*) =
    NodeConfig.parse(build)(Json.obj(keys*).noSpaces)

  private def settings(build: ReferenceBuild)(keys: (String, Json)*): ConfigSettings =
    read(build)(keys*).fold(e => fail(e.message), _.settings)

  private def follow(source: String, path: String): Main.Options =
    Main
      .parse(List("follow", source, path, "--peer", "127.0.0.1:9"))
      .fold(e => fail(e.message), identity)

  test("12.0 takes any value of a key it does not read, and lists it") {
    val retired =
      List("EgressBudgetMbps", "LeiosDbConfig", "LeiosMinOfferLead", "LeiosAdaptiveEndorsements")
    List(Json.arr(), Json.fromString("none"), Json.fromInt(-1), Json.obj("Enabled" -> Json.arr()))
      .foreach { value =>
        val config =
          read(Release12_0)(retired.map(_ -> value)*).fold(e => fail(e.message), identity)
        assertEquals(config.ignoredKeys.toSet, retired.toSet, value.noSpaces)
        assertEquals(config.settings.leios, LeiosSettings(), value.noSpaces)
      }
    // the builds that read them refuse what they did
    earlier.foreach { build =>
      assert(read(build)("EgressBudgetMbps" -> Json.arr()).isLeft, build.name)
      assert(read(build)("LeiosAdaptiveEndorsements" -> Json.arr()).isLeft, build.name)
    }
  }

  test("11.2 and 12.0 refuse a malformed EgressPollInterval or TxSubmissionLogicVersion") {
    reading.foreach(build =>
      assert(read(build)("EgressPollInterval" -> Json.False).isLeft, build.name)
    )
    // of two malformed keys the first the reference reads is named
    read(Release12_0)(
      "EgressPollInterval" -> Json.False,
      "PerasEnabled" -> Json.fromString("bad")
    ).leftMap(_.problem) match
      case Left(ConfigProblem.JsonField(_, "PerasEnabled", _)) => ()
      case other                                               => fail(s"unexpected $other")
    for
      build <- reading
      logic <- List("TxSubmissionLogicV1", "TxSubmissionLogicV2")
    do
      val stated = settings(build)("TxSubmissionLogicVersion" -> Json.fromString(logic))
      assert(
        stated.unsupported.contains("TxSubmissionLogicVersion: recognised but unused"),
        s"${build.name} $logic"
      )
    val prefix = "config: configuration.TxSubmissionLogicVersion: "
    def expected(found: String) =
      s"parsing TxSubmissionLogicVersion failed, expected String, but encountered $found"
    List(
      Json.fromString("V2") -> (
        LogicVersionError.Unknown,
        "Invalid JSON for TxSubmissionLogicVersion"
      ),
      Json.fromInt(2) -> (LogicVersionError.NotText(JsonKind.Number), expected("Number")),
      Json.obj() -> (LogicVersionError.NotText(JsonKind.Object), expected("Object"))
    ).foreach { case (logic, (cause, text)) =>
      reading.foreach(build =>
        assertEquals(
          read(build)("TxSubmissionLogicVersion" -> logic).leftMap(e => (e.problem, e.message)),
          Left(
            (
              ConfigProblem.Ancillary(ConfigFieldError.LogicVersion("configuration", cause)),
              prefix + text
            )
          ),
          build.name
        )
      )
      ignoring.foreach(build =>
        assertEquals(
          read(build)("TxSubmissionLogicVersion" -> logic).map(_.ignoredKeys),
          Right(List("TxSubmissionLogicVersion")),
          build.name
        )
      )
    }
  }

  test("of two malformed timeouts 11.2 and 12.0 name the first that cardano-node reads") {
    val order = List(
      "LedgerDB",
      "ProtocolIdleTimeout",
      "TimeWaitTimeout",
      "EgressPollInterval",
      "ChainSyncIdleTimeout",
      "TxSubmissionInitDelay"
    )
    for
      build <- reading
      case first :: rest <- order.tails.toList
      second <- rest
    do
      read(build)(second -> Json.False, first -> Json.False) match
        case Left(error) =>
          assert(
            error.message.contains(first) && !error.message.contains(second),
            s"${build.name} $first $second: ${error.message}"
          )
        case Right(_) => fail(s"${build.name} read $first and $second")
  }

  test("a flat file's EgressPollInterval is read within 0 and 200 ms, but under 11.1") {
    def polled(build: ReferenceBuild, seconds: Json): FiniteDuration =
      val stated = settings(build)("EgressPollInterval" -> seconds)
      assert(!stated.unsupported.exists(_.startsWith("EgressPollInterval")), stated.unsupported)
      stated.leios.egressPollInterval
    List(Release11_2, Release12_0, Leios).foreach { build =>
      assertEquals(polled(build, Json.fromBigDecimal(0.1)), 100.millis, build.name)
      assertEquals(polled(build, Json.fromInt(3)), 200.millis, build.name)
      List(Json.fromInt(0), Json.fromInt(-1), Json.Null).foreach(seconds =>
        assertEquals(polled(build, seconds), Duration.Zero, seconds.noSpaces)
      )
    }
    assertEquals(polled(Release11_1, Json.fromBigDecimal(0.1)), Duration.Zero)
  }

  test(
    "a flat file's ProtocolIdleTimeout reaches the responder and the manager under 11.2 and 12.0"
  ) {
    def idle(build: ReferenceBuild, seconds: Json): (FiniteDuration, FiniteDuration) =
      val options = follow("--genesis-dir", "genesis").copy(referenceBuild = build)
      val stated = settings(build)("ProtocolIdleTimeout" -> seconds)
      (
        Main.responderSettings(options, stated, HotBundle.of(build)).protocolIdleTimeout,
        Main.connectionLimits(options, stated, 0L).outboundIdle
      )
    val none = (5.seconds, 5.seconds)
    reading.foreach { build =>
      assertEquals(idle(build, Json.fromInt(17)), (17.seconds, 17.seconds))
      assertEquals(idle(build, Json.fromBigDecimal(0.25)), (250.millis, 250.millis))
      assertEquals(idle(build, Json.fromInt(-1)), (Duration.Zero, Duration.Zero))
      assertEquals(idle(build, Json.Null), none)
      // no deadline overflows, however long the file waits
      assertEquals(idle(build, Json.fromBigInt(BigInt(10).pow(300)))._1, 36500.days)
      assert(read(build)("ProtocolIdleTimeout" -> Json.False).isLeft)
    }
    ignoring.foreach { build =>
      assertEquals(idle(build, Json.fromInt(17)), none, build.name)
      assertEquals(
        read(build)("ProtocolIdleTimeout" -> Json.False).map(_.ignoredKeys),
        Right(List("ProtocolIdleTimeout")),
        build.name
      )
    }
  }

  test("a flat file's TimeWaitTimeout holds a closed connection under 11.2 and 12.0") {
    def held(build: ReferenceBuild, seconds: Json): FiniteDuration =
      val options = follow("--genesis-dir", "genesis").copy(referenceBuild = build)
      Main.connectionLimits(options, settings(build)("TimeWaitTimeout" -> seconds), 0L).timeWait
    reading.foreach { build =>
      assertEquals(held(build, Json.fromInt(7)), 7.seconds)
      List(0, -1).foreach(n => assertEquals(held(build, Json.fromInt(n)), Duration.Zero))
      assertEquals(held(build, Json.Null), 60.seconds)
    }
    ignoring.foreach(build => assertEquals(held(build, Json.fromInt(7)), 60.seconds, build.name))
  }

  private def responder(build: ReferenceBuild, keys: (String, Json)*) =
    val options = follow("--genesis-dir", "genesis").copy(referenceBuild = build)
    Main.responderSettings(options, settings(build)(keys*), HotBundle.of(build))

  test("a flat file's ChainSyncIdleTimeout limits the clients served under 11.2 and 12.0, 0 none") {
    def idle(build: ReferenceBuild, seconds: Json): ProtocolDeadline =
      responder(build, "ChainSyncIdleTimeout" -> seconds).chainSync.idle
    reading.foreach { build =>
      assertEquals(idle(build, Json.fromInt(7)), ProtocolDeadline.After(7.seconds))
      List(0, -1).foreach(n =>
        assertEquals(idle(build, Json.fromInt(n)), ProtocolDeadline.Unbounded)
      )
      assertEquals(idle(build, Json.Null), ChainSyncRuntime.DefaultIdle)
    }
    ignoring.foreach(build =>
      List(0, 7).foreach(n =>
        assertEquals(idle(build, Json.fromInt(n)), ChainSyncRuntime.DefaultIdle, build.name)
      )
    )
  }

  test(
    "11.2 and 12.0 wait TxSubmissionInitDelay before a peer is asked for transactions, or 60 s"
  ) {
    def delay(build: ReferenceBuild, seconds: Json): DiffTime =
      responder(build, "TxSubmissionInitDelay" -> seconds).transactions.initDelay
    reading.foreach { build =>
      assertEquals(delay(build, Json.fromInt(7)), DiffTime.of(7.seconds))
      assertEquals(delay(build, Json.fromInt(0)), DiffTime.Zero)
      assertEquals(delay(build, Json.Null), DiffTime.of(60.seconds))
    }
    ignoring.foreach(build =>
      assertEquals(delay(build, Json.fromInt(7)), DiffTime.Zero, build.name)
    )
  }

  test("11.2 and 12.0 read the responders' core affinity under both names and say it is not used") {
    List("ResponderCoreAffinityPolicy", "ForkPolicy").foreach { key =>
      for
        build <- reading
        name <- List("NoResponderCoreAffinity", "ResponderCoreAffinity")
      do
        assert(
          settings(build)(key -> Json.fromString(name)).unsupported.exists(_.startsWith(key)),
          s"${build.name} $key $name"
        )
      val parsing = "parsing Cardano.Node.Configuration.POM.ResponderCoreAffinityPolicy failed, "
      List(
        Json.fromString("Cores") -> (
          CoreAffinityError.UnknownTag("Cores"),
          "expected one of the tags [\"NoResponderCoreAffinity\",\"ResponderCoreAffinity\"], " +
            "but found tag \"Cores\""
        ),
        Json.fromInt(2) -> (
          CoreAffinityError.NotText(JsonKind.Number),
          "expected String, but encountered Number"
        )
      ).foreach { case (value, (cause, text)) =>
        reading.foreach(build =>
          assertEquals(
            read(build)(key -> value).leftMap(e => (e.problem, e.message)).void,
            Left(
              (
                ConfigProblem
                  .Ancillary(ConfigFieldError.CoreAffinity("configuration", key, cause)),
                s"config: configuration.$key: $parsing$text"
              )
            ),
            build.name
          )
        )
      }
      ignoring.foreach(build =>
        assertEquals(
          read(build)(key -> Json.fromString("Cores")).map(_.ignoredKeys),
          Right(List(key)),
          build.name
        )
      )
    }
  }

  /** The keys of a flat file in the order cardano-node 12.0.0 reads them (d9ee5c7a
    * `Configuration/POM.hs:355-463`, with the ledger database's `:539-599`, the hard forks'
    * `:700-732`, the genesis files' `:628-698` and the checkpoints' `:759-761`).
    */
  private val order12: Vector[String] =
    Vector(
      "StartAsNonProducingNode",
      "SocketPath",
      "DatabasePath",
      "DiffusionMode",
      "ExperimentalProtocolsEnabled",
      "TestEnableDevelopmentNetworkProtocols",
      "PerasEnabled",
      "MaxConcurrencyBulkSync",
      "MaxConcurrencyDeadline",
      "Protocol",
      "ExperimentalHardForksEnabled",
      "TestEnableDevelopmentHardForkEras"
    ) ++
      Vector("Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway", "Dijkstra")
        .flatMap(era => Vector(s"Test${era}HardForkAtEpoch", s"Test${era}HardForkAtVersion")) ++
      Vector(
        "ByronGenesisFile",
        "GenesisFile",
        "ByronGenesisHash",
        "RequiresNetworkMagic",
        "PBftSignatureThreshold",
        "LastKnownBlockVersion-Major",
        "LastKnownBlockVersion-Minor",
        "LastKnownBlockVersion-Alt",
        "ShelleyGenesisFile",
        "ShelleyGenesisHash",
        "AlonzoGenesisFile",
        "AlonzoGenesisHash",
        "ConwayGenesisFile",
        "ConwayGenesisHash",
        "DijkstraGenesisFile",
        "DijkstraGenesisHash",
        "CheckpointsFile",
        "CheckpointsFileHash",
        "MempoolCapacityBytesOverride",
        "SnapshotInterval",
        "NumOfDiskSnapshots",
        "LedgerDB",
        "ProtocolIdleTimeout",
        "TimeWaitTimeout",
        "EgressPollInterval",
        "AcceptedConnectionsLimit"
      ) ++
      Vector("TargetNumberOf", "SyncTargetNumberOf").flatMap(targets =>
        Vector(
          "Root",
          "Known",
          "Established",
          "Active",
          "KnownBigLedger",
          "EstablishedBigLedger",
          "ActiveBigLedger"
        ).map(peers => s"$targets${peers}Peers")
      ) ++
      Vector(
        "MinBigLedgerPeersForTrustedState",
        "ConsensusMode",
        "ChainSyncIdleTimeout",
        "MempoolTimeoutSoft",
        "MempoolTimeoutHard",
        "MempoolTimeoutCapacity",
        "PreparedForging",
        "LeiosAnnouncementAgeLimits",
        "PeerSharing",
        "LowLevelGenesisOptions",
        "ResponderCoreAffinityPolicy",
        "ForkPolicy",
        "EnableRpc",
        "RpcSocketPath",
        "RpcListenAddress",
        "RpcListenPort",
        "RpcTlsCertificateFile",
        "RpcTlsPrivateKeyFile",
        "RpcTlsChainCertificateFiles",
        "TxSubmissionLogicVersion",
        "TxSubmissionInitDelay",
        "TxSubmissionMaxUnacknowledgedTxIds",
        "TxSubmissionMaxTxIdsToRequest"
      )

  test("of a flat file's malformed keys 12.0 names the first the reference reads") {
    val unread =
      Set("EgressBudgetMbps", "LeiosDbConfig", "LeiosMinOfferLead", "LeiosAdaptiveEndorsements")
    // every key it declares, but the node's own
    assertEquals(order12.toSet, NodeConfig.TopLevelKeys -- unread - "MaxOutboundConnections")
    // an empty list is what the chain's key takes
    def malformed(key: String): (String, Json) =
      key -> (if key == "RpcTlsChainCertificateFiles" then Json.False else Json.arr())
    order12.indices.foreach { first =>
      val error = read(Release12_0)(order12.drop(first).map(malformed)*)
        .fold(identity, _ => fail(s"${order12(first)} is taken"))
      // the refusals whose text, the reference's, does not name its key or names another's too
      val message = error.problem match
        case ConfigProblem.Ancillary(RpcConfigError.AddressNotText(_)) => "RpcListenAddress"
        case ConfigProblem.Ancillary(ConfigFieldError.NotGenesisFile(_, key, _)) => key
        case ConfigProblem.Ancillary(ConfigFieldError.CoreAffinity(_, key, _))   => key
        case _                                                                   => error.message
      val named =
        order12.filter(key => s"(?<![\\w-])$key(?![\\w-])".r.findFirstIn(message).nonEmpty)
      assertEquals(named, Vector(order12(first)), message)
    }
  }

  test("a field 12.0 requires is missed where the reference reads it") {
    def refused(keys: (String, Json)*) =
      NodeConfig
        .parse(Release12_0)(
          Json
            .obj(
              (Vector("ByronGenesisFile", "ShelleyGenesisFile", "ConwayGenesisFile")
                .map(_ -> Json.fromString("genesis.json")) ++
                Vector("Major", "Minor", "Alt")
                  .map(part => s"LastKnownBlockVersion-$part" -> Json.fromInt(0)) ++ keys)*
            )
            .noSpaces,
          strict = true
        )
        .leftMap(_.problem)
    // Alonzo's file is missing: read after Shelley's hash and before Conway's
    refused("ShelleyGenesisHash" -> Json.arr()) match
      case Left(ConfigProblem.JsonField(_, "ShelleyGenesisHash", _)) => ()
      case other                                                     => fail(s"unexpected $other")
    assertEquals(
      refused("ConwayGenesisHash" -> Json.arr()).void,
      Left(ConfigProblem.MissingField("configuration", "AlonzoGenesisFile"))
    )
  }

  test("a null genesis file is of another type where 12.0 reads it by .:, and absent elsewhere") {
    val required = List("AlonzoGenesisFile", "ConwayGenesisFile", "DijkstraGenesisFile")
    val complete =
      (Vector("ByronGenesisFile", "ShelleyGenesisFile") ++ required)
        .map(_ -> Json.fromString("genesis.json")) ++
        Vector("Major", "Minor", "Alt")
          .map(part => s"LastKnownBlockVersion-$part" -> Json.fromInt(0))
    def parsed(key: String, value: Json, strict: Boolean) =
      NodeConfig.parse(Release12_0)(
        Json.obj(complete*).deepMerge(Json.obj(key -> value)).noSpaces,
        strict
      )
    assert(parsed("ByronGenesisFile", Json.fromString("byron.json"), strict = true).isRight)
    def mismatch(key: String, value: Json, shown: String) = Left(
      (
        ConfigProblem.Ancillary(ConfigFieldError.NotGenesisFile("configuration", key, value)),
        s"config: configuration.$key: Parsing of GenesisFile failed due to type mismatch. " +
          s"Encountered: $shown"
      )
    )
    required.foreach { key =>
      assertEquals(
        parsed(key, Json.Null, strict = true).leftMap(e => (e.problem, e.message)).void,
        mismatch(key, Json.Null, "Null")
      )
      List(false, true).foreach(strict =>
        assertEquals(
          parsed(key, Json.fromInt(5), strict).leftMap(e => (e.problem, e.message)).void,
          mismatch(key, Json.fromInt(5), "Number 5.0")
        )
      )
    }
    // a genesis directory's file keeps the standard names
    val standard = required.foldLeft(Json.obj(complete*))((config, key) =>
      config.deepMerge(Json.obj(key -> Json.Null))
    )
    assertEquals(
      NodeConfig
        .parse(Release12_0)(standard.noSpaces)
        .map(c => (c.files.alonzo, c.files.conway, c.files.dijkstra)),
      Right(
        (
          GenesisFiles.standard.alonzo,
          GenesisFiles.standard.conway,
          Some(GenesisFiles.StandardDijkstra)
        )
      )
    )
    // `.:?`, then the refusal of neither name
    List("ByronGenesisFile", "ShelleyGenesisFile").foreach(key =>
      assertEquals(
        parsed(key, Json.Null, strict = true).leftMap(_.problem).void,
        Left(ConfigProblem.MissingField("configuration", s"$key (or GenesisFile)"))
      )
    )
    // the builds before it are as they were
    assertEquals(
      NodeConfig
        .parse(Leios)(
          Json.obj(complete*).deepMerge(Json.obj("AlonzoGenesisFile" -> Json.Null)).noSpaces,
          strict = true
        )
        .leftMap(_.problem)
        .void,
      Left(ConfigProblem.MissingField("configuration", "AlonzoGenesisFile"))
    )
  }

  test("a file, mode or protocol 12.0 cannot read is refused in cardano-node's words") {
    def words(key: String, value: Json) =
      read(Release12_0)(key -> value).fold(_.message, _ => fail(s"$key ${value.noSpaces} is taken"))
    def checkpoints(shown: String) =
      "config: configuration.CheckpointsFile: Parsing of CheckpointsFile failed due to type " +
        s"mismatch. Encountered: $shown"
    val mode = "config: configuration.DiffusionMode: Parsing NodeDiffusionMode failed"
    val protocol = "config: configuration.Protocol: "
    List(
      ("CheckpointsFile", Json.False, checkpoints("Bool False")),
      ("CheckpointsFile", Json.fromInt(-5), checkpoints("Number (-5.0)")),
      ("CheckpointsFile", Json.arr(Json.True), checkpoints("[true]")),
      (
        "DiffusionMode",
        Json.fromString("Both"),
        s"$mode: can be either 'InitiatorOnly' or 'InitiatorAndResponder'"
      ),
      ("DiffusionMode", Json.True, mode),
      (
        "Protocol",
        Json.fromString("Byron"),
        protocol + "Parsing of Protocol failed. \"Byron\" is not a valid protocol"
      ),
      (
        "Protocol",
        Json.fromInt(1),
        protocol + "parsing Protocol failed, expected String, but encountered Number"
      )
    ).foreach((key, value, expected) => assertEquals(words(key, value), expected))
    // null is absent, and a text is taken
    List("CheckpointsFile", "DiffusionMode", "Protocol").foreach(key =>
      assert(read(Release12_0)(key -> Json.Null).isRight, key)
    )
    // the builds before it are as they were
    earlier.foreach(build =>
      read(build)("CheckpointsFile" -> Json.False).leftMap(_.problem) match
        case Left(ConfigProblem.JsonField(_, "CheckpointsFile", _)) => ()
        case other => fail(s"${build.name}: $other")
    )
  }

  test("the submission window is checked with the second logic, in the reference's order") {
    import TxConfigurationError.*
    def of(keys: (String, Int)*) =
      settings(Release12_0)(
        ("TxSubmissionLogicVersion" -> Json.fromString("TxSubmissionLogicV2")) ::
          keys.toList.map(_.map(Json.fromInt))*
      ).network.txSubmission.checked
    val (window, request) = ("TxSubmissionMaxUnacknowledgedTxIds", "TxSubmissionMaxTxIdsToRequest")
    assertEquals(of(), Right(()))
    // 4 + 44 * 1489 = 65520 and 4 + 44 * 1490 = 65564, against 65535
    assertEquals(of(window -> 1489), Right(()))
    assertEquals(of(window -> 1490), Left(NumUnacknowledgedTxIdsTooLarge(1490)))
    assertEquals(of(window -> 0), Left(NumUnacknowledgedTxIdsTooSmall(0)))
    // 65540 * 65531 = 4294901740 and 65540 * 65532 = 4294967280, against 4294967295
    assertEquals(of(request -> 65532), Right(()))
    assertEquals(of(request -> 65533), Left(MaxNumTxIdsToRequestTooLarge(65533)))
    assertEquals(of(request -> 0), Left(MaxNumTxIdsToRequestTooSmall(0)))
    assertEquals(of(window -> 0, request -> 0), Left(NumUnacknowledgedTxIdsTooSmall(0)))
    assertEquals(
      NumUnacknowledgedTxIdsTooLarge(1490).message,
      "NumUnacknowledgedTxIdsTooLarge (NumTxIdsToAck 1490)"
    )
    // the first logic takes a window of its own
    assertEquals(
      settings(Release12_0)(window -> Json.fromInt(0)).network.txSubmission,
      TxSubmissionLogic.V1
    )
  }

  private val directory = FunFixture[Path](
    setup = _ => Files.createTempDirectory("scarab-12-settings"),
    teardown = dir =>
      Files.list(dir).toArray.toList.foreach { case file: Path => Files.delete(file) }
      Files.delete(dir)
  )

  directory.test("a node does not start with a window past the bound under 12.0") { dir =>
    val genesis = Path.of("fixtures", "dijkstra-devnet-w49", "genesis")
    Files.list(genesis).toArray.toList.foreach { case file: Path =>
      if Files.isRegularFile(file) then Files.copy(file, dir.resolve(file.getFileName))
    }
    val shipped = parser
      .parse(Files.readString(genesis.resolve("config.json")))
      .fold(e => fail(e.message), identity)
    val stated = Json.obj(
      "ExperimentalHardForksEnabled" -> Json.True,
      "TxSubmissionLogicVersion" -> Json.fromString("TxSubmissionLogicV2"),
      "TxSubmissionMaxUnacknowledgedTxIds" -> Json.fromInt(2000)
    )
    Files.writeString(dir.resolve("config.json"), shipped.deepMerge(stated).noSpaces)
    def start(build: ReferenceBuild) =
      List(
        follow("--genesis-dir", dir.toString),
        follow("--config", dir.resolve("config.json").toString)
      ).map(options => Main.nodeSetup(options.copy(referenceBuild = build)).leftMap(_.problem).void)
    val refused =
      Left(ConfigProblem.Ancillary(TxConfigurationError.NumUnacknowledgedTxIdsTooLarge(2000)))
    assertEquals(start(Release12_0), List(refused, refused))
    assertEquals(start(Leios), List(Right(()), Right(())))
  }
