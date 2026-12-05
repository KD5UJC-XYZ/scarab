// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.alonzo

import cats.syntax.all.*
import io.circe.{ACursor, Json}
import xyz.kd5ujc.scarab.ledger.{
  ConfigError,
  ConfigProblem,
  GenesisCostModels,
  GenesisFieldError,
  GenesisFile,
  GenesisSchema,
  Unsigned
}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.{W16, W32}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.json.{BoundedRatio, FromJson, NumberError, Scientific}
import xyz.kd5ujc.scarab.ledger.state.Coin
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Alonzo genesis as the context of the translation into Alonzo (`type instance
  * TranslationContext AlonzoEra = AlonzoGenesis`, `Alonzo/Translation.hs:49`, cardano-ledger
  * f649f975): its upgrade of the parameters (`unAlonzoGenesisWrapper :: UpgradeAlonzoPParams
  * Identity`, `Alonzo/Genesis.hs:82-85`), which the translation of the parameters runs
  * (`translateEra (AlonzoGenesisWrapper upgradeArgs _) = pure . upgradePParams upgradeArgs`,
  * `Alonzo/Translation.hs:64-65`). Its `extraConfig` is not part of it: the cost models it injects
  * are the start of a chain in Alonzo's ([[xyz.kd5ujc.scarab.ledger.rules.GenesisStart]]).
  */
object AlonzoGenesis:
  /** The upgrade of `FromJSON AlonzoGenesis` (`Alonzo/Genesis.hs:222-242`, cardano-ledger
    * f649f975), its fields in the instance's order, each with the `FromJSON` instance of its type
    * and the reader of the genesis check ([[GenesisSchema]]), so a file the check accepts is read
    * and a refusal is the check's: the cost per UTxO word a `CoinPerWord`, a `Coin`, so an
    * `Integer` (`Alonzo/PParams.hs:401-403`); the PlutusV1 cost model of `costModels`
    * ([[GenesisCostModels.alonzo]]); the prices and the units of `FromJSON Prices` and `FromJSON
    * ExUnits` (`Plutus/ExUnits.hs:118-128, 176-181`); the largest value a `Word32`, and the
    * collateral's percentage and inputs `Word16` s.
    */
  def upgrade(alonzo: Json)(using
      ReferenceBuild
  ): Either[ConfigError, UpgradeAlonzoPParams[Identity]] =
    val a = alonzo.hcursor
    def number[A](read: Json => Either[NumberError, A])(name: String) =
      GenesisSchema.numberAt(GenesisFile.Alonzo, read)(a.downField(name), Vector(name))
    for
      perWord <- number(FromJson.integer)("lovelacePerUTxOWord")
      costModels <- GenesisCostModels
        .alonzo(alonzo)
        .leftMap(e => ConfigError(ConfigProblem.GenesisCostModel(e)))
      // `prSteps` before `prMem`, as `FromJSON Prices` reads them (`Plutus/ExUnits.hs:179-180`,
      // cardano-ledger f649f975)
      priceSteps <- price(a, "priceSteps", "prSteps")
      priceMem <- price(a, "priceMemory", "prMem")
      maxTxExUnits <- exUnits(a, "maxTxExUnits")
      maxBlockExUnits <- exUnits(a, "maxBlockExUnits")
      maxValSize <- number(unsigned[W32](32))("maxValueSize")
      collateralPercentage <- number(unsigned[W16](16))("collateralPercentage")
      maxCollateralInputs <- number(unsigned[W16](16))("maxCollateralInputs")
    yield UpgradeAlonzoPParams[Identity](
      CoinPerWord(Coin(perWord)),
      CostModel.mkCostModel[Language.PlutusV1](costModels.plutusV1),
      Prices(priceMem, priceSteps),
      maxTxExUnits,
      maxBlockExUnits,
      maxValSize,
      collateralPercentage,
      maxCollateralInputs
    )

  /** A price of `FromJSON Prices` (`Plutus/ExUnits.hs:176-181`, cardano-ledger f649f975) under the
    * genesis's `executionPrices`: `o .: first <|> o .: second`, a `NonNegativeInterval`, read as a
    * bounded ratio as a decimal or as its object form.
    */
  private[ledger] def price(alonzo: ACursor, first: String, second: String)(using
      ReferenceBuild
  ): Either[ConfigError, NonNegativeInterval] =
    val prices = alonzo.downField("executionPrices")
    def one(name: String) =
      GenesisSchema.numberAt(GenesisFile.Alonzo, nonNegative)(
        prices.downField(name),
        Vector("executionPrices", name)
      )
    one(first).orElse(one(second))

  /** `FromJSON NonNegativeInterval`: the bounded ratio ([[BoundedRatio.NonNegative]]) as the
    * interval, whose bounds are the same.
    */
  private def nonNegative(
      json: Json
  )(using ReferenceBuild): Either[NumberError, NonNegativeInterval] =
    BoundedRatio.NonNegative
      .fromJson(json)
      .flatMap(r => NonNegativeInterval.boundRational(r).toRight(NumberError.OutsideOfBounds(r)))

  /** `FromJSON ExUnits` (`Plutus/ExUnits.hs:118-128`, cardano-ledger f649f975) of the object at
    * `name`: its memory and steps, each a `Natural` within `Word64` ([[GenesisSchema.unit]]).
    */
  private def exUnits(alonzo: ACursor, name: String)(using
      ReferenceBuild
  ): Either[ConfigError, ExUnits] =
    def unit(first: String, second: String) =
      GenesisSchema.unit(GenesisFile.Alonzo)(alonzo.downField(name), Vector(name), first, second)
    for
      mem <- unit("memory", "exUnitsMem")
      steps <- unit("steps", "exUnitsSteps")
      units <- ExUnits
        .from(xyz.kd5ujc.scarab.plutus.ExUnits(mem, steps))
        .toRight(
          ConfigError(
            ConfigProblem.GenesisField(
              GenesisFile.Alonzo,
              Vector(name),
              GenesisFieldError.Number(NumberError.NotNatural(Scientific(mem.min(steps), 0)))
            )
          )
        )
    yield units

  /** `FromJSON Word16` or `FromJSON Word32` ([[FromJson.word]]) as the word of its width. */
  private def unsigned[W <: Unsigned.Width](bits: Int)(json: Json)(using
      b: Unsigned.Bound[W]
  ): Either[NumberError, Unsigned[W]] =
    FromJson
      .word(bits)(json)
      .flatMap(n => Unsigned.from[W](n).toRight(NumberError.NotWord(bits, Scientific(n, 0))))
