// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node

import xyz.kd5ujc.scarab.protocol.{ReferenceBuild, StateLayout}
import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.crypto.pq.PqCrypto
import xyz.kd5ujc.scarab.consensus.state.{EraLedgerState, MirrorExtras, MirrorProvenance}
import xyz.kd5ujc.scarab.ledger.{ConfigProblem, CostModelProblem, GenesisState, ProtocolParams, Ptr}
import xyz.kd5ujc.scarab.ledger.rules.{
  CertLens,
  GenesisInjections,
  GenesisStart,
  GenesisStartError,
  Globals,
  Handover,
  Translate
}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.ledger.GenesisState.{FundAddress, InjectionSource}
import xyz.kd5ujc.scarab.ledger.ConfigError

/** The start state of a chain, made from its genesis files as the reference makes it
  * (`GenesisStart`, `GenesisMirror`): the devnet genesis of `devnet.py up` starts in Conway with
  * injected funds, pools, staking keys, DReps and vote delegations.
  */
class GenesisStartSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Release11_1

  private val devnet = Path.of("fixtures/devnet/lsq/genesis")

  private def files(edit: (String, Json) => Json): String => Option[Array[Byte]] =
    name =>
      Option.when(Files.exists(devnet.resolve(name))) {
        val bytes = Files.readAllBytes(devnet.resolve(name))
        parser
          .parse(new String(bytes, "UTF-8"))
          .toOption
          .fold(bytes)(j =>
            val e = edit(name, j)
            if e == j then bytes else e.noSpaces.getBytes("UTF-8")
          )
      }

  private def json(name: String): Json =
    parser
      .parse(new String(Files.readAllBytes(devnet.resolve(name)), "UTF-8"))
      .fold(e => fail(e.message), identity)

  private def conwayOf(setup: NodeSetup): NewEpochState[Conway] =
    setup.mirrorStart.ext.ledgerState.state match
      case EraLedgerState.InShelleyEra(ShelleyBasedEra.SConway, state) => state.nes
      case other => fail(s"not a Conway start: $other")

  private val unchanged = files((_, j) => j)
  private val setup =
    NodeSetup.fromFiles(ReferenceBuild.Default)(unchanged).fold(e => fail(e.message), identity)
  private val nes = conwayOf(setup)

  private def hash[R <: KeyRole](hex: String): KeyHash[R] =
    Bytes
      .fromHex(hex)
      .toOption
      .flatMap(b => KeyHash.fromBytes[R](b).toOption)
      .getOrElse(fail(s"not a hash: $hex"))

  private def staking(hex: String): Credential[Staking] = Credential.KeyHashObj(hash[Staking](hex))

  /** The governance state of the start is `emptyGovState` 's (cardano-ledger f649f975
    * `Shelley/Governance.hs:185-192`, `State/Governance.hs:104-105`): no update until the first
    * boundary, which nothing at the origin may predict. The reward update is empty
    * (`ByronTranslation.hs:109`).
    */
  test("the start holds no parameter update and no reward update until the first boundary") {
    assertEquals(nes.es.ls.utxo.gov.futurePParams, FuturePParams.NoPParamsUpdate)
    assertEquals(nes.ru, None)
    assertEquals(setup.mirrorStart.provenance, MirrorProvenance.complete)
    assert(setup.mirrorStart.extras.isInstanceOf[MirrorExtras.InShelley])
  }

  private val enterpriseFund = "60" + "19" * 28

  Files
    .readString(Path.of("fixtures/reference/genesis-initial-funds/cases.jsonl"))
    .linesIterator
    .foreach { line =>
      val row = parser.parse(line).fold(e => fail(e.message), identity).hcursor
      def field[A: io.circe.Decoder](name: String): A =
        row.get[A](name).fold(e => fail(e.message), identity)
      test(s"native initial-funds input: ${field[String]("name")}") {
        val decoded = GenesisState.address(field[String]("address")).toOption
        assertEquals(decoded.map(_.canonicalBytes.hex), field[Option[String]]("canonicalAddress"))
        val pseudo = decoded.map { address =>
          val (input, _) = GenesisState
            .initialOutput(address, Coin(0))
            .fold(e => fail(e.toString), identity)
          assertEquals(input.index, BigInt(0))
          "825820" + input.id.hex + "00"
        }
        assertEquals(pseudo, field[Option[String]]("pseudoInput"))
        val files = GenesisState.Files(
          Json.obj(
            "networkId" -> Json.fromString("Testnet"),
            "initialFunds" -> Json.obj(enterpriseFund -> field[Json]("amount"))
          ),
          json("alonzo-genesis.json"),
          Json.obj(),
          xyz.kd5ujc.scarab.ledger.json.CanonicalJson.Obj(Vector.empty)
        )
        val coin = GenesisInjections
          .read(StateLayout.Node11_1)(files)
          .toOption
          .flatMap(_.initialFunds.legacy.headOption)
          .map(_._2)
        assertEquals(coin.map(_.value.toString), field[Option[String]]("coin"))
        assertEquals(
          coin.flatMap(c => CompactCoin.fromCoin(c).toOption).map(_.toBigInt.toString),
          field[Option[String]]("compact")
        )
      }
    }

  private def fundAddress(hex: String): FundAddress =
    GenesisState.address(hex).fold(e => fail(e.message), identity)

  private def replaceExtra(value: Json, name: String, source: Json): Json =
    val extra = value.hcursor
      .downField("extraConfig")
      .focus
      .flatMap(_.asObject)
      .getOrElse(io.circe.JsonObject.empty)
    value.mapObject(_.add("extraConfig", Json.fromJsonObject(extra.add(name, source))))

  private def sourceFiles(shelley: Json): GenesisState.Files =
    GenesisState.Files(
      shelley,
      json("alonzo-genesis.json"),
      Json.obj(),
      xyz.kd5ujc.scarab.ledger.json.CanonicalJson.Obj(Vector.empty)
    )

  private def fundSources(extra: Json): Json = Json.obj(
    "networkId" -> Json.fromString("Testnet"),
    "initialFunds" -> Json.obj(enterpriseFund -> Json.fromInt(1)),
    "extraConfig" -> Json.obj("initialFunds" -> extra)
  )

  test(
    "an initial fund's Coin takes the build's lower exponent bound, legacy and embedded (#1544)"
  ) {
    // `Coin` is read as `Integer` (`Coin.hs:93-101`, cardano-ledger f649f975), through
    // `parseIntegral`: aeson 2.2.5.1, which the 11.2 and Leios builds link, refuses an exponent
    // below -1024 (`src/Data/Aeson/Types/FromJSON.hs:796-808`, aeson v2.2.5.1); 2.2.5.0 reads it
    def amount(zeros: Int) =
      parser.parse(s"7${"0" * zeros}e-$zeros").fold(e => fail(e.message), identity)
    def legacy(zeros: Int) =
      sourceFiles(
        Json.obj(
          "networkId" -> Json.fromString("Testnet"),
          "initialFunds" -> Json.obj(enterpriseFund -> amount(zeros))
        )
      )
    def embedded(zeros: Int) = sourceFiles(
      Json.obj(
        "networkId" -> Json.fromString("Testnet"),
        "initialFunds" -> Json.obj(),
        "extraConfig" -> Json.obj(
          "initialFunds" -> Json.obj("data" -> Json.obj(enterpriseFund -> amount(zeros)))
        )
      )
    )
    def funds(files: GenesisState.Files)(using ReferenceBuild) =
      GenesisInjections.read(StateLayout.Node11_1)(files).map { parsed =>
        (parsed.initialFunds.legacy ++ (parsed.initialFunds.extra match
          case GenesisState.InjectionData.Embedded(entries) => entries
          case _                                            => Vector.empty)).map(_._2.value)
      }
    val later = Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios)
    Vector(
      (legacy, Vector("initialFunds", enterpriseFund)),
      (embedded, Vector("extraConfig", "initialFunds", "data", enterpriseFund))
    ).foreach { (files, path) =>
      ReferenceBuild.values.foreach(build =>
        assertEquals(
          funds(files(1024))(using build),
          Right(Vector(BigInt(7))),
          s"$path ${build.name}"
        )
      )
      assertEquals(funds(files(1025))(using ReferenceBuild.Release11_1), Right(Vector(BigInt(7))))
      later.foreach(build =>
        assertEquals(
          funds(files(1025))(using build).left.map(_.problem),
          Left(
            ConfigProblem.GenesisField(
              xyz.kd5ujc.scarab.ledger.GenesisFile.Shelley,
              path,
              xyz.kd5ujc.scarab.ledger.GenesisFieldError.Number(
                xyz.kd5ujc.scarab.ledger.json.NumberError.ExponentBelowBound(
                  xyz.kd5ujc.scarab.ledger.json.Scientific(7 * BigInt(10).pow(1025), -1025)
                )
              )
            )
          ),
          s"$path ${build.name}"
        )
      )
    }
  }

  test(
    "a genesis DRep's expiry and deposit are Word64s, read with aeson's word semantics (#1547)"
  ) {
    // `FromJSON DRepState` (`DRep.hs:213-221`, cardano-ledger f649f975): `expiry` an `EpochNo` and
    // `deposit` a `CompactForm Coin`, both `Word64` newtypes (`parseBoundedIntegral`), under every
    // build: no exponent bound, the exponent a machine-width `Int` that wraps at 2^64
    val drep = "keyHash-" + "3f" * 28
    def entry(expiry: String, deposit: String) =
      parser
        .parse(s"""{"expiry": $expiry, "deposit": $deposit}""")
        .fold(e => fail(e.message), identity)
    def conway(source: Vector[String], value: Json) = source match
      case Vector("initialDReps") => Json.obj("initialDReps" -> Json.obj(drep -> value))
      case _ =>
        Json.obj(
          "extraConfig" -> Json.obj("initialDReps" -> Json.obj("data" -> Json.obj(drep -> value)))
        )
    def dreps(source: Vector[String], value: Json)(using ReferenceBuild) =
      GenesisInjections
        .read(StateLayout.Node11_1)(
          sourceFiles(
            Json.obj("networkId" -> Json.fromString("Testnet"), "initialFunds" -> Json.obj())
          )
            .copy(conway = conway(source, value))
        )
        .left
        .map(_.problem)
        .map(parsed =>
          (parsed.initialDReps.legacy ++ (parsed.initialDReps.extra match
            case GenesisState.InjectionData.Embedded(entries) => entries
            case _                                            => Vector.empty))
            .map((_, s) => (s.expiry.toBigInt, s.deposit.toBigInt))
        )
    def refused(path: Vector[String], cause: xyz.kd5ujc.scarab.ledger.GenesisFieldError) =
      Left(ConfigProblem.GenesisField(xyz.kd5ujc.scarab.ledger.GenesisFile.Conway, path, cause))
    def number(cause: xyz.kd5ujc.scarab.ledger.json.NumberError) =
      xyz.kd5ujc.scarab.ledger.GenesisFieldError.Number(cause)
    Vector(Vector("initialDReps"), Vector("extraConfig", "initialDReps", "data")).foreach {
      source =>
        val at = source :+ drep
        ReferenceBuild.values.foreach { build =>
          given ReferenceBuild = build
          val where = s"$source ${build.name}"
          assertEquals(
            dreps(source, entry("1e18446744073709551616", s"1${"0" * 1025}e-1025")),
            Right(Vector(BigInt(1) -> BigInt(1))),
            where
          )
          assertEquals(
            dreps(source, entry("18446744073709551615", "0.5e1")),
            Right(Vector(BigInt("18446744073709551615") -> BigInt(5))),
            where
          )
          assertEquals(
            dreps(source, entry("1", "18446744073709551616")),
            refused(
              at :+ "deposit",
              number(
                xyz.kd5ujc.scarab.ledger.json.NumberError.NotWord64(
                  xyz.kd5ujc.scarab.ledger.json.Scientific(BigInt("18446744073709551616"), 0)
                )
              )
            ),
            where
          )
          // a numeric string, which Circe read, is refused as aeson refuses it
          assertEquals(
            dreps(source, entry("\"5\"", "1")),
            refused(
              at :+ "expiry",
              number(
                xyz.kd5ujc.scarab.ledger.json.NumberError
                  .TypeMismatch(xyz.kd5ujc.scarab.ledger.json.JsonKind.String)
              )
            ),
            where
          )
          assertEquals(
            dreps(source, Json.obj("expiry" -> Json.fromInt(1))),
            refused(at :+ "deposit", xyz.kd5ujc.scarab.ledger.GenesisFieldError.Missing),
            where
          )
        }
    }
  }

  test("no injection preserves legacy funds, but embedded empty data conflicts with them") {
    for extra <- Vector(Json.obj(), Json.Null, Json.obj("data" -> Json.Null, "file" -> Json.Null))
    do
      val parsed = GenesisInjections
        .read(StateLayout.Node11_1)(sourceFiles(fundSources(extra)))
        .fold(e => fail(e.message), identity)
      val next =
        GenesisStart.registerInitialFunds(parsed, nes).fold(e => fail(e.toString), identity)
      assertEquals(next.es.chainAccount.reserves.value, nes.es.chainAccount.reserves.value - 1)
    val embedded = GenesisInjections
      .read(StateLayout.Node11_1)(sourceFiles(fundSources(Json.obj("data" -> Json.obj()))))
      .fold(e => fail(e.message), identity)
    assertEquals(
      GenesisStart.registerInitialFunds(embedded, nes),
      Left(GenesisStartError.ConflictingSources("initialFunds"))
    )
  }

  test(
    "a parsed funds conflict is resolved after Mainnet, while invalid unselected data is parsed first"
  ) {
    val extra = Json.obj("data" -> Json.obj(enterpriseFund -> Json.fromInt(2)))
    val parsed = GenesisInjections
      .read(StateLayout.Node11_1)(sourceFiles(fundSources(extra)))
      .fold(e => fail(e.message), identity)
    assertEquals(
      GenesisStart.registerInitialFunds(parsed.copy(mainnet = true), nes),
      Left(GenesisStartError.InjectionNotAllowedOnMainnet)
    )
    assertEquals(
      GenesisStart.registerInitialFunds(parsed, nes),
      Left(GenesisStartError.ConflictingSources("initialFunds"))
    )
    val invalid = replaceExtra(
      fundSources(extra),
      "initialFunds",
      Json.obj("data" -> Json.obj(enterpriseFund -> Json.fromString("1")))
    )
    assert(
      GenesisInjections
        .read(StateLayout.Node11_1)(sourceFiles(invalid))
        .left
        .toOption
        .exists(_.problem.isInstanceOf[ConfigProblem.GenesisField])
    )
    val invalidKey = fundSources(extra).mapObject(
      _.add("initialFunds", Json.obj("not-hex" -> Json.fromString("also not a Coin")))
    )
    assert(
      GenesisInjections
        .read(StateLayout.Node11_1)(sourceFiles(invalidKey))
        .left
        .toOption
        .exists(_.problem.isInstanceOf[ConfigProblem.Hex])
    )
  }

  test(
    "file metadata is parsed before injection; selection and consumption retain native ordering"
  ) {
    val file = Json.obj(
      "file" -> Json.arr(Json.fromString("funds.json")),
      "hash" -> Json.fromString("00" * 32)
    )
    val legacy = GenesisInjections
      .read(StateLayout.Node11_1)(sourceFiles(fundSources(file)))
      .fold(e => fail(e.message), identity)
    assertEquals(
      GenesisStart.registerInitialFunds(legacy.copy(mainnet = true), nes),
      Left(GenesisStartError.InjectionNotAllowedOnMainnet)
    )
    assertEquals(
      GenesisStart.registerInitialFunds(legacy, nes),
      Left(GenesisStartError.ConflictingSources("initialFunds"))
    )
    val selected = legacy.copy(initialFunds = legacy.initialFunds.copy(legacy = Vector.empty))
    GenesisStart.registerInitialFunds(selected, nes) match
      case Left(GenesisStartError.UnsupportedFile("initialFunds", Vector("funds.json"), hash)) =>
        assertEquals(hash.bytes.hex, "00" * 32)
      case other => fail(s"unexpected selected file result: $other")
    for invalid <- Vector(
        Json.obj("file" -> Json.arr(Json.fromString("funds.json"))),
        file.mapObject(_.add("hash", Json.fromString("00"))),
        file.mapObject(_.add("hash", Json.fromString("not hex"))),
        file.mapObject(_.add("file", Json.fromString("funds.json"))),
        file.mapObject(_.add("data", Json.obj()))
      )
    do
      assert(GenesisInjections.read(StateLayout.Node11_1)(sourceFiles(fundSources(invalid))) match {
        case Left(ConfigError(ConfigProblem.ConflictingFields(_))) | Left(
              ConfigError(
                ConfigProblem.GenesisStart(
                  xyz.kd5ujc.scarab.ledger.rules.GenesisStartError.Vocab(_)
                )
              )
            ) | Left(
              ConfigError(ConfigProblem.Hex(xyz.kd5ujc.scarab.codec.Bytes.HexError.OddLength(_)))
            ) | Left(ConfigError(ConfigProblem.JsonField(_, _, _))) =>
          true
        case _ => false
      })
  }

  // `injectInitialExtLedgerState` (ouroboros-consensus 82ecba32 `Embed/Nary.hs:259-306`) extends the
  // genesis state to slot 0: a genesis state has no definite update, so an era with a version
  // trigger is not entered there, whatever the Shelley genesis's protocol version
  test("a genesis start at protocol 10 with only Shelley configured at epoch 0 stays in Shelley") {
    val later = Vector("Allegra", "Mary", "Alonzo", "Babbage", "Conway")
    val shelleyOnly = NodeSetup
      .fromFiles(ReferenceBuild.Default)(files { (name, value) =>
        if name == "configuration.yaml" then
          value.mapObject(o =>
            later.foldLeft(o)((acc, era) => acc.remove(s"Test${era}HardForkAtEpoch"))
          )
        else value
      })
      .fold(e => fail(e.message), identity)
    assertEquals(
      shelleyOnly.mirrorStart.ext.ledgerState.era,
      xyz.kd5ujc.scarab.protocol.Era.Shelley
    )
    val params = MirrorSteps.ledger(shelleyOnly.mirrorStart) match
      case Some(xyz.kd5ujc.scarab.node.read.InEra.Of(_, l)) => l.params
      case None                                             => fail("not a Shelley-based start")
    assertEquals(params.protocolMajor, BigInt(10))
    // the Conway genesis is not read into the parameters of a start that is not in Conway
    assertEquals(params.drepDeposit, BigInt(0))
    assert(MirrorSteps.ledger(setup.mirrorStart).exists {
      case xyz.kd5ujc.scarab.node.read.InEra.Of(_, l) => l.params.drepDeposit > 0
    })
    // configured up to Mary, the start is in Mary
    val toMary = NodeSetup
      .fromFiles(ReferenceBuild.Default)(files { (name, value) =>
        if name == "configuration.yaml" then
          value.mapObject(o =>
            later.drop(2).foldLeft(o)((acc, era) => acc.remove(s"Test${era}HardForkAtEpoch"))
          )
        else value
      })
      .fold(e => fail(e.message), identity)
    assertEquals(toMary.mirrorStart.ext.ledgerState.era, xyz.kd5ujc.scarab.protocol.Era.Mary)
  }

  Vector("initialFunds", "stakePools", "stakeCredentials", "initialDReps", "delegs").foreach {
    source =>
      test(s"$source requires an object when supplied, even for a Byron start") {
        val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
          val started = byronStart(name, value)
          val genesis =
            if Set("initialDReps", "delegs")(source) then "conway-genesis.json"
            else "shelley-genesis.json"
          if name == genesis then replaceExtra(started, source, Json.arr()) else started
        })
        assert(result.left.toOption.exists(_.problem.isInstanceOf[ConfigProblem.JsonField]))
      }
  }

  Vector("initialDReps", "delegs").foreach { source =>
    test(s"Conway resolves $source conflicts before the funds Mainnet guard") {
      val problem = refusal { (name, value) =>
        if name == "shelley-genesis.json" then
          value.mapObject(_.add("networkId", Json.fromString("Mainnet")))
        else if name == "conway-genesis.json" then
          val entries = value.hcursor
            .downField("extraConfig")
            .downField(source)
            .downField("data")
            .focus
            .getOrElse(fail(s"missing $source fixture"))
          value.mapObject(_.add(source, entries))
        else value
      }
      assertEquals(
        problem,
        ConfigProblem.GenesisStart(GenesisStartError.ConflictingSources(source))
      )
    }
  }

  Vector("stakePools", "stakeCredentials").foreach { source =>
    test(s"Shelley resolves $source conflicts after Mainnet and before funds compaction") {
      def edit(mainnet: Boolean)(name: String, value: Json): Json =
        if name != "shelley-genesis.json" then value
        else
          val field = if source == "stakePools" then "pools" else "stake"
          val entries = value.hcursor
            .downField("extraConfig")
            .downField(source)
            .downField("data")
            .focus
            .getOrElse(fail(s"missing $source fixture"))
          val staking =
            Json.obj("pools" -> Json.obj(), "stake" -> Json.obj()).mapObject(_.add(field, entries))
          replaceExtra(
            value.mapObject(
              _.add("staking", staking)
                .add("networkId", Json.fromString(if mainnet then "Mainnet" else "Testnet"))
            ),
            "initialFunds",
            Json.obj("data" -> Json.obj(enterpriseFund -> Json.fromInt(-1)))
          )
      assertEquals(
        refusal(edit(true)),
        ConfigProblem.GenesisStart(GenesisStartError.InjectionNotAllowedOnMainnet)
      )
      assertEquals(
        refusal(edit(false)),
        ConfigProblem.GenesisStart(GenesisStartError.ConflictingSources(source))
      )
    }
  }

  Vector(
    "invalid address" -> Json.obj("not-hex" -> Json.fromInt(1)),
    "invalid Coin" -> Json.obj(enterpriseFund -> Json.fromString("1"))
  ).foreach { (label, funds) =>
    test(s"a Byron start validates unused initial funds: $label") {
      val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
        val started = byronStart(name, value)
        if name == "shelley-genesis.json" then
          replaceExtra(started, "initialFunds", Json.obj("data" -> funds))
        else started
      })
      assert(result match {
        case Left(
              ConfigError(ConfigProblem.Hex(xyz.kd5ujc.scarab.codec.Bytes.HexError.OddLength(_)))
            ) | Left(ConfigError(ConfigProblem.GenesisField(_, _, _))) =>
          true
        case _ => false
      })
    }
  }

  test("a Byron start parses valid file metadata and conflicts without resolving either") {
    val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
      val started = byronStart(name, value)
      if name == "shelley-genesis.json" then
        replaceExtra(
          started.mapObject(_.add("initialFunds", Json.obj(enterpriseFund -> Json.fromInt(-1)))),
          "initialFunds",
          Json.obj(
            "file" -> Json.arr(Json.fromString("unread.json")),
            "hash" -> Json.fromString("00" * 32)
          )
        )
      else started
    })
    assertEquals(
      result.map(_.mirrorStart.ext.ledgerState.era),
      Right(xyz.kd5ujc.scarab.protocol.Era.Byron)
    )
  }

  private def injections(
      funds: Vector[(FundAddress, Coin)],
      mainnet: Boolean = false
  ): GenesisInjections =
    GenesisInjections(
      mainnet,
      InjectionSource.legacy(funds),
      InjectionSource.legacy(Vector.empty),
      InjectionSource.legacy(Vector.empty),
      InjectionSource.legacy(Vector.empty),
      InjectionSource.legacy(Vector.empty),
      Map.empty
    )

  Vector(BigInt(-1), BigInt(1) << 64).foreach { amount =>
    test(s"the native public initial-funds operation checks Mainnet before compacting $amount") {
      val funds = injections(Vector(fundAddress(enterpriseFund) -> Coin(amount)), mainnet = true)
      assertEquals(
        GenesisStart.registerInitialFunds(funds, nes),
        Left(GenesisStartError.InjectionNotAllowedOnMainnet)
      )
    }

    test(s"a parsed Mainnet genesis retains signed Coin $amount until the injection guard") {
      val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
        if name != "shelley-genesis.json" then value
        else
          value.deepMerge(
            Json.obj(
              "networkId" -> Json.fromString("Mainnet"),
              "extraConfig" -> Json.obj(
                "initialFunds" -> Json.obj(
                  "data" -> Json.obj(enterpriseFund -> Json.fromBigInt(amount))
                )
              )
            )
          )
      })
      assertEquals(
        result.left.toOption.map(_.problem),
        Some(ConfigProblem.GenesisStart(GenesisStartError.InjectionNotAllowedOnMainnet))
      )
    }

    test(s"the native public initial-funds operation compacts every output amount $amount") {
      val funds = injections(Vector(fundAddress(enterpriseFund) -> Coin(amount)))
      val expected = CompactCoin.fromBigInt(amount).left.map(GenesisStartError.Vocab(_))
      assertEquals(
        GenesisStart.registerInitialFunds(funds, nes).map(_ => ()),
        expected.map(_ => ())
      )
    }
  }

  test("initial funds retain an exact signed reserve total beyond Word64") {
    val maximum = (BigInt(1) << 64) - 1
    val addresses = Vector(fundAddress(enterpriseFund), fundAddress("60" + "1a" * 28))
    val start =
      nes.copy(es = nes.es.copy(chainAccount = nes.es.chainAccount.copy(reserves = Coin(0))))
    val funded = GenesisStart
      .registerInitialFunds(injections(addresses.map(_ -> Coin(maximum))), start)
      .fold(e => fail(e.toString), identity)
    assertEquals(funded.es.chainAccount.reserves.value, -2 * maximum)
    addresses.foreach { address =>
      val input =
        xyz.kd5ujc.scarab.ledger
          .TxIn(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(address.canonicalBytes), 0)
      assertEquals(funded.es.ls.utxo.utxo.utxo.get(input).map(_.value.coin), Some(maximum))
    }
  }

  test("ordered initial funds overwrite a repeated address but sum every Coin") {
    val address = fundAddress(enterpriseFund)
    val funded = GenesisStart
      .registerInitialFunds(injections(Vector(address -> Coin(1), address -> Coin(2))), nes)
      .fold(e => fail(e.toString), identity)
    val input =
      xyz.kd5ujc.scarab.ledger
        .TxIn(xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(address.canonicalBytes), 0)
    assertEquals(funded.es.ls.utxo.utxo.utxo.get(input).map(_.value.coin), Some(BigInt(2)))
    assertEquals(funded.es.chainAccount.reserves.value, nes.es.chainAccount.reserves.value - 3)
    assertEquals(
      GenesisStart.registerInitialFunds(injections(Vector(address -> Coin(3))), funded),
      Left(GenesisStartError.InitialFundInUtxo(input))
    )
  }

  Vector(Json.fromString("1"), Json.fromBigDecimal(BigDecimal("1.5"))).foreach { amount =>
    test(s"Coin JSON syntax is checked before the Mainnet injection guard: ${amount.noSpaces}") {
      val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
        if name != "shelley-genesis.json" then value
        else
          value.deepMerge(
            Json.obj(
              "networkId" -> Json.fromString("Mainnet"),
              "extraConfig" -> Json.obj(
                "initialFunds" -> Json.obj("data" -> Json.obj(enterpriseFund -> amount))
              )
            )
          )
      })
      result.left.toOption.map(_.problem) match
        // an aeson `Integer`'s refusal at the fund's path (`Coin.hs:93-101`, cardano-ledger f649f975)
        case Some(
              ConfigProblem.GenesisField(
                _,
                path,
                _: xyz.kd5ujc.scarab.ledger.GenesisFieldError.Number
              )
            ) if path == Vector("extraConfig", "initialFunds", "data", enterpriseFund) =>
          ()
        case other => fail(s"expected Coin JSON refusal, got $other")
    }
  }

  test("genesis address parsing uses strict pointers and reserved header bits") {
    val reservedHeader = "62" + "19" * 28
    assertEquals(
      GenesisState.address(reservedHeader).left.toOption.map(_.problem),
      Some(
        ConfigProblem.LedgerValue(xyz.kd5ujc.scarab.ledger.LedgerDecodeError.AddressHeader(0x62))
      )
    )
    val overflowPointer = "40" + "19" * 28 + "90808080000000"
    assert(GenesisState.address(overflowPointer) match {
      case Left(
            ConfigError(
              ConfigProblem.LedgerValue(xyz.kd5ujc.scarab.ledger.LedgerDecodeError.Pointer(_))
            )
          ) =>
        true
      case _ => false
    })
    val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
      if name != "shelley-genesis.json" then value
      else
        value.deepMerge(
          Json.obj(
            "networkId" -> Json.fromString("Mainnet"),
            "extraConfig" -> Json.obj(
              "initialFunds" -> Json.obj("data" -> Json.obj("not-hex" -> Json.fromInt(1)))
            )
          )
        )
    })
    assert(result.left.toOption.exists(_.problem.isInstanceOf[ConfigProblem.Hex]))
  }

  test("initial-fund pseudo inputs hash the decoded pointer address serialization") {
    val canonical = "40" + "19" * 28 + "000000"
    val noncanonical = "40" + "19" * 28 + "80000000"
    val address = fundAddress(noncanonical)
    assertEquals(address.canonicalBytes.hex, canonical)
    val output = GenesisState.output(noncanonical, 1).fold(e => fail(e.message), identity)
    assertEquals(
      output._1.id,
      xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(address.canonicalBytes)
    )
  }

  test("initial-fund Byron addresses use native serialization before pseudo-input hashing") {
    import xyz.kd5ujc.scarab.ledger.byron.ByronCbor
    val payload = ByronCbor.of(0x83, 0x58, 0x1c) ++ Bytes.fromArray(
      Array.fill[Byte](28)(0)
    ) ++ ByronCbor.of(0xa0, 0)
    val checksum = ByronCbor.uint(BigInt(ByronCbor.crc32(payload)))
    val canonical = ByronCbor.of(0x82, 0xd8, 0x18) ++ ByronCbor.bytes(payload) ++ checksum
    val noncanonical = ByronCbor.of(0x82, 0xd9, 0, 0x18) ++ ByronCbor.bytes(payload) ++ checksum
    val output = GenesisState.outputBytes(noncanonical, 1).fold(e => fail(e.message), identity)
    assertEquals(output._2.address.raw, canonical)
    assertEquals(output._1.id, xyz.kd5ujc.scarab.crypto.Blake2b.hash256.hash(canonical))
  }

  // `registerInitialFunds` constructs `mkBasicTxOut`, whose value must compact even though the
  // chain account's reserve arithmetic uses signed Coin (f649f975 Shelley/Transition.hs:650-653;
  // Shelley/TxOut.hs:139-143, Alonzo/TxOut.hs:326-327, Babbage/TxOut.hs:449-450).
  Vector(BigInt(0), (BigInt(1) << 64) - 1).foreach { amount =>
    test(s"an initial-fund output retains compact boundary amount $amount") {
      val output = GenesisState.output(enterpriseFund, amount).fold(e => fail(e.message), _._2)
      assertEquals(output.value.coin, amount)
      assertEquals(output.address.raw.hex, enterpriseFund)
    }
  }

  Vector(
    BigInt(-1) -> VocabError.Negative(VocabError.Kind.CompactCoin, BigInt(-1)),
    (BigInt(1) << 64) -> VocabError.OutOfRange(VocabError.Kind.CompactCoin, BigInt(1) << 64)
  ).foreach { (amount, cause) =>
    test(s"an initial-fund output refuses noncompact amount $amount") {
      val result = GenesisState.output(enterpriseFund, amount).left.map(_.problem)
      assertEquals(result, Left(ConfigProblem.GenesisStart(GenesisStartError.Vocab(cause))))
    }
  }

  test("a negative initial fund without staking cannot enter the genesis UTxO") {
    val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
      if name != "shelley-genesis.json" then value
      else
        value.deepMerge(
          Json.obj(
            "extraConfig" -> Json.obj(
              "initialFunds" -> Json.obj("data" -> Json.obj(enterpriseFund -> Json.fromInt(-1)))
            )
          )
        )
    })
    assertEquals(
      result.left.toOption.map(_.problem),
      Some(
        ConfigProblem.GenesisStart(
          GenesisStartError.Vocab(VocabError.Negative(VocabError.Kind.CompactCoin, BigInt(-1)))
        )
      )
    )
  }

  test("the initial funds join the Byron genesis UTxO and the reserves give them up") {
    val funds = json("shelley-genesis.json").hcursor
      .downField("extraConfig")
      .downField("initialFunds")
      .downField("data")
      .as[Map[String, BigInt]]
      .fold(e => fail(e.message), identity)
    val byron = json("byron-genesis.json").hcursor
      .downField("nonAvvmBalances")
      .as[Map[String, String]]
      .fold(e => fail(e.message), identity)
    val utxo = nes.es.ls.utxo.utxo.utxo
    assertEquals(utxo.size, funds.size + byron.size)
    assertEquals(utxo.coin, funds.values.sum + byron.values.map(BigInt(_)).sum)
    assertEquals(nes.es.chainAccount.reserves.value, setup.globals.maxSupply - utxo.coin)
    assertEquals(nes.es.chainAccount.treasury.value, BigInt(0))
    assertEquals(nes.es.ls.utxo.deposited.value, BigInt(0))
  }

  test("each staking key is registered with the key deposit and delegates to its pool") {
    val stake = json("shelley-genesis.json").hcursor
      .downField("extraConfig")
      .downField("stakeCredentials")
      .downField("data")
      .as[Map[String, String]]
      .fold(e => fail(e.message), identity)
    val accounts = CertLens.accounts.get(nes.es.ls.cert)
    val pools = CertLens.pools.get(nes.es.ls.cert)
    assertEquals(accounts.keySet, stake.keySet.map(staking))
    stake.foreach { (key, pool) =>
      val account = accounts(staking(key))
      assertEquals(account.deposit.toBigInt, BigInt(400000))
      assertEquals(account.pool, Some(hash[StakePool](pool)))
      assert(pools(hash[StakePool](pool)).delegators.contains(staking(key)))
    }
    assert(pools.values.forall(_.deposit.toBigInt == 0))
    assert(nes.es.ls.cert.pState.vrfKeyHashes.isEmpty)
  }

  test("the genesis DReps hold the vote delegations, and the delegators' accounts name them") {
    val dreps = CertLens.dreps.get(nes.es.ls.cert)
    val accounts = CertLens.accounts.get(nes.es.ls.cert)
    assertEquals(dreps.size, 3)
    dreps.foreach { (drep, state) =>
      assertEquals(state.deposit.toBigInt, BigInt(1000000))
      assertEquals(state.expiry, EpochNo.fromUnsigned(1000L))
      assertEquals(state.delegators.size, 1)
      state.delegators.foreach(d =>
        assertEquals(
          accounts(d).drep.flatMap {
            case DRep.DRepKeyHash(h) =>
              Some(Credential.KeyHashObj[DRepRole](h): Credential[DRepRole])
            case _ => None
          },
          Some(drep)
        )
      )
    }
  }

  test("the mark snapshot and the pool distribution are taken from the injected stake") {
    val mark = nes.es.snapshots.mark
    assertEquals(nes.pd, PoolDistr.of(mark))
    assertEquals(mark.pools.keySet, CertLens.pools.get(nes.es.ls.cert).keySet)
    assert(mark.activeStake.entries.nonEmpty)
    assertEquals(nes.es.snapshots.set, SnapShot.empty)
    assertEquals(nes.es.snapshots.go, SnapShot.empty)
  }

  test("the injected cost models override the current parameters' only") {
    val injected = ProtocolParams
      .injectedCostModels(json("alonzo-genesis.json"), PqCrypto.Disabled)
      .fold(e => fail(e.message), identity)
    assert(injected.contains(1))
    assertEquals(nes.es.ls.utxo.gov.curPParams.costModels.get(1), injected.get(1))
    assertEquals(nes.es.ls.utxo.gov.prevPParams.costModels.get(1), None)
    assertEquals(nes.es.ls.utxo.gov.drepPulsing.ratify.enact.params.costModels.get(1), None)
  }

  /** The Dijkstra devnet's genesis in the quantum-dingo network's form: its `extraConfig` PlutusV1
    * and PlutusV2 models at the top level of `costModels`, no `extraConfig`, and, with `gate`, the
    * network's `pqCrypto` object in the Shelley genesis; the configuration's hashes are dropped.
    */
  private def quantumDingoForm(gate: Boolean): String => Option[Array[Byte]] =
    val dir = Path.of("fixtures", "dijkstra-devnet-w49", "genesis")
    val pqCrypto = Json.obj(
      "enabled" -> Json.True,
      "kes" -> Json.fromString("hashed-compact-sum6-fn-dsa-512"),
      "opcertReuse" -> Json.True,
      "vrfParamsSeed" -> Json.fromString(
        "d7fef62e08b9884d9a205e1586d5a1e72653e324ed7b2ab55dbefbd8c87796ed"
      )
    )
    def edit(name: String, j: Json): Json = name match
      case "config.json" => j.mapObject(_.filterKeys(k => !k.endsWith("Hash")))
      case "alonzo-genesis.json" =>
        val extra = j.hcursor.downField("extraConfig").downField("costModels")
        j.mapObject(
          _.remove("extraConfig").add(
            "costModels",
            Json.obj(
              "PlutusV1" -> extra.downField("PlutusV1").focus.getOrElse(fail("no PlutusV1")),
              "PlutusV2" -> extra.downField("PlutusV2").focus.getOrElse(fail("no PlutusV2"))
            )
          )
        )
      case "shelley-genesis.json" if gate => j.mapObject(_.add("pqCrypto", pqCrypto))
      case _                              => j
    name =>
      Option.when(Files.exists(dir.resolve(name))) {
        val bytes = Files.readAllBytes(dir.resolve(name))
        parser
          .parse(new String(bytes, "UTF-8"))
          .toOption
          .fold(bytes)(j => edit(name, j).noSpaces.getBytes("UTF-8"))
      }

  test("a post-quantum network's start holds the Alonzo genesis's top-level PlutusV2 model") {
    val alonzo = quantumDingoForm(gate = true)("alonzo-genesis.json")
      .flatMap(b => parser.parse(new String(b, "UTF-8")).toOption)
      .getOrElse(fail("no Alonzo genesis"))
    def model(language: String) =
      alonzo.hcursor
        .downField("costModels")
        .downField(language)
        .as[Vector[BigInt]]
        .fold(e => fail(e.message), identity)
    def start(gate: Boolean) = conwayOf(
      NodeSetup
        .fromFiles(ReferenceBuild.Leios)(quantumDingoForm(gate))
        .fold(e => fail(e.message), identity)
    )
    val pq = start(gate = true).es.ls.utxo.gov
    assertEquals(model("PlutusV2").size, 332)
    assertEquals(pq.curPParams.costModels.get(1), Some(model("PlutusV2")), "the file's PlutusV2")
    assertEquals(pq.curPParams.costModels.get(0), Some(model("PlutusV1")), "the file's PlutusV1")
    assertEquals(pq.prevPParams.costModels.get(1), None, "the previous parameters' PlutusV2")
    val plain = start(gate = false).es.ls.utxo.gov
    assertEquals(plain.curPParams.costModels.get(1), None, "without the gate, no PlutusV2")
    assertEquals(
      plain.curPParams.costModels - 1,
      pq.curPParams.costModels - 1,
      "the other languages are the same with and without the gate"
    )
  }

  /** A chain that starts in Conway is carried from Shelley through every era to Conway at its first
    * slot (`GenesisStart.translateTo`). Its parameters hold the Conway genesis's PlutusV3 model
    * from the start (`translatedFromGenesis`), but each era's translation is the reference's:
    * Mary's to Alonzo upgrades them with the Alonzo genesis, PlutusV1 the only cost model
    * (`upgradePParams`, cardano-ledger f649f975 `Alonzo/PParams.hs:599-633`), Babbage's keeps them,
    * and Conway's adds the Conway genesis's PlutusV3 model again (`Conway/Translation.hs:109`).
    */
  test(
    "a Conway start's passing Alonzo and Babbage states hold PlutusV1 alone, its Conway one V3"
  ) {
    val shelleyJson = json("shelley-genesis.json")
    val params = ProtocolParams
      .translatedFromGenesis(
        shelleyJson,
        json("alonzo-genesis.json"),
        Some(json("conway-genesis.json"))
      )
      .fold(e => fail(e.message), identity)
    assertEquals(params.costModels.keySet, Set(0, 2))
    val genDelegs = GenesisState.genDelegs(shelleyJson).fold(e => fail(e.message), identity)
    val shelley = Handover
      .toShelley(
        xyz.kd5ujc.scarab.ledger.rules.FromByron(genDelegs, params, setup.globals.maxSupply),
        EpochNo.fromUnsigned(0L),
        Map.empty,
        StateLayout.Node11_1
      )
      .fold(e => fail(e.toString), identity)
    val globals = Globals(setup.globals, setup.genesis.geometry)
    def at(era: xyz.kd5ujc.scarab.protocol.Era) =
      GenesisStart
        .translateTo(
          globals,
          era,
          xyz.kd5ujc.scarab.ledger.rules.EraNes.InEra(ShelleyBasedEra.SShelley, shelley)
        )
        .fold(e => fail(e.toString), identity)
    val v1Only =
      Vector(xyz.kd5ujc.scarab.protocol.Era.Alonzo, xyz.kd5ujc.scarab.protocol.Era.Babbage)
        .map(at)
        .flatMap {
          case xyz.kd5ujc.scarab.ledger.rules.EraNes.InEra(ShelleyBasedEra.SAlonzo, a) =>
            Vector(a.es.ls.utxo.gov.curPParams, a.es.ls.utxo.gov.prevPParams)
          case xyz.kd5ujc.scarab.ledger.rules.EraNes.InEra(ShelleyBasedEra.SBabbage, b) =>
            Vector(b.es.ls.utxo.gov.curPParams, b.es.ls.utxo.gov.prevPParams)
          case other => fail(s"not Alonzo or Babbage: $other")
        }
    assertEquals(v1Only.size, 4)
    v1Only.foreach(p => assertEquals(p.costModels, params.costModels.view.filterKeys(_ == 0).toMap))
    val v3 = setup.globals.conway.map(_.plutusV3CostModel).getOrElse(fail("no Conway genesis"))
    at(xyz.kd5ujc.scarab.protocol.Era.Conway) match
      case xyz.kd5ujc.scarab.ledger.rules.EraNes.InEra(ShelleyBasedEra.SConway, c) =>
        Vector(c.es.ls.utxo.gov.curPParams, c.es.ls.utxo.gov.prevPParams).foreach(p =>
          assertEquals(p.costModels, params.costModels)
        )
      case other => fail(s"not Conway: $other")
    assertEquals(params.costModels.get(2), Some(v3))
    // the start itself: the previous parameters hold PlutusV1 and the Conway genesis's PlutusV3
    assertEquals(nes.es.ls.utxo.gov.prevPParams.costModels, params.costModels)
  }

  private def byronStart(name: String, value: Json): Json = name match
    case "configuration.yaml" =>
      Vector("Shelley", "Allegra", "Mary", "Alonzo", "Babbage", "Conway").zipWithIndex
        .foldLeft(value) { case (config, (era, index)) =>
          config.deepMerge(Json.obj(s"Test${era}HardForkAtEpoch" -> Json.fromInt(index + 1)))
        }
    case "shelley-genesis.json" =>
      value.deepMerge(
        Json.obj(
          "protocolParams" -> Json.obj(
            "protocolVersion" -> Json.obj("major" -> Json.fromInt(2), "minor" -> Json.fromInt(0))
          )
        )
      )
    case _ => value

  test("a Byron hand-over keeps base cost models without the era-skipping injection") {
    val byron = NodeSetup
      .fromFiles(ReferenceBuild.Default)(files(byronStart))
      .fold(e => fail(e.message), identity)
    val context = byron.handOver.getOrElse(fail("a Byron start has no hand-over context"))
    val utxo = byron.mirrorStart.ext.ledgerState.state match
      case EraLedgerState.ByronCurrent(state) =>
        state.ledger.getOrElse(fail("a Byron start has no ledger")).utxo
      case other => fail(s"not a Byron start: $other")
    val shelley = Handover
      .toShelley(context, EpochNo.fromUnsigned(1L), utxo, StateLayout.Node11_1)
      .fold(e => fail(e.toString), identity)
    val allegra = Translate.shelleyToAllegra(shelley).fold(e => fail(e.toString), identity)
    val alonzo = Translate
      .maryToAlonzo(
        Globals(byron.globals, byron.genesis.geometry),
        Translate.allegraToMary(allegra)
      )
      .fold(e => fail(e.toString), identity)
    val baseModel = nes.es.ls.utxo.gov.prevPParams.costModels.get(0)
    assert(baseModel.nonEmpty)
    for params <- Vector(
        context.protocolParams,
        shelley.es.ls.utxo.gov.curPParams,
        shelley.es.ls.utxo.gov.prevPParams,
        alonzo.es.ls.utxo.gov.curPParams,
        alonzo.es.ls.utxo.gov.prevPParams
      )
    do
      assertEquals(params.costModels.get(0), baseModel)
      assertEquals(params.costModels.get(1), None)
  }

  test("a Byron start still refuses a malformed cost model in the unused injection") {
    val problem = refusal { (name, value) =>
      val started = byronStart(name, value)
      if name != "alonzo-genesis.json" then started
      else
        started.deepMerge(
          Json.obj(
            "extraConfig" -> Json.obj(
              "costModels" -> Json.obj("PlutusV2" -> Json.fromString("not a cost model"))
            )
          )
        )
    }
    problem match
      case ConfigProblem.GenesisCostModel(CostModelProblem.NotObjectOrArray(_, _)) => ()
      case other => fail(s"unexpected refusal: $other")
  }

  test("a Byron start does not construct outputs from unused initial-fund injections") {
    val result = NodeSetup.fromFiles(ReferenceBuild.Default)(files { (name, value) =>
      val started = byronStart(name, value)
      if name != "shelley-genesis.json" then started
      else
        started.deepMerge(
          Json.obj(
            "extraConfig" -> Json.obj(
              "initialFunds" -> Json.obj("data" -> Json.obj(enterpriseFund -> Json.fromInt(-1)))
            )
          )
        )
    })
    assertEquals(
      result.map(_.mirrorStart.ext.ledgerState.era),
      Right(xyz.kd5ujc.scarab.protocol.Era.Byron)
    )
  }

  /** The devnet genesis started in Shelley: the staking injection of the eras before Conway. */
  test("before Conway each injected staking key has the pointer of its position") {
    val shelley = NodeSetup
      .fromFiles(ReferenceBuild.Default)(files { (name, j) =>
        name match
          case "configuration.yaml" =>
            Vector("Allegra", "Mary", "Alonzo", "Babbage", "Conway")
              .foldLeft(j)((c, e) => c.mapObject(_.remove(s"Test${e}HardForkAtEpoch")))
          case "shelley-genesis.json" =>
            j.deepMerge(
              Json.obj(
                "protocolParams" -> Json.obj(
                  "protocolVersion" -> Json
                    .obj("major" -> Json.fromInt(2), "minor" -> Json.fromInt(0))
                )
              )
            )
          case _ => j
      })
      .fold(e => fail(e.message), identity)
    shelley.mirrorStart.ext.ledgerState.state match
      case EraLedgerState.InShelleyEra(ShelleyBasedEra.SShelley, state) =>
        val accounts = state.nes.es.ls.cert.dState.accounts
        assertEquals(accounts.states.size, 3)
        accounts.states.keys.zipWithIndex.foreach { (credential, index) =>
          assertEquals(accounts.states(credential).ptr, Ptr(0, 0, index))
          assertEquals(accounts.ptrs.get(Ptr(0, 0, index)), Some(credential))
        }
        assertEquals(state.nes.es.ls.utxo.gov.curPParams.costModels.get(1), None)
      case other => fail(s"not a Shelley start: $other")
  }

  private def refusal(edit: (String, Json) => Json): ConfigProblem =
    NodeSetup
      .fromFiles(ReferenceBuild.Default)(files(edit))
      .fold(_.problem, s => fail(s"accepted: $s"))

  test("a staking key delegated to a pool the genesis does not register is refused") {
    val unknown = "ab" * 28
    val problem = refusal { (name, j) =>
      if name != "shelley-genesis.json" then j
      else
        j.deepMerge(
          Json.obj(
            "extraConfig" -> Json.obj(
              "stakeCredentials" -> Json.obj(
                "data" -> Json.obj("cd" * 28 -> Json.fromString(unknown))
              )
            )
          )
        )
    }
    problem match
      case ConfigProblem.GenesisStart(GenesisStartError.DelegationToUnregisteredPool(_, pool)) =>
        assertEquals(pool, hash[StakePool](unknown))
      case other => fail(s"$other")
  }

  test("a chain on mainnet does not start in a Shelley-based era") {
    val problem = refusal((name, j) =>
      if name == "shelley-genesis.json" then
        j.deepMerge(Json.obj("networkId" -> Json.fromString("Mainnet")))
      else j
    )
    assertEquals(
      problem,
      ConfigProblem.GenesisStart(GenesisStartError.InjectionNotAllowedOnMainnet)
    )
  }

  test("an injection both in extraConfig and in the legacy field, or from a file, is refused") {
    val both = refusal((name, j) =>
      if name == "shelley-genesis.json" then
        j.deepMerge(Json.obj("initialFunds" -> Json.obj(enterpriseFund -> Json.fromInt(1))))
      else j
    )
    assertEquals(
      both,
      ConfigProblem.GenesisStart(GenesisStartError.ConflictingSources("initialFunds"))
    )
    val file = refusal((name, j) =>
      if name == "conway-genesis.json" then
        replaceExtra(
          j,
          "delegs",
          Json.obj(
            "file" -> Json.arr(Json.fromString("d.json")),
            "hash" -> Json.fromString("00" * 32)
          )
        )
      else j
    )
    file match
      case ConfigProblem.GenesisStart(
            GenesisStartError.UnsupportedFile("delegs", Vector("d.json"), _)
          ) =>
        ()
      case other => fail(s"unexpected file refusal: $other")
  }

  test("a vote delegation of a key with no account adds the DRep's delegator only") {
    val loner = "ef" * 28
    val drep = "6902ee7cec9b7848293e11580953e11dce23f36289243163b476035f"
    val delegated = NodeSetup
      .fromFiles(ReferenceBuild.Default)(files { (name, j) =>
        if name != "conway-genesis.json" then j
        else
          j.deepMerge(
            Json.obj(
              "extraConfig" -> Json.obj(
                "delegs" -> Json.obj(
                  "data" -> Json.obj(
                    s"keyHash-$loner" -> Json.obj("dRep" -> Json.fromString(s"drep-keyHash-$drep"))
                  )
                )
              )
            )
          )
      })
      .fold(e => fail(e.message), identity)
    val state = conwayOf(delegated)
    assert(!CertLens.accounts.get(state.es.ls.cert).contains(staking(loner)))
    val drepState = CertLens.dreps.get(state.es.ls.cert)(
      Credential.KeyHashObj[DRepRole](hash[DRepRole](drep))
    )
    assert(drepState.delegators.contains(staking(loner)))
  }

  test("the probe of #1552: a minFeeA of 44e18446744073709551616 starts the node with 44") {
    // aeson's exponent is a machine `Int`, so 2^64 wraps to 0 and the reference reads 44; the
    // parameters' reader refused the number through Circe after the check had accepted it
    val plain = "\"minFeeA\": 1,"
    val probe: String => Option[Array[Byte]] = name =>
      unchanged(name).map(bytes =>
        if name != "shelley-genesis.json" then bytes
        else
          val text = new String(bytes, "UTF-8")
          assert(text.contains(plain), "the devnet's minFeeA")
          text.replace(plain, "\"minFeeA\": 44e18446744073709551616,").getBytes("UTF-8")
      )
    def minFeeA(read: String => Option[Array[Byte]])(build: ReferenceBuild) =
      NodeSetup
        .fromFiles(build)(read)
        .map(s =>
          MirrorSteps.ledger(s.mirrorStart) match
            case Some(xyz.kd5ujc.scarab.node.read.InEra.Of(_, l)) => Some(l.params.minFeeA)
            case None                                             => None
        )
        .left
        .map(_.problem)
    // each build's own outcome: 11.1 and Leios start with 44; 11.2 is refused at start for its
    // state layout, before any genesis reader runs
    ReferenceBuild.values.foreach(build =>
      val expected = build match
        case ReferenceBuild.Release11_1 | ReferenceBuild.Leios => Right(Some(BigInt(44)))
        case ReferenceBuild.Release11_2 =>
          Left(
            ConfigProblem.ReferenceBuildNotYet(
              xyz.kd5ujc.scarab.protocol.ReferenceBuildNotYet.Layout(ReferenceBuild.Release11_2)
            )
          )
      assertEquals(minFeeA(probe)(build), expected, build.name)
    )
  }
