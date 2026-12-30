// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import cats.data.NonEmptyList
import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Using
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigNumberField, ConfigProblem}
import xyz.kd5ujc.scarab.network.{ChainSyncRuntime, DiffTime, ProtocolDeadline}
import xyz.kd5ujc.scarab.network.selection.ConsensusMode
import xyz.kd5ujc.scarab.node.log.{EventKind, NodeEvent, Render, Traced}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The two dialects of a node configuration: the flat one, every key at the top level, and the
  * cardano-config envelope, every setting nested under `Configuration`. Under 11.2 and 12.0 a
  * `--config` envelope is resolved with the build's cardano-config; elsewhere an envelope is
  * refused wherever the reference's dialect test (`classifyConfigurationFile`) applies, never read
  * as an empty configuration. The keys of a genesis directory's configuration that the node does
  * not read are reported.
  */
class ConfigDialectSuite extends FunSuite:
  private val preview = Path.of("fixtures", "preview", "genesis")
  private def text(file: String) = Files.readString(preview.resolve(file))
  private val flat = parser.parse(text("config.json")).fold(e => fail(e.message), identity)
  private def withKey(key: String, value: Json) = flat.deepMerge(Json.obj(key -> value)).noSpaces

  /** cardano-node 90bc1cd9 (11.2.1) `configuration/cardano/mainnet-config.json`, the file the
    * release ships, with its `HermodTracing.TraceOptions` cut to the root entry.
    */
  private val envelope =
    """{
      |  "$schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v2/schemas/config.schema.json",
      |  "Configuration": {
      |    "Consensus": { "ConsensusMode": "GenesisMode" },
      |    "HermodTracing": {
      |      "TraceOptionForwarder": { "maxReconnectDelay": 30, "queueSize": 128 },
      |      "TraceOptionMetricsPrefix": "cardano.node.metrics.",
      |      "TraceOptionResourceFrequency": 1000,
      |      "TraceOptions": {
      |        "": {
      |          "backends": ["EKGBackend", "Forwarder", "PrometheusSimple suffix 127.0.0.1 12798", "Stdout HumanFormatColoured"],
      |          "detail": "DNormal",
      |          "severity": "Notice"
      |        }
      |      }
      |    },
      |    "Protocol": {
      |      "AlonzoGenesisFile": "mainnet-alonzo-genesis.json",
      |      "AlonzoGenesisHash": "7e94a15f55d1e82d10f09203fa1d40f8eede58fd8066542cf6566008068ed874",
      |      "ByronGenesisFile": "mainnet-byron-genesis.json",
      |      "ByronGenesisHash": "5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb",
      |      "CheckpointsFile": "mainnet-checkpoints.json",
      |      "CheckpointsFileHash": "3e6dee5bae7acc6d870187e72674b37c929be8c66e62a552cf6a876b1af31ade",
      |      "ConwayGenesisFile": "mainnet-conway-genesis.json",
      |      "ConwayGenesisHash": "15a199f895e461ec0ffc6dd4e4028af28a492ab4e806d39cb674c88f7643ef62",
      |      "RequiresNetworkMagic": "RequiresNoMagic",
      |      "ShelleyGenesisFile": "mainnet-shelley-genesis.json",
      |      "ShelleyGenesisHash": "1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81"
      |    },
      |    "Storage": {
      |      "LedgerDB": {
      |        "Backend": "V2InMemory",
      |        "QueryBatchSize": 100000,
      |        "Snapshots": { "Interval": 86400, "MaxDelay": 3600, "MinDelay": 300, "NumOfDiskSnapshots": 2, "Offset": 0 }
      |      }
      |    }
      |  },
      |  "MinNodeVersion": "11.2.0",
      |  "Version": 2
      |}""".stripMargin

  private val refused: Either[ConfigProblem, Unit] = Left(ConfigProblem.CardanoConfigEnvelope)
  private def problem[A](result: Either[ConfigError, A]) = result.left.map(_.problem).map(_ => ())

  /** A genesis directory of the preview genesis files, deleted with what the test wrote in it. */
  private val genesisDir = FunFixture[Path](
    _ =>
      val dir = Files.createTempDirectory("config-dialect")
      List(
        "byron-genesis.json",
        "shelley-genesis.json",
        "alonzo-genesis.json",
        "conway-genesis.json"
      )
        .foreach(name => Files.copy(preview.resolve(name), dir.resolve(name)))
      dir
    ,
    dir => Using.resource(Files.walk(dir))(_.iterator.asScala.toList).reverse.foreach(Files.delete)
  )

  /** The directory's `config.json`, written as `config`. */
  private def configured(dir: Path, config: String): Path =
    Files.writeString(dir.resolve("config.json"), config)

  genesisDir.test(
    "a genesis directory refuses the 11.2.1 envelope under every build, never reads it empty"
  ) { dir =>
    configured(dir, envelope)
    ReferenceBuild.values.foreach { build =>
      assertEquals(problem(NodeSetup.fromDirectory(build)(dir)), refused, build.name)
      assertEquals(
        problem(NodeConfig.parse(build)(envelope)),
        refused,
        s"${build.name}: the genesis directory's reading"
      )
    }
    val options = Main
      .parse(List("follow", "--genesis-dir", dir.toString, "--peer", "127.0.0.1:9"))
      .fold(e => fail(e.message), identity)
    assertEquals(problem(Main.nodeSetup(options)), refused, "--genesis-dir")
    assertEquals(problem(Main.configured(options)), refused, "--genesis-dir, completed")
  }

  genesisDir.test(
    "with --config the 11.2 build resolves the envelope, the Leios build refuses it, 11.1 reads it flat"
  ) { dir =>
    val file = configured(dir, envelope)
    // cardano-node 11.1.3 reads every file flat and stops at the first required key it misses
    assertEquals(
      problem(NodeSetup.readConfig(ReferenceBuild.Release11_1)(file)),
      Left(ConfigProblem.MissingField("configuration", "ByronGenesisFile (or GenesisFile)")),
      "11.1"
    )
    // 11.2.4 tells the envelope by its Configuration key and resolves it with cardano-config, as a
    // relay with every setting from the file
    NodeSetup.readConfigFile(ReferenceBuild.Release11_2)(
      file,
      cardanoconfig.Resolve.CommandLine.empty
    ) match
      case Right(NodeSetup.ConfigRead.Enveloped(resolved)) =>
        assertEquals(resolved.config.settings.consensusMode, ConsensusMode.GenesisMode)
        assertEquals(
          resolved.config.files,
          GenesisFiles(
            "mainnet-byron-genesis.json",
            "mainnet-shelley-genesis.json",
            "mainnet-alonzo-genesis.json",
            "mainnet-conway-genesis.json",
            None,
            Some("mainnet-checkpoints.json")
          )
        )
        assertEquals(
          resolved.report.headOption,
          Some(
            "cardano-config: resolved the configuration (the node's own parser was not run: this " +
              "is a cardano-config envelope configuration, which it cannot read)"
          )
        )
      case other => fail(s"11.2: $other")
    // the Leios build's cardano-config is another (#1002): it tells the envelope apart and refuses it
    assertEquals(problem(NodeSetup.readConfig(ReferenceBuild.Leios)(file)), refused, "Leios")
    assertEquals(
      problem(NodeSetup.fromConfigFile(ReferenceBuild.Leios)(file)),
      refused,
      "Leios: the setup"
    )
    val options = Main
      .parse(
        List(
          "follow",
          "--config",
          file.toString,
          "--peer",
          "127.0.0.1:9",
          "--reference-build",
          ReferenceBuild.Leios.name
        )
      )
      .fold(e => fail(e.message), identity)
    assertEquals(problem(Main.nodeSetup(options)), refused, "--config, Leios build")
  }

  /** cardano-node 12.0.0's `configuration/cardano/mainnet-config.json` (d9ee5c7a), an envelope of
    * format 5, as the 12.0.0 corpus of `config migrate` holds it.
    */
  private def shipped12: String =
    Files
      .readAllLines(Path.of("fixtures", "reference", "cardano-config-migrate-12.0", "cases.jsonl"))
      .asScala
      .toList
      .flatMap(parser.parse(_).toOption)
      .find(_.hcursor.get[String]("name").contains("node/mainnet-config"))
      .flatMap(_.hcursor.downField("input").focus)
      .fold(fail("no node/mainnet-config"))(_.noSpaces)

  /** What the envelope reader refused `config` with under `build`, if it did. */
  private def envelopeRefusal(build: ReferenceBuild, file: Path) =
    NodeSetup.readConfig(build)(file).left.map(_.problem) match
      case Left(ConfigProblem.Ancillary(e: cardanoconfig.Envelope.EnvelopeError)) => Some(e)
      case _                                                                      => None

  genesisDir.test("12.0's envelope loads under 12.0 alone, with the Dijkstra genesis it requires") {
    dir =>
      import cardanoconfig.{
        ConfigFile,
        ConfigFormat,
        Envelope,
        GenesisKeys,
        Reason,
        Sections,
        Section
      }
      val file = configured(dir, shipped12)
      val read = NodeSetup
        .readConfig(ReferenceBuild.Release12_0)(file)
        .fold(e => fail(e.message), identity)
      assertEquals(read.files.dijkstra, Some("mainnet-dijkstra-genesis.json"))
      assert(read.hashes.dijkstra.isDefined)
      assertEquals(read.settings.consensusMode, ConsensusMode.GenesisMode)
      envelopeRefusal(ReferenceBuild.Release11_2, file) match
        case Some(
              Envelope.EnvelopeError.Reader(
                ConfigFile.ConfigFileError.UnsupportedVersion(_, 5L, ConfigFormat.V2)
              )
            ) =>
          ()
        case other => fail(s"11.2: $other")
      assertEquals(problem(NodeSetup.readConfig(ReferenceBuild.Leios)(file)), refused, "Leios")
      assertEquals(
        problem(NodeSetup.readConfig(ReferenceBuild.Release11_1)(file)),
        Left(ConfigProblem.MissingField("configuration", "ByronGenesisFile (or GenesisFile)")),
        "11.1"
      )
      // 11.2's file, of format 2, is migrated, and names no Dijkstra genesis
      envelopeRefusal(ReferenceBuild.Release12_0, configured(dir, envelope)) match
        case Some(
              Envelope.EnvelopeError.InSection(
                Sections.SectionFailure(
                  Section.Protocol,
                  cardanoconfig.Failure(_, Reason.KeyNotFound(key))
                )
              )
            ) =>
          assertEquals(key.text.asString, GenesisKeys.Dijkstra.file)
        case other => fail(s"12.0 of format 2: $other")
  }

  genesisDir.test("12.0 takes PreparedForging and the announcement age limits from the envelope") {
    dir =>
      val document = parser.parse(shipped12).fold(e => fail(e.message), identity)
      def leios(configuration: Json) =
        NodeSetup.readConfig(ReferenceBuild.Release12_0)(
          configured(dir, document.deepMerge(Json.obj("Configuration" -> configuration)).noSpaces)
        )
      def limits(send: Int, receive: Int) = Json.obj(
        "Consensus" -> Json.obj("PreparedForging" -> Json.False),
        "Leios" -> Json.obj(
          "AnnouncementAgeLimits" -> Json
            .obj("Send" -> Json.fromInt(send), "Receive" -> Json.fromInt(receive))
        )
      )
      val stated = leios(limits(60, 120)).fold(e => fail(e.message), _.settings.leios)
      assertEquals(stated.preparedForging, forge.PreparationLeadSlots.NoPreparation)
      assertEquals(stated.announcementAges.send, DiffTime.of(60.seconds))
      assertEquals(stated.announcementAges.receive, DiffTime.of(120.seconds))
      val absent = leios(Json.obj()).fold(e => fail(e.message), _.settings.leios)
      assertEquals(absent, LeiosSettings())
      assert(leios(limits(60, 60)).isLeft)
  }

  genesisDir.test("12.0 takes its network settings from the envelope") { dir =>
    val document = parser.parse(shipped12).fold(e => fail(e.message), identity)
    def network(settings: Json) =
      NodeSetup
        .readConfig(ReferenceBuild.Release12_0)(
          configured(
            dir,
            document
              .deepMerge(Json.obj("Configuration" -> Json.obj("Network" -> settings)))
              .noSpaces
          )
        )
        .fold(e => fail(e.message), _.settings)
    def logic(window: Int) =
      Json.obj("V2" -> Json.obj("MaxUnacknowledgedTxIds" -> Json.fromInt(window)))
    val stated = network(
      Json.obj(
        "ProtocolIdleTimeout" -> Json.fromInt(17),
        "EgressPollInterval" -> Json.fromBigDecimal(0.1),
        "TimeWaitTimeout" -> Json.fromInt(7),
        "ChainSyncIdleTimeout" -> Json.fromInt(0),
        "TxSubmissionInitDelay" -> Json.fromInt(9),
        "ResponderCoreAffinityPolicy" -> Json.fromString("ResponderCoreAffinity"),
        "TxSubmissionLogic" -> logic(1490)
      )
    )
    assertEquals(stated.network.timeWait, 7.seconds)
    assertEquals(stated.network.chainSyncIdle, ProtocolDeadline.Unbounded)
    assertEquals(stated.network.txSubmissionInitDelay, DiffTime.of(9.seconds))
    // what the node has no use for is said
    assertEquals(stated.leios.configured, Set("ResponderCoreAffinityPolicy", "TxSubmissionLogic"))
    List("ResponderCoreAffinityPolicy", "TxSubmissionLogic").foreach(field =>
      assert(stated.unsupported.contains(s"$field: recognised but unused"), stated.unsupported)
    )
    assertEquals(
      network(Json.obj("ChainSyncIdleTimeout" -> Json.fromInt(8))).network.chainSyncIdle,
      ProtocolDeadline.After(8.seconds)
    )
    assertEquals(stated.leios.egressPollInterval, 100.millis)
    assertEquals(
      network(Json.obj("EgressPollInterval" -> Json.fromInt(3))).leios.egressPollInterval,
      200.millis
    )
    assertEquals(stated.protocolIdleTimeout, 17.seconds)
    assertEquals(
      stated.network.txSubmission.checked,
      Left(TxConfigurationError.NumUnacknowledgedTxIdsTooLarge(1490))
    )
    val absent = network(Json.obj())
    assertEquals(absent.protocolIdleTimeout, 5.seconds)
    assertEquals(absent.leios.egressPollInterval, Duration.Zero)
    assertEquals(absent.network.txSubmission, TxSubmissionLogic.V1)
    assertEquals(absent.network.timeWait, 60.seconds)
    assertEquals(absent.network.chainSyncIdle, ChainSyncRuntime.DefaultIdle)
    assertEquals(absent.network.txSubmissionInitDelay, DiffTime.of(60.seconds))
    assertEquals(absent.leios.configured, Set.empty)
  }

  genesisDir.test("11.2 takes its network settings from the envelope of format 2") { dir =>
    val document = parser.parse(envelope).fold(e => fail(e.message), identity)
    def network(settings: Json) =
      NodeSetup
        .readConfig(ReferenceBuild.Release11_2)(
          configured(
            dir,
            document
              .deepMerge(Json.obj("Configuration" -> Json.obj("Network" -> settings)))
              .noSpaces
          )
        )
        .map(_.settings)
    def read(settings: Json) = network(settings).fold(e => fail(e.message), identity)
    val stated = read(
      Json.obj(
        "ProtocolIdleTimeout" -> Json.fromInt(17),
        "EgressPollInterval" -> Json.fromBigDecimal(0.1),
        "TimeWaitTimeout" -> Json.fromInt(7),
        "ChainSyncIdleTimeout" -> Json.fromInt(0),
        "TxSubmissionInitDelay" -> Json.fromInt(9),
        "ResponderCoreAffinityPolicy" -> Json.fromString("ResponderCoreAffinity"),
        "TxSubmissionLogicVersion" -> Json.fromString("TxSubmissionLogicV2")
      )
    )
    assertEquals(stated.protocolIdleTimeout, 17.seconds)
    assertEquals(stated.network.timeWait, 7.seconds)
    assertEquals(stated.network.chainSyncIdle, ProtocolDeadline.Unbounded)
    assertEquals(stated.network.txSubmissionInitDelay, DiffTime.of(9.seconds))
    assertEquals(stated.leios.egressPollInterval, 100.millis)
    // the second logic is not run and its window is no setting, so it stops no start
    assertEquals(stated.network.txSubmission.checked, Right(()))
    List("ResponderCoreAffinityPolicy", "TxSubmissionLogicVersion").foreach(field =>
      assert(stated.unsupported.contains(s"$field: recognised but unused"), stated.unsupported)
    )
    List("ResponderCoreAffinityPolicy", "TxSubmissionLogicVersion").foreach(field =>
      assert(network(Json.obj(field -> Json.fromString("other"))).isLeft, field)
    )
    val absent = read(Json.obj())
    assertEquals(absent.leios.egressPollInterval, Duration.Zero)
    assertEquals(absent.protocolIdleTimeout, 5.seconds)
    assertEquals(absent.network.timeWait, 60.seconds)
    assertEquals(absent.network.chainSyncIdle, ChainSyncRuntime.DefaultIdle)
    assertEquals(absent.network.txSubmissionInitDelay, DiffTime.of(60.seconds))
    assertEquals(absent.leios.configured, Set.empty)
  }

  /** `document` with a member before the one of the same key that `key` names. */
  private def repeated(document: String, key: String, first: String): String =
    val at = document.indexOf(s""""$key":""")
    assert(at >= 0, key)
    document.take(at) + s""""$key":$first,""" + document.drop(at)

  // Data.Yaml's `parseM` inserts each member over the one before it (yaml 0.11.11.2)
  genesisDir.test("of a repeated key of an envelope 12.0 takes the last, at any depth") { dir =>
    val stated = parser
      .parse(shipped12)
      .fold(e => fail(e.message), identity)
      .deepMerge(
        Json.obj(
          "Configuration" -> Json.obj(
            "Network" -> Json.obj(
              "PeerSharing" -> Json.False,
              "ProtocolIdleTimeout" -> Json.fromInt(17)
            )
          )
        )
      )
      .noSpaces
    def settings(document: String) =
      NodeSetup
        .readConfig(ReferenceBuild.Release12_0)(configured(dir, document))
        .fold(e => fail(e.message), _.settings)
    val once = settings(stated)
    assertEquals((once.peerSharing, once.protocolIdleTimeout), (Some(false), 17.seconds))
    List(
      "PeerSharing" -> "true",
      "ProtocolIdleTimeout" -> "\"none\"",
      "Network" -> """{"PeerSharing":true}""",
      "Configuration" -> "{}"
    ).foreach((key, first) => assertEquals(settings(repeated(stated, key, first)), once, key))
  }

  // what `cardano-node config resolve` of cardano-node 11.2.4 printed of a document with each of
  // these repetitions (#1002)
  genesisDir.test("of a repeated key of an envelope 11.2 takes the last, at any depth") { dir =>
    def settings(document: String) =
      NodeSetup
        .readConfig(ReferenceBuild.Release11_2)(configured(dir, document))
        .fold(e => fail(e.message), _.settings)
    val stated = parser
      .parse(envelope)
      .fold(e => fail(e.message), identity)
      .deepMerge(
        Json.obj(
          "Configuration" -> Json.obj(
            "Consensus" -> Json.obj("ConsensusMode" -> Json.fromString("PraosMode")),
            "Network" -> Json.obj("TimeWaitTimeout" -> Json.fromInt(9))
          )
        )
      )
      .noSpaces
    assertEquals(
      settings(repeated(stated, "ConsensusMode", "\"GenesisMode\"")).consensusMode,
      ConsensusMode.PraosMode
    )
    // a repeated object is not merged with the one before it: its idle timeout is the default's
    val network = settings(repeated(stated, "Network", """{"ProtocolIdleTimeout":17}"""))
    assertEquals(network.network.timeWait, 9.seconds)
    assertEquals(network.protocolIdleTimeout, 5.seconds)
  }

  genesisDir.test("12.0 says that it does not use the Peras an envelope turns on") { dir =>
    val document = parser.parse(shipped12).fold(e => fail(e.message), identity)
    def unused(peras: Json) =
      NodeSetup
        .readConfig(ReferenceBuild.Release12_0)(
          configured(
            dir,
            document.deepMerge(Json.obj("Configuration" -> Json.obj("Peras" -> peras))).noSpaces
          )
        )
        .fold(e => fail(e.message), _.settings.unsupported.filter(_.startsWith("Peras")))
    assertEquals(
      unused(Json.obj("PerasEnabled" -> Json.True)),
      List("PerasEnabled: recognised but unused")
    )
    assertEquals(unused(Json.obj("PerasEnabled" -> Json.False)), Nil)
    assertEquals(unused(Json.obj()), Nil)
  }

  genesisDir.test(
    "under 11.2 an envelope is resolved against the command line's database, socket and role"
  ) { dir =>
    val file = configured(dir, envelope)
    def settings(flags: String*) =
      val options = Main
        .parse(
          List(
            "run",
            "--config",
            file.toString,
            "--reference-build",
            ReferenceBuild.Release11_2.name
          )
            ++ flags
        )
        .fold(e => fail(e.message), identity)
      NodeSetup
        .readConfigFile(ReferenceBuild.Release11_2)(file, Main.configCommandLine(options))
        .fold(e => fail(e.message), _.config.settings)
    val overridden = settings(
      "--database-path",
      "/var/override-db",
      "--socket-path",
      "/run/override.socket",
      "--start-as-non-producing-node"
    )
    assertEquals(overridden.databasePath, Some("/var/override-db"))
    assertEquals(overridden.socketPath, Some("/run/override.socket"))
    assertEquals(overridden.startAsNonProducingNode, Some(true))
    // the role picks the defaults: a relay's PeerSharing is on, a block producer's off
    // (cardano-config's defaults/config.relay.json and config.blockproducer.json)
    assertEquals(settings().peerSharing, Some(true), "no credentials: a relay")
    val producer = settings(
      "--shelley-kes-key",
      "kes.skey",
      "--shelley-vrf-key",
      "vrf.skey",
      "--shelley-operational-certificate",
      "opcert.cert"
    )
    assertEquals(producer.peerSharing, Some(false), "forging credentials: a block producer")
  }

  genesisDir.test(
    "under 11.2 an envelope's gRPC server takes the socket the envelope resolves to; a flat file's needs the flag"
  ) { dir =>
    val grpc = parser
      .parse(envelope)
      .fold(e => fail(e.message), identity)
      .deepMerge(
        Json.obj(
          "Configuration" -> Json.obj(
            "LocalConnections" -> Json.obj(
              "EnableGrpc" -> Json.True,
              "SocketPath" -> Json.fromString("node.socket")
            )
          )
        )
      )
    val file = configured(dir, grpc.noSpaces)
    // the files the envelope names, from the mainnet fixtures, for the start to read them
    val mainnet = Path.of("fixtures", "mainnet", "genesis")
    List("byron", "shelley", "alonzo", "conway").foreach(era =>
      Files.copy(mainnet.resolve(s"$era-genesis.json"), dir.resolve(s"mainnet-$era-genesis.json"))
    )
    Files.copy(mainnet.resolve("checkpoints.json"), dir.resolve("mainnet-checkpoints.json"))
    val options = Main
      .parse(
        List("run", "--config", file.toString, "--reference-build", ReferenceBuild.Release11_2.name)
      )
      .fold(e => fail(e.message), identity)
    val read = NodeSetup
      .readConfigFile(ReferenceBuild.Release11_2)(file, Main.configCommandLine(options))
      .fold(e => fail(e.message), identity)
    assertEquals(read.config.settings.rpc, RpcSettings.Enabled)
    // the start admits it without --socket-path, as 11.2.4 does
    assertEquals(problem(Main.nodeSetup(options)), Right(()))
    assertEquals(read.rpcSocket(None), Some("node.socket"))
    assertEquals(NodeSetup.ConfigRead.Flat(read.config).rpcSocket(None), None)
    assertEquals(
      NodeSetup.ConfigRead.Flat(read.config).rpcSocket(Some("cli.socket")),
      Some("cli.socket")
    )
  }

  test(
    "the dialect is told by the Configuration key, whatever its value, as the reference tells it"
  ) {
    List(Json.Null, Json.fromString("flat"), Json.obj(), Json.arr()).foreach { value =>
      val marked = withKey("Configuration", value)
      ReferenceBuild.values.foreach { build =>
        assertEquals(problem(NodeConfig.parse(build)(marked)), refused, s"${build.name}: $value")
      }
      List(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach { build =>
        assertEquals(
          problem(NodeConfig.parse(build)(marked, strict = true)),
          refused,
          s"${build.name}, strict: $value"
        )
      }
      // a flat file with the key beside it is what cardano-node 11.1.3 reads: the key is not one of
      // its keys
      val hybrid = NodeConfig
        .parse(ReferenceBuild.Release11_1)(marked, strict = true)
        .fold(e => fail(e.message), identity)
      assertEquals(
        hybrid.copy(ignoredKeys = Nil),
        NodeConfig
          .parse(ReferenceBuild.Release11_1)(flat.noSpaces, strict = true)
          .fold(e => fail(e.message), identity)
          .copy(ignoredKeys = Nil),
        s"11.1, strict: $value"
      )
      assert(hybrid.ignoredKeys.contains("Configuration"), hybrid.ignoredKeys)
    }
    // the key's name is matched exactly
    val lower = withKey("configuration", Json.obj())
    ReferenceBuild.values.foreach { build =>
      assertEquals(problem(NodeConfig.parse(build)(lower)), Right(()), build.name)
    }
  }

  test("the flat dialect still reads: the public files and every fixture configuration") {
    val strict = NodeConfig
      .parse(ReferenceBuild.Default)(text("config.json"), strict = true)
      .fold(e => fail(e.message), identity)
    val lenient = NodeConfig
      .parse(ReferenceBuild.Default)(text("config.json"))
      .fold(e => fail(e.message), identity)
    assertEquals(strict.settings.consensusMode, ConsensusMode.GenesisMode)
    assertEquals(lenient, strict)
    val setup = NodeSetup.fromDirectory(ReferenceBuild.Default)(preview)
    assertEquals(setup.map(_.config.hashes), Right(strict.hashes))
    List(
      "fixtures/mainnet/genesis/config.json",
      "fixtures/preprod/genesis/config.json",
      "fixtures/dijkstra-devnet/genesis/config.json",
      "fixtures/leios/testnet/config/config.json",
      "fixtures/leios/state/genesis/config.json",
      "fixtures/eras/genesis/configuration.yaml",
      "fixtures/chain-dep/genesis/configuration.yaml",
      "fixtures/devnet/lsq/genesis/configuration.yaml"
    ).foreach { file =>
      ReferenceBuild.values.foreach { build =>
        assert(
          NodeConfig.parse(build)(Files.readString(Path.of(file))).isRight,
          s"$file, ${build.name}"
        )
      }
    }
  }

  test("a genesis directory's keys the node does not read are reported, in order; --config's not") {
    val unread = NonEmptyList.of(
      "MinNodeVersion",
      "TraceOptionForwarder",
      "TraceOptionMetricsPrefix",
      "TraceOptionResourceFrequency",
      "TraceOptions"
    )
    List(false, true).foreach { strict =>
      assertEquals(
        NodeConfig.parse(ReferenceBuild.Default)(text("config.json"), strict).map(_.ignoredKeys),
        Right(unread.toList),
        s"strict: $strict"
      )
    }
    def reported(arguments: List[String]) =
      val options = Main
        .parse("follow" :: arguments ++ List("--peer", "127.0.0.1:9"))
        .fold(e => fail(e.message), identity)
      Main.nodeSetup(options).map(Main.ignoredKeysReported(options, _))
    assertEquals(reported(List("--genesis-dir", preview.toString)), Right(Some(unread)))
    assertEquals(reported(List("--config", preview.resolve("config.json").toString)), Right(None))
    assertEquals(
      reported(
        List("--config", preview.resolve("config.json").toString, "--genesis-dir", preview.toString)
      ),
      Right(None),
      "--genesis-dir beside --config is where the genesis files are looked up"
    )
    // a misspelt key is reported and not read
    val misspelt = NodeConfig
      .parse(ReferenceBuild.Default)(withKey("ConsensusMod", Json.fromString("PraosMode")))
      .fold(e => fail(e.message), identity)
    assert(misspelt.ignoredKeys.contains("ConsensusMod"), misspelt.ignoredKeys)
    assertEquals(misspelt.settings.consensusMode, ConsensusMode.GenesisMode)
    // a key the node does not read is not read, whatever its value
    val anyValue =
      NodeConfig.parse(ReferenceBuild.Default)(withKey("ChainSyncIdleTimeout", Json.arr()))
    assertEquals(anyValue.map(_.ignoredKeys.contains("ChainSyncIdleTimeout")), Right(true))
    // in the file's order
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Default)("""{"Zeta": 1, "Protocol": "Cardano", "Alpha": {}}""")
        .map(_.ignoredKeys),
      Right(List("Zeta", "Alpha"))
    )
    assertEquals(NodeConfig.parse(ReferenceBuild.Default)("{}").map(_.ignoredKeys), Right(Nil))
    // the start-up warning names them
    val line = summon[Traced[NodeEvent]].line(
      NodeEvent.ConfigKeysIgnored(NonEmptyList.of("MinNodeVersion", "TraceOptions"))
    )
    assertEquals(line.kind, EventKind.ConfigKeysIgnored)
    assertEquals(
      Render.json(line, java.time.Instant.EPOCH),
      """{"event":"configKeysIgnored","at":"1970-01-01T00:00:00Z","keys":["MinNodeVersion","TraceOptions"]}"""
    )
  }

  test("only a declared key can be read: an undeclared one does not compile") {
    assert(
      compileErrors(
        """(f: ConfigFields[NodeConfig.TopLevelKey]) => f.value("MaxOutboundConnections")"""
      ).isEmpty
    )
    assert(
      compileErrors(
        """(f: ConfigFields[NodeConfig.TopLevelKey]) => f.value("TraceOptions")"""
      ).nonEmpty,
      "a key the parser does not declare is not readable"
    )
    assert(
      compileErrors(
        """(f: ConfigFields[NodeConfig.TopLevelKey], key: String) => f.value(key)"""
      ).nonEmpty,
      "nor is a key computed at run time"
    )
  }

  test("every declared key is read: a value no reader takes is refused") {
    val enabled = flat
      .deepMerge(
        Json.obj(
          "ExperimentalHardForksEnabled" -> Json.True,
          "DijkstraGenesisFile" -> Json.fromString("dijkstra-genesis.json")
        )
      )
    assert(NodeConfig.parse(ReferenceBuild.Default)(enabled.noSpaces).isRight)
    NodeConfig.topLevelKeys(ReferenceBuild.Default).toList.sorted.foreach { key =>
      val wrong = enabled.deepMerge(Json.obj(key -> Json.arr())).noSpaces
      // Test the parser that actually owns this key. The Leios build added prepared forging
      // and removed the old backend selector; the release parser still owns the latter.
      val build =
        if Set("PreparedForging", "LeiosAnnouncementAgeLimits")(key) then ReferenceBuild.Leios
        else if key.startsWith("RpcListen") || key.startsWith("RpcTls") then
          ReferenceBuild.Release11_2
        else if NodeConfig.ReadBy12(key) then ReferenceBuild.Release12_0
        else ReferenceBuild.Default
      assert(
        NodeConfig.parse(build)(wrong) match {
          case Left(
                ConfigError(
                  ConfigProblem.Ancillary(
                    xyz.kd5ujc.scarab.node.ConfigFieldError.NotDouble(_, _, _)
                  )
                )
              ) | Left(
                ConfigError(
                  ConfigProblem.Ancillary(
                    xyz.kd5ujc.scarab.node.ConfigFieldError.Number(_, _, _) |
                    xyz.kd5ujc.scarab.node.ConfigFieldError
                      .LogicVersion(_, LogicVersionError.NotText(_)) |
                    xyz.kd5ujc.scarab.node.ConfigFieldError
                      .CoreAffinity(_, _, CoreAffinityError.NotText(_))
                  )
                )
              ) | Left(
                ConfigError(
                  ConfigProblem
                    .ConfigNumber(_, xyz.kd5ujc.scarab.ledger.json.NumberError.TypeMismatch(_))
                )
              ) | Left(ConfigError(ConfigProblem.ExpectedObject(_, _))) |
              Left(ConfigError(ConfigProblem.JsonField(_, _, _))) | Left(
                ConfigError(
                  ConfigProblem.Ancillary(
                    RpcConfigError.AddressNotText(_) | RpcConfigError.ChainWithoutTls
                  )
                )
              ) | Left(ConfigError(ConfigProblem.MempoolCapacity(_))) =>
            true
          case _ => false
        },
        key
      )
    }
  }

  test("the keys a build reads and does not use are said, those it does not read are listed") {
    // the Leios build polls, so `EgressPollInterval` is its key too
    val keys: List[String] = LeiosSettings.Unused12.filter(NodeConfig.ReadBy12)
    val of11_2: List[String] = LeiosSettings.Unused11_2
    assertEquals(
      of11_2,
      List("TxSubmissionLogicVersion", "ResponderCoreAffinityPolicy", "ForkPolicy")
    )
    val stated = flat.deepMerge(
      Json.obj(
        "PerasEnabled" -> Json.True,
        "TxSubmissionLogicVersion" -> Json.fromString("TxSubmissionLogicV2"),
        "TxSubmissionMaxUnacknowledgedTxIds" -> Json.fromInt(10),
        "TxSubmissionMaxTxIdsToRequest" -> Json.fromInt(65535),
        "ResponderCoreAffinityPolicy" -> Json.fromString("ResponderCoreAffinity"),
        "ForkPolicy" -> Json.fromString("NoResponderCoreAffinity"),
        "DijkstraGenesisFile" -> Json.fromString("dijkstra-genesis.json")
      )
    )
    def read(build: ReferenceBuild, config: Json) =
      NodeConfig.parse(build)(config.noSpaces, strict = true)
    ReferenceBuild.values.foreach { build =>
      val config = read(build, stated).fold(e => fail(e.message), identity)
      val used = config.settings.unsupported
      build match
        case ReferenceBuild.Release12_0 =>
          assertEquals(config.ignoredKeys.filter(keys.contains), Nil)
          assert(keys.forall(key => used.exists(_.startsWith(key))), used)
        case ReferenceBuild.Release11_2 =>
          assertEquals(
            config.ignoredKeys.filter(keys.contains).toSet,
            keys.toSet -- of11_2,
            build.name
          )
          assertEquals(keys.filter(key => used.exists(_.startsWith(key))), of11_2)
        case ReferenceBuild.Release11_1 | ReferenceBuild.Leios =>
          assertEquals(config.ignoredKeys.filter(keys.contains).toSet, keys.toSet, build.name)
          assert(!keys.exists(key => used.exists(_.startsWith(key))), used)
    }
    // a `Word16`
    val past = stated.deepMerge(Json.obj("TxSubmissionMaxTxIdsToRequest" -> Json.fromInt(65536)))
    assert(read(ReferenceBuild.Release12_0, past).isLeft)
    List(ReferenceBuild.Leios, ReferenceBuild.Release11_2).foreach(build =>
      assert(read(build, past).isRight, build.name)
    )
  }

  test("a hard-fork trigger is read by the key its number field names") {
    NodeConfig.HardForks.foreach { (era, epoch, version) =>
      assertEquals[String, String](ConfigNumberField.HardForkAtEpoch(era).key, epoch)
      assertEquals[String, String](ConfigNumberField.HardForkAtVersion(era).key, version)
    }
    assert(NodeConfig.TopLevelKeys(ConfigNumberField.DijkstraHardForkAtEpoch.key))
    assert(NodeConfig.TopLevelKeys(ConfigNumberField.DijkstraHardForkAtVersion.key))
  }

  test("the node's own key MaxOutboundConnections is read in a genesis directory, not ignored") {
    val config = NodeConfig
      .parse(ReferenceBuild.Default)(withKey("MaxOutboundConnections", Json.fromInt(50)))
      .fold(e => fail(e.message), identity)
    assertEquals(config.settings.maxOutboundConnections.map(_.value), Some(50))
    assert(!config.ignoredKeys.contains("MaxOutboundConnections"), config.ignoredKeys)
  }
