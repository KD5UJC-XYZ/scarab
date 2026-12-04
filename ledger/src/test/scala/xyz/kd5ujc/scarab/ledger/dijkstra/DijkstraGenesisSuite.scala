// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.dijkstra

import io.circe.{Decoder, Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{ConfigProblem, CostModelLanguage, CostModelProblem, GenesisFile}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Dijkstra genesis files against the unchanged reference parser of the Leios testnet build.
  *
  * `fixtures/reference/dijkstra-genesis/cases.jsonl` holds one case per line: a Dijkstra genesis
  * file of the repository, whole or with one field removed, given another JSON type or another
  * value, and the verdict of `FromJSON DijkstraGenesis` of cardano-ledger 9df9f98c on it, with the
  * genesis the reference read when it accepts. Each case is rebuilt from its base file and read by
  * [[DijkstraGenesis.read]], which must accept exactly what the reference accepts, read the same
  * values, and refuse a field removed or of the wrong JSON type at that field.
  *
  * The verdicts were recorded before the Leios build's two changes to the parser since: the
  * multi-asset fee's new name, a `CoinPerByte` (cardano-ledger 09d00711f), and the PlutusV4 cost
  * model of 369 parameters, where the recorded files have 251 (cardano-ledger fa5547e6,
  * `CostModels.hs:234-242`; nothing else of `FromJSON (UpgradeDijkstraPParams Identity era)` or the
  * instances it uses changed from 9df9f98c to fa5547e6). Each case is therefore read as the re-cut
  * build would read its file ([[recut]]): a 251-parameter model extended to 369 and the fee under
  * its new name. These verdicts are derived from the recorded ones and the reference's source, not
  * recorded at fa5547e6; recording them again there is the way to retire the derivation.
  */
class DijkstraGenesisSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Leios

  private def parse(text: String): Json = parser.parse(text).fold(e => fail(e.message), identity)
  private def field[A: Decoder](row: Json, key: String): A =
    row.hcursor.get[A](key).fold(e => fail(e.message), identity)

  private val rows: Vector[Json] =
    Files
      .readString(Path.of("fixtures/reference/dijkstra-genesis/cases.jsonl"))
      .linesIterator
      .map(parse)
      .toVector

  private def edit(json: Json, path: List[String], value: Option[Json]): Json = path match
    case Nil        => value.getOrElse(json)
    case key :: Nil => json.mapObject(o => value.fold(o.remove(key))(o.add(key, _)))
    case key :: rest =>
      json.mapObject(o => o.add(key, edit(o(key).getOrElse(Json.obj()), rest, value)))

  private val recordedCount = RecordedDijkstraGenesis.recordedCount
  private val recutCount = RecordedDijkstraGenesis.leiosCount

  /** A model of the recorded count extended with zeros to the re-cut build's; any other unchanged.
    */
  private def extended(model: Vector[Json]): Vector[Json] =
    if model.sizeIs == recordedCount then model.padTo(recutCount, Json.fromInt(0)) else model

  /** A recorded file, or a case made from one, as the re-cut build reads its counterpart: a
    * PlutusV4 model of 251 parameters extended to 369, and the multi-asset fee under its new name.
    * A model of another length, a model that is not an array and a value that is not an object are
    * kept as they are.
    */
  private def recut(json: Json): Json =
    RecordedDijkstraGenesis.renamedFee(json.mapObject { o =>
      o("plutusV4CostModel")
        .flatMap(_.asArray)
        .fold(o)(a => o.add("plutusV4CostModel", Json.fromValues(extended(a))))
    })

  /** A recorded case's field in its counterpart ([[recut]]): the fee under its new name. */
  private def counterpart(field: String): String =
    if field == "refInputsCostPerMultiAssetPolicy" then "refInputsCostPerMultiAssetByte" else field

  private def input(row: Json): Json =
    val base = parse(Files.readString(Path.of(field[String](row, "base"))))
    val path = field[List[String]](row, "path")
    recut(field[String](row, "op") match
      case "none"    => base
      case "remove"  => edit(base, path, None)
      case "replace" => edit(base, path, Some(field[Json](row, "value")))
      case other     => fail(s"unknown change $other"))

  private def reference(row: Json): Json = field[Json](row, "reference")
  private def accepted(row: Json): Boolean = field[Boolean](reference(row), "accepted")

  /** A ratio as the reference writes it back: a decimal, or the rational form. */
  private def ratio(json: Json): Rational =
    json.asObject match
      case Some(_) => Rational(field[BigInt](json, "numerator"), field[BigInt](json, "denominator"))
      case None    => Rational.fromDecimal(json.as[BigDecimal].fold(e => fail(e.message), identity))

  private def optional[A](json: Json, key: String)(f: Json => A): Option[A] =
    json.hcursor.downField(key).focus.filterNot(_.isNull).map(f)

  private def same(g: DijkstraGenesis, r: Json): Unit =
    val p = g
    def int(key: String) = field[BigInt](r, key)
    def rat(key: String) = ratio(field[Json](r, key))
    assertEquals(p.maxRefScriptSizePerBlock, int("maxRefScriptSizePerBlock"))
    assertEquals(p.maxRefScriptSizePerTx, int("maxRefScriptSizePerTx"))
    assertEquals(p.refScriptCostStride, int("refScriptCostStride"))
    assertEquals(p.refScriptCostMultiplier, rat("refScriptCostMultiplier"))
    assertEquals(p.maxPledgeLeverage, optional(r, "maxPledgeLeverage")(ratio))
    assertEquals(p.minPoolMargin, rat("minPoolMargin"))
    assertEquals(
      g.plutusV4CostModel,
      extended(field[Vector[Json]](r, "plutusV4CostModel")).map(
        _.as[Long].fold(e => fail(e.message), identity)
      )
    )
    assertEquals(p.leiosAnnouncementPeriodLength, int("leiosAnnouncementPeriodLength"))
    assertEquals(p.leiosVotePeriodLength, int("leiosVotePeriodLength"))
    assertEquals(p.leiosDiffusionPeriodLength, int("leiosDiffusionPeriodLength"))
    assertEquals(p.leiosCommitteeSize, int("leiosCommitteeSize"))
    assertEquals(p.leiosQuorumStakeThreshold, rat("leiosQuorumStakeThreshold"))
    assertEquals(p.maxEndorserBlockReferencesSize, int("maxEndorserBlockReferencesSize"))
    assertEquals(p.maxEndorserBlockTxsSize, int("maxEndorserBlockTxsSize"))
    val units = field[Json](r, "maxEndorserBlockExecutionUnits")
    assertEquals(
      p.maxEndorserBlockExUnits,
      ExUnits(field[BigInt](units, "memory"), field[BigInt](units, "steps"))
    )
    assertEquals(p.maxRefScriptSizePerEndorserBlock, int("maxRefScriptSizePerEndorserBlock"))
    assertEquals(p.perasMinCandidateBlockAge, int("perasMinCandidateBlockAge"))
    assertEquals(p.perasHealingFactor, rat("perasHealingFactor"))
    assertEquals(p.perasCertBoost, int("perasCertBoost"))
    assertEquals(p.perasTargetCommitteeSize, int("perasTargetCommitteeSize"))
    assertEquals(
      p.perasBootstrapRound,
      optional(r, "perasBootstrapRound")(_.as[BigInt].fold(e => fail(e.message), identity))
    )
    assertEquals(p.perasQuorumThresholdSafetyMargin, rat("perasQuorumThresholdSafetyMargin"))
    // the reference writes the field under the name of its pin: `refInputsCostPerMultiAssetByte`
    // from cardano-ledger 09d00711f, `refInputsCostPerMultiAssetPolicy` before
    assertEquals(
      p.refInputsCostPerMultiAssetByte,
      r.hcursor
        .get[BigInt]("refInputsCostPerMultiAssetByte")
        .getOrElse(int("refInputsCostPerMultiAssetPolicy"))
    )
    assertEquals(p.refInputsCostPerDatumByte, int("refInputsCostPerDatumByte"))

  test("the fixture holds both files whole, refusals and acceptances") {
    assertEquals(rows.size, 133)
    assertEquals(rows.count(r => field[String](r, "op") == "none" && accepted(r)), 2)
    assert(rows.exists(r => !accepted(r)))
    assert(rows.exists(r => field[String](r, "op") == "replace" && accepted(r)))
  }

  /** Cases whose verdict recorded at cardano-ledger 9df9f98c the Leios build's pin 2db03976
    * changed, skipped until the fixture is recorded again at that pin: the reason names the commit.
    */
  private val changedSinceRecorded: Map[String, String] = Map(
    "leios-testnet/negative:refInputsCostPerMultiAssetPolicy" ->
      "cardano-ledger 09d00711f reads the field as a CoinPerByte, a Word64: a negative fee is refused",
    "leios-testnet/pastWord64:refInputsCostPerMultiAssetPolicy" ->
      "cardano-ledger 09d00711f reads the field as a CoinPerByte, a Word64: a fee past 2^64 - 1 is refused"
  )

  for row <- rows do
    test(s"${field[String](row, "name")}: as the reference") {
      changedSinceRecorded.get(field[String](row, "name")).foreach(reason => assume(false, reason))
      val scarab = DijkstraGenesis.read(input(row))
      val failure = reference(row).hcursor.get[String]("failure").getOrElse("accepted")
      assertEquals(
        scarab.isRight,
        accepted(row),
        s"${scarab.fold(_.message, _ => "accepted")} | reference: $failure"
      )
      val name = field[String](row, "name")
      val path = field[List[String]](row, "path")
      // a field removed or of another JSON type is refused at that field (the counterpart's): a
      // unit of the execution units under the second of its names (`<|>`), the cost model by its
      // own refusal
      if name.contains("/remove:") || name.contains("/wrongType:") then
        scarab.left.foreach(e =>
          e.problem match
            case ConfigProblem.GenesisField(f, at, _) =>
              assertEquals(f, GenesisFile.Dijkstra)
              assertEquals(at.take(1).toList, path.take(1).map(counterpart), e.message)
            case _ => fail(s"not a genesis field refusal: ${e.message}")
        )
      scarab.foreach(same(_, field[Json](reference(row), "result")))
    }

  test(
    "the upgrade lays the PlutusV4 model over the cost models, keeps Conway's fields and sets Dijkstra's"
  ) {
    val g = DijkstraGenesis.read(testnet).fold(e => fail(e.message), identity)
    val conway = xyz.kd5ujc.scarab.ledger.ProtocolParams(
      1,
      2,
      3,
      4,
      5,
      6,
      7,
      8,
      9,
      10,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      11,
      10,
      12,
      13,
      14,
      15,
      Rational.zero,
      costModels = Map(0 -> Vector(BigInt(1)), 2 -> Vector(BigInt(2)), 3 -> Vector(BigInt(9)))
    )
    val upgraded = g.upgrade(conway)
    assertEquals(upgraded.costModels(3), g.plutusV4CostModel.map(BigInt(_)))
    assertEquals(upgraded.costModels - 3, conway.costModels - 3)
    // Conway's fields, the first 37, are kept but for the cost models; the fields Dijkstra adds
    // are the genesis values, in the genesis' order less its cost model
    val conwayFields = 37
    assertEquals(
      upgraded.copy(costModels = conway.costModels).productIterator.take(conwayFields).toVector,
      conway.productIterator.take(conwayFields).toVector
    )
    assertEquals(
      upgraded.productIterator.drop(conwayFields).toVector,
      g.productIterator.zipWithIndex.collect { case (v, i) if i != 6 => v }.toVector
    )
  }

  /** The recorded testnet file, as the 11.1 and 11.2 builds read it. */
  private val testnetRecorded: Json =
    parse(Files.readString(Path.of("fixtures/leios/testnet/config/dijkstra-genesis.json")))

  /** The recorded testnet file's counterpart the Leios build reads ([[recut]]). */
  private val testnet: Json = recut(testnetRecorded)

  private def renamed(json: Json, value: Json): Json =
    json.mapObject(o =>
      o.remove("refInputsCostPerMultiAssetPolicy").add("refInputsCostPerMultiAssetByte", value)
    )

  /** Where the Leios build refuses `json`, or the fee it reads. */
  private def leiosFee(json: Json): Either[(GenesisFile, List[String]), BigInt] =
    DijkstraGenesis
      .read(json)
      .left
      .map(_.problem match
        case ConfigProblem.GenesisField(f, at, _) => (f, at.toList)
        case other                                => fail(other.toString))
      .map(_.refInputsCostPerMultiAssetByte)

  test(
    "the Leios build reads refInputsCostPerMultiAssetByte alone, as a CoinPerByte (cardano-ledger cf400247 and fa5547e6)"
  ) {
    val atNewName = Left((GenesisFile.Dijkstra, List("refInputsCostPerMultiAssetByte")))
    assertEquals(leiosFee(renamed(testnet, Json.fromInt(7))), Right(BigInt(7)))
    // both names: the new one is read
    assertEquals(
      leiosFee(testnet.mapObject(_.add("refInputsCostPerMultiAssetPolicy", Json.fromInt(9)))),
      leiosFee(testnet)
    )
    // the old name alone is not read: the new one is missing
    val oldOnly = testnet.mapObject(o =>
      o.remove("refInputsCostPerMultiAssetByte")
        .add("refInputsCostPerMultiAssetPolicy", Json.fromInt(7))
    )
    assertEquals(leiosFee(oldOnly), atNewName)
    // the new name's value not a CoinPerByte: refused there, whatever the old name holds
    for old <- Vector(None, Some(Json.fromInt(7))) do
      val json = testnet.mapObject(o =>
        old
          .fold(o)(o.add("refInputsCostPerMultiAssetPolicy", _))
          .add("refInputsCostPerMultiAssetByte", Json.fromString("x"))
      )
      assertEquals(leiosFee(json), atNewName)
    // a negative fee or one past the Word64 maximum is refused
    for value <- Vector(Json.fromInt(-1), Json.fromBigInt(BigInt(2).pow(64))) do
      assertEquals(leiosFee(renamed(testnet, value)), atNewName)
  }

  test("the 11.1 and 11.2 builds read only the old name, as an Integer") {
    for build <- Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2) do
      val negative =
        testnetRecorded.mapObject(_.add("refInputsCostPerMultiAssetPolicy", Json.fromInt(-1)))
      assertEquals(
        DijkstraGenesis.read(negative)(using build).map(_.refInputsCostPerMultiAssetByte),
        Right(BigInt(-1))
      )
      assert(DijkstraGenesis.read(renamed(testnetRecorded, Json.fromInt(7)))(using build).isLeft)
  }

  /** The PlutusV4 model of `json` replaced by `n` zeros. */
  private def withModel(json: Json, n: Int): Json =
    json.mapObject(_.add("plutusV4CostModel", Json.fromValues(Vector.fill(n)(Json.fromInt(0)))))

  /** The refusal of a model's length, or the number of parameters read. */
  private def modelLength(json: Json)(using ReferenceBuild): Either[ConfigProblem, Int] =
    DijkstraGenesis.read(json).left.map(_.problem).map(_.plutusV4CostModel.size)

  test(
    "the Leios build reads exactly 369 PlutusV4 parameters (cardano-ledger fa5547e6), the 11.1 and 11.2 builds 251"
  ) {
    for n <- Vector(recordedCount, recutCount - 1, recutCount + 1) do
      assertEquals(
        modelLength(withModel(testnet, n)),
        Left(
          ConfigProblem.GenesisCostModel(
            CostModelProblem.ParameterCount(CostModelLanguage.PlutusV4, n, recutCount)
          )
        ),
        s"$n parameters"
      )
    assertEquals(modelLength(withModel(testnet, recutCount)), Right(recutCount))
    for build <- Vector(ReferenceBuild.Release11_1, ReferenceBuild.Release11_2) do
      given ReferenceBuild = build
      assertEquals(modelLength(testnetRecorded), Right(recordedCount))
      assertEquals(
        modelLength(withModel(testnetRecorded, recutCount)),
        Left(
          ConfigProblem.GenesisCostModel(
            CostModelProblem.ParameterCount(CostModelLanguage.PlutusV4, recutCount, recordedCount)
          )
        )
      )
  }
