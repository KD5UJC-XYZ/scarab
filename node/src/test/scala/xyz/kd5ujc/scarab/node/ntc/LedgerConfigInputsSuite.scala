// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import io.circe.{Json, JsonNumber, parser}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.{Bytes, Cbor, Node, Value}
import xyz.kd5ujc.scarab.ledger.byron.ByronCbor
import xyz.kd5ujc.scarab.ledger.{ConfigError, ConfigProblem, GenesisFieldError, GenesisFile}
import xyz.kd5ujc.scarab.ledger.json.{NumberError, Scientific}
import xyz.kd5ujc.scarab.ledger.state.VocabError
import xyz.kd5ujc.scarab.node.NodeSetup
import xyz.kd5ujc.scarab.protocol.{NtcVersion, ReferenceBuild}

/** `DebugLedgerConfig` on configurations the recorded ones do not exercise: the Conway devnet's or
  * the eras capture's genesis directory with a file edited, read as the node reads its
  * configuration at start ([[NodeSetup.fromFiles]]), and the values each case edits written as the
  * reference's types write them: negative and bignum coins, a ratio object and absent minima, 24
  * delegates and 26 extra cost models (indefinite maps), wrapped stability windows, addresses of
  * one root, a system start in year 1,000,000,000 and anchor urls past 128 bytes. The last cases
  * give [[LedgerConfig.encode]] and [[GenesisConfig.encode]] values outside their types' ranges and
  * require the typed reasons.
  */
class LedgerConfigInputsSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Release11_1

  private val devnet = Path.of("fixtures/devnet/lsq/genesis")

  /** The eras capture's, whose chain starts in Byron: the Conway genesis is read, but no state is
    * translated with it at start.
    */
  private val eras = Path.of("fixtures/eras/genesis")

  private def file(dir: Path, name: String): Option[Array[Byte]] =
    Option.when(Files.exists(dir.resolve(name)))(Files.readAllBytes(dir.resolve(name)))

  private def json(name: String, dir: Path = devnet): Json =
    parser.parse(Files.readString(dir.resolve(name))).fold(e => fail(e.message), identity)

  /** The setup of the directory `dir` with the files of `edits` replaced. */
  private def setupWith(edits: Map[String, Json], dir: Path = devnet): NodeSetup =
    NodeSetup
      .fromFiles(ReferenceBuild.Default)(name =>
        edits.get(name).map(_.noSpaces.getBytes(UTF_8)).orElse(file(dir, name))
      )
      .fold(e => fail(e.message), identity)

  private def answer(setup: NodeSetup): Bytes =
    setup.ledgerConfig.fold(e => fail(e.message), _.at(NtcVersion.LatestReleased))

  private def decoded(b: Bytes): Node = Cbor.decode(b).fold(e => fail(e.message), identity)

  /** The item at `path`, each step an index into an array. */
  private def at(n: Node, path: Int*): Node =
    path.foldLeft(n)((node, i) =>
      node.value match
        case Value.Arr(xs) if i < xs.size => xs(i)
        case other                        => fail(s"no item $i in $other")
    )

  private def shelley: Json = json("shelley-genesis.json")
  private def params: Json = shelley.hcursor.downField("protocolParams").focus.getOrElse(Json.Null)

  /** The Shelley genesis with its protocol parameters replaced by `p`, not merged into them. */
  private def withParams(p: Json): Json = shelley.mapObject(_.add("protocolParams", p))

  private val recorded: Bytes =
    val golden = parser
      .parse(Files.readString(Path.of("fixtures/ntc-golden/debug-ledger-config.json")))
      .fold(e => fail(e.message), identity)
    golden.hcursor
      .downField("cases")
      .downN(0)
      .get[String]("result")
      .flatMap(h => Bytes.fromHex(h).left.map(e => io.circe.DecodingFailure(e.message, Nil)))
      .fold(e => fail(e.message), identity)

  test("the unedited directory answers the reference's bytes") {
    assertEquals(answer(setupWith(Map.empty)).hex, recorded.hex)
  }

  // `Coin` is an `Integer` (`Coin.hs:93-106`, cardano-ledger f649f975)
  test("a negative coin of the Alonzo or Conway genesis is written as the negative integer it is") {
    val alonzo =
      json("alonzo-genesis.json").deepMerge(Json.obj("lovelacePerUTxOWord" -> Json.fromInt(-1)))
    val n = decoded(answer(setupWith(Map("alonzo-genesis.json" -> alonzo))))
    assertEquals(at(n, 1, 4, 11, 0).original.hex, "20", "the Alonzo coins per word, -1")
    val conway = json("conway-genesis.json", eras).deepMerge(
      Json.obj("govActionDeposit" -> Json.fromInt(-5), "dRepDeposit" -> Json.fromInt(-300))
    )
    val m = decoded(answer(setupWith(Map("conway-genesis.json" -> conway), eras)))
    assertEquals(at(m, 1, 6, 11, 0, 5).original.hex, "24", "the governance action deposit, -5")
    assertEquals(at(m, 1, 6, 11, 0, 6).original.hex, "39012b", "the DRep deposit, -300")
  }

  test("a coin beyond 64 bits is written as the bignum it is") {
    val conway = json("conway-genesis.json", eras).deepMerge(
      Json.obj("govActionDeposit" -> Json.fromBigInt(BigInt(2).pow(70)))
    )
    val n = decoded(answer(setupWith(Map("conway-genesis.json" -> conway), eras)))
    assertEquals(at(n, 1, 6, 11, 0, 5).original.hex, "c249400000000000000000", "2^70, tag 2")
  }

  // `FromJSON (BoundedRatio b Word64)` reads a rational object (`BaseTypes.hs:437-442`), and
  // the minimum output and pool cost are `.:? .!= mempty` (`Shelley/Genesis.hs:423-424`),
  // cardano-ledger f649f975
  test(
    "a Shelley genesis with a rational object and without the minima answers as the decimal and zeros"
  ) {
    val edited = withParams(
      params
        .mapObject(_.remove("minUTxOValue").remove("minPoolCost"))
        .deepMerge(
          Json.obj(
            "rho" -> Json.obj("numerator" -> Json.fromInt(1), "denominator" -> Json.fromInt(10))
          )
        )
    )
    assertEquals(answer(setupWith(Map("shelley-genesis.json" -> edited))).hex, recorded.hex)
    assertEquals(
      GenesisConfig.encode(edited).map(_.hex),
      GenesisConfig.encode(shelley).map(_.hex),
      "GetGenesisConfig reads the genesis alike"
    )
  }

  // `encodeMap` from version 2 is indefinite above 23 pairs (`Binary/Encoding/Encoder.hs:391-408`,
  // cardano-ledger-binary 048b78d2)
  test(
    "24 genesis delegates are written as an indefinite map, in the answer and in GetGenesisConfig"
  ) {
    def hash(size: Int, i: Int): String = f"$i%02x" * size
    val delegates = Json.fromFields((1 to 24).map { i =>
      hash(28, i) -> Json.obj(
        "delegate" -> Json.fromString(hash(28, 100 + i)),
        "vrf" -> Json.fromString(hash(32, 200 + i))
      )
    })
    val edited = shelley.mapObject(_.add("genDelegs", delegates))
    val n = decoded(answer(setupWith(Map("shelley-genesis.json" -> edited))))
    val compactDelegates = at(n, 1, 1, 0, 12)
    assert(compactDelegates.isIndefinite, compactDelegates.original.hex.take(8))
    assert(at(n, 1, 1, 11, 0).isIndefinite, "the Shelley translation context's delegates")
    val genesisConfig = decoded(GenesisConfig.encode(edited).fold(e => fail(e.message), identity))
    assert(at(genesisConfig, 12).isIndefinite, "GetGenesisConfig's delegates")
  }

  test("26 extra cost models of the Alonzo genesis are written as an indefinite map") {
    val unknown = Json.fromFields((10 to 33).map(tag => tag.toString -> Json.arr(Json.fromInt(1))))
    val alonzo = json("alonzo-genesis.json").mapObject(
      _.add(
        "extraConfig",
        json("alonzo-genesis.json").hcursor
          .downField("extraConfig")
          .focus
          .getOrElse(Json.obj())
          .deepMerge(Json.obj("costModels" -> Json.obj("Unknown" -> unknown)))
      )
    )
    val n = decoded(answer(setupWith(Map("alonzo-genesis.json" -> alonzo))))
    val models = at(n, 1, 4, 11, 8, 0, 0)
    assert(models.isIndefinite, models.original.hex.take(8))
    models.value match
      case Value.Map(pairs) =>
        assertEquals(
          pairs.map(_._1.value),
          ((0 to 1) ++ (10 to 33)).map(i => Value.UInt(BigInt(i))).toVector
        )
      case other => fail(s"not a map: $other")
  }

  // `computeStabilityWindow` is a `Word64` (`Shelley/StabilityWindow.hs:14-37`, cardano-ledger
  // f649f975)
  test("the stability windows wrap as Word64s, alike in the shape and in Globals") {
    val edited = shelley.deepMerge(
      Json.obj(
        "activeSlotsCoeff" -> Json.obj(
          "numerator" -> Json.fromInt(1),
          "denominator" -> Json.fromBigInt(BigInt(10).pow(19))
        )
      )
    )
    val n = decoded(answer(setupWith(Map("shelley-genesis.json" -> edited))))
    val word64 = BigInt(1) << 64
    val stability = (BigInt(15) * BigInt(10).pow(19)).mod(word64)
    val randomness = (BigInt(20) * BigInt(10).pow(19)).mod(word64)
    assertEquals(stability, BigInt("2426047410323587072"))
    assertEquals(at(n, 1, 1, 2).value, Value.UInt(stability), "Globals' stability window")
    assertEquals(at(n, 1, 1, 3).value, Value.UInt(randomness), "Globals' randomness window")
    assertEquals(at(n, 0, 1, 2, 1).value, Value.UInt(stability), "the shape's safe zone")
  }

  // `Ord Address` compares the root, then the attributes, then the type
  // (`Common/Address.hs:141-151`, `Attributes.hs:80-86`, `AddrAttributes.hs:47-51`, cardano-ledger
  // f649f975)
  test(
    "non-AVVM addresses of one root are ordered by their attributes, as the reference orders them"
  ) {
    val root = Bytes(Vector.fill(28)(7.toByte))
    val magic = ByronCbor.concat(ByronCbor.uint(2), ByronCbor.bytes(ByronCbor.uint(1082026)))
    // no derivation path, an unknown attribute of 50 bytes
    val unparsed = ByronCbor.concat(
      ByronCbor.mapHead(2),
      magic,
      ByronCbor.uint(5),
      ByronCbor.bytes(Bytes(Vector.fill(50)(1.toByte)))
    )
    // a derivation path of one byte
    val derived = ByronCbor.concat(
      ByronCbor.mapHead(2),
      ByronCbor.uint(1),
      ByronCbor.bytes(ByronCbor.bytes(Bytes(Vector(9.toByte)))),
      magic
    )
    def address(attributes: Bytes): Bytes =
      val payload =
        ByronCbor.concat(ByronCbor.of(0x83), ByronCbor.bytes(root), attributes, ByronCbor.uint(0))
      ByronCbor.concat(
        ByronCbor.of(0x82, 0xd8, 0x18),
        ByronCbor.bytes(payload),
        ByronCbor.uint(BigInt(ByronCbor.crc32(payload)))
      )
    val first = address(unparsed)
    val second = address(derived)
    val byron = json("byron-genesis.json").mapObject(
      _.add(
        "nonAvvmBalances",
        Json.obj(
          base58(second) -> Json.fromString("1000"),
          base58(first) -> Json.fromString("2000")
        )
      )
    )
    val n = decoded(answer(setupWith(Map("byron-genesis.json" -> byron))))
    val keys = at(n, 1, 0, 0, 0, 3, 0).value match
      case Value.Map(pairs) => pairs.map(_._1.original)
      case other            => fail(s"not a map: $other")
    assertEquals(keys.map(_.hex), Vector(first.hex, second.hex))
  }

  private def base58(b: Bytes): String =
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    val digits = LazyList
      .iterate(BigInt(1, b.toArray))(_ / 58)
      .takeWhile(_ > 0)
      .map(n => alphabet((n % 58).toInt))
      .reverse
      .mkString
    "1" * b.toArray.takeWhile(_ == 0).length + digits

  // `encodeUTCTime` (`Binary/Encoding/Encoder.hs:549-557`, cardano-ledger-binary 048b78d2): the year
  // an `Integer` of `toOrdinalDate`, whatever its size
  test("a system start in year 1,000,000,000 is written, in the answer and in GetGenesisConfig") {
    val edited =
      shelley.mapObject(_.add("systemStart", Json.fromString("+1000000000-01-01T00:00:00Z")))
    val n = decoded(answer(setupWith(Map("shelley-genesis.json" -> edited))))
    assertEquals(at(n, 1, 1, 0, 0).original.hex, "831a3b9aca000100", "the compact genesis' start")
    val genesisConfig = decoded(GenesisConfig.encode(edited).fold(e => fail(e.message), identity))
    assertEquals(at(genesisConfig, 0).original.hex, "831a3b9aca000100")
  }

  test(
    "the system start's year, day of the year and picoseconds are java.time's where it has them"
  ) {
    val instants = Vector(
      "1970-01-01T00:00:00Z",
      "1969-12-31T23:59:59.999999999Z",
      "2000-02-29T12:00:00.5Z",
      "2000-12-31T23:59:59Z",
      "1900-03-01T00:00:00Z",
      "2100-12-31T00:00:00Z",
      "0000-01-01T00:00:00Z",
      "-0001-12-31T23:59:59Z",
      "-0400-03-01T01:02:03Z",
      "+999999999-12-31T23:59:59.999999999Z",
      "-999999999-01-01T00:00:00Z"
    ).map(java.time.Instant.parse) ++
      (0 until 200).map(i =>
        java.time.Instant
          .ofEpochSecond(
            (BigInt(i).pow(7) * 7919)
              .mod(BigInt(6) * BigInt(10).pow(16))
              .toLong - 30000000000000000L
          )
      )
    instants.foreach { at =>
      val utc = at.atZone(java.time.ZoneOffset.UTC)
      val picos = BigInt(utc.toLocalTime.toNanoOfDay) * 1000
      val expected =
        CborOut.build(_.array(3).integer(utc.getYear).integer(utc.getDayOfYear).integer(picos))
      assertEquals(CborOut.build(GenesisConfig.utcTime(_, at)).hex, expected.hex, at.toString)
    }
  }

  // `Url` is any text for `FromJSON` and `EncCBOR` (`BaseTypes.hs:674-676`, cardano-ledger f649f975)
  test("a constitution and a DRep anchor url past 128 bytes are written") {
    val url = "https://example.org/" + "a" * 200
    val conway = json("conway-genesis.json", eras).deepMerge(
      Json.obj(
        "constitution" -> Json.obj(
          "anchor" -> Json
            .obj("url" -> Json.fromString(url), "dataHash" -> Json.fromString("11" * 32))
        ),
        "initialDReps" -> Json.obj(
          ("keyHash-" + "22" * 28) -> Json.obj(
            "expiry" -> Json.fromInt(7),
            "deposit" -> Json.fromInt(9),
            "anchor" -> Json.obj(
              "url" -> Json.fromString(url),
              "dataHash" -> Json.fromString("33" * 32)
            )
          )
        )
      )
    )
    val n = decoded(answer(setupWith(Map("conway-genesis.json" -> conway), eras)))
    assertEquals(at(n, 1, 6, 11, 1, 0, 0).value, Value.Text(url), "the constitution's url")
    val drep = at(n, 1, 6, 11, 4).value match
      case Value.Map(Vector((_, state))) => state
      case other                         => fail(s"not one DRep: $other")
    assertEquals(at(drep, 1, 0, 0).value, Value.Text(url), "the DRep's url")
  }

  /** The source of the unedited Conway devnet's answer, whose files a case then replaces. */
  private def source: LedgerConfig.Source =
    val setup = setupWith(Map.empty)
    LedgerConfig.Source(
      setup.byronParams.getOrElse(fail("no Byron genesis")),
      true,
      setup.geometry,
      setup.genesis.raw,
      json("alonzo-genesis.json"),
      json("conway-genesis.json"),
      xyz.kd5ujc.scarab.ledger.GenesisState.InjectionSource.legacy(Vector.empty),
      xyz.kd5ujc.scarab.ledger.GenesisState.InjectionSource.legacy(Vector.empty),
      None,
      Map.empty
    )

  test("a value outside its type's range is the typed reason the answer has none") {
    val maxValue =
      json("alonzo-genesis.json").deepMerge(Json.obj("maxValueSize" -> Json.fromLong(1L << 32)))
    assertEquals(
      LedgerConfig.encode(source.copy(alonzo = maxValue)).left.toOption,
      Some(
        LedgerConfig.Error.Genesis(
          ConfigError(
            ConfigProblem.GenesisField(
              GenesisFile.Alonzo,
              Vector("maxValueSize"),
              GenesisFieldError.Number(NumberError.NotWord(32, Scientific(BigInt(1L << 32), 0)))
            )
          )
        )
      )
    )
    val big = BigInt(2).pow(65) + 1
    val bigger = BigInt(2).pow(66) + 1
    val threshold = json("conway-genesis.json").deepMerge(
      Json.obj(
        "poolVotingThresholds" -> Json.obj(
          "motionNoConfidence" -> Json.obj(
            "numerator" -> Json.fromBigInt(big),
            "denominator" -> Json.fromBigInt(bigger)
          )
        )
      )
    )
    // a threshold is a `UnitInterval`, two `Word64`s (`BoundedRatio b Word64`), refused as the
    // genesis check refuses it, at its path
    assertEquals(
      LedgerConfig.encode(source.copy(conway = threshold)).left.toOption,
      Some(
        LedgerConfig.Error.Genesis(
          ConfigError(
            ConfigProblem.GenesisField(
              GenesisFile.Conway,
              Vector("poolVotingThresholds", "motionNoConfidence"),
              GenesisFieldError.Number(
                NumberError.OutsideOfBounds(xyz.kd5ujc.scarab.codec.Rational(big, bigger))
              )
            )
          )
        )
      )
    )
    val shortHash = json("conway-genesis.json").deepMerge(
      Json.obj(
        "constitution" -> Json.obj("anchor" -> Json.obj("dataHash" -> Json.fromString("00" * 31)))
      )
    )
    assertEquals(
      LedgerConfig.encode(source.copy(conway = shortHash)).left.toOption,
      Some(LedgerConfig.Error.Hash(VocabError.WrongHashLength(VocabError.Kind.Hash32, 32, 31)))
    )
    val magic = shelley.deepMerge(Json.obj("networkMagic" -> Json.fromLong(1L << 32)))
    val notWord32 = GenesisConfig.Error.InvalidNumber(
      "networkMagic",
      NumberError.NotWord(32, Scientific(BigInt(1L << 32), 0))
    )
    assertEquals(GenesisConfig.encode(magic).left.toOption, Some(notWord32))
    assertEquals(
      LedgerConfig.encode(source.copy(shelley = magic)).left.toOption,
      Some(LedgerConfig.Error.Shelley(notWord32))
    )
    val shortDelegate = shelley.mapObject(
      _.add(
        "genDelegs",
        Json.obj(
          "01" * 28 -> Json.obj(
            "delegate" -> Json.fromString("02" * 27),
            "vrf" -> Json.fromString("03" * 32)
          )
        )
      )
    )
    assertEquals(
      GenesisConfig.encode(shortDelegate).left.toOption,
      Some(
        GenesisConfig.Error.InvalidHash(
          "delegate",
          VocabError.WrongHashLength(VocabError.Kind.KeyHash, 28, 27)
        )
      )
    )
    val longEntropy = shelley.mapObject(
      _.add(
        "protocolParams",
        shelley.hcursor
          .downField("protocolParams")
          .focus
          .fold(Json.obj())(identity)
          .mapObject(
            _.add(
              "extraEntropy",
              Json.obj("tag" -> Json.fromString("Nonce"), "contents" -> Json.fromString("04" * 33))
            )
          )
      )
    )
    assertEquals(
      GenesisConfig.encode(longEntropy).left.toOption,
      Some(
        GenesisConfig.Error.InvalidHash(
          "contents",
          VocabError.WrongHashLength(VocabError.Kind.Hash32, 32, 33)
        )
      )
    )
  }

  // ---- numbers in the forms the reference reads (#1542)

  /** `value` with 2^64 added to its exponent: aeson's `Scientific` keeps its exponent in a 64-bit
    * `Int`, which wraps, so the reference reads the number as `value` (the retained
    * `port-exponent-wraps` case of `fixtures/reference/genesis-pool-fields`). A number written
    * without an exponent gets `e18446744073709551616`, as that case writes it.
    */
  private def wrapped(value: Json): Json =
    value.asNumber.fold(fail(s"not a number: $value")) { n =>
      val text = n.toString
      val spelled = text.split("[eE]", 2) match
        case Array(mantissa, exponent) => s"${mantissa}e${BigInt(exponent) + (BigInt(1) << 64)}"
        case _                         => s"${text}e18446744073709551616"
      Json.fromJsonNumber(JsonNumber.fromDecimalStringUnsafe(spelled))
    }

  /** `json` with the number at each of `paths` (keys from the root) respelled ([[wrapped]]). */
  private def respelled(json: Json, paths: List[String]*): Json =
    paths.foldLeft(json)((j, path) =>
      path
        .foldLeft(j.hcursor: io.circe.ACursor)(_.downField(_))
        .withFocus(wrapped)
        .top
        .getOrElse(fail(s"no $path"))
    )

  /** `json` with every number respelled ([[wrapped]]), but those under the keys of `kept`. */
  private def respelledAll(json: Json, kept: Set[String] = Set.empty): Json =
    json.arrayOrObject(
      json.asNumber.fold(json)(_ => wrapped(json)),
      values => Json.fromValues(values.map(respelledAll(_, kept))),
      fields =>
        Json.fromFields(
          fields.toVector.map((k, v) => k -> (if kept(k) then v else respelledAll(v, kept)))
        )
    )

  /** The slot length, a `NominalDiffTimeMicro` and no whole number, which the ledger's reader and
    * GetGenesisConfig's both read as a decimal (`Genesis.shelley`), is kept as written.
    */
  private val slotLength = Set("slotLength")

  /** The devnet's Shelley genesis with nonzero minima, so that a reading of them that drops a
    * respelled value to the default of an absent one is seen.
    */
  private def shelleyWithMinima: Json =
    withParams(
      params.deepMerge(
        Json.obj("minUTxOValue" -> Json.fromInt(1000000), "minPoolCost" -> Json.fromInt(340000000))
      )
    )

  /** The devnet's Conway genesis with a committee member, so that a member's expiry is read. */
  private def conwayWithMember: Json =
    json("conway-genesis.json").deepMerge(
      Json.obj(
        "committee" -> Json.obj(
          "members" -> Json.obj(("keyHash-" + "5a" * 28) -> Json.fromInt(300)),
          "threshold" -> Json.obj("numerator" -> Json.fromInt(2), "denominator" -> Json.fromInt(3))
        )
      )
    )

  test("every number of the genesis files in the reference's exponent form answers as plain") {
    val base = source.copy(shelley = shelleyWithMinima, conway = conwayWithMember)
    def answers(s: LedgerConfig.Source) = (
      GenesisConfig.encode(s.shelley),
      GenesisConfig.encode(s.shelley, xyz.kd5ujc.scarab.protocol.NtcVersion.V16),
      LedgerConfig.encode(s)
    )
    val plain = answers(base)
    assert(plain._1.isRight && plain._2.isRight && plain._3.isRight, s"$plain")
    // the minima are read: their answer is not that of the devnet's zero minima
    assertNotEquals(plain._1, GenesisConfig.encode(shelley))
    val spelled = base.copy(
      shelley = respelledAll(base.shelley, slotLength),
      alonzo = respelledAll(base.alonzo),
      conway = respelledAll(base.conway)
    )
    assertNotEquals(spelled.shelley, base.shelley)
    assertNotEquals(spelled.alonzo, base.alonzo)
    assertNotEquals(spelled.conway, base.conway)
    assertEquals(answers(spelled), plain)
  }

  /** `value` written with 1024 or 1025 zeros and their exponent: the same number (#1544). */
  private def belowBound(value: BigInt, zeros: Int): Json =
    parser.parse(s"$value${"0" * zeros}e-$zeros").fold(e => fail(e.message), identity)

  private val laterBuilds = Vector(ReferenceBuild.Release11_2, ReferenceBuild.Leios)

  test(
    "DebugLedgerConfig's Coins: exponent -1025 answers under 11.1, refused under 11.2 and Leios"
  ) {
    // `govActionDeposit` and `dRepDeposit` are `Coin` s (`Conway/PParams.hs:753-754`) and
    // `lovelacePerUTxOWord` a `CoinPerWord` (`Alonzo/PParams.hs:401-403`), cardano-ledger
    // f649f975, read with `parseIntegral`; aeson 2.2.5.1 refuses an exponent below -1024
    val base = source
    val plain = ReferenceBuild.values.map { build =>
      val encoded = LedgerConfig.encode(base)(using build)
      assert(encoded.isRight, s"$build $encoded")
      build -> encoded
    }.toMap
    def respelled(json: Json, name: String, zeros: Int) =
      val n = json.hcursor.get[BigInt](name).fold(e => fail(e.message), identity)
      (json.mapObject(_.add(name, belowBound(n, zeros))), n)
    Vector(
      (GenesisFile.Conway, "govActionDeposit"),
      (GenesisFile.Conway, "dRepDeposit"),
      (GenesisFile.Alonzo, "lovelacePerUTxOWord")
    ).foreach { (file, name) =>
      def edited(zeros: Int) = file match
        case GenesisFile.Conway =>
          val (j, n) = respelled(source.conway, name, zeros)
          (source.copy(conway = j), n)
        case _ =>
          val (j, n) = respelled(source.alonzo, name, zeros)
          (source.copy(alonzo = j), n)
      ReferenceBuild.values.foreach(build =>
        assertEquals(
          LedgerConfig.encode(edited(1024)._1)(using build),
          plain(build),
          s"$name at -1024"
        )
      )
      val (spelled, n) = edited(1025)
      assertEquals(
        LedgerConfig.encode(spelled),
        plain(ReferenceBuild.Release11_1),
        s"$name at -1025 under 11.1"
      )
      laterBuilds.foreach(build =>
        assertEquals(
          LedgerConfig.encode(spelled)(using build).left.toOption,
          Some(
            LedgerConfig.Error.Genesis(
              ConfigError(
                ConfigProblem.GenesisField(
                  file,
                  Vector(name),
                  GenesisFieldError.Number(
                    NumberError.ExponentBelowBound(Scientific(n * BigInt(10).pow(1025), -1025))
                  )
                )
              )
            )
          ),
          s"$name under ${build.name}"
        )
      )
    }
  }

  test("the node's start reads the genesis numbers as its build's aeson does") {
    // `NodeSetup.assemble` checks the files under the configured build, before any reader runs
    val conway = json("conway-genesis.json")
    val n = conway.hcursor.get[BigInt]("govActionDeposit").fold(e => fail(e.message), identity)
    def start(build: ReferenceBuild, zeros: Int) =
      val edited = conway.mapObject(_.add("govActionDeposit", belowBound(n, zeros)))
      NodeSetup.fromFiles(build)(name =>
        Option
          .when(name == "conway-genesis.json")(edited.noSpaces.getBytes(UTF_8))
          .orElse(file(devnet, name))
      )
    assert(start(ReferenceBuild.Release11_1, 1025).isRight)
    assertEquals(
      start(ReferenceBuild.Release11_1, 1025).map(_.ledgerConfig),
      start(ReferenceBuild.Release11_1, 1024).map(_.ledgerConfig)
    )
    laterBuilds.foreach(build =>
      assertEquals(
        start(build, 1025).left.map(_.problem),
        Left(
          ConfigProblem.GenesisField(
            GenesisFile.Conway,
            Vector("govActionDeposit"),
            GenesisFieldError.Number(
              NumberError.ExponentBelowBound(Scientific(n * BigInt(10).pow(1025), -1025))
            )
          )
        ),
        build.name
      )
    )
  }

  test("GetGenesisConfig reads the slot length with the build's Fixed bounds") {
    // `NominalDiffTimeMicro`, a `Fixed E6` (`Shelley/Genesis.hs:264-267, 316`, cardano-ledger
    // f649f975): `withBoundedScientific'` (`src/Data/Aeson/Types/FromJSON.hs:1725-1726`, aeson
    // v2.2.5.1)
    def slot(value: Json) = shelley.mapObject(_.add("slotLength", value))
    val plain = GenesisConfig.encode(slot(Json.fromInt(1)))
    assert(plain.isRight, s"$plain")
    ReferenceBuild.values.foreach { build =>
      assertEquals(GenesisConfig.encode(slot(belowBound(1, 1024)))(using build), plain)
      assertEquals(
        GenesisConfig
          .encode(slot(parser.parse("1e1025").fold(e => fail(e.message), identity)))(using build)
          .left
          .toOption,
        Some(
          GenesisConfig.Error.InvalidNumber(
            "slotLength",
            NumberError.ExponentOutOfBounds(Scientific(1, 1025))
          )
        )
      )
    }
    assertEquals(GenesisConfig.encode(slot(belowBound(1, 1025))), plain)
    laterBuilds.foreach(build =>
      assertEquals(
        GenesisConfig.encode(slot(belowBound(1, 1025)))(using build).left.toOption,
        Some(
          GenesisConfig.Error.InvalidNumber(
            "slotLength",
            NumberError.ExponentBelowBound(Scientific(BigInt(10).pow(1025), -1025))
          )
        )
      )
    )
  }

  test("the node's start refuses a slot length above exponent 1024 with a typed refusal") {
    // `Genesis.shelley` reads the slot length first (`NodeSetup.assemble`): a refusal, not a throw
    val edited = shelley.mapObject(
      _.add("slotLength", parser.parse("1e1025").fold(e => fail(e.message), identity))
    )
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        NodeSetup
          .fromFiles(build)(name =>
            Option
              .when(name == "shelley-genesis.json")(edited.noSpaces.getBytes(UTF_8))
              .orElse(file(devnet, name))
          )
          .left
          .map(_.problem),
        Left(
          ConfigProblem.GenesisNumber(
            xyz.kd5ujc.scarab.ledger.GenesisNumberField.SlotLength,
            NumberError.ExponentOutOfBounds(Scientific(1, 1025))
          )
        ),
        build.name
      )
    )
  }

  test("GetGenesisConfig: a ratio object's component follows the build, a word does not") {
    // `rho` is a `UnitInterval` (`Shelley/Genesis.hs:403-424`, cardano-ledger f649f975), whose
    // object form reads its numerator as an `Integer`; `epochLength` an `EpochSize`, a `Word64`
    def rho(numerator: Json) =
      withParams(
        params.deepMerge(
          Json.obj("rho" -> Json.obj("numerator" -> numerator, "denominator" -> Json.fromInt(1000)))
        )
      )
    val plain = GenesisConfig.encode(rho(Json.fromInt(3)))
    assert(plain.isRight, s"$plain")
    ReferenceBuild.values.foreach(build =>
      assertEquals(GenesisConfig.encode(rho(belowBound(3, 1024)))(using build), plain)
    )
    assertEquals(GenesisConfig.encode(rho(belowBound(3, 1025))), plain)
    laterBuilds.foreach(build =>
      assertEquals(
        GenesisConfig.encode(rho(belowBound(3, 1025)))(using build).left.toOption,
        Some(
          GenesisConfig.Error.InvalidRatio(
            ConfigError(
              ConfigProblem.GenesisField(
                GenesisFile.Shelley,
                Vector("protocolParams", "rho"),
                GenesisFieldError.Number(
                  NumberError.InComponent(
                    xyz.kd5ujc.scarab.ledger.json.RatioKey.Numerator,
                    NumberError.ExponentBelowBound(Scientific(3 * BigInt(10).pow(1025), -1025))
                  )
                )
              )
            )
          )
        )
      )
    )
    val epochs = shelley.hcursor.get[BigInt]("epochLength").fold(e => fail(e.message), identity)
    val words = shelley.mapObject(_.add("epochLength", belowBound(epochs, 1025)))
    ReferenceBuild.values.foreach(build =>
      assertEquals(
        GenesisConfig.encode(words)(using build),
        GenesisConfig.encode(shelley),
        build.name
      )
    )
  }

  // `pvMajor` is `mkVersion32 =<< obj .: "major"` (`BaseTypes.hs:230-235`) and `sgSecurityParam` a
  // `NonZero Word64` (`Shelley/Genesis.hs:312`), cardano-ledger f649f975
  test("GetGenesisConfig refuses a zero security parameter and a major version above 13") {
    val zero = shelley.deepMerge(Json.obj("securityParam" -> Json.fromInt(0)))
    assertEquals(
      GenesisConfig.encode(zero).left.toOption,
      Some(GenesisConfig.Error.InvalidNumber("securityParam", NumberError.Zero))
    )
    def major(value: Json) =
      GenesisConfig.encode(
        withParams(params.deepMerge(Json.obj("protocolVersion" -> Json.obj("major" -> value))))
      )
    val above = Some(
      GenesisConfig.Error.InvalidNumber(
        "major",
        NumberError.OutsideOfBounds(xyz.kd5ujc.scarab.codec.Rational(14))
      )
    )
    assertEquals(major(Json.fromInt(14)).left.toOption, above)
    assertEquals(major(wrapped(Json.fromInt(14))).left.toOption, above)
    assert(major(Json.fromInt(13)).isRight)
  }

  test("a configuration the node starts with in the exponent form answers the reference's bytes") {
    // the Shelley numbers the node's own readers read as the reference does (`FromJson`), so the
    // node starts with them respelled: both answers are those of the plain spelling
    val spelled = respelled(
      shelley,
      List("networkMagic"),
      List("securityParam"),
      List("slotsPerKESPeriod"),
      List("maxKESEvolutions"),
      List("updateQuorum")
    )
    // and the Conway genesis's voting parameters, committee and cost model, and the Alonzo
    // genesis's cost models, which the node's readers read as the reference does too
    val conway = json("conway-genesis.json")
    val conwaySpelled = conway.mapObject(o =>
      Vector(
        "poolVotingThresholds",
        "dRepVotingThresholds",
        "committeeMinSize",
        "committeeMaxTermLength",
        "committee",
        "plutusV3CostModel"
      ).foldLeft(o)((o, k) => o(k).fold(o)(v => o.add(k, respelledAll(v))))
    )
    val alonzo = json("alonzo-genesis.json")
    val alonzoSpelled =
      alonzo.mapObject(o =>
        Vector("costModels", "extraConfig").foldLeft(o)((o, k) =>
          o(k).fold(o)(v => o.add(k, respelledAll(v)))
        )
      )
    assertNotEquals(conwaySpelled, conway)
    assertNotEquals(alonzoSpelled, alonzo)
    assertEquals(
      answer(
        setupWith(
          Map(
            "shelley-genesis.json" -> spelled,
            "conway-genesis.json" -> conwaySpelled,
            "alonzo-genesis.json" -> alonzoSpelled
          )
        )
      ).hex,
      recorded.hex
    )
    assertEquals(
      GenesisConfig.encode(spelled).map(_.hex),
      GenesisConfig.encode(shelley).map(_.hex),
      "GetGenesisConfig"
    )
  }
