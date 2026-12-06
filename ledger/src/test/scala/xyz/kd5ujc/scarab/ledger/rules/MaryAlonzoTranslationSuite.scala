// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import io.circe.{Json, parser}
import java.nio.file.{Files, Path}
import munit.FunSuite
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.{
  ConfigProblem,
  CostModelLanguage,
  CostModelProblem,
  DecodeField,
  GenesisFieldError,
  GenesisFile,
  ProtocolParams,
  TestLedger
}
import xyz.kd5ujc.scarab.ledger.json.{NumberError, Scientific}
import xyz.kd5ujc.scarab.ledger.era.{
  GovStateParams,
  PParamsError,
  ShelleyGovStateReadError,
  StoredGovError
}
import xyz.kd5ujc.scarab.ledger.era.alonzo.AlonzoGenesis
import xyz.kd5ujc.scarab.ledger.state.{FuturePParams, Mary, NewEpochState}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The parameters of a Mary state entering Alonzo (`Translate.maryToAlonzo`): each record upgraded
  * with the Alonzo genesis's upgrade, the context of the translation (`upgradePParams`,
  * cardano-ledger f649f975 `Alonzo/Translation.hs:64-65`, `Alonzo/PParams.hs:599-633`).
  */
class MaryAlonzoTranslationSuite extends FunSuite:
  private given ReferenceBuild = ReferenceBuild.Default

  private def right[E, A](what: String)(e: Either[E, A]): A =
    e.fold(x => fail(s"$what: $x"), identity)

  private def json(path: String): Json =
    right(path)(parser.parse(Files.readString(Path.of(path))))

  /** The state's parameters, current, previous and future, all `p`. */
  private def mary(p: ProtocolParams): NewEpochState[Mary] =
    val nes = NativeRules.stateUnder[Mary](p, Vector.empty)
    val ls = nes.es.ls
    nes.copy(es =
      nes.es.copy(ls =
        ls.copy[Mary](utxo =
          ls.utxo.copy(gov =
            ls.utxo.gov.copy(futurePParams = FuturePParams.PotentialPParamsUpdate(Some(p)))
          )
        )
      )
    )

  private def records(nes: NewEpochState[xyz.kd5ujc.scarab.ledger.state.Alonzo]) =
    val gov = nes.es.ls.utxo.gov
    Vector(gov.curPParams, gov.prevPParams) ++ gov.futurePParams.nextParams

  // A public network (Preview starts in Alonzo, through the translations at its first slot): its
  // Mary parameters are those of the genesis
  // (`translatedFromGenesis`, the Alonzo genesis's fields already in the flat record, PlutusV1 its
  // only cost model), so the upgrade gives what the record holds, with the minimum UTxO value gone.
  Vector("mainnet", "preprod", "preview").foreach { network =>
    test(s"$network: entering Alonzo changes nothing of the genesis's parameters but the minimum") {
      val shelley = json(s"fixtures/$network/genesis/shelley-genesis.json")
      val alonzo = json(s"fixtures/$network/genesis/alonzo-genesis.json")
      val p = right("parameters")(ProtocolParams.translatedFromGenesis(shelley, alonzo, None))
        .copy(protocolMajor = 4)
      assertEquals(p.costModels.keySet, Set(0))
      val upgrade = right("upgrade")(AlonzoGenesis.upgrade(alonzo))
      val globals = NativeRules.globals(NativeRules.ledgerGlobals.copy(alonzo = upgrade))
      val translated = right("translation")(Translate.maryToAlonzo(globals, mary(p)))
      val expected = p.copy(minUTxOValue = 0)
      records(translated).foreach(q => assertEquals(q, expected))
      assertEquals(records(translated).size, 3)
    }
  }

  // `FromJSON AlonzoGenesis` (cardano-ledger f649f975 `Alonzo/Genesis.hs:222-242`) parses
  // `costModels` second but requires its PlutusV1 model last, after the other fields and
  // `extraConfig`: an empty model map is refused only when nothing before it is
  test("the Alonzo genesis's upgrade refuses in the order FromJSON AlonzoGenesis reads") {
    val mainnet = json("fixtures/mainnet/genesis/alonzo-genesis.json")
    // each field of `edit` replaces the genesis's whole (`deepMerge` would merge `costModels`)
    def refusal(edit: Json) =
      AlonzoGenesis
        .upgrade(
          mainnet.mapObject(o => edit.asObject.fold(o)(_.toIterable.foldLeft(o)(_.add.tupled(_))))
        )
        .left
        .map(_.problem)
    val noModels = Json.obj("costModels" -> Json.obj())
    assertEquals(
      refusal(noModels.deepMerge(Json.obj("maxValueSize" -> Json.fromInt(-1)))),
      Left(
        ConfigProblem.GenesisField(
          GenesisFile.Alonzo,
          Vector("maxValueSize"),
          GenesisFieldError.Number(NumberError.NotWord(32, Scientific(BigInt(-1), 0)))
        )
      )
    )
    assertEquals(
      refusal(noModels.deepMerge(Json.obj("extraConfig" -> Json.fromInt(1)))),
      Left(ConfigProblem.GenesisCostModel(CostModelProblem.NotObject(Json.fromInt(1))))
    )
    assertEquals(
      refusal(noModels),
      Left(
        ConfigProblem.GenesisCostModel(CostModelProblem.MissingLanguage(CostModelLanguage.PlutusV1))
      )
    )
  }

  test("a second language of a Mary record is gone in Alonzo: PlutusV1 is its only cost model") {
    val p = TestLedger.params(4)
    assertEquals(p.costModels.keySet, Set(0, 1))
    val translated =
      right("translation")(
        Translate.maryToAlonzo(NativeRules.globals(NativeRules.ledgerGlobals), mary(p))
      )
    records(translated).foreach { q =>
      assertEquals(q.costModels, Map(0 -> Vector[BigInt](1, 2, 3)))
      assertEquals(q, p.copy(minUTxOValue = 0, costModels = Map(0 -> Vector[BigInt](1, 2, 3))))
    }
  }

  test("Alonzo's fields are the genesis's, not those a Mary record holds") {
    val p = TestLedger
      .params(4)
      .copy(
        coinsPerUTxOWord = 1,
        priceMem = Rational(1, 2),
        priceSteps = Rational(1, 3),
        maxTxExUnits = xyz.kd5ujc.scarab.plutus.ExUnits(1, 2),
        maxBlockExUnits = xyz.kd5ujc.scarab.plutus.ExUnits(3, 4),
        maxValueSize = 1,
        collateralPercentage = 1,
        maxCollateralInputs = 1,
        costModels = Map(0 -> Vector[BigInt](9), 2 -> Vector[BigInt](8))
      )
    val translated =
      right("translation")(
        Translate.maryToAlonzo(NativeRules.globals(NativeRules.ledgerGlobals), mary(p))
      )
    // the context of the rule tests is the Alonzo fields of `TestLedger.params`
    val genesis = TestLedger.params(4)
    records(translated).foreach(q =>
      assertEquals(
        q,
        p.copy(
          minUTxOValue = 0,
          coinsPerUTxOWord = genesis.coinsPerUTxOWord,
          priceMem = genesis.priceMem,
          priceSteps = genesis.priceSteps,
          maxTxExUnits = genesis.maxTxExUnits,
          maxBlockExUnits = genesis.maxBlockExUnits,
          maxValueSize = genesis.maxValueSize,
          collateralPercentage = genesis.collateralPercentage,
          maxCollateralInputs = genesis.maxCollateralInputs,
          costModels = Map(0 -> Vector[BigInt](1, 2, 3))
        )
      )
    )
  }

  test("a Mary record outside Mary's types does not enter Alonzo, and says which record") {
    val good = TestLedger.params(4)
    val bad = good.copy(nOpt = 1 << 16)
    val nes = mary(good)
    val ls = nes.es.ls
    val damaged = nes.copy(es =
      nes.es.copy(ls =
        ls.copy[Mary](utxo = ls.utxo.copy(gov = ls.utxo.gov.copy(prevPParams = bad)))
      )
    )
    assertEquals(
      Translate.maryToAlonzo(NativeRules.globals(NativeRules.ledgerGlobals), damaged).map(_ => ()),
      Left(
        TickFailure.GovRecord(
          StoredGovError.ReadShelley(
            ShelleyGovStateReadError.Parameters(
              GovStateParams.Previous,
              PParamsError.OutOfRange(DecodeField.NOpt, BigInt(1 << 16))
            )
          )
        )
      )
    )
  }
