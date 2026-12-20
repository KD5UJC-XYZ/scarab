// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.state.Word64
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.ledger.ConfigNumberField
import xyz.kd5ujc.scarab.ledger.ConfigProblem
import xyz.kd5ujc.scarab.ledger.json.{NumberError, Scientific}

class LeiosSettingsSuite extends FunSuite:
  private def read(text: String): ConfigSettings =
    NodeConfig.parse(ReferenceBuild.Default)(text).fold(e => fail(e.message), _.settings)

  private val snapshotBuilds = List(
    ReferenceBuild.Release11_1 -> BigInt(600),
    ReferenceBuild.Release11_2 -> BigInt(21600),
    ReferenceBuild.Leios -> BigInt(21600)
  )

  snapshotBuilds.foreach { (build, maximum) =>
    test(
      s"${build.name}: omitted, Mithril and incomplete delay settings use the binary's defaults"
    ) {
      val inputs = List(
        "{}",
        """{"LedgerDB":null}""",
        """{"LedgerDB":{}}""",
        """{"LedgerDB":{"Snapshots":{}}}""",
        """{"LedgerDB":{"Snapshots":"Mithril"}}""",
        """{"LedgerDB":{"MinDelay":90000}}""",
        """{"LedgerDB":{"MaxDelay":-1}}""",
        """{"LedgerDB":{"Snapshots":{"MinDelay":90000}}}""",
        """{"LedgerDB":{"Snapshots":{"MaxDelay":-1}}}"""
      )
      inputs.foreach { input =>
        val settings =
          NodeConfig.parse(build)(input).fold(e => fail(e.message), _.settings.ledgerDb.snapshots)
        assertEquals(settings.minimumDelaySeconds, BigInt(300), input)
        assertEquals(settings.maximumDelaySeconds, maximum, input)
      }
    }

    test(
      s"${build.name}: a complete explicit delay pair wins, including the other build's default"
    ) {
      List(BigInt(-1), BigInt(600), BigInt(21600)).foreach { explicit =>
        val fields = s"""{"MinDelay":-20,"MaxDelay":$explicit}"""
        List(s"""{"LedgerDB":$fields}""", s"""{"LedgerDB":{"Snapshots":$fields}}""").foreach {
          input =>
            val settings = NodeConfig
              .parse(build)(input)
              .fold(e => fail(e.message), _.settings.ledgerDb.snapshots)
            assertEquals(settings.minimumDelaySeconds, BigInt(-20), input)
            assertEquals(settings.maximumDelaySeconds, explicit, input)
        }
      }
      assert(NodeConfig.parse(build)("""{"LedgerDB":{"MinDelay":10,"MaxDelay":9}}""") match {
        case Left(
              ConfigError(ConfigProblem.Ancillary(ConfigFieldError.SnapshotDelayRange(_, _)))
            ) =>
          true
        case _ => false
      })
    }
  }

  test("Double bit patterns agree with the executed aeson 2.3.1.0 and scientific 0.3.8.1 reader") {
    // ghc -package aeson -e: fmap GHC.Float.castDoubleToWord64 (eitherDecode input :: Either String Double)
    val cases = List(
      "0" -> "0",
      "-0" -> "0",
      "0.1" -> "4591870180066957722",
      "0.84551240822557006" -> "4605790918278520032",
      "2.2250738585072011e-308" -> "4503599627370495",
      "5e-324" -> "1",
      "1e400" -> "9218868437227405312",
      "-1e400" -> "18442240474082181120",
      "10e9223372036854775807" -> "9218868437227405312",
      "-10e9223372036854775807" -> "18442240474082181120",
      "10e-9223372036854775808" -> "0",
      "0e9223372036854775807" -> "0",
      "1e18446744073709551616" -> "4607182418800017408"
    )
    cases.foreach { (input, bits) =>
      val value = read(s"""{"EgressBudgetMbps":$input}""").leios.egressBudgetMbps
      assertEquals(
        java.lang.Long.toUnsignedString(java.lang.Double.doubleToRawLongBits(value)),
        bits
      )
    }
  }

  test("absent and null optional settings use reference defaults without unused-setting warnings") {
    val absent = read("{}")
    val nulled = read(
      """{"EgressBudgetMbps":null,"LeiosDbConfig":null,"LeiosAdaptiveEndorsements":null,"LedgerDB":null}"""
    )
    assertEquals(absent, nulled)
    assertEquals(absent.leios, LeiosSettings())
    assertEquals(absent.ledgerDb, LedgerDbSettings())
    assertEquals(absent.unsupported, Nil)
  }

  test("Dijkstra fields are ignored unless experimental hard forks are enabled") {
    val invalid =
      """"DijkstraGenesisFile":5,"DijkstraGenesisHash":false,"TestDijkstraHardForkAtEpoch":-1,"TestDijkstraHardForkAtVersion":[]"""
    val disabled = NodeConfig
      .parse(ReferenceBuild.Default)("{" + invalid + "}")
      .fold(e => fail(e.message), identity)
    assertEquals(disabled.files.dijkstra, None)
    assertEquals(disabled.hashes.dijkstra, None)
    assertEquals(disabled.settings.dijkstraHardForkEpoch, None)
    assertEquals(disabled.settings.dijkstraHardForkVersion, None)
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          "{\"ExperimentalHardForksEnabled\":true," + invalid + "}"
        )) match {
        case Left(
              ConfigError(
                ConfigProblem
                  .ConfigNumber(ConfigNumberField.DijkstraHardForkAtEpoch, NumberError.NotWord64(_))
              )
            ) =>
          true
        case _ => false
      }
    )
  }

  test("enabled Dijkstra triggers retain the full unsigned Word64 range") {
    val settings = read(
      """{"ExperimentalHardForksEnabled":true,"TestDijkstraHardForkAtEpoch":18446744073709551615,"TestDijkstraHardForkAtVersion":1.2e1}"""
    )
    assertEquals(settings.dijkstraHardForkEpoch, Some(Word64.max.toBigInt))
    assertEquals(settings.dijkstraHardForkVersion, Some(BigInt(12)))
    for key <- List("TestDijkstraHardForkAtEpoch", "TestDijkstraHardForkAtVersion") do
      for value <- List("-1", "18446744073709551616", "1.1", "\"12\"") do
        assert(
          (NodeConfig
            .parse(ReferenceBuild.Default)(
              s"""{"ExperimentalHardForksEnabled":true,"$key":$value}"""
            )) match {
            case Left(
                  ConfigError(
                    ConfigProblem.ConfigNumber(
                      xyz.kd5ujc.scarab.ledger.ConfigNumberField.DijkstraHardForkAtEpoch,
                      xyz.kd5ujc.scarab.ledger.json.NumberError.NotWord64(_)
                    )
                  )
                ) | Left(
                  ConfigError(
                    ConfigProblem.ConfigNumber(
                      xyz.kd5ujc.scarab.ledger.ConfigNumberField.DijkstraHardForkAtEpoch,
                      xyz.kd5ujc.scarab.ledger.json.NumberError.TypeMismatch(_)
                    )
                  )
                ) | Left(
                  ConfigError(
                    ConfigProblem.ConfigNumber(
                      xyz.kd5ujc.scarab.ledger.ConfigNumberField.DijkstraHardForkAtVersion,
                      xyz.kd5ujc.scarab.ledger.json.NumberError.NotWord64(_)
                    )
                  )
                ) | Left(
                  ConfigError(
                    ConfigProblem.ConfigNumber(
                      xyz.kd5ujc.scarab.ledger.ConfigNumberField.DijkstraHardForkAtVersion,
                      xyz.kd5ujc.scarab.ledger.json.NumberError.TypeMismatch(_)
                    )
                  )
                ) =>
              true
            case _ => false
          }
        )
  }

  test("the release backend parser requires its selector; W49 ignores the historical offer lead") {
    assertEquals(
      read("""{"LeiosDbConfig":{"Backend":"InMemory"},"LeiosMinOfferLead":0}""").leios.database,
      LeiosDbBackend.InMemory
    )
    for value <- List("{}", "{\"Backend\":null}", "{\"Backend\":\"Other\"}", "\"SQLite\"") do
      assert(NodeConfig.parse(ReferenceBuild.Default)(s"""{"LeiosDbConfig":$value}""") match {
        case Left(ConfigError(ConfigProblem.ExpectedObject(_, _))) |
            Left(ConfigError(ConfigProblem.MissingField(_, _))) |
            Left(ConfigError(ConfigProblem.Selection(_, _, _))) =>
          true
        case _ => false
      })
    // rc-2026w49's node reads no `LeiosMinOfferLead` (cardano-node 78843ec2
    // `cardano-node/src/Cardano/Node/Configuration/POM.hs`), so no value of it is refused
    for value <- List("-1", "18446744073709551616", "0.5", "\"1\"") do
      val text = s"""{"LeiosMinOfferLead":$value}"""
      assert(NodeConfig.parse(ReferenceBuild.Leios)(text).isRight)
      assert(NodeConfig.parse(ReferenceBuild.Release11_1)(text).isLeft)
      assert(NodeConfig.parse(ReferenceBuild.Release11_2)(text).isLeft)
  }

  test("Word64 and signed Int settings refuse normalization overflow as the reference does") {
    for value <- List(
        "10e9223372036854775807",
        "100e9223372036854775806",
        "-10e9223372036854775807"
      )
    do
      for config <- List(
          s"""{"ExperimentalHardForksEnabled":true,"TestDijkstraHardForkAtEpoch":$value}""",
          s"""{"LedgerDB":{"QueryBatchSize":$value}}"""
        )
      do
        assert(
          NodeConfig.parse(ReferenceBuild.Default)(config) match {
            case Left(
                  ConfigError(
                    ConfigProblem.Ancillary(xyz.kd5ujc.scarab.node.ConfigFieldError.Number(_, _, _))
                  )
                ) | Left(
                  ConfigError(
                    ConfigProblem.ConfigNumber(
                      xyz.kd5ujc.scarab.ledger.ConfigNumberField.DijkstraHardForkAtEpoch,
                      xyz.kd5ujc.scarab.ledger.json.NumberError.NotWord64(_)
                    )
                  )
                ) =>
              true
            case _ => false
          },
          config
        )
  }

  test("release builds retain the historical adaptive configuration fields") {
    for build <- List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2) do
      val w49Only = """{"LeiosAdaptiveEndorsements":{"Decrease":"auto","Increase":false}}"""
      val settings = NodeConfig.parse(build)(w49Only).fold(e => fail(e.message), _.settings)
      assert(settings.unsupported.contains("LeiosAdaptiveEndorsements: recognised but unused"))
      for key <- List("GainP", "Attack", "Release", "MinScale", "AliveWindow") do
        val malformed = s"""{"LeiosAdaptiveEndorsements":{"Enabled":false,"$key":"auto"}}"""
        assert(NodeConfig.parse(build)(malformed).isLeft, s"${build.name}: $key")
  }

  test("adaptive presence enables w49's defaults, and disabled settings still parse every field") {
    def readW49(text: String) =
      NodeConfig.parse(ReferenceBuild.Leios)(text).fold(e => fail(e.message), _.settings)
    // `FromJSON LeiosAdaptiveEndorsements`, cardano-node 2d43d1c5
    // `cardano-node/src/Cardano/Node/Configuration/Leios.hs:30-38`
    assertEquals(
      readW49("""{"LeiosAdaptiveEndorsements":{}}""").leios.adaptiveEndorsements,
      Some(LeiosAdaptiveEndorsements.Config.default)
    )
    assertEquals(
      readW49(
        """{"LeiosAdaptiveEndorsements":{"Enabled":false,"Decrease":0.5}}"""
      ).leios.adaptiveEndorsements,
      None
    )
    // rc-2026w44's keys are no keys of w49's: read as any other key the reference does not know
    assertEquals(
      readW49(
        """{"LeiosAdaptiveEndorsements":{"GainP":2,"AliveWindow":20}}"""
      ).leios.adaptiveEndorsements,
      Some(LeiosAdaptiveEndorsements.Config.default)
    )
    for (key, value) <- List(
        "Decrease" -> "\"x\"",
        "MinScale" -> "true",
        "Enabled" -> "0"
      )
    do
      assert(
        (NodeConfig
          .parse(ReferenceBuild.Leios)(
            s"""{"LeiosAdaptiveEndorsements":{"Enabled":false,"$key":$value}}"""
          )) match {
          case Left(
                ConfigError(
                  ConfigProblem.Ancillary(
                    xyz.kd5ujc.scarab.node.ConfigFieldError.NotDouble(_, _, _)
                  )
                )
              ) | Left(
                ConfigError(
                  ConfigProblem.Ancillary(xyz.kd5ujc.scarab.node.ConfigFieldError.Number(_, _, _))
                )
              ) | Left(ConfigError(ConfigProblem.JsonField(_, _, _))) =>
            true
          case _ => false
        }
      )
    assertEquals(
      readW49(
        """{"LeiosAdaptiveEndorsements":{"Decrease":0.5,"Increase":0.05,"MinScale":0.2}}"""
      ).leios.adaptiveEndorsements,
      Some(LeiosAdaptiveEndorsements.Config(0.5, 0.05, 0.2))
    )
  }

  test("Double uses aeson's infinity strings and has no positivity or finite-value constraint") {
    assertEquals(
      read("""{"EgressBudgetMbps":"+inf"}""").leios.egressBudgetMbps,
      Double.PositiveInfinity
    )
    assertEquals(
      read("""{"EgressBudgetMbps":"-inf"}""").leios.egressBudgetMbps,
      Double.NegativeInfinity
    )
    assertEquals(
      read("""{"EgressBudgetMbps":1e400}""").leios.egressBudgetMbps,
      Double.PositiveInfinity
    )
    assertEquals(read("""{"EgressBudgetMbps":-2.5}""").leios.egressBudgetMbps, -2.5)
    for value <- List("\"250\"", "\"Infinity\"", "\"NaN\"", "true", "[]") do
      assert(NodeConfig.parse(ReferenceBuild.Default)(s"""{"EgressBudgetMbps":$value}""") match {
        case Left(ConfigError(ConfigProblem.Ancillary(ConfigFieldError.NotDouble(_, _, _)))) => true
        case _ => false
      })
  }

  test("nested snapshots win over deprecated keys, but malformed top-level values still fail") {
    val settings = read(
      """{"SnapshotInterval":10,"NumOfDiskSnapshots":3,"LedgerDB":{"Snapshots":{"SnapshotInterval":20,"NumOfDiskSnapshots":4}}}"""
    ).ledgerDb
    val expected =
      read("""{"LedgerDB":{"Snapshots":{"SnapshotInterval":20,"NumOfDiskSnapshots":4}}}""").ledgerDb
    assertEquals(settings.snapshots, expected.snapshots)
    assertEquals(settings.deprecated, List("SnapshotInterval", "NumOfDiskSnapshots"))
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          """{"SnapshotInterval":0,"LedgerDB":{"Snapshots":{"SnapshotInterval":20}}}"""
        )) match {
        case Left(ConfigError(ConfigProblem.Ancillary(ConfigFieldError.Number(_, _, _)))) => true
        case _                                                                            => false
      }
    )
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          """{"SnapshotInterval":10,"LedgerDB":{"Snapshots":{"SnapshotInterval":0}}}"""
        )) match {
        case Left(ConfigError(ConfigProblem.Ancillary(ConfigFieldError.Number(_, _, _)))) => true
        case _                                                                            => false
      }
    )
  }

  test(
    "named Mithril ignores valid deprecated overrides, and rejects shadowed flat options first"
  ) {
    val settings = read(
      """{"SnapshotInterval":10,"NumOfDiskSnapshots":9,"LedgerDB":{"Snapshots":"Mithril"}}"""
    ).ledgerDb
    assertEquals(settings.snapshots, LedgerSnapshotSettings())
    for value <- List("\"Mithril\"", "{}", "false") do
      assert(
        (NodeConfig
          .parse(ReferenceBuild.Default)(
            s"""{"LedgerDB":{"SlotOffset":0,"Snapshots":$value}}"""
          )) match {
          case Left(ConfigError(ConfigProblem.ConflictingFields(_))) => true
          case _                                                     => false
        }
      )
    assertEquals(
      read("""{"LedgerDB":{"SlotOffset":null,"Snapshots":"Mithril"}}""").ledgerDb.snapshots,
      LedgerSnapshotSettings()
    )
  }

  test(
    "snapshot integer durations accept negatives and only a complete delay pair overrides defaults"
  ) {
    val settings = read(
      """{"LedgerDB":{"RateLimit":-10,"MinDelay":-20,"MaxDelay":-1,"QueryBatchSize":0,"NumOfDiskSnapshots":0}}"""
    ).ledgerDb
    assertEquals(settings.snapshots.rateLimitSeconds, BigInt(-10))
    assertEquals(settings.snapshots.minimumDelaySeconds, BigInt(-20))
    assertEquals(settings.snapshots.maximumDelaySeconds, BigInt(-1))
    assertEquals(settings.snapshots.number, Word64.zero)
    assertEquals(settings.queryBatchSize, LedgerQueryBatchSize.Requested(Word64.zero))
    assertEquals(
      read("""{"LedgerDB":{"MinDelay":90000}}""").ledgerDb.snapshots,
      LedgerSnapshotSettings()
    )
    assert(NodeConfig.parse(ReferenceBuild.Default)("""{"LedgerDB":{"MinDelay":"300"}}""") match {
      case Left(ConfigError(ConfigProblem.Ancillary(ConfigFieldError.Number(_, _, _)))) => true
      case _                                                                            => false
    })
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)("""{"LedgerDB":{"MinDelay":10,"MaxDelay":9}}""")) match {
        case Left(
              ConfigError(ConfigProblem.Ancillary(ConfigFieldError.SnapshotDelayRange(_, _)))
            ) =>
          true
        case _ => false
      }
    )
    assert(NodeConfig.parse(ReferenceBuild.Default)("""{"LedgerDB":{"RateLimit":1e1025}}""") match {
      case Left(ConfigError(ConfigProblem.Ancillary(ConfigFieldError.Number(_, _, _)))) => true
      case _                                                                            => false
    })
  }

  test("the snapshot durations, Integers, take the build's lower exponent bound (#1544)") {
    // `secondsToDiffTime <$> s .:? "RateLimit"` and the delays (cardano-node b004fe0c
    // `Configuration/POM.hs:550-552`) read an `Integer` through `parseIntegral`: aeson 2.2.5.0,
    // which 11.1.3 links, bounds the exponent above only, and aeson 2.2.5.1, which 11.2.1 and the
    // Leios build link, also below -1024
    def config(zeros: Int) = s"""{"LedgerDB":{"RateLimit":7${"0" * zeros}e-$zeros}}"""
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        NodeConfig.parse(build)(config(1024)).map(_.settings.ledgerDb.snapshots.rateLimitSeconds),
        Right(BigInt(7))
      )
    )
    assertEquals(
      NodeConfig
        .parse(ReferenceBuild.Release11_1)(config(1025))
        .map(_.settings.ledgerDb.snapshots.rateLimitSeconds),
      Right(BigInt(7))
    )
    Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios).foreach(build =>
      assertEquals(
        NodeConfig.parse(build)(config(1025)).left.map(_.problem),
        Left(
          ConfigProblem.Ancillary(
            ConfigFieldError.Number(
              "configuration.LedgerDB",
              "RateLimit",
              NumberError.ExponentBelowBound(Scientific(7 * BigInt(10).pow(1025), -1025))
            )
          )
        )
      )
    )
  }

  test("LSM paths are read only for the LSM backend") {
    assertEquals(
      read("""{"LedgerDB":{"LSMDatabasePath":false}}""").ledgerDb.backend,
      LedgerDbBackend.V2InMemory
    )
    assertEquals(
      read(
        """{"LedgerDB":{"Backend":"V2LSM","LSMDatabasePath":"data","LSMExportPath":"export"}}"""
      ).ledgerDb.backend,
      LedgerDbBackend.V2LSM(Some("data"), Some("export"))
    )
    assert(
      (NodeConfig
        .parse(ReferenceBuild.Default)(
          """{"LedgerDB":{"Backend":"V2LSM","LSMDatabasePath":false}}"""
        )) match {
        case Left(ConfigError(ConfigProblem.JsonField(_, _, _))) => true
        case _                                                   => false
      }
    )
  }

  test("explicit unused settings are reported, including disabled adaptive settings") {
    val settings =
      read("""{"LeiosAdaptiveEndorsements":{"Enabled":false},"EgressBudgetMbps":0,"LedgerDB":{}}""")
    assertEquals(
      settings.unsupported,
      List(
        "EgressBudgetMbps: recognised but unused",
        "LeiosAdaptiveEndorsements: recognised but unused",
        "LedgerDB: recognised but unused"
      )
    )
  }

  test("W49 ignores the removed LeiosDbConfig, including malformed former selectors") {
    // cardano-node 2d43d1c5, run with the W49 testnet config and a deliberately absent Byron
    // genesis: omitted, null, false, [], {Backend:3}, InMemory and SQLite reached the genesis
    // open. PreparedForgingLeadSlots:false, a key W50 removed, instead failed in the config parser.
    for value <- List(
        "null",
        "false",
        "[]",
        "{}",
        "\"SQLite\"",
        """{"Backend":3}""",
        """{"Backend":"Other"}""",
        """{"Backend":"InMemory"}""",
        """{"Backend":"SQLite"}"""
      )
    do
      val config = NodeConfig
        .parse(ReferenceBuild.Leios)(s"""{"LeiosDbConfig":$value}""")
        .fold(e => fail(e.message), identity)
      assertEquals(config.settings.leios, LeiosSettings(), value)
      assertEquals(config.settings.unsupported, Nil, value)
      assertEquals(config.ignoredKeys, List("LeiosDbConfig"), value)
  }

  test("both releases retain their legacy backend validation and unused-setting diagnostic") {
    for build <- List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2) do
      for backend <- LeiosDbBackend.values do
        val config = NodeConfig
          .parse(build)(s"""{"LeiosDbConfig":{"Backend":"$backend"}}""")
          .fold(e => fail(e.message), identity)
        assertEquals(config.settings.leios.database, backend)
        assertEquals(config.settings.unsupported, List("LeiosDbConfig: recognised but unused"))
        assertEquals(config.ignoredKeys, Nil)
      assert(NodeConfig.parse(build)("""{"LeiosDbConfig":false}""") match {
        case Left(ConfigError(ConfigProblem.ExpectedObject(_, _))) => true
        case _                                                     => false
      })
  }
