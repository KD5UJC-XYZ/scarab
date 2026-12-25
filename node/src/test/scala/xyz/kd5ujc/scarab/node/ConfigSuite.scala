// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.consensus.ForkTrigger
import xyz.kd5ujc.scarab.node.FileText.*
import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import scala.annotation.unused
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigNumberField, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.{JsonKind, NumberError, Scientific}
import xyz.kd5ujc.scarab.ledger.state.Word64
import com.comcast.ip4s.port
import io.circe.Json
import io.circe.parser
import java.nio.file.{Files, Path}
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{Era, NtcVersion, NtnVersion, NtnVersionTable}
import xyz.kd5ujc.scarab.network.selection.{
  AfterSlot,
  AssociationMode,
  BootstrapPeers,
  ConsensusMode,
  DiffusionMode,
  GovernorState,
  LocalRoots,
  OutboundConnectionsState,
  Sensitivity,
  Targets,
  UseLedgerPeers
}
import scala.concurrent.duration.*
import xyz.kd5ujc.scarab.network.{AcceptedConnectionsLimit, DiffTime, Word32}
import xyz.kd5ujc.scarab.node.mempool.MempoolTimeouts
import munit.FunSuite

/** The Haskell node's `config.json` and `topology.json`, read as `cardano-node run` reads them,
  * against the public Preview, preprod and mainnet files (`fixtures/<network>/genesis`, unchanged).
  */
class ConfigSuite extends FunSuite:
  private val networks = List("preview", "preprod", "mainnet")
  private def dir(network: String) = Path.of("fixtures", network, "genesis")
  private def text(network: String, file: String) = Files.readString(dir(network).resolve(file))
  private def read(network: String): String => Option[Array[Byte]] = name =>
    Option.when(Files.exists(dir(network).resolve(name)))(
      Files.readAllBytes(dir(network).resolve(name))
    )
  @unused private def hex(s: String) = Bytes.fromHex(s).toOption.get
  private def blake(bytes: Array[Byte]) = Blake2b.hash256.hash(Bytes.fromArray(bytes))

  private def parsed(network: String) =
    NodeConfig
      .parse(ReferenceBuild.Default)(text(network, "config.json"), strict = true)
      .fold(e => fail(e.message), identity)

  test("the public configurations offer the latest release, 15; experimental protocols add 16") {
    Vector("preview", "preprod", "mainnet").foreach { network =>
      assertEquals(
        parsed(network).settings.maxNtnVersion(NtnVersionTable.Release),
        NtnVersion.V15,
        network
      )
    }
    assertEquals(ConfigSettings().maxNtnVersion(NtnVersionTable.Release), NtnVersion.V15)
    assertEquals(
      ConfigSettings(experimentalProtocolsEnabled = true).maxNtnVersion(NtnVersionTable.Release),
      NtnVersion.V16
    )
    // the Leios build's table at rc-2026w49 goes on to 17 (ouroboros-network 7732e7ec)
    assertEquals(
      ConfigSettings(experimentalProtocolsEnabled = true).maxNtnVersion(NtnVersionTable.Leios),
      NtnVersion.V17
    )
    assertEquals(ConfigSettings().maxNtnVersion(NtnVersionTable.Leios), NtnVersion.V15)
  }

  test("the 12.0 build offers 16 and client version 24 without experimental protocols") {
    // `latestReleasedNodeVersion` (ouroboros-consensus ea09ca5b
    // `ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/Node.hs:365`)
    val build = ReferenceBuild.Release12_0
    val released = ConfigSettings()
    val experimental = ConfigSettings(experimentalProtocolsEnabled = true)
    assertEquals(released.maxNtnVersion(NtnVersionTable.Node12), NtnVersion.V16)
    assertEquals(experimental.maxNtnVersion(NtnVersionTable.Node12), NtnVersion.V17)
    Vector(released, experimental).foreach(settings =>
      assertEquals(
        settings.ntcVersionOffer(build).versions,
        Vector(NtcVersion.V23, NtcVersion.V24)
      )
    )
  }

  test("the public configurations parse as the reference parses them") {
    val preview = parsed("preview")
    assertEquals(preview.files.byron, "byron-genesis.json")
    assertEquals(preview.files.conway, "conway-genesis.json")
    assertEquals(preview.hardForkEpochs.get(Era.Shelley), Some(BigInt(0)))
    assertEquals(preview.hardForkEpochs.get(Era.Alonzo), Some(BigInt(0)))
    assertEquals(preview.requiresNetworkMagic, Some(true))
    assertEquals(preview.settings.lastKnownBlockVersion, Some((3, 1, 0)))
    assertEquals(preview.settings.experimentalHardForksEnabled, false)
    assertEquals(preview.settings.consensusMode, ConsensusMode.GenesisMode)
    assertEquals(preview.files.checkpoints, Some("checkpoints.json"))
    val preprod = parsed("preprod")
    assertEquals(preprod.settings.lastKnownBlockVersion, Some((2, 0, 0)))
    assertEquals(preprod.hardForkEpochs, Map.empty)
    assertEquals(preprod.requiresNetworkMagic, Some(true))
    val mainnet = parsed("mainnet")
    assertEquals(mainnet.requiresNetworkMagic, Some(false))
    // no parser of the reference builds reads it (#1547), so the node does not either
    assert(mainnet.ignoredKeys.contains("MaxKnownMajorProtocolVersion"), mainnet.ignoredKeys)
    assertEquals(mainnet.hashes.conway.map(_.hex).map(_.take(8)), Some("15a199f8"))
  }

  /** The files' read, their hashes checked, at a start. */
  private def startFiles(config: NodeConfig, read: String => Option[Array[Byte]]) =
    StartFiles.read(ReferenceBuild.Default)(config, read).map(_ => ())

  test("every hash of every public configuration equals the file it names") {
    networks.foreach { network =>
      val config = parsed(network)
      val result = startFiles(config, read(network))
      assertEquals(result, Right(()), network)
      List(
        config.files.shelley -> config.hashes.shelley,
        config.files.alonzo -> config.hashes.alonzo,
        config.files.conway -> config.hashes.conway
      ).foreach { (file, expected) =>
        val bytes = read(network)(file).getOrElse(fail(s"$network/$file is missing"))
        assertEquals(Some(blake(bytes)), expected, s"$network/$file")
      }
    }
  }

  test("the mainnet Byron hash is verified against the complete pinned public file") {
    assertEquals(startFiles(parsed("mainnet"), read("mainnet")), Right(()))
  }

  test("a genesis file that differs from its listed hash is a typed GenesisHashMismatch") {
    networks.filter(_ != "mainnet").foreach { network =>
      val config = parsed(network)
      List(
        "Shelley" -> config.files.shelley,
        "Alonzo" -> config.files.alonzo,
        "Conway" -> config.files.conway,
        "Byron" -> config.files.byron
      )
        .foreach { (role, file) =>
          val altered: String => Option[Array[Byte]] = name =>
            read(network)(name).map(b =>
              // one more space at the end changes the bytes (and the Shelley/Alonzo/Conway hash); for
              // Byron, which is hashed in canonical form, a changed value is needed
              if name != file then b
              else if role == "Byron" then
                new String(b, "UTF-8")
                  .replaceFirst("\"k\": ?[0-9]+", "\"k\": 999999")
                  .getBytes("UTF-8")
              else b :+ ' '.toByte
            )
          startFiles(config, altered) match
            case Left(ConfigError(ConfigProblem.GenesisHashMismatch(r, f, expected, actual))) =>
              assertEquals((r, f), (role, file))
              assertNotEquals(expected, actual)
            case other => fail(s"$network $role: $other")
        }
    }
  }

  test("whitespace does not change the Byron hash, which is over the canonical JSON") {
    val config = parsed("preview")
    val reformatted: String => Option[Array[Byte]] = name =>
      read("preview")(name).map(b =>
        if name == config.files.byron then
          parser.parse(new String(b, "UTF-8")).toOption.get.spaces4.getBytes("UTF-8")
        else b
      )
    assertEquals(startFiles(config, reformatted), Right(()))
  }

  test("a missing genesis file is a typed FileMissing, and a hash of the wrong shape is invalid") {
    val config = parsed("preview")
    val without: String => Option[Array[Byte]] =
      name => if name == config.files.alonzo then None else read("preview")(name)
    assertEquals(
      startFiles(config, without).left.map(_.problem),
      Left(ConfigProblem.FileMissing("Alonzo", "alonzo-genesis.json"))
    )
    val short = text("preview", "config.json").replace(config.hashes.shelley.get.hex, "abcd")
    assertEquals(
      NodeConfig.parse(ReferenceBuild.Default)(short).left.map(_.problem),
      Left(ConfigProblem.ByteLength("ShelleyGenesisHash", 32, 2))
    )
  }

  test("the setup from the preview configuration is the setup from its directory") {
    val viaConfig = NodeSetup
      .fromConfigFile(ReferenceBuild.Default)(dir("preview").resolve("config.json"))
      .fold(e => fail(e.message), identity)
    val viaDir = NodeSetup
      .fromDirectory(ReferenceBuild.Default)(dir("preview"))
      .fold(e => fail(e.message), identity)
    assertEquals(viaConfig.identity, viaDir.identity)
    assertEquals(viaConfig.genesis.geometry, viaDir.genesis.geometry)
    assertEquals(viaConfig.config, viaDir.config)
    assertEquals(viaConfig.identity.magic, 2L)
  }

  test("the preprod configuration starts a chain with a Byron prefix, and its hashes verify") {
    val setup = NodeSetup
      .fromConfigFile(ReferenceBuild.Default)(dir("preprod").resolve("config.json"))
      .fold(e => fail(e.message), identity)
    assertEquals(setup.identity.magic, 1L)
    assert(setup.byron.isDefined)
    assertEquals(setup.byron.map(_.hash), parsed("preprod").hashes.byron)
  }

  test("--genesis-dir is where the genesis files a configuration names are looked up") {
    val elsewhere = Files.createTempDirectory("config-suite")
    Files.copy(dir("preview").resolve("config.json"), elsewhere.resolve("config.json"))
    // no genesis files next to the configuration: they are missing...
    assertEquals(
      NodeSetup
        .fromConfigFile(ReferenceBuild.Default)(elsewhere.resolve("config.json"))
        .left
        .map(_.problem.getClass.getSimpleName),
      Left("FileMissing")
    )
    // ...unless the directory is given
    assert(
      NodeSetup
        .fromConfigFile(ReferenceBuild.Default)(
          elsewhere.resolve("config.json"),
          Some(dir("preview"))
        )
        .isRight
    )
  }

  test("strict reading insists on what cardano-node insists on") {
    def without(key: String) =
      parser
        .parse(text("preview", "config.json"))
        .toOption
        .get
        .hcursor
        .downField(key)
        .delete
        .top
        .get
        .noSpaces
    // `LastKnownBlockVersion-Alt` is read by `.:` and then `.!= 0`: required, though `null` is 0
    // (#1549)
    List(
      "ConwayGenesisFile",
      "AlonzoGenesisFile",
      "ShelleyGenesisFile",
      "ByronGenesisFile",
      "LastKnownBlockVersion-Major",
      "LastKnownBlockVersion-Minor",
      "LastKnownBlockVersion-Alt"
    ).foreach { key =>
      assert(
        NodeConfig.parse(ReferenceBuild.Default)(without(key), strict = true).left.exists {
          case ConfigError(ConfigProblem.MissingField("configuration", field)) =>
            field == key || field == s"$key (or GenesisFile)"
          case _ => false
        },
        key
      )
      // the directory mode takes the standard name instead
      if key.endsWith("File") || key.startsWith("Last") then
        assert(NodeConfig.parse(ReferenceBuild.Default)(without(key)).isRight, key)
    }
    // a `null` major or minor is there, so `.:` reads it as a `Word16` and refuses it as one; in a
    // genesis directory it is absent, as any `null` there
    List("LastKnownBlockVersion-Major", "LastKnownBlockVersion-Minor").foreach { key =>
      val withNull = parser
        .parse(text("preview", "config.json"))
        .fold(e => fail(e.message), identity)
        .deepMerge(Json.obj(key -> Json.Null))
        .noSpaces
      ReferenceBuild.values.foreach(build =>
        assertEquals(
          NodeConfig.parse(build)(withNull, strict = true).left.map(_.problem),
          Left(
            ConfigProblem.Ancillary(
              ConfigFieldError.Number("configuration", key, NumberError.TypeMismatch(JsonKind.Null))
            )
          ),
          s"${build.name} $key"
        )
      )
      assert(NodeConfig.parse(ReferenceBuild.Default)(withNull).isRight, key)
    }
    // GenesisFile is the older name of the Byron and Shelley files, and not allowed next to them
    val both = parser
      .parse(text("preview", "config.json"))
      .toOption
      .get
      .deepMerge(Json.obj("GenesisFile" -> Json.fromString("g.json")))
    assertEquals(
      NodeConfig.parse(ReferenceBuild.Default)(both.noSpaces).left.map(_.problem),
      Left(ConfigProblem.ConflictingFields(Set("ByronGenesisFile", "GenesisFile")))
    )
    val old = Json.obj(
      "GenesisFile" -> Json.fromString("shelley-genesis.json"),
      "AlonzoGenesisFile" -> Json.fromString("a"),
      "ConwayGenesisFile" -> Json.fromString("c"),
      "LastKnownBlockVersion-Major" -> Json.fromInt(3),
      "LastKnownBlockVersion-Minor" -> Json.fromInt(0),
      "LastKnownBlockVersion-Alt" -> Json.Null
    )
    val config = NodeConfig
      .parse(ReferenceBuild.Default)(old.noSpaces, strict = true)
      .fold(e => fail(e.message), identity)
    assertEquals(
      (config.files.byron, config.files.shelley),
      ("shelley-genesis.json", "shelley-genesis.json")
    )
    assertEquals(config.settings.lastKnownBlockVersion, Some((3, 0, 0)))
  }

  test("the hard-fork triggers are read as the reference's EpochNo and Word: Word64 numbers") {
    val base = parser.parse(text("preprod", "config.json")).toOption.get
    def parse(key: String, value: Json) =
      NodeConfig.parse(ReferenceBuild.Default)(base.deepMerge(Json.obj(key -> value)).noSpaces)
    val beyond = Json.fromBigInt(BigInt(2).pow(64))
    val max = BigInt(2).pow(64) - 1
    def refused(key: String, value: Json, field: ConfigNumberField) =
      parse(key, value).left.map(_.problem) match
        case Left(ConfigProblem.ConfigNumber(`field`, _)) => ()
        case other                                        => fail(s"$key = $value: $other")
    val epoch = ConfigNumberField.HardForkAtEpoch(Era.Shelley)
    refused("TestShelleyHardForkAtEpoch", beyond, epoch)
    refused("TestShelleyHardForkAtEpoch", Json.fromInt(-1), epoch)
    refused("TestShelleyHardForkAtEpoch", Json.fromDoubleOrNull(1.5), epoch)
    refused("TestShelleyHardForkAtEpoch", Json.fromString("5"), epoch)
    refused(
      "TestConwayHardForkAtVersion",
      beyond,
      ConfigNumberField.HardForkAtVersion(Era.Conway)
    )
    assertEquals(
      parse("TestShelleyHardForkAtEpoch", Json.fromBigInt(max)).map(_.firstShelleyEpoch),
      Right(Some(max))
    )
    // `parseBoundedIntegral` takes any notation of a whole number, and `.:?` reads null as absent
    val notations = parser.parse("""{"TestShelleyHardForkAtEpoch": 0.5e1}""").toOption.get
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Default)(base.deepMerge(notations).noSpaces)
        .map(_.firstShelleyEpoch),
      Right(Some(BigInt(5)))
    )
    assertEquals(
      parse("TestShelleyHardForkAtEpoch", Json.Null).map(_.firstShelleyEpoch),
      Right(None)
    )
  }

  test("Genesis bucket settings preserve the reference signed-integer domain") {
    val base = parser.parse(text("preview", "config.json")).fold(e => fail(e.message), identity)
    for
      capacity <- Vector(BigInt(-1), BigInt(0), BigInt(100000))
      rate <- Vector(BigInt(-500), BigInt(0), BigInt(500))
    do
      val json = base.deepMerge(
        Json.obj(
          "LowLevelGenesisOptions" -> Json.obj(
            "BucketCapacity" -> Json.fromBigInt(capacity),
            "BucketRate" -> Json.fromBigInt(rate)
          )
        )
      )
      val config =
        NodeConfig
          .parse(ReferenceBuild.Default)(json.noSpaces, strict = true)
          .fold(e => fail(e.message), identity)
      assertEquals(config.settings.genesis.bucketCapacity, capacity)
      assertEquals(config.settings.genesis.bucketRate, xyz.kd5ujc.scarab.codec.Rational(rate))
    Vector("BucketCapacity", "BucketRate").foreach { field =>
      val fractional = base.deepMerge(
        Json.obj(
          "LowLevelGenesisOptions" ->
            Json.obj(field -> Json.fromBigDecimal(BigDecimal("0.5")))
        )
      )
      assertEquals(
        NodeConfig.parse(ReferenceBuild.Default)(fractional.noSpaces).left.map(_.problem),
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError.Number(
              "LowLevelGenesisOptions",
              field,
              NumberError.Floating(Scientific(5, -1))
            )
          )
        )
      )
    }
  }

  test("LowLevelGenesisOptions reads each number as the build's aeson reads its type (#1547)") {
    // `FromJSON GenesisConfigFlags` (cardano-node 11.1.3 `Orphans.hs:48-58`): `BucketCapacity` and
    // `BucketRate` `Integer`, `CSJJumpSize` a `SlotNo` (`Word64`), the two periods `DiffTime`
    def genesis(build: ReferenceBuild)(field: String, text: String) =
      NodeConfig
        .parse(build)(s"""{"LowLevelGenesisOptions": {"$field": $text}}""")
        .map(_.settings.genesis)
    def refusal(field: String, cause: NumberError) = Left(
      ConfigError(
        ConfigProblem.Ancillary(ConfigFieldError.Number("LowLevelGenesisOptions", field, cause))
      )
    )
    val one1024 = s"1${"0" * 1024}e-1024"
    val one1025 = s"1${"0" * 1025}e-1025"
    val written1025 = Scientific(BigInt(10).pow(1025), -1025)
    // the settings a field of the value 1 gives
    val oneOf: Map[String, GenesisSettings] = Map(
      "BucketCapacity" -> GenesisSettings(bucketCapacity = 1),
      "BucketRate" -> GenesisSettings(bucketRate = xyz.kd5ujc.scarab.codec.Rational(1)),
      "BlockFetchGracePeriod" -> GenesisSettings(blockFetchGracePicos =
        GenesisSettings.PicosPerSecond
      ),
      "GDDRateLimit" -> GenesisSettings(gddIntervalPicos = GenesisSettings.PicosPerSecond)
    )
    oneOf.foreach { (field, expected) =>
      // -1024 under every build; -1025 under 11.1 only (aeson 2.2.5.1's `withBoundedScientific_`,
      // `src/Data/Aeson/Types/FromJSON.hs:796-808`, aeson v2.2.5.1)
      ReferenceBuild.values.foreach(build =>
        assertEquals(genesis(build)(field, one1024), Right(expected), s"$field ${build.name}")
      )
      assertEquals(
        genesis(ReferenceBuild.Release11_1)(field, one1025),
        Right(expected),
        field
      )
      Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
        assertEquals(
          genesis(build)(field, one1025),
          refusal(field, NumberError.ExponentBelowBound(written1025)),
          s"$field ${build.name}"
        )
      )
      // above 1024 and a numeric string, both of which Circe read, are refused under every build
      ReferenceBuild.values.foreach { build =>
        assertEquals(
          genesis(build)(field, "1e1025"),
          refusal(field, NumberError.ExponentOutOfBounds(Scientific(1, 1025))),
          s"$field ${build.name}"
        )
        assertEquals(
          genesis(build)(field, "\"5\""),
          refusal(field, NumberError.TypeMismatch(JsonKind.String)),
          s"$field ${build.name}"
        )
        // the exponent is a machine-width `Int`: 2^64 wraps to 0
        assertEquals(
          genesis(build)(field, "1e18446744073709551616"),
          Right(expected),
          s"$field ${build.name}"
        )
      }
    }
    // a `SlotNo` is a `Word64` (`parseBoundedIntegral`): no exponent bound, the wrap, and its range
    ReferenceBuild.values.foreach { build =>
      Vector(one1025, "1e18446744073709551616", "1.0", "0.1e1").foreach(text =>
        assertEquals(genesis(build)("CSJJumpSize", text).map(_.jumpSlots), Right(BigInt(1)), text)
      )
      assertEquals(
        genesis(build)("CSJJumpSize", "18446744073709551615").map(_.jumpSlots),
        Right(BigInt("18446744073709551615"))
      )
      Vector(
        "18446744073709551616" -> Scientific(BigInt("18446744073709551616"), 0),
        "-1" -> Scientific(-1, 0)
      )
        .foreach((text, written) =>
          assertEquals(
            genesis(build)("CSJJumpSize", text),
            refusal("CSJJumpSize", NumberError.NotWord64(written))
          )
        )
      assertEquals(
        genesis(build)("CSJJumpSize", "\"5\""),
        refusal("CSJJumpSize", NumberError.TypeMismatch(JsonKind.String))
      )
    }
  }

  test("MaxKnownMajorProtocolVersion is not read, as no reference build reads it (#1547)") {
    Vector("2", "\"two\"", "1e18446744073709551616", "0.5", "{}", "null").foreach { text =>
      ReferenceBuild.values.foreach(build =>
        assertEquals(
          NodeConfig
            .parse(build)(s"""{"MaxKnownMajorProtocolVersion": $text}""")
            .map(_.ignoredKeys),
          Right(List("MaxKnownMajorProtocolVersion")),
          s"$text ${build.name}"
        )
      )
    }
  }

  test("other protocols, unknown modes, a renamed key and experimental forks are handled") {
    val base = parser.parse(text("preview", "config.json")).toOption.get
    def with_(key: String, value: Json) = base.deepMerge(Json.obj(key -> value)).noSpaces
    assert(
      NodeConfig.parse(ReferenceBuild.Default)(with_("Protocol", Json.fromString("Byron"))) match {
        case Left(ConfigError(ConfigProblem.Selection(_, _, _))) => true
        case _                                                   => false
      }
    )
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(with_("ConsensusMode", Json.fromString("Other")))) match {
        case Left(ConfigError(ConfigProblem.Selection(_, _, _))) => true
        case _                                                   => false
      }
    )
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(with_("DiffusionMode", Json.fromString("Other")))) match {
        case Left(ConfigError(ConfigProblem.Selection(_, _, _))) => true
        case _                                                   => false
      }
    )
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          with_("TestEnableDevelopmentHardForkEras", Json.True)
        )) match {
        case Left(ConfigError(ConfigProblem.RenamedField(_, _))) => true
        case _                                                   => false
      }
    )
    // Dijkstra: required once enabled, and recorded as unsupported
    val enabled = with_("ExperimentalHardForksEnabled", Json.True)
    assert(
      NodeConfig
        .parse(ReferenceBuild.Default)(enabled, strict = true)
        .left
        .exists(_.problem == ConfigProblem.MissingField("configuration", "DijkstraGenesisFile"))
    )
    val dijkstra = base
      .deepMerge(
        Json.obj(
          "ExperimentalHardForksEnabled" -> Json.True,
          "DijkstraGenesisFile" -> Json.fromString("d.json")
        )
      )
      .noSpaces
    val config = NodeConfig
      .parse(ReferenceBuild.Default)(dijkstra, strict = true)
      .fold(e => fail(e.message), identity)
    assert(config.settings.unsupported.exists(_.contains("Dijkstra")))
    assertEquals(parsed("preview").settings.consensusMode, ConsensusMode.GenesisMode)
    // settings the node acts on when started from a configuration file
    val settings = NodeConfig
      .parse(ReferenceBuild.Default)(
        base
          .deepMerge(
            Json.obj(
              "SocketPath" -> Json.fromString("/s/node.socket"),
              "DatabasePath" -> Json.fromString("db"),
              "MempoolCapacityBytesOverride" -> Json.fromLong(2000000)
            )
          )
          .noSpaces
      )
      .fold(e => fail(e.message), _.settings)
    assertEquals(
      (settings.socketPath, settings.databasePath, settings.mempoolCapacityBytes),
      (Some("/s/node.socket"), Some("db"), Word32.fromLong(2000000))
    )
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Default)(
          with_("MempoolCapacityBytesOverride", Json.fromString("NoOverride"))
        )
        .map(_.settings.mempoolCapacityBytes),
      Right(None)
    )
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          with_("MempoolCapacityBytesOverride", Json.fromString("lots"))
        )) match {
        case Left(ConfigError(ConfigProblem.MempoolCapacity(_))) => true
        case _                                                   => false
      }
    )
    // AcceptedConnectionsLimit (POM.hs 373-375): three required keys, the limits Word32 and the
    // delay a DiffTime of seconds (OrphanInstances.hs:302-307, aeson's FromJSON Word32/DiffTime)
    def accepted(hard: Long, soft: Long, picos: BigInt) =
      for h <- Word32.fromLong(hard); s <- Word32.fromLong(soft)
      yield AcceptedConnectionsLimit(h, s, DiffTime.picoseconds(picos))
    assertEquals(
      Some(parsed("preview").settings.acceptedConnectionsLimit),
      accepted(512, 384, BigInt(5000000000000L))
    )
    def limit(hard: Json, soft: Json, delay: Json) = NodeConfig
      .parse(ReferenceBuild.Default)(
        with_(
          "AcceptedConnectionsLimit",
          Json.obj("hardLimit" -> hard, "softLimit" -> soft, "delay" -> delay)
        )
      )
      .map(_.settings.acceptedConnectionsLimit)
      .toOption
    def number(text: String) = io.circe.parser.parse(text).toOption.getOrElse(Json.Null)
    assertEquals(
      limit(Json.fromInt(10), Json.fromInt(5), number("2.5")),
      accepted(10, 5, BigInt(2500000000000L))
    )
    // the whole Word32 domain, in any integral notation; not negative, fractional, too wide or text
    assertEquals(
      limit(number("4294967295"), number("384.0"), number("5")),
      accepted(4294967295L, 384, BigInt(5000000000000L))
    )
    assertEquals(
      limit(number("5.12e2"), number("0"), number("5")),
      accepted(512, 0, BigInt(5000000000000L))
    )
    List("4294967296", "-1", "1.5", "\"512\"").foreach { bad =>
      assertEquals(limit(number(bad), Json.fromInt(384), Json.fromInt(5)), None, bad)
    }
    // any delay of seconds, negative too, floored to a picosecond, up to an exponent of 1024
    assertEquals(
      limit(Json.fromInt(512), Json.fromInt(384), number("100000000")),
      accepted(512, 384, BigInt("100000000000000000000"))
    )
    assertEquals(
      limit(Json.fromInt(512), Json.fromInt(384), number("-0.0000000000015")),
      accepted(512, 384, BigInt(-2))
    )
    assertEquals(
      limit(Json.fromInt(512), Json.fromInt(384), number("1e-100")),
      accepted(512, 384, BigInt(0))
    )
    assertEquals(
      limit(Json.fromInt(512), Json.fromInt(384), number("-1e-100")),
      accepted(512, 384, BigInt(-1))
    )
    assertEquals(
      limit(Json.fromInt(512), Json.fromInt(384), number("1e1024")),
      accepted(512, 384, BigInt(10).pow(1036))
    )
    assertEquals(limit(Json.fromInt(512), Json.fromInt(384), number("1e1025")), None)
    // below an exponent of -1024 the builds differ (#1544): aeson 2.2.5.0, which 11.1.3 links,
    // reads it; aeson 2.2.5.1, which 11.2.1 and the Leios build link, refuses it
    // (`withBoundedScientific_`, `src/Data/Aeson/Types/FromJSON.hs:796-808`, aeson v2.2.5.1)
    def delayUnder(build: ReferenceBuild, zeros: Int) = NodeConfig
      .parse(build)(
        with_(
          "AcceptedConnectionsLimit",
          Json.obj(
            "hardLimit" -> Json.fromInt(512),
            "softLimit" -> Json.fromInt(384),
            "delay" -> number(s"5${"0" * zeros}e-$zeros")
          )
        )
      )
      .map(_.settings.acceptedConnectionsLimit)
      .toOption
    ReferenceBuild.values.foreach(build =>
      assertEquals(delayUnder(build, 1024), accepted(512, 384, BigInt(5000000000000L)), build.name)
    )
    assertEquals(
      delayUnder(ReferenceBuild.Release11_1, 1025),
      accepted(512, 384, BigInt(5000000000000L))
    )
    List(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        NodeConfig
          .parse(build)(
            with_(
              "AcceptedConnectionsLimit",
              Json.obj(
                "hardLimit" -> Json.fromInt(512),
                "softLimit" -> Json.fromInt(384),
                "delay" -> number(s"5${"0" * 1025}e-1025")
              )
            )
          )
          .left
          .map(_.problem),
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError.Number(
              "configuration.AcceptedConnectionsLimit",
              "delay",
              xyz.kd5ujc.scarab.ledger.json.NumberError.ExponentBelowBound(
                xyz.kd5ujc.scarab.ledger.json.Scientific(5 * BigInt(10).pow(1025), -1025)
              )
            )
          )
        ),
        build.name
      )
    )
    // the exponent is aeson's machine-width `Int`, read as attoparsec reads it, which wraps:
    // `1e-18446744073709551616` is one second under every build
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        NodeConfig
          .parse(build)(
            with_(
              "AcceptedConnectionsLimit",
              Json.obj(
                "hardLimit" -> Json.fromInt(512),
                "softLimit" -> Json.fromInt(384),
                "delay" -> number("1e-18446744073709551616")
              )
            )
          )
          .map(_.settings.acceptedConnectionsLimit)
          .toOption,
        accepted(512, 384, BigInt(1000000000000L)),
        build.name
      )
    )
    assertEquals(limit(Json.fromInt(512), Json.fromInt(384), Json.fromString("5")), None)
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          with_(
            "AcceptedConnectionsLimit",
            Json.obj("hardLimit" -> Json.fromInt(10), "softLimit" -> Json.fromInt(5))
          )
        )) match {
        case Left(ConfigError(ConfigProblem.JsonField(_, _, _))) => true
        case _                                                   => false
      }
    )
    // Global fetching-peer targets, `Word`s; preferred-peer handover follows the reference.
    def concurrency(key: String, value: Json) =
      NodeConfig.parse(ReferenceBuild.Default)(with_(key, value)).map(_.settings)
    assertEquals(
      concurrency("MaxConcurrencyDeadline", Json.fromInt(2)).map(_.maxConcurrencyDeadline),
      Right(Some(Word64.fromUnsigned(2)))
    )
    assertEquals(parsed("preview").settings.maxConcurrencyDeadline, None)
    assertEquals(parsed("preview").settings.deadlineConcurrency, 1)
    assertEquals(
      concurrency("MaxConcurrencyDeadline", Json.fromInt(0)).map(_.maxConcurrencyDeadline),
      Right(Some(Word64.zero))
    )
    assertEquals(
      concurrency("MaxConcurrencyBulkSync", Json.fromInt(3)).map(_.maxConcurrencyBulkSync),
      Right(Some(Word64.fromUnsigned(3)))
    )
    assertEquals(
      concurrency("MaxConcurrencyBulkSync", Json.fromInt(0)).map(_.bulkConcurrency),
      Right(0)
    )
    // -1 is refused by `FromJSON Word`, where it was refused as negative (#1549)
    List("MaxConcurrencyDeadline", "MaxConcurrencyBulkSync").foreach(key =>
      assertEquals(
        concurrency(key, Json.fromInt(-1)).left.map(_.problem),
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError
              .Number("configuration", key, NumberError.NotMachineWord(Scientific(-1, 0)))
          )
        ),
        key
      )
    )
    // `MaxOutboundConnections`, not a key of the reference: the opt-in outbound limit, a positive
    // number of connections; absent or null, none
    def maxOutbound(value: Json) =
      NodeConfig
        .parse(ReferenceBuild.Default)(with_("MaxOutboundConnections", value))
        .map(_.settings.maxOutboundConnections.map(_.value))
    assertEquals(maxOutbound(Json.fromInt(50)), Right(Some(50)))
    assertEquals(maxOutbound(Json.fromInt(1)), Right(Some(1)))
    assertEquals(maxOutbound(Json.Null), Right(None))
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Default)(base.noSpaces)
        .map(_.settings.maxOutboundConnections),
      Right(None)
    )
    List(0, -5).foreach(n =>
      assertEquals(
        maxOutbound(Json.fromInt(n)).left.map(_.problem),
        Left(ConfigProblem.NonPositive("MaxOutboundConnections", BigDecimal(n)))
      )
    )
    // read as the reference reads its own `Int` keys (#1549)
    def refused(cause: NumberError) =
      Left(
        ConfigProblem.Ancillary(
          ConfigFieldError.Number("configuration", "MaxOutboundConnections", cause)
        )
      )
    assertEquals(
      maxOutbound(Json.fromString("50")).left.map(_.problem),
      refused(NumberError.TypeMismatch(JsonKind.String))
    )
    assertEquals(
      maxOutbound(Json.fromDoubleOrNull(1.5)).left.map(_.problem),
      refused(NumberError.NotInt(Scientific(15, -1)))
    )
    assertEquals(
      maxOutbound(Json.fromLong(1L << 32)).left.map(_.problem),
      Left(
        ConfigProblem.Ancillary(
          ConfigFieldError.AboveIntRange("configuration", "MaxOutboundConnections", 1L << 32)
        )
      )
    )
    assertEquals(maxOutbound(number("5e1")), Right(Some(50)))
    // `StartAsNonProducingNode` (POM.hs 325): a Boolean, absent or null is the default
    def nonProducing(value: Json) =
      NodeConfig
        .parse(ReferenceBuild.Default)(with_("StartAsNonProducingNode", value))
        .map(_.settings.startAsNonProducingNode)
    assertEquals(nonProducing(Json.True), Right(Some(true)))
    assertEquals(nonProducing(Json.False), Right(Some(false)))
    assertEquals(nonProducing(Json.Null), Right(None))
    assert(nonProducing(Json.fromString("true")) match {
      case Left(ConfigError(ConfigProblem.JsonField(_, _, _))) => true
      case _                                                   => false
    })
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Default)(base.noSpaces)
        .map(_.settings.startAsNonProducingNode),
      Right(None)
    )
    assert(NodeConfig.parse(ReferenceBuild.Default)("[]") match {
      case Left(ConfigError(ConfigProblem.ExpectedObject(_, _))) => true
      case _                                                     => false
    })
    assert(NodeConfig.parse(ReferenceBuild.Default)("{") match {
      case Left(ConfigError(ConfigProblem.JsonSyntax(_, _: io.circe.ParsingFailure))) => true
      case _                                                                          => false
    })
  }

  test(
    "the remaining numbers are read through their reference types' FromJSON, the same under every build (#1549)"
  ) {
    // `parseBoundedIntegral` reads through `withScientific'`, which has no exponent bound
    // (`src/Data/Aeson/Types/FromJSON.hs:210-212`, aeson v2.2.5.0 and v2.2.5.1), so every case
    // below is the same under 11.1, 11.2 and Leios: -1025 included, where `Integer` differs
    val base = parser.parse(text("preview", "config.json")).fold(e => fail(e.message), identity)
    def number(text: String) = parser.parse(text).fold(e => fail(e.message), identity)
    val wrap = "e18446744073709551616" // an exponent of 2^64, which wraps to 0
    def under(build: ReferenceBuild, keys: (String, Json)*) =
      NodeConfig.parse(build)(base.deepMerge(Json.obj(keys*)).noSpaces).map(_.settings)
    def number_(key: String, cause: NumberError) =
      Left(ConfigProblem.Ancillary(ConfigFieldError.Number("configuration", key, cause)))
    ReferenceBuild.values.foreach { build =>
      def read(key: String, value: Json) = under(build, key -> value)
      def refused(key: String, value: Json) = read(key, value).left.map(_.problem)
      // LastKnownBlockVersion: `Word16`, `Word16` and `Word8`
      def version(key: String, value: Json) = read(key, value).map(_.lastKnownBlockVersion)
      assertEquals(
        version("LastKnownBlockVersion-Major", number(s"3$wrap")),
        Right(Some((3, 1, 0)))
      )
      assertEquals(
        version("LastKnownBlockVersion-Major", number(s"3${"0" * 1025}e-1025")),
        Right(Some((3, 1, 0))),
        build.name
      )
      assertEquals(
        version("LastKnownBlockVersion-Minor", number("65535")),
        Right(Some((3, 65535, 0)))
      )
      assertEquals(version("LastKnownBlockVersion-Alt", number("255.0")), Right(Some((3, 1, 255))))
      assertEquals(version("LastKnownBlockVersion-Alt", Json.Null), Right(Some((3, 1, 0))))
      assertEquals(
        refused("LastKnownBlockVersion-Major", number("65536")),
        number_("LastKnownBlockVersion-Major", NumberError.NotWord(16, Scientific(65536, 0)))
      )
      assertEquals(
        refused("LastKnownBlockVersion-Minor", number("-1")),
        number_("LastKnownBlockVersion-Minor", NumberError.NotWord(16, Scientific(-1, 0)))
      )
      assertEquals(
        refused("LastKnownBlockVersion-Alt", number("256")),
        number_("LastKnownBlockVersion-Alt", NumberError.NotWord(8, Scientific(256, 0)))
      )
      assertEquals(
        refused("LastKnownBlockVersion-Major", Json.fromString("3")),
        number_("LastKnownBlockVersion-Major", NumberError.TypeMismatch(JsonKind.String))
      )
      assertEquals(
        refused("LastKnownBlockVersion-Major", number("3e1025")),
        number_("LastKnownBlockVersion-Major", NumberError.NotWord(16, Scientific(3, 1025)))
      )
      // the peer-selection targets: `Int`s, 64 bits wide, then checked for sanity
      def targets(key: String, value: Json) = read(key, value).map(_.peerTargets)
      assertEquals(
        targets("TargetNumberOfKnownPeers", number("9223372036854775807")).map(_.known),
        Right(Some(Long.MaxValue))
      )
      assertEquals(
        targets("TargetNumberOfKnownPeers", number(s"150$wrap")).map(_.known),
        Right(Some(150L))
      )
      assertEquals(
        read("SyncTargetNumberOfRootPeers", number(s"5${"0" * 1025}e-1025"))
          .map(_.syncPeerTargets.root),
        Right(Some(5L)),
        build.name
      )
      assertEquals(
        refused("TargetNumberOfKnownPeers", number("9223372036854775808")),
        number_(
          "TargetNumberOfKnownPeers",
          NumberError.NotInt(Scientific(BigInt("9223372036854775808"), 0))
        )
      )
      // every one of the fourteen targets: a string refused, the wrap read
      val targetKeys = Vector("Root", "Known", "Established", "Active")
        .flatMap(k => Vector(s"${k}Peers") ++ Option.when(k != "Root")(s"${k}BigLedgerPeers"))
        .flatMap(k => Vector(s"TargetNumberOf$k", s"SyncTargetNumberOf$k"))
      assertEquals(targetKeys.size, 14)
      targetKeys.foreach { key =>
        assertEquals(
          refused(key, Json.fromString("20")),
          number_(key, NumberError.TypeMismatch(JsonKind.String)),
          s"${build.name} $key"
        )
        val read20 = read(key, number(s"20$wrap")).map(s =>
          if key.startsWith("Sync") then s.syncPeerTargets else s.peerTargets
        )
        assert(read20.exists(_.productIterator.contains(Some(20L))), s"${build.name} $key $read20")
      }
      // a target beyond 32 bits is read, and is not sane: the start refuses it, as it did when it
      // could not be read
      assertEquals(
        read("TargetNumberOfKnownPeers", Json.fromLong(1L << 40))
          .flatMap(_.peerTargets(Targets.relay))
          .left
          .map(_.problem),
        Left(
          ConfigProblem.PeerTargets(
            Targets.Problem.AboveCap(Targets.Kind.Ordinary, Targets.KnownCap)
          )
        )
      )
      // `MinBigLedgerPeersForTrustedState`, a `NumberOfBigLedgerPeers`: an `Int`
      assertEquals(
        read("MinBigLedgerPeersForTrustedState", Json.fromLong(1L << 40))
          .map(_.minBigLedgerPeersForTrustedState),
        Right(1L << 40)
      )
      assertEquals(
        refused("MinBigLedgerPeersForTrustedState", Json.fromString("3")),
        number_("MinBigLedgerPeersForTrustedState", NumberError.TypeMismatch(JsonKind.String))
      )
      // of any sign, as the reference reads it (`POM.hs:862-864`, cardano-node 11.1.3), and carried
      // to the governor, which is trusted in Genesis mode without bootstrap peers once at least
      // that many big ledger peers are active (`Governor/Types.hs:110-116`, ouroboros-network
      // c5117705): with none active, 0 and -1 are met and 1 is not
      Vector(0L -> true, -1L -> true, Long.MinValue -> true, 1L -> false).foreach {
        (threshold, trusted) =>
          val minimum = read("MinBigLedgerPeersForTrustedState", Json.fromLong(threshold))
            .map(_.minBigLedgerPeersForTrustedState)
          assertEquals(minimum, Right(threshold), s"${build.name} $threshold")
          val sensitivity = Sensitivity.initial(
            bootstrapPeers = BootstrapPeers.DontUse,
            consensusMode = ConsensusMode.GenesisMode,
            minBigLedgerPeersForTrustedState = minimum.getOrElse(fail("not read"))
          )
          val state = GovernorState.initial[Int](7L, LocalRoots.empty, Targets.relay, sensitivity)
          assertEquals(
            GovernorState
              .outboundConnectionsState(AssociationMode.Unrestricted, state.view(0.seconds)),
            if trusted then OutboundConnectionsState.TrustedStateWithExternalPeers
            else OutboundConnectionsState.UntrustedState,
            s"${build.name} $threshold"
          )
      }
      // `MaxConcurrencyDeadline` and `MaxConcurrencyBulkSync`: `Word`s
      val maxWord = number("18446744073709551615")
      assertEquals(
        read("MaxConcurrencyDeadline", maxWord).map(s =>
          (s.maxConcurrencyDeadline, s.deadlineConcurrency)
        ),
        Right((Some(Word64.max), Int.MaxValue))
      )
      assertEquals(
        read("MaxConcurrencyBulkSync", number(s"2$wrap")).map(_.bulkConcurrency),
        Right(2)
      )
      assertEquals(
        refused("MaxConcurrencyBulkSync", number("18446744073709551616")),
        number_(
          "MaxConcurrencyBulkSync",
          NumberError.NotMachineWord(Scientific(BigInt("18446744073709551616"), 0))
        )
      )
      assertEquals(
        refused("MaxConcurrencyDeadline", Json.fromString("2")),
        number_("MaxConcurrencyDeadline", NumberError.TypeMismatch(JsonKind.String))
      )
      // `AcceptedConnectionsLimit`'s limits: `Word32`s
      def limitsOf(hard: Json, soft: Json) =
        read(
          "AcceptedConnectionsLimit",
          Json.obj("hardLimit" -> hard, "softLimit" -> soft, "delay" -> Json.fromInt(5))
        )
      def limits(hard: Json) = limitsOf(hard, Json.fromInt(384))
      assertEquals(
        limitsOf(Json.fromInt(512), number(s"384$wrap"))
          .map(_.acceptedConnectionsLimit.acceptedConnectionsSoftLimit.toLong),
        Right(384L)
      )
      assertEquals(
        limitsOf(Json.fromInt(512), Json.fromString("384")).left.map(_.problem),
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError.Number(
              "configuration.AcceptedConnectionsLimit",
              "softLimit",
              NumberError.TypeMismatch(JsonKind.String)
            )
          )
        )
      )
      assertEquals(
        limits(number(s"512$wrap"))
          .map(_.acceptedConnectionsLimit.acceptedConnectionsHardLimit.toLong),
        Right(512L)
      )
      assertEquals(
        limits(number("4294967295"))
          .map(_.acceptedConnectionsLimit.acceptedConnectionsHardLimit.toLong),
        Right(4294967295L)
      )
      def limitRefused(cause: NumberError) =
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError.Number("configuration.AcceptedConnectionsLimit", "hardLimit", cause)
          )
        )
      assertEquals(
        limits(number("4294967296")).left.map(_.problem),
        limitRefused(NumberError.NotWord(32, Scientific(4294967296L, 0)))
      )
      assertEquals(
        limits(Json.fromString("512")).left.map(_.problem),
        limitRefused(NumberError.TypeMismatch(JsonKind.String))
      )
      // `MempoolCapacityBytesOverride`: a `Word32`, or `NoOverride`
      assertEquals(
        read("MempoolCapacityBytesOverride", number(s"512$wrap"))
          .map(_.mempoolCapacityBytes.map(_.toLong)),
        Right(Some(512L))
      )
      assertEquals(
        refused("MempoolCapacityBytesOverride", Json.fromString("512")),
        Left(ConfigProblem.MempoolCapacity(Json.fromString("512")))
      )
    }
  }

  test("MempoolCapacityBytesOverride is a Word32, as cardano-node 11.1.3 reads it") {
    // `parseMempoolCapacityBytesOverride` (`POM.hs:475-487`): `FromJSON Word32`, or `NoOverride`
    val base = parser.parse(text("preview", "config.json")).toOption.get
    def read(value: Json) = NodeConfig
      .parse(ReferenceBuild.Default)(
        base.deepMerge(Json.obj("MempoolCapacityBytesOverride" -> value)).noSpaces
      )
      .map(_.settings.mempoolCapacityBytes.map(_.toLong))
    val held = List(
      Json.fromLong(0) -> Some(0L),
      Json.fromLong(4294967295L) -> Some(4294967295L),
      Json.fromBigDecimal(BigDecimal("5.12e2")) -> Some(512L),
      Json.fromString("NoOverride") -> None,
      Json.Null -> None
    )
    held.foreach((json, expected) => assertEquals(read(json), Right(expected), json.noSpaces))
    List(Json.fromLong(4294967296L), Json.fromLong(-1), Json.fromBigDecimal(BigDecimal("1.5")))
      .foreach(json =>
        assertEquals(
          read(json),
          Left(ConfigError(ConfigProblem.MempoolCapacity(json))),
          json.noSpaces
        )
      )
    assertEquals(
      ConfigProblem.MempoolCapacity(Json.fromLong(4294967296L)).message,
      "configuration MempoolCapacityBytesOverride: 4294967296 is neither a number of bytes from 0 to 4294967295 nor NoOverride"
    )
    // `--mempool-bytes` takes the same width
    def flag(value: String) = Main
      .parse(
        List("follow", "--genesis-dir", "/g", "--peer", "127.0.0.1:9", "--mempool-bytes", value)
      )
      .map(_.mempoolBytes.map(_.toLong))
    assertEquals(flag("0"), Right(Some(0L)))
    assertEquals(flag("4294967295"), Right(Some(4294967295L)))
    assert(flag("4294967296") match {
      case Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.FlagValue(_, _), _))) => true
      case _                                                                            => false
    })
    assert(flag("-1") match {
      case Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.FlagValue(_, _), _))) => true
      case _                                                                            => false
    })
  }

  test("the mempool's time limits are all three or none, as cardano-node reads them") {
    // `.:? "MempoolTimeoutSoft"` and its two siblings, each a `DiffTime` of seconds (`POM.hs`
    // 400-402), all set or all unset, unset being 1, 1.5 and 5 seconds (`POM.hs` 889-897)
    val base = parser.parse(text("preview", "config.json")).toOption.get
    def read(fields: (String, Json)*) = NodeConfig
      .parse(ReferenceBuild.Default)(base.deepMerge(Json.obj(fields*)).noSpaces)
      .map(_.settings.mempoolTimeouts)
    def seconds(picos: BigInt) = DiffTime.picoseconds(picos)
    def number(text: String) = parser.parse(text).toOption.getOrElse(Json.Null)
    val unit = BigInt(1000000000000L)
    assertEquals(parsed("preview").settings.mempoolTimeouts, MempoolTimeouts.default)
    assertEquals(
      MempoolTimeouts.default,
      MempoolTimeouts(seconds(unit), seconds(unit * 3 / 2), seconds(unit * 5))
    )
    // `.:?` reads `null` as unset
    assertEquals(
      read(
        "MempoolTimeoutSoft" -> Json.Null,
        "MempoolTimeoutHard" -> Json.Null,
        "MempoolTimeoutCapacity" -> Json.Null
      ),
      Right(MempoolTimeouts.default)
    )
    // any number of seconds, of any sign, floored to a picosecond (aeson's `FromJSON DiffTime`)
    assertEquals(
      read(
        "MempoolTimeoutSoft" -> number("0.25"),
        "MempoolTimeoutHard" -> number("-1e-100"),
        "MempoolTimeoutCapacity" -> number("1e3")
      ),
      Right(MempoolTimeouts(seconds(unit / 4), seconds(BigInt(-1)), seconds(unit * 1000)))
    )
    // some and not all: the reference's refusal
    List(
      Seq("MempoolTimeoutSoft" -> Json.fromInt(2)) -> Set("MempoolTimeoutSoft"),
      Seq("MempoolTimeoutHard" -> Json.fromInt(2), "MempoolTimeoutCapacity" -> Json.fromInt(9)) ->
        Set("MempoolTimeoutHard", "MempoolTimeoutCapacity"),
      Seq("MempoolTimeoutSoft" -> Json.fromInt(1), "MempoolTimeoutHard" -> Json.Null) ->
        Set("MempoolTimeoutSoft")
    ).foreach((fields, set) =>
      assertEquals(read(fields*), Left(ConfigError(ConfigProblem.MempoolTimeouts(set))), set)
    )
    assertEquals(
      ConfigProblem.MempoolTimeouts(Set("MempoolTimeoutSoft")).message,
      "Mempool timeouts must be either all set or all unset"
    )
    // a value aeson's `FromJSON DiffTime` refuses refuses the configuration, as its typed cause
    List(
      Json.fromString("1") -> xyz.kd5ujc.scarab.ledger.json.NumberError
        .TypeMismatch(JsonKind.String),
      number("1e1025") -> xyz.kd5ujc.scarab.ledger.json.NumberError
        .ExponentOutOfBounds(xyz.kd5ujc.scarab.ledger.json.Scientific(1, 1025)),
      Json.True -> xyz.kd5ujc.scarab.ledger.json.NumberError.TypeMismatch(JsonKind.Boolean),
      Json.obj() -> xyz.kd5ujc.scarab.ledger.json.NumberError.TypeMismatch(JsonKind.Object)
    ).foreach((bad, cause) =>
      assertEquals(
        read(
          "MempoolTimeoutSoft" -> bad,
          "MempoolTimeoutHard" -> Json.fromInt(2),
          "MempoolTimeoutCapacity" -> Json.fromInt(5)
        ).left.map(_.problem),
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError.Number("configuration", "MempoolTimeoutSoft", cause)
          )
        ),
        bad.noSpaces
      )
    )
  }

  test(
    "the hard limit is floored to microseconds and narrowed to 64 bits, as io-classes takes it"
  ) {
    // `timeout = MonadTimer.timeout . diffTimeToMicrosecondsAsInt` (io-classes 1.8.0.1 `SI.hs`
    // 43-49, 262) and base's `timeout` (`System/Timeout.hs` 99-101): negative is no limit, zero
    // cuts off at once
    def hard(picos: BigInt) =
      MempoolTimeouts.default.copy(hard = DiffTime.picoseconds(picos)).hardLimit
    import scala.concurrent.duration.*
    assertEquals(hard(BigInt(1500000000000L)), MempoolTimeouts.HardLimit.After(1500.millis))
    assertEquals(hard(BigInt(1999999)), MempoolTimeouts.HardLimit.After(1.micro))
    assertEquals(hard(BigInt(999999)), MempoolTimeouts.HardLimit.Immediate)
    assertEquals(hard(BigInt(0)), MempoolTimeouts.HardLimit.Immediate)
    assertEquals(hard(BigInt(-1)), MempoolTimeouts.HardLimit.Unbounded)
    // 2^64 microseconds narrow to 0, 2^63 to the least Int
    assertEquals(hard(BigInt(2).pow(64) * 1000000), MempoolTimeouts.HardLimit.Immediate)
    assertEquals(hard(BigInt(2).pow(63) * 1000000), MempoolTimeouts.HardLimit.Unbounded)
  }

  test("PBftSignatureThreshold is a Maybe Double, as cardano-node 11.1.3 reads it") {
    // `.:? "PBftSignatureThreshold"` (`POM.hs:600`) through yaml and aeson's `parseRealFloat`. Each
    // verdict and value below is the 11.1.3 release binary's own: the `npcByronPbftSignatureThresh`
    // of its startup `Node configuration` line, or its refusal, on this Preview configuration with
    // the value inserted (run 2026-11-14).
    val base = text("preview", "config.json")
    def read(raw: Option[String]) =
      val at = base.indexOf('{') + 1
      val inserted =
        raw.fold(base)(r => base.take(at) + s""""PBftSignatureThreshold": $r,""" + base.drop(at))
      NodeConfig
        .parse(ReferenceBuild.Default)(inserted, strict = true)
        .map(_.pbftSignatureThreshold)
    def bits(raw: Option[String]) = read(raw).map(_.map(java.lang.Double.doubleToRawLongBits))
    // Exactly half the smallest subnormal, 5^1075 * 10^-1075 = 2^-1075, ties to even: zero.
    val tie = s"${BigInt(5).pow(1075)}e-1075"
    val accepted = List(
      None -> None,
      Some("null") -> None,
      Some("0.3") -> Some(0.3),
      Some("\"+inf\"") -> Some(Double.PositiveInfinity),
      Some("\"-inf\"") -> Some(Double.NegativeInfinity),
      Some("\"\\u002binf\"") -> Some(Double.PositiveInfinity),
      Some("-0.5") -> Some(-0.5),
      Some("1e400") -> Some(Double.PositiveInfinity),
      Some("1e-400") -> Some(0.0),
      Some("-1e-400") -> Some(-0.0),
      Some("-0") -> Some(0.0),
      Some("1.7976931348623158e308") -> Some(Double.MaxValue),
      Some("1.7976931348623159e308") -> Some(Double.PositiveInfinity),
      Some("2.4703282292062328e-324") -> Some(Double.MinPositiveValue),
      Some("2.4703282292062327e-324") -> Some(0.0),
      Some("9007199254740993") -> Some(9.007199254740992e15),
      Some("123456789012345678901234567890e-10") -> Some(1.2345678901234567e19),
      Some("2.5E-1") -> Some(0.25),
      Some(tie) -> Some(0.0)
    )
    // The exponent wraps in a 64-bit Int, as attoparsec's `scientific` reads it.
    val wrapped = List(
      Some("1e18446744073709551617") -> Some(10.0),
      Some("1e-18446744073709551615") -> Some(10.0),
      Some("1.5e18446744073709551617") -> Some(15.0),
      Some("1e9223372036854775807") -> Some(Double.PositiveInfinity),
      Some("1e9223372036854775808") -> Some(0.0),
      Some("-1e9223372036854775808") -> Some(-0.0)
    )
    (accepted ++ wrapped).foreach((raw, expected) =>
      assertEquals(
        bits(raw),
        Right(expected.map(java.lang.Double.doubleToRawLongBits)),
        raw.getOrElse("absent")
      )
    )
    assertEquals(NodeConfig.DefaultPBftSignatureThreshold, 0.22)
    // A numeric string, any other string, a Boolean, an array and an object are refused:
    // "parsing Double failed".
    List(
      "\"0.3\"" -> JsonKind.String,
      "\"NaN\"" -> JsonKind.String,
      "\"Infinity\"" -> JsonKind.String,
      "true" -> JsonKind.Boolean,
      "[]" -> JsonKind.Array,
      "{}" -> JsonKind.Object
    ).foreach((raw, found) =>
      assertEquals(
        read(Some(raw)),
        Left(
          ConfigError(
            ConfigProblem.Ancillary(
              ConfigFieldError.NotDouble("configuration", "PBftSignatureThreshold", found)
            )
          )
        ),
        raw
      )
    )
    // No JSON value is NaN: a bare NaN, a YAML string to the reference, is not JSON here.
    read(Some("NaN")) match
      case Left(ConfigError(ConfigProblem.JsonSyntax("configuration", _))) => ()
      case other => fail(s"a bare NaN is refused, not $other")
  }

  test("Genesis sync targets and trusted-state threshold are typed settings") {
    val input = Json.obj(
      "SyncTargetNumberOfRootPeers" -> Json.fromInt(0),
      "SyncTargetNumberOfKnownPeers" -> Json.fromInt(40),
      "SyncTargetNumberOfEstablishedPeers" -> Json.fromInt(8),
      "SyncTargetNumberOfActivePeers" -> Json.fromInt(4),
      "SyncTargetNumberOfKnownBigLedgerPeers" -> Json.fromInt(50),
      "SyncTargetNumberOfEstablishedBigLedgerPeers" -> Json.fromInt(20),
      "SyncTargetNumberOfActiveBigLedgerPeers" -> Json.fromInt(10),
      "MinBigLedgerPeersForTrustedState" -> Json.fromInt(3)
    )
    val settings =
      NodeConfig
        .parse(ReferenceBuild.Default)(input.noSpaces)
        .fold(error => fail(error.message), identity)
        .settings
    val expected = Targets.validated(0, 40, 8, 4, 50, 20, 10).fold(e => fail(e.message), identity)
    assertEquals(
      settings.syncTargets(Targets.sync),
      Right(expected)
    )
    assertEquals(settings.minBigLedgerPeersForTrustedState, 3L)
  }

  /** The access points of the local roots and the bootstrap peers, in order, without repeats. */
  private def configuredPoints(topology: Topology): Vector[String] =
    (topology.localRoots.flatMap(_.accessPoints) ++ topology.bootstrapPeers.getOrElse(
      Vector.empty
    )).distinct
      .map(_.toString)

  test(
    "the public topologies: the peers are the bootstrap peers, the ledger peers start at a slot"
  ) {
    val preview =
      parseTopology(text("preview", "topology.json")).fold(e => fail(e.message), identity)
    assertEquals(configuredPoints(preview), Vector("preview-node.play.dev.cardano.org.:3001"))
    assertEquals(preview.useLedgerAfterSlot, UseLedgerPeers.Use(AfterSlot.After(119231973)))
    assertEquals(preview.peerSnapshotFile, Some("peer-snapshot.json"))
    assertEquals(preview.localRoots.map(_.accessPoints), Vector(Vector.empty))
    assertEquals(preview.localRoots.map(_.hotValency), Vector(1L))
    val mainnet =
      parseTopology(text("mainnet", "topology.json")).fold(e => fail(e.message), identity)
    assertEquals(
      configuredPoints(mainnet),
      Vector("backbone.cardano.iog.io.:3001", "backbone.mainnet.cardanofoundation.org.:3001")
    )
    assertEquals(mainnet.useLedgerAfterSlot, UseLedgerPeers.Use(AfterSlot.After(194140785)))
    val preprod =
      parseTopology(text("preprod", "topology.json")).fold(e => fail(e.message), identity)
    assertEquals(configuredPoints(preprod).size, 1)
  }

  test(
    "local roots come first, then the bootstrap peers, without repeats; both spellings of valency"
  ) {
    val topology = parseTopology(
      """{"localRoots": [{"accessPoints": [{"address": "127.0.0.1", "port": 3001}, {"address": "relay.example", "port": 3002}],
        |  "advertise": true, "valency": 2, "trustable": true},
        |  {"accessPoints": [{"address": "10.0.0.5", "port": 3003}], "hotValency": 1, "warmValency": 2, "behindFirewall": true, "diffusionMode": "InitiatorOnly"}],
        | "publicRoots": [{"accessPoints": [{"address": "public.example", "port": 3004}], "advertise": false}],
        | "bootstrapPeers": [{"address": "relay.example", "port": 3002}, {"address": "boot.example.", "port": 3005}],
        | "useLedgerAfterSlot": 0}""".stripMargin
    )
      .fold(e => fail(e.message), identity)
    assertEquals(
      configuredPoints(topology),
      Vector("127.0.0.1:3001", "relay.example.:3002", "10.0.0.5:3003", "boot.example.:3005")
    )
    assertEquals(topology.localRoots.map(_.hotValency), Vector(2L, 1L))
    assertEquals(topology.localRoots.map(_.warmValency), Vector(2L, 2L))
    assertEquals(topology.localRoots.map(_.trustable), Vector(true, false))
    assertEquals(topology.localRoots.map(_.behindFirewall), Vector(false, true))
    assertEquals(
      topology.localRoots.map(_.diffusionMode),
      Vector(DiffusionMode.InitiatorAndResponder, DiffusionMode.InitiatorOnly)
    )
    assertEquals(topology.useLedgerAfterSlot, UseLedgerPeers.Use(AfterSlot.Always))
  }

  test("the public roots are read with their access points; no bootstrap peers is none") {
    val topology = parseTopology(
      """{"localRoots": [], "publicRoots": [{"accessPoints": [{"address": "public.example", "port": 3004}]}], "bootstrapPeers": null}"""
    )
      .fold(e => fail(e.message), identity)
    assertEquals(
      topology.publicRoots.flatMap(_.accessPoints).map(_.toString),
      Vector("public.example.:3004")
    )
    assertEquals(topology.bootstrapPeers, None)
    assertEquals(topology.useLedgerAfterSlot, UseLedgerPeers.Disabled)
  }

  test("public and bootstrap topology roots accept SRV access points") {
    val topology = parseTopology(
      """{"localRoots": [], "publicRoots": [{"accessPoints": [{"address": "relay.example"}]}], "bootstrapPeers": [{"address": "boot.example"}]}"""
    )
      .fold(e => fail(e.message), identity)
    assertEquals(
      topology.publicRoots.flatMap(_.accessPoints),
      Vector(RelayAccessPoint.Srv(DnsName.fullyQualified("relay.example")))
    )
    assertEquals(
      topology.bootstrapPeers,
      Some(Vector(RelayAccessPoint.Srv(DnsName.fullyQualified("boot.example"))))
    )
  }

  test("each local root group's diffusion mode reaches its root configs; another mode is refused") {
    val topology = parseTopology(
      """{"localRoots": [
          |  {"accessPoints": [{"address": "10.0.0.1", "port": 3001}, {"address": "one.example"}], "valency": 1},
          |  {"accessPoints": [{"address": "10.0.0.2", "port": 3002}, {"address": "two.example"}], "valency": 1,
          |   "diffusionMode": "InitiatorOnly"},
          |  {"accessPoints": [{"address": "10.0.0.3", "port": 3003}], "valency": 1,
          |   "diffusionMode": "InitiatorAndResponder"}],
          | "publicRoots": []}""".stripMargin
    )
      .fold(e => fail(e.message), identity)
    val roots = PeerNetwork.roots(Nil, Some(topology))
    assertEquals(
      roots.local.map(_.members.map(_._2.diffusionMode)),
      List(
        List(DiffusionMode.InitiatorAndResponder, DiffusionMode.InitiatorAndResponder),
        List(DiffusionMode.InitiatorOnly, DiffusionMode.InitiatorOnly),
        List(DiffusionMode.InitiatorAndResponder)
      )
    )
    val other = parseTopology(
      """{"localRoots": [{"accessPoints": [], "valency": 1, "diffusionMode": "ResponderOnly"}], "publicRoots": []}"""
    )
    assertEquals(
      other.left.map(_.problem),
      Left(
        ConfigProblem.Selection(
          "topology diffusionMode",
          "ResponderOnly",
          Set("InitiatorOnly", "InitiatorAndResponder")
        )
      )
    )
  }

  test(
    "a negative slot disables ledger peers; a legacy Producers key is ignored, as aeson ignores it"
  ) {
    val negative =
      parseTopology("""{"localRoots": [], "publicRoots": [], "useLedgerAfterSlot": -1}""")
    assertEquals(negative.map(_.useLedgerAfterSlot), Right(UseLedgerPeers.Disabled))
    // `networkTopologyFromJSON` reads only its own keys (#1554): beside the P2P roots the key
    // changes nothing, and alone it leaves the file without its required localRoots
    val producers = """"Producers": [{"addr": "127.0.0.1", "port": 3001, "valency": 1}]"""
    assertEquals(
      parseTopology(
        s"""{$producers, "localRoots": [], "publicRoots": [], "useLedgerAfterSlot": -1}"""
      ),
      negative
    )
    assert(
      parseTopology(s"{$producers}").left.exists {
        case ConfigError(ConfigProblem.JsonField("topology", "localRoots", _)) => true
        case _                                                                 => false
      },
      "Producers alone has no localRoots"
    )
  }

  test("topology validates bad ports and addresses, missing fields, and no way to progress") {
    def topology(extra: String) =
      parseTopology(s"""{"localRoots": [$extra], "publicRoots": []}""")
    def group(point: String) = s"""{"accessPoints": [$point], "valency": 1}"""
    // An address without a port is an SRV name and is accepted for every root class.
    val srv =
      parseTopology(
        """{"localRoots": [{"accessPoints": [{"address": "local.example"}], "valency": 1}], "publicRoots": []}"""
      )
    val parsed = srv.fold(e => fail(e.message), identity)
    val local: RelayAccessPoint = RelayAccessPoint.Srv(DnsName.fullyQualified("local.example"))
    assertEquals(parsed.localRoots.head.accessPoints, Vector(local))
    val roots = PeerNetwork.roots(Nil, Some(parsed))
    assertEquals(roots.local.head.members.map(_._1), List(local))
    assert(roots.hasPeers)
    assert(topology(group("""{"address": "relay.example", "port": 70000}""")) match {
      case Left(ConfigError(ConfigProblem.TopologyPort(_))) => true
      case _                                                => false
    })
    // a port `FromJSON Int` refuses is no port: `parseMaybe` makes the relay an SRV name (#1552)
    assertEquals(
      topology(group("""{"address": "relay.example", "port": "3001"}"""))
        .map(_.localRoots.flatMap(_.accessPoints)),
      Right(Vector(RelayAccessPoint.Srv(DnsName.fullyQualified("relay.example"))))
    )
    assert(topology(group("""{"address": "0.0.0.0", "port": 3001}""")) match {
      case Left(ConfigError(ConfigProblem.UnspecifiedDestination(_))) => true
      case _                                                          => false
    })
    // a domain is kept as written, a dot appended, whatever its name, as `RelayAccessDomain
    // (fullyQualified address) port` (`RelayAccessPoint.hs:78-85` at ouroboros-network c45735a5):
    // only its lookup fails (#1555)
    assertEquals(
      topology(group("""{"address": "", "port": 3001}"""))
        .map(_.localRoots.flatMap(_.accessPoints)),
      Right(Vector(RelayAccessPoint.Domain(DnsName.fullyQualified(""), port"3001")))
    )
    assert(
      topology("""{"accessPoints": []}""") match {
        case Left(ConfigError(ConfigProblem.MissingValency)) => true
        case _                                               => false
      },
      "valency is required"
    )
    assert(
      parseTopology("""{"publicRoots": []}""") match {
        case Left(ConfigError(ConfigProblem.JsonField(_, _, _))) => true
        case _                                                   => false
      },
      "localRoots is required"
    )
    assert(
      parseTopology("""{"localRoots": []}""") match {
        case Left(ConfigError(ConfigProblem.JsonField(_, _, _))) => true
        case _                                                   => false
      },
      "publicRoots is required"
    )
    assertEquals(
      parseTopology("""{"localRoots": [], "publicRoots": [], "useLedgerAfterSlot": "x"}""").left
        .map(_.problem),
      Left(
        ConfigProblem.TopologyNumber(
          xyz.kd5ujc.scarab.ledger.TopologyNumberField.UseLedgerAfterSlot,
          NumberError.TypeMismatch(JsonKind.String)
        )
      )
    )
    assert(parseTopology("[]") match {
      case Left(ConfigError(ConfigProblem.ExpectedObject(_, _))) => true
      case _                                                     => false
    })
    // an empty bootstrap list and no trustable local root: nothing to make progress from
    assert(parseTopology("""{"localRoots": [], "publicRoots": [], "bootstrapPeers": []}""") match {
      case Left(ConfigError(ConfigProblem.UntrustedBootstrap)) => true
      case _                                                   => false
    })
    // a trustable group counts only with an access point (`isValidTrustedPeerConfiguration`,
    // cardano-diffusion 1.1.1.0 `Cardano/Network/Diffusion/Topology.hs` 29-40)
    assertEquals(
      parseTopology(
        """{"localRoots": [{"accessPoints": [], "valency": 1, "trustable": true}], "publicRoots": [], "bootstrapPeers": []}"""
      ).left
        .map(_.problem),
      Left(ConfigProblem.UntrustedBootstrap),
      "a trustable group with no access point is no trustable peer"
    )
    assert(
      parseTopology(
        """{"localRoots": [{"accessPoints": [{"address": "127.0.0.1", "port": 3001}], "valency": 1, "trustable": true}], "publicRoots": [], "bootstrapPeers": []}"""
      ).isRight
    )
    assert(
      parseTopology(
        """{"localRoots": [{"accessPoints": [{"address": "relays.example"}], "valency": 1, "trustable": true}], "publicRoots": [], "bootstrapPeers": []}"""
      ).isRight,
      "an SRV access point is an access point"
    )
  }

  test(
    "the official topologies in Genesis mode: the bootstrap peers dropped with the reference's warning, the snapshot required"
  ) {
    networks.foreach { network =>
      val beside = Files.createTempDirectory(s"config-suite-genesis-$network")
      val topology = beside.resolve("topology.json")
      Files.copy(dir(network).resolve("topology.json"), topology)
      val options = Main
        .parse(
          List(
            "follow",
            "--config",
            dir(network).resolve("config.json").toString,
            "--topology",
            topology.toString
          )
        )
        .fold(error => fail(error.message), identity)
      val setup = Main.nodeSetup(options).fold(e => fail(e.message), identity)
      assertEquals(setup.config.settings.consensusMode, ConsensusMode.GenesisMode, network)
      val read = Main.readTopology(options, setup).fold(e => fail(e.message), identity)
      assertEquals(
        read.map(_.notices),
        Some(List(TopologyNotice.BootstrapPeersInGenesisMode)),
        s"$network: the one warning of a relay with ledger peers and a snapshot"
      )
      assertEquals(read.map(_.topology.bootstrapPeers), Some(None), s"$network: no bootstrap peer")
      // the topology names `peer-snapshot.json`, which the reference's Genesis mode must read at
      // start (`Run.hs` 733-736): without it the node stops
      assert(
        Main.configured(options).left.exists {
          case ConfigError(
                ConfigProblem.PeerSnapshot(
                  PeerSnapshotRefusal.UnreadableSnapshot(PeerSnapshotError.Unreadable(_, _))
                )
              ) =>
            true
          case _ => false
        },
        s"$network: a Genesis start without its snapshot stops"
      )
      Files.writeString(
        beside.resolve("peer-snapshot.json"),
        s"""{"NodeToClientVersion": 23, "NetworkMagic": ${setup.identity.magic},
           | "Point": {"blockPointSlot": 300000000, "blockPointHash": "${"ab" * 32}"},
           | "bigLedgerPools": [{"accumulatedStake": 1, "relativeStake": 1,
           |   "relays": [{"address": "127.0.0.1", "port": 3001}]}]}""".stripMargin
      )
      val (completed, _, loaded) = Main.configured(options).fold(e => fail(e.message), identity)
      assertEquals(completed.peers, Nil, s"$network: no root peer, only big ledger peers")
      assertEquals(loaded.flatMap(_.bootstrapPeers), None, s"$network: no bootstrap peer")
      val roots = completed.roots.getOrElse(fail("no roots"))
      assertEquals(roots.bootstrapConfigured, false, s"$network: bootstrap peers not in use")
      assert(roots.ledgerPeers, s"$network: ledger peers on")
      assert(completed.snapshot.snapshot.isDefined, s"$network: the snapshot loaded")
    }
  }

  test("an unreadable topology retains the path and original file-system cause") {
    val path = Path.of("/nonexistent/topology.json")
    assert(Topology.read(path).left.exists {
      case ConfigError(ConfigProblem.FileRead(file, cause: java.nio.file.NoSuchFileException)) =>
        file == path.toString && cause.getFile == path.toString
      case _ => false
    })
  }

  test(
    "the flags: --config replaces --genesis-dir, --topology replaces --peer, and one of each is needed"
  ) {
    val viaFiles =
      Main.parse(List("follow", "--config", "/c/config.json", "--topology", "/c/topology.json"))
    assert(viaFiles.isRight, viaFiles.toString)
    assertEquals(viaFiles.toOption.get.genesisDir, None)
    assertEquals(viaFiles.toOption.get.configFile, Some(Path.of("/c/config.json")))
    assert(
      Main.parse(List("follow", "--config", "/c/config.json", "--peer", "127.0.0.1:3001")).isRight
    )
    assert(
      Main.parse(List("follow", "--genesis-dir", "/g", "--topology", "/c/topology.json")).isRight
    )
    assert(
      Main.parse(List("follow", "--topology", "/c/topology.json")) match {
        case Left(ConfigError(ConfigProblem.RequiredOneOf(_))) => true
        case _                                                 => false
      },
      "no genesis"
    )
    assert(
      Main.parse(List("follow", "--config", "/c/config.json")) match {
        case Left(ConfigError(ConfigProblem.RequiredOneOf(_))) => true
        case _                                                 => false
      },
      "no peers"
    )
    assert(Main.parse(List("follow", "--config", "a", "--config", "b", "--peer", "x:1")) match {
      case Left(ConfigError(ConfigProblem.WithUsage(ConfigProblem.DuplicateFlag(_), _))) => true
      case _                                                                             => false
    })
  }

  /** A temporary directory, removed after the test whatever its outcome. */
  private val directory = FunFixture[Path](
    _ => Files.createTempDirectory("config-suite-snapshot"),
    d => Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(Files.delete(_))
  )

  directory.test(
    "the build of the options reaches the peer snapshot's stakes through the start's topology roots (#1547)"
  ) { root =>
    // a stake object's numerator at exponent -1025 is read under 11.1 and refused under 11.2 and
    // Leios, which in PraosMode (this configuration's) ignores the file
    List("byron", "shelley", "alonzo", "conway").foreach { n =>
      Files.copy(dir("preview").resolve(s"$n-genesis.json"), root.resolve(s"$n-genesis.json"))
    }
    Files.copy(dir("preview").resolve("checkpoints.json"), root.resolve("checkpoints.json"))
    val preview = parser
      .parse(text("preview", "config.json"))
      .fold(error => fail(error.toString), identity)
    val config = Files.writeString(
      root.resolve("config.json"),
      preview.deepMerge(Json.obj("ConsensusMode" -> Json.fromString("PraosMode"))).noSpaces
    )
    Files.writeString(
      root.resolve("peer-snapshot.json"),
      s"""{"NodeToClientVersion": 23, "NetworkMagic": 2, "Point": {"blockPointSlot": 1, "blockPointHash": "${"ab" * 32}"}, "bigLedgerPools": [{"accumulatedStake": {"numerator": 1${"0" * 1025}e-1025, "denominator": 1}, "relativeStake": 1, "relays": [{"address": "127.0.0.1", "port": 3001}]}]}"""
    )
    val topology = Files.writeString(
      root.resolve("topology.json"),
      """{"localRoots": [], "publicRoots": [], "useLedgerAfterSlot": 0, "peerSnapshotFile": "peer-snapshot.json"}"""
    )
    val options = Main
      .parse(
        List(
          "follow",
          "--config",
          config.toString,
          "--topology",
          topology.toString,
          "--peer",
          "127.0.0.1:9"
        )
      )
      .fold(e => fail(e.message), identity)
    val (_, setup, _) = Main.configured(options).fold(e => fail(e.message), identity)
    def snapshotUnder(build: ReferenceBuild) =
      val requested = options.copy(referenceBuild = build)
      Main
        .readTopology(requested, setup)
        .flatMap(read => Main.topologyRoots(requested, setup, read.map(_.topology)))
        .map(_._2)
        .fold(e => fail(e.message), identity)
    assertEquals(
      snapshotUnder(ReferenceBuild.Release11_1).snapshot.map(_.pools.map(_.accumulated.share)),
      Some(Vector(xyz.kd5ujc.scarab.codec.Rational.one))
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        snapshotUnder(build),
        SnapshotUse.Ignored(
          PeerSnapshotError.Number(
            "bigLedgerPools[0].accumulatedStake",
            NumberError.InComponent(
              xyz.kd5ujc.scarab.ledger.json.RatioKey.Numerator,
              NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025))
            )
          )
        ),
        build.name
      )
    )
  }

  test(
    "the options are completed from the files: peers after the flags' ones, socket and database only with --config"
  ) {
    val praos = Files.createTempDirectory("config-suite-praos")
    List("byron", "shelley", "alonzo", "conway").foreach { n =>
      Files.copy(dir("preview").resolve(s"$n-genesis.json"), praos.resolve(s"$n-genesis.json"))
    }
    Files.copy(dir("preview").resolve("checkpoints.json"), praos.resolve("checkpoints.json"))
    val preview = parser
      .parse(text("preview", "config.json"))
      .fold(error => fail(error.toString), identity)
    Files.writeString(
      praos.resolve("config.json"),
      preview.deepMerge(Json.obj("ConsensusMode" -> Json.fromString("PraosMode"))).noSpaces
    )
    val config = praos.resolve("config.json")
    val topology = dir("preview").resolve("topology.json")
    val options = Main
      .parse(
        List(
          "follow",
          "--config",
          config.toString,
          "--topology",
          topology.toString,
          "--peer",
          "127.0.0.1:9"
        )
      )
      .toOption
      .get
    val (completed, setup, loaded) = Main.configured(options).fold(e => fail(e.message), identity)
    assertEquals(
      completed.peers.map(_.toString),
      List("127.0.0.1:9")
    )
    assertEquals(
      completed.roots.flatMap(_.bootstrap).map(_.map(_.toString)),
      Some(Vector("preview-node.play.dev.cardano.org.:3001")),
      "the topology's peers are roots, not command-line peers"
    )
    assertEquals(setup.identity.magic, 2L)
    assert(loaded.isDefined)
    val topologyA = Files.createTempFile("topology-a", ".json")
    val topologyB = Files.createTempFile("topology-b", ".json")
    Files.writeString(
      topologyA,
      """{"localRoots": [], "publicRoots": [{"accessPoints": [{"address": "a.example", "port": 3001}]}]}"""
    )
    Files.writeString(
      topologyB,
      """{"localRoots": [], "publicRoots": [{"accessPoints": [{"address": "b.example", "port": 3002}]}]}"""
    )
    val requestedA = options.copy(topologyFile = Some(topologyA))
    val (_, reloadSetup, _) = Main.configured(requestedA).fold(e => fail(e.message), identity)
    val (_, rootsA) = Main
      .topologyRoots(requestedA, reloadSetup)
      .fold(e => fail(e.message), identity)
    val requestedB = requestedA.copy(topologyFile = Some(topologyB))
    val (_, rootsB) = Main
      .topologyRoots(requestedB, reloadSetup)
      .fold(e => fail(e.message), identity)
    assertEquals(rootsA.public.keySet.map(_.toString), Set("a.example.:3001"))
    assertEquals(rootsB.public.keySet.map(_.toString), Set("b.example.:3002"))
    assertEquals(
      rootsB.local.flatMap(_.members.map(_._1.toString)),
      List("127.0.0.1:9")
    )
    // a snapshot name the JDK cannot make a path of is a typed refusal, which a SIGHUP reload
    // logs and survives, not an exception that escapes the reload (#953)
    val topologyNul = Files.createTempFile("topology-nul", ".json")
    Files.writeString(
      topologyNul,
      "{\"localRoots\": [], \"publicRoots\": [], \"peerSnapshotFile\": \"snap\\u0000.json\"}"
    )
    assertEquals(
      Main
        .topologyRoots(requestedA.copy(topologyFile = Some(topologyNul)), reloadSetup)
        .left
        .map(_.message),
      Left("config: cannot name the file snap\u0000.json: Nul character not allowed")
    )
    // the file's defaults for the flags (here none are set), and a flag wins over the file
    val withSettings = Files.createTempDirectory("config-suite-settings")
    Files.copy(dir("preview").resolve("checkpoints.json"), withSettings.resolve("checkpoints.json"))
    List("byron", "shelley", "alonzo", "conway").foreach { n =>
      Files.copy(
        dir("preview").resolve(s"$n-genesis.json"),
        withSettings.resolve(s"$n-genesis.json")
      )
    }
    val edited = parser
      .parse(text("preview", "config.json"))
      .toOption
      .get
      .deepMerge(
        Json.obj(
          "SocketPath" -> Json.fromString("/s/node.socket"),
          "DatabasePath" -> Json.fromString("/d"),
          "MempoolCapacityBytesOverride" -> Json.fromLong(3000000)
        )
      )
    Files.writeString(withSettings.resolve("config.json"), edited.noSpaces)
    val bare = Main
      .parse(
        List(
          "follow",
          "--config",
          withSettings.resolve("config.json").toString,
          "--peer",
          "127.0.0.1:9"
        )
      )
      .toOption
      .get
    val (fromFile, _, _) = Main.configured(bare).fold(e => fail(e.message), identity)
    assertEquals(fromFile.localSocket, Some("/s/node.socket"))
    assertEquals(fromFile.db, Some(Path.of("/d")))
    assertEquals(fromFile.mempoolBytes, Word32.fromLong(3000000))
    val five = Word32.fromLong(5)
    // a flag wins over the file; `SocketPath` is taken at all only by Scarab, an approved
    // deviation (#949: the reference's command line always replaces it)
    val flagged = bare.copy(
      localSocket = Some("/mine.socket"),
      db = Some(Path.of("/mine")),
      mempoolBytes = five
    )
    val (overridden, _, _) = Main.configured(flagged).fold(e => fail(e.message), identity)
    assertEquals(
      (overridden.localSocket, overridden.db, overridden.mempoolBytes),
      (Some("/mine.socket"), Some(Path.of("/mine")), five)
    )
    // a topology that names no peer, and no --peer: the node starts with no root, as the
    // reference does (`readTopologyFile` has no such check; its own
    // `testnet-template-topology-empty-p2p.json` is such a topology)
    val empty = Files.createTempFile("topology", ".json")
    Files.writeString(
      empty,
      """{"localRoots": [], "publicRoots": [], "bootstrapPeers": null}"""
    )
    val nobody = Main
      .parse(List("follow", "--config", config.toString, "--topology", empty.toString))
      .toOption
      .get
    val (alone, _, _) = Main.configured(nobody).fold(e => fail(e.message), identity)
    assertEquals(alone.peers, Nil, "no peer to follow")
    val aloneRoots = alone.roots.getOrElse(fail("no roots"))
    assertEquals(
      (aloneRoots.local.flatMap(_.members), aloneRoots.public, aloneRoots.bootstrap),
      (Nil, TestRoots.none, None),
      "no root of any kind"
    )
    // Genesis mode with bootstrap peers: they are dropped, as the reference reverts to
    // `DontUseBootstrapPeers` with a warning (`TopologyP2P.hs` 103-108)
    val bootstrap = Files.createTempFile("genesis-topology", ".json")
    Files.writeString(
      bootstrap,
      """{"localRoots": [], "publicRoots": [], "bootstrapPeers": [{"address":"127.0.0.1","port":3001}]}"""
    )
    val genesisMode = Main
      .parse(
        List(
          "follow",
          "--config",
          dir("preview").resolve("config.json").toString,
          "--topology",
          bootstrap.toString
        )
      )
      .fold(error => fail(error.message), identity)
    val (genesisOptions, _, genesisTopology) =
      Main.configured(genesisMode).fold(e => fail(e.message), identity)
    assertEquals(genesisTopology.map(_.bootstrapPeers), Some(None), "the bootstrap peers dropped")
    assertEquals(genesisOptions.peers, Nil, "the bootstrap peer is not followed")
    assertEquals(
      genesisOptions.roots.map(_.bootstrapConfigured),
      Some(false),
      "bootstrap peers are not in use"
    )
    // the same settings in a genesis directory's configuration are not applied
    val directoryMode = Main
      .parse(List("follow", "--genesis-dir", withSettings.toString, "--peer", "127.0.0.1:9"))
      .toOption
      .get
    val (plain, _, _) = Main.configured(directoryMode).fold(e => fail(e.message), identity)
    assertEquals((plain.localSocket, plain.db, plain.mempoolBytes), (None, None, None))
  }

  /** The devnet's configuration without `ExperimentalHardForksEnabled`, with `changed`. */
  private def devnetConfig(changed: (String, Option[Json])*): String =
    val path = Path.of("fixtures", "dijkstra-devnet-w49", "genesis", "config.json")
    val top = parser
      .parse(Files.readString(path))
      .toOption
      .flatMap(_.asObject)
      .getOrElse(fail("not an object"))
      .remove("ExperimentalHardForksEnabled")
    Json
      .fromJsonObject(changed.foldLeft(top) { case (o, (key, value)) =>
        value.fold(o.remove(key))(o.add(key, _))
      })
      .noSpaces

  test("Dijkstra's keys are read without the setting under the 12.0 build only") {
    val off = Some(Json.False)
    for
      build <- ReferenceBuild.values
      setting <- Vector(None, off)
    do
      val config = NodeConfig
        .parse(build)(devnetConfig("ExperimentalHardForksEnabled" -> setting), strict = true)
        .fold(e => fail(e.message), identity)
      val read = (
        config.files.dijkstra,
        config.hashes.dijkstra.map(_.hex),
        config.settings.dijkstraHardForkEpoch
      )
      val expected = build match
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          (None, None, None)
        case ReferenceBuild.Release12_0 =>
          (
            Some("dijkstra-genesis.json"),
            Some("3b0949d6d6a76e5b487e1fe982a04db5ca8816102e36a87094e65f3055ca8904"),
            Some(BigInt(1))
          )
      assertEquals(read, expected, build.name)
  }

  test("the 12.0 build requires the Dijkstra genesis file, not its hash, and a directory's name") {
    val build = ReferenceBuild.Release12_0
    val unnamed = devnetConfig("DijkstraGenesisFile" -> None, "DijkstraGenesisHash" -> None)
    assertEquals(
      NodeConfig.parse(build)(unnamed, strict = true).left.map(_.problem),
      Left(ConfigProblem.MissingField("configuration", "DijkstraGenesisFile"))
    )
    assertEquals(
      NodeConfig.parse(build)(unnamed).map(_.files.dijkstra),
      Right(Some("dijkstra-genesis.json")),
      "a genesis directory's standard name"
    )
    // the other builds name none, even where the setting has them read the genesis
    val enabled = devnetConfig(
      "DijkstraGenesisFile" -> None,
      "DijkstraGenesisHash" -> None,
      "ExperimentalHardForksEnabled" -> Some(Json.True)
    )
    ReferenceBuild.values.filterNot(_ == build).foreach { other =>
      assertEquals(NodeConfig.parse(other)(enabled).map(_.files.dijkstra), Right(None), other.name)
      assertEquals(
        NodeConfig.parse(other)(enabled, strict = true).left.map(_.problem),
        Left(ConfigProblem.MissingField("configuration", "DijkstraGenesisFile")),
        other.name
      )
    }
    val unhashed = devnetConfig("DijkstraGenesisHash" -> None)
    assertEquals(
      NodeConfig
        .parse(build)(unhashed, strict = true)
        .map(c => (c.files.dijkstra, c.hashes.dijkstra)),
      Right((Some("dijkstra-genesis.json"), None))
    )
  }

  test("without the setting only the 12.0 build reaches Dijkstra: at the epoch, or by version 12") {
    val genesis = Path.of("fixtures", "dijkstra-devnet-w49", "genesis")
    def forks(build: ReferenceBuild, text: String) =
      NodeSetup
        .fromFiles(build)(name =>
          if name == "config.json" then Some(text.getBytes("UTF-8"))
          else
            Option.when(Files.exists(genesis.resolve(name)))(
              Files.readAllBytes(genesis.resolve(name))
            )
        )
        .fold(e => fail(e.message), _.praos.forks)
    val atEpoch = devnetConfig()
    val byVersion = devnetConfig("TestDijkstraHardForkAtEpoch" -> None)
    ReferenceBuild.values.foreach { build =>
      val read = Vector(atEpoch, byVersion).map(forks(build, _))
      val expected = build match
        case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 | ReferenceBuild.Leios =>
          Vector((11, None), (11, None))
        case ReferenceBuild.Release12_0 =>
          Vector((12, Some(ForkTrigger.AtEpoch(BigInt(1)))), (12, Some(ForkTrigger.AtVersion(12))))
      assertEquals(
        read.map(f => (f.maxMajorProtVer, f.trigger(Era.Dijkstra))),
        expected,
        build.name
      )
    }
  }
