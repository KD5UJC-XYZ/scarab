// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.ReferenceBuild
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem}
import xyz.kd5ujc.scarab.ledger.json.{JsonKind, NumberError}
import xyz.kd5ujc.scarab.network.DiffTime
import xyz.kd5ujc.scarab.node.forge.PreparationLeadSlots
import xyz.kd5ujc.scarab.node.read.ChainRead.given
import xyz.kd5ujc.scarab.node.read.InEra
import xyz.kd5ujc.scarab.crypto.Blake2b
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.protocol.{
  Era,
  NtcVersion,
  NtcVersionTable,
  NtnVersion,
  NtnVersionTable,
  StateLayout
}
import xyz.kd5ujc.scarab.models.runtime.ConstraintViolation
import xyz.kd5ujc.scarab.storage.haskell.state.StateNotWritable

/** The published configuration of the public Leios testnet (`fixtures/leios/testnet/config`: the
  * files of `book.play.dev.cardano.org/environments-pre/leios`, unchanged; hashes in
  * `fixtures/leios/README.md`), read as the node reads any configuration. What the node accepts of
  * it and what it records as not implemented is the first line of the gap table in docs/leios.md.
  */
class LeiosTestnetConfigSuite extends FunSuite:
  private val dir = Path.of("fixtures", "leios", "testnet", "config")
  private val configText = Files.readString(dir.resolve("config.json"))
  private val config =
    NodeConfig
      .parse(ReferenceBuild.Leios)(configText, strict = true)
      .fold(e => fail(e.message), identity)
  private def read(name: String): Option[Array[Byte]] =
    Option.when(Files.exists(dir.resolve(name)))(Files.readAllBytes(dir.resolve(name)))

  test("PreparedForging defaults to one slot of preparation, and is ignored by release builds") {
    def parse(build: ReferenceBuild, json: String) = NodeConfig.parse(build)(json)
    def prepared(json: String) =
      parse(ReferenceBuild.Leios, json).map(_.settings.leios.preparedForging)
    assertEquals(prepared("{}"), Right(PreparationLeadSlots.OneSlotBefore))
    assertEquals(
      prepared("""{"PreparedForging":null}"""),
      Right(PreparationLeadSlots.OneSlotBefore)
    )
    assertEquals(
      prepared("""{"PreparedForging":true}"""),
      Right(PreparationLeadSlots.OneSlotBefore)
    )
    assertEquals(
      prepared("""{"PreparedForging":false}"""),
      Right(PreparationLeadSlots.NoPreparation)
    )
    val invalid = """{"PreparedForging":1}"""
    parse(ReferenceBuild.Leios, invalid) match
      case Left(ConfigError(ConfigProblem.JsonField(_, _, _))) => ()
      case other => fail(s"expected a refused field, got $other")
    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      assertEquals(parse(build, invalid).map(_.ignoredKeys), Right(List("PreparedForging")))
    }
  }

  test("PreparedForgingLeadSlots, the key PreparedForging replaced, is ignored by every build") {
    val replaced = """{"PreparedForgingLeadSlots":0}"""
    ReferenceBuild.values.foreach { build =>
      val read = NodeConfig.parse(build)(replaced)
      assertEquals(read.map(_.ignoredKeys), Right(List("PreparedForgingLeadSlots")))
      assertEquals(
        read.map(_.settings.leios.preparedForging),
        Right(PreparationLeadSlots.OneSlotBefore)
      )
    }
  }

  test("LeiosAnnouncementAgeLimits are read as the reference reads them, and kept to its bounds") {
    def ages(value: String) =
      NodeConfig
        .parse(ReferenceBuild.Leios)(s"""{"LeiosAnnouncementAgeLimits":$value}""")
        .map(_.settings.leios.announcementAges)
    def picos(n: String) = DiffTime.picoseconds((BigDecimal(n) * BigDecimal(10).pow(12)).toBigInt)
    def read(value: String) = ages(value).map(a => (a.send, a.receive))
    assertEquals(ages("null"), Right(LeiosAnnouncementAgeLimits.Default))
    assertEquals(read("null"), Right((picos("300"), picos("600"))))
    assertEquals(read("""{"Send":60,"Receive":120}"""), Right((picos("60"), picos("120"))))
    assertEquals(read("""{"Send":0,"Receive":0.5}"""), Right((picos("0"), picos("0.5"))))
    def refused(value: String): ConfigProblem =
      ages(value).fold(_.problem, a => fail(s"read as $a"))
    def invalid(cause: LeiosAnnouncementAgeLimits.Invalid) =
      ConfigProblem.Ancillary(
        ConfigFieldError.AnnouncementAges("LeiosAnnouncementAgeLimits", cause)
      )
    import LeiosAnnouncementAgeLimits.Invalid
    assertEquals(
      refused("""{"Send":-1,"Receive":-2}"""),
      invalid(Invalid.NegativeSend(picos("-1")))
    )
    assertEquals(
      refused("""{"Send":60,"Receive":60}"""),
      invalid(Invalid.ReceiveNotAboveSend(picos("60"), picos("60")))
    )
    assertEquals(
      refused("""{"Send":10,"Receive":9}"""),
      invalid(Invalid.ReceiveNotAboveSend(picos("10"), picos("9")))
    )
    // the reference's `show` of each, its whole message
    assertEquals(Invalid.NegativeSend(picos("-1.5")).message, "NegativeAnnouncementAgeSend -1.5s")
    assertEquals(
      Invalid.ReceiveNotAboveSend(picos("60"), picos("9.25")).message,
      "AnnouncementAgeRecvNotAboveSend 60s 9.25s"
    )
    List("""{"Send":60}""" -> "Receive", """{"Receive":60}""" -> "Send").foreach {
      (value, missing) =>
        refused(value) match
          case ConfigProblem.MissingField(_, field) => assertEquals(field, missing)
          case other                                => fail(s"unexpected refusal: $other")
    }
    def mistyped(field: String, found: JsonKind) = ConfigProblem.Ancillary(
      ConfigFieldError
        .Number("configuration.LeiosAnnouncementAgeLimits", field, NumberError.TypeMismatch(found))
    )
    assertEquals(
      refused("""{"Send":"60","Receive":120}"""),
      mistyped("Send", JsonKind.String)
    )
    assertEquals(refused("""{"Send":null,"Receive":20}"""), mistyped("Send", JsonKind.Null))
    assertEquals(refused("""{"Send":20,"Receive":null}"""), mistyped("Receive", JsonKind.Null))
    val notObject = List("[]", "300").map(refused)
    // both settings malformed: the one the reference reads first is reported
    val both = NodeConfig
      .parse(ReferenceBuild.Leios)(
        """{"LeiosAnnouncementAgeLimits":[],"LeiosAdaptiveEndorsements":[]}"""
      )
      .left
      .map(_.problem)
    val adaptive = NodeConfig
      .parse(ReferenceBuild.Leios)("""{"LeiosAdaptiveEndorsements":[]}""")
      .left
      .map(_.problem)
    assert(adaptive.isLeft)
    assertEquals(both, adaptive)
    assert(!notObject.map(Left(_)).contains(both), s"$notObject")
    List(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2).foreach { build =>
      assertEquals(
        NodeConfig
          .parse(build)("""{"LeiosAnnouncementAgeLimits":[]}""")
          .map(_.ignoredKeys),
        Right(List("LeiosAnnouncementAgeLimits"))
      )
    }
  }

  test("every genesis hash the configuration lists is the hash of the published file") {
    // each file as a start reads it, without decoding the Dijkstra genesis of an earlier build
    assert(StartFile.byron(read)(config.files.byron, config.hashes.byron).isRight)
    List(
      ("Shelley", Some(config.files.shelley), config.hashes.shelley),
      ("Alonzo", Some(config.files.alonzo), config.hashes.alonzo),
      ("Conway", Some(config.files.conway), config.hashes.conway),
      ("Dijkstra", config.files.dijkstra, config.hashes.dijkstra)
    ).foreach { (role, file, listed) =>
      assert(listed.isDefined, role)
      assertEquals(
        file.map(StartFile.read(read)(role, _, listed).map(_.hash)),
        listed.map(Right(_)),
        role
      )
    }
    // the Dijkstra hash is listed and checked too
    val dijkstra = Blake2b.hash256.hash(Bytes.fromArray(read("dijkstra-genesis.json").get))
    assertEquals(
      dijkstra.hex,
      "868a465b7115ae653ec532f46eca1a31a89211a96e810d78f82d6e60e3cdca87"
    )
    assertEquals(config.hashes.dijkstra.map(_.hex), Some(dijkstra.hex))
  }

  test("the chain starts in Conway at epoch 0, and the node records Dijkstra as not implemented") {
    assertEquals(config.hardForkEpochs.get(Era.Conway), Some(BigInt(0)))
    assertEquals(config.hardForkEpochs.get(Era.Shelley), Some(BigInt(0)))
    assertEquals(config.settings.experimentalHardForksEnabled, true)
    assert(
      config.settings.unsupported.exists(_.contains("Dijkstra")),
      config.settings.unsupported.toString
    )
    assertEquals(config.requiresNetworkMagic, Some(true))
  }

  test("the testnet enables experimental protocols, so the node offers version 17 to its relay") {
    assertEquals(config.settings.experimentalProtocolsEnabled, true)
    assertEquals(config.settings.maxNtnVersion(NtnVersionTable.Leios), NtnVersion.V17)
  }

  test(
    "the testnet's experimental protocols offer node-to-client 24 under the Leios build only"
  ) {
    // `limitToLatestReleasedVersion` keeps 24 behind the key (cardano-node 644be620
    // `cardano-node/src/Cardano/Node/Run.hs:592-602`)
    val leios = config.settings.ntcVersionOffer(ReferenceBuild.Leios)
    assertEquals((leios.table, leios.max), (NtcVersionTable.Leios, NtcVersion.V24))
    val withoutKey =
      config.settings
        .copy(experimentalProtocolsEnabled = false)
        .ntcVersionOffer(ReferenceBuild.Leios)
    assertEquals((withoutKey.table, withoutKey.max), (NtcVersionTable.Leios, NtcVersion.V23))
    Vector(
      ReferenceBuild.Release11_1 -> NtcVersionTable.Release,
      ReferenceBuild.Release11_2 -> NtcVersionTable.Release11_2
    ).foreach { (build, table) =>
      val release = config.settings.ntcVersionOffer(build)
      assertEquals((release.table, release.max), (table, NtcVersion.V23), build)
    }
  }

  test(
    "the published configuration retains the supported settings and ignores its former selectors"
  ) {
    val settings = config.settings
    assertEquals(settings.dijkstraHardForkEpoch, Some(BigInt(0)))
    assertEquals(settings.leios.egressBudgetMbps, 250.0)
    assertEquals(settings.leios.database, LeiosDbBackend.SQLite)
    assertEquals(
      settings.leios.adaptiveEndorsements,
      Some(LeiosAdaptiveEndorsements.Config.default)
    )
    assertEquals(settings.ledgerDb.backend, LedgerDbBackend.V2InMemory)
    assertEquals(
      settings.ledgerDb.queryBatchSize,
      LedgerQueryBatchSize.Requested(xyz.kd5ujc.scarab.ledger.state.Word64.fromUnsigned(100000))
    )
    val interval = settings.ledgerDb.snapshots.interval match
      case LedgerSnapshotInterval.Requested(slots) => Some(slots.value.toBigInt)
      case LedgerSnapshotInterval.Default          => None
    assertEquals(interval, Some(BigInt(4320)))
    assertEquals(settings.ledgerDb.snapshots.minimumDelaySeconds, BigInt(300))
    assertEquals(settings.ledgerDb.snapshots.maximumDelaySeconds, BigInt(1080))
    assert(!settings.unsupported.contains("EgressBudgetMbps: recognised but unused"))
    assert(settings.unsupported.contains("LedgerDB: recognised but unused"))
    // the Leios build runs the adaptive endorsements its keys configure
    assert(!settings.unsupported.contains("LeiosAdaptiveEndorsements: recognised but unused"))
    // Both selectors present in these older published configs were removed by 2d43d1c5.
    assert(config.ignoredKeys.contains("LeiosMinOfferLead"))
    assert(config.ignoredKeys.contains("LeiosDbConfig"))
    assert(!settings.unsupported.contains("LeiosDbConfig: recognised but unused"))
  }

  test("the node setup reads the genesis, funds and pool from `extraConfig` included") {
    val setup =
      RecordedLeiosSetup
        .fromConfigFile(dir.resolve("config.json"))
        .fold(e => fail(e.message), identity)
    assertEquals(setup.identity.magic, 164L)
    assertEquals(setup.genesis.geometry.epochSize, BigInt(21600))
    // `initialFunds` and `staking` are empty at the top level; the two funds and the one pool are
    // in `extraConfig`, which GenesisState reads (injection)
    val start = setup.mirrorStart
    assertEquals((start.utxo.size, start.utxo.coin), (2, BigInt("30000000900000000")))
    val (pools, distribution) = start
      .ledger(None)
      .toOption
      .flatten
      .fold(fail("the start state has no ledger state")) { case InEra.Of(_, l) =>
        (l.poolCount, l.leaderPools(nextEpoch = false))
      }
    assertEquals(pools, 1)
    // the pool's `blsKey` is null in the genesis: the pool holds no voting key
    assertEquals(distribution.total, BigInt(900000000))
  }

  test("the start state is in the Leios layout throughout: it writes as a Leios ledger file only") {
    val setup =
      RecordedLeiosSetup
        .fromConfigFile(dir.resolve("config.json"))
        .fold(e => fail(e.message), identity)
    val file = xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile
      .of(setup.mirrorStart.ext)
      .fold(e => fail(e.toString), identity)
    // every part's layout is checked before a byte is written
    assert(
      xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile
        .encode(file, StateLayout.Leios)
        .isRight
    )
    assert(xyz.kd5ujc.scarab.storage.haskell.state.HaskellLedgerFile.encode(file) match {
      case Left(StateNotWritable(ConstraintViolation(_, _, _, _))) => true
      case _                                                       => false
    })
    assertEquals(
      setup.mirrorStart.ext.layout,
      xyz.kd5ujc.scarab.consensus.state.ExtLedgerState.Layout.Leios(
        xyz.kd5ujc.scarab.consensus.state.PerasState.default
      )
    )
  }

  test(
    "Dijkstra's epoch-0 trigger is carried, and under the Leios build the node starts in Dijkstra"
  ) {
    val setup =
      RecordedLeiosSetup
        .fromConfigFile(dir.resolve("config.json"))
        .fold(e => fail(e.message), identity)
    val forks = setup.praos.forks
    assertEquals(
      forks.triggers.get(Era.Dijkstra),
      Some(xyz.kd5ujc.scarab.consensus.ForkTrigger.AtEpoch(0))
    )
    // the maximum major protocol version is the node's own, 12 with ExperimentalHardForksEnabled
    // (`Cardano/Node.hs:548-549`, ouroboros-consensus 2416493b)
    assertEquals(forks.maxMajorProtVer, 12)
    assertEquals(
      forks.trigger(Era.Dijkstra),
      Some(xyz.kd5ujc.scarab.consensus.ForkTrigger.AtEpoch(0))
    )
    assertEquals(setup.mirrorStart.ext.ledgerState.era, Era.Dijkstra)
  }
  test("the node setup reads the Dijkstra genesis the configuration names") {
    val setup =
      RecordedLeiosSetup
        .fromConfigFile(dir.resolve("config.json"))
        .fold(e => fail(e.message), identity)
    val dijkstra = setup.globals.dijkstra.fold(fail("no Dijkstra genesis was read"))(identity)
    assertEquals(dijkstra.leiosCommitteeSize, BigInt(900))
    assertEquals(dijkstra.refScriptCostStride, BigInt(25600))
    assertEquals(dijkstra.plutusV4CostModel.size, 251)
  }

  test("a Dijkstra genesis the reference refuses stops the node setup") {
    // the hash is left out, so the file's content is what refuses
    val unhashed = config.copy(hashes = config.hashes.copy(dijkstra = None))
    def withDijkstra(text: String)(name: String) =
      if name == "dijkstra-genesis.json" then Some(text.getBytes("UTF-8")) else read(name)
    val refused = NodeSetup.assemble(ReferenceBuild.Leios)(
      unhashed,
      withDijkstra("""{"maxRefScriptSizePerBlock": 1}""")
    )
    assertEquals(
      refused.left.map(_.problem),
      Left(
        xyz.kd5ujc.scarab.ledger.ConfigProblem.GenesisField(
          xyz.kd5ujc.scarab.ledger.GenesisFile.Dijkstra,
          Vector("maxRefScriptSizePerTx"),
          xyz.kd5ujc.scarab.ledger.GenesisFieldError.Missing
        )
      )
    )
  }
end LeiosTestnetConfigSuite
