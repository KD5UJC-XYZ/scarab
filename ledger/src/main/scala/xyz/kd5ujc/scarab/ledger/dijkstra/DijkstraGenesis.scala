// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.dijkstra

import cats.syntax.all.*
import io.circe.{Json, JsonObject}
import xyz.kd5ujc.scarab.ledger.{
  ConfigError,
  ConfigProblem,
  CostModelLanguage,
  GenesisCostModels,
  GenesisFieldError,
  GenesisFile,
  GenesisSchema,
  ProtocolParams
}
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.json.{BoundedRatio, FromJson, JsonKind, NumberError}
import xyz.kd5ujc.scarab.plutus.ExUnits
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** The Dijkstra genesis (`DijkstraGenesis`, cardano-ledger 9df9f98c
  * `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Genesis.hs:32-35`): a newtype of the parameters
  * the translation from Conway introduces (`UpgradeDijkstraPParams`, `Dijkstra/PParams.hs:410-435`,
  * whose fields these are, in its order), which is the translation's context (`TranslationContext
  * DijkstraEra`, `Dijkstra/Translation.hs:51`). They are the values of the fields Dijkstra adds to
  * the parameters ([[ProtocolParams]], from `maxRefScriptSizePerBlock`) and the PlutusV4 cost
  * model.
  *
  * @param maxPledgeLeverage
  *   `MaxPledgeLeverage`, a `NonNegativeInterval` or none (`Core/PParams.hs:369-373`).
  * @param perasBootstrapRound
  *   a `Word32` or none.
  */
final case class DijkstraGenesis(
    maxRefScriptSizePerBlock: BigInt,
    maxRefScriptSizePerTx: BigInt,
    refScriptCostStride: BigInt,
    refScriptCostMultiplier: Rational,
    maxPledgeLeverage: Option[Rational],
    minPoolMargin: Rational,
    plutusV4CostModel: Vector[Long],
    leiosAnnouncementPeriodLength: BigInt,
    leiosVotePeriodLength: BigInt,
    leiosDiffusionPeriodLength: BigInt,
    leiosCommitteeSize: BigInt,
    leiosQuorumStakeThreshold: Rational,
    maxEndorserBlockReferencesSize: BigInt,
    maxEndorserBlockTxsSize: BigInt,
    maxEndorserBlockExUnits: ExUnits,
    maxRefScriptSizePerEndorserBlock: BigInt,
    perasMinCandidateBlockAge: BigInt,
    perasHealingFactor: Rational,
    perasCertBoost: BigInt,
    perasTargetCommitteeSize: BigInt,
    perasBootstrapRound: Option[BigInt],
    perasQuorumThresholdSafetyMargin: Rational,
    refInputsCostPerMultiAssetByte: BigInt,
    refInputsCostPerDatumByte: BigInt
):

  /** `upgradeDijkstraPParams` (`PParams.hs:593-665`, cardano-ledger 9df9f98c) of Conway's
    * parameters: every Conway field kept, the PlutusV4 model laid over the cost models
    * (`hkdAlignWith` of both present, `updateCostModels`), and each field Dijkstra adds the genesis
    * value. The flat parameters keep the old name of `refInputsCostPerMultiAssetByte`,
    * `refInputsCostPerMultiAssetPolicy`, which the state codecs name it by.
    */
  def upgrade(p: ProtocolParams): ProtocolParams =
    p.copy(
      costModels =
        p.costModels.updated(CostModelLanguage.PlutusV4.tag, plutusV4CostModel.map(BigInt(_))),
      maxRefScriptSizePerBlock = maxRefScriptSizePerBlock,
      maxRefScriptSizePerTx = maxRefScriptSizePerTx,
      refScriptCostStride = refScriptCostStride,
      refScriptCostMultiplier = refScriptCostMultiplier,
      maxPledgeLeverage = maxPledgeLeverage,
      minPoolMargin = minPoolMargin,
      leiosAnnouncementPeriodLength = leiosAnnouncementPeriodLength,
      leiosVotePeriodLength = leiosVotePeriodLength,
      leiosDiffusionPeriodLength = leiosDiffusionPeriodLength,
      leiosCommitteeSize = leiosCommitteeSize,
      leiosQuorumStakeThreshold = leiosQuorumStakeThreshold,
      maxEndorserBlockReferencesSize = maxEndorserBlockReferencesSize,
      maxEndorserBlockTxsSize = maxEndorserBlockTxsSize,
      maxEndorserBlockExUnits = maxEndorserBlockExUnits,
      maxRefScriptSizePerEndorserBlock = maxRefScriptSizePerEndorserBlock,
      perasMinCandidateBlockAge = perasMinCandidateBlockAge,
      perasHealingFactor = perasHealingFactor,
      perasCertBoost = perasCertBoost,
      perasTargetCommitteeSize = perasTargetCommitteeSize,
      perasBootstrapRound = perasBootstrapRound,
      perasQuorumThresholdSafetyMargin = perasQuorumThresholdSafetyMargin,
      refInputsCostPerMultiAssetPolicy = refInputsCostPerMultiAssetByte,
      refInputsCostPerDatumByte = refInputsCostPerDatumByte
    )

object DijkstraGenesis:
  /** The Leios node's genesis when no Dijkstra file is configured (cardano-node 2d43d1c5
    * `Cardano/Node/Protocol/Dijkstra.hs:47-106`). Its built-in cost model is the literal
    * `plutusV4ExampleValues` of that build. It differs from the model shipped in the testnet file.
    */
  lazy val emptyLeios: DijkstraGenesis =
    // format: off
    val costModel = Vector[Long](
      205665, 812, 1, 1, 1000, 571, 0, 1, 1000, 24177, 4, 1, 1000, 32, 117366, 10475, 4, 23000,
      100, 23000, 100, 23000, 100, 23000, 100, 23000, 100, 23000, 100, 100, 100, 23000, 100,
      19537, 32, 175354, 32, 46417, 4, 221973, 511, 0, 1, 89141, 32, 497525, 14068, 4, 2,
      196500, 453240, 220, 0, 1, 1, 1000, 28662, 4, 2, 245000, 216773, 62, 1, 1060367, 12586, 1,
      208512, 421, 1, 187000, 1000, 52998, 1, 80436, 32, 43249, 32, 1000, 32, 80556, 1, 57667,
      4, 1000, 10, 197145, 156, 1, 197145, 156, 1, 204924, 473, 1, 208896, 511, 1, 52467, 32,
      64832, 32, 65493, 32, 22558, 32, 16563, 32, 76511, 32, 196500, 453240, 220, 0, 1, 1,
      69522, 11687, 0, 1, 60091, 32, 196500, 453240, 220, 0, 1, 1, 196500, 453240, 220, 0, 1, 1,
      1159724, 392670, 0, 2, 806990, 30482, 4, 1927926, 82523, 4, 265318, 0, 4, 0, 85931, 32,
      205665, 812, 1, 1, 41182, 32, 212342, 32, 31220, 32, 32696, 32, 43357, 32, 32247, 32,
      38314, 32, 35190005, 10, 57996947, 18975, 10, 39121781, 32260, 10, 23000, 100, 23000, 100,
      832808, 18, 3209094, 6, 331451, 1, 65990684, 23097, 18, 114242, 18, 94393407, 87060, 18,
      16420089, 18, 2145798, 36, 3795345, 12, 889023, 1, 204237282, 23271, 36, 129165, 36,
      189977790, 85902, 36, 33012864, 36, 388443360, 1, 401885761, 72, 2331379, 72, 1927926,
      82523, 4, 117366, 10475, 4, 1292075, 24469, 74, 0, 1, 936157, 49601, 237, 0, 1
    )
    // format: on
    DijkstraGenesis(
      maxRefScriptSizePerBlock = 1048576,
      maxRefScriptSizePerTx = 204800,
      refScriptCostStride = 25600,
      refScriptCostMultiplier = Rational(6, 5),
      maxPledgeLeverage = None,
      minPoolMargin = Rational(0, 1),
      plutusV4CostModel = costModel,
      leiosAnnouncementPeriodLength = 1000,
      leiosVotePeriodLength = 1000,
      leiosDiffusionPeriodLength = 1000,
      leiosCommitteeSize = 1,
      leiosQuorumStakeThreshold = Rational(0, 1),
      maxEndorserBlockReferencesSize = 0,
      maxEndorserBlockTxsSize = 0,
      maxEndorserBlockExUnits = ExUnits.zero,
      maxRefScriptSizePerEndorserBlock = 0,
      perasMinCandidateBlockAge = 0,
      perasHealingFactor = Rational(1, 2),
      perasCertBoost = 0,
      perasTargetCommitteeSize = 1,
      perasBootstrapRound = None,
      perasQuorumThresholdSafetyMargin = Rational(0, 1),
      refInputsCostPerMultiAssetByte = 0,
      refInputsCostPerDatumByte = 0
    )

  /** `FromJSON (UpgradeDijkstraPParams Identity era)` (`PParams.hs:442-468`) over the whole file,
    * as `readGenesisAny` decodes it (cardano-node b004fe0c `Protocol/Shelley.hs:120-140`): an
    * object, its fields read in this order, a key it does not know ignored. Every field is `.:`
    * except the maximum pledge leverage, `.:? .!= MaxPledgeLeverage SNothing`, absent or null being
    * none; the Peras bootstrap round is required and may be null.
    */
  def read(json: Json)(using ReferenceBuild): Either[ConfigError, DijkstraGenesis] =
    for
      o <- json.asObject.toRight(kind(Vector.empty, JsonKind.Object, json))
      blockScripts <- req(o, "maxRefScriptSizePerBlock")(FromJson.word(32))
      txScripts <- req(o, "maxRefScriptSizePerTx")(FromJson.word(32))
      // `NonZero Word32` (`BaseTypes/NonZero.hs:108-109`, cardano-ledger 9df9f98c)
      stride <- req(o, "refScriptCostStride")(j =>
        FromJson.word(32)(j).flatMap(v => Either.cond(v != 0, v, NumberError.Zero))
      )
      multiplier <- req(o, "refScriptCostMultiplier")(BoundedRatio.Positive.fromJson)
      leverage <- o("maxPledgeLeverage")
        .filterNot(_.isNull)
        .traverse(number("maxPledgeLeverage", _)(BoundedRatio.NonNegative.fromJson))
      margin <- req(o, "minPoolMargin")(BoundedRatio.Unit.fromJson)
      v4 <- costModel(o, "plutusV4CostModel")
      // `Milliseconds32` is a `Word32` (`BaseTypes.hs:706-708`, cardano-ledger 9df9f98c)
      announcement <- req(o, "leiosAnnouncementPeriodLength")(FromJson.word(32))
      vote <- req(o, "leiosVotePeriodLength")(FromJson.word(32))
      diffusion <- req(o, "leiosDiffusionPeriodLength")(FromJson.word(32))
      committee <- req(o, "leiosCommitteeSize")(FromJson.word(16))
      quorum <- req(o, "leiosQuorumStakeThreshold")(BoundedRatio.Unit.fromJson)
      references <- req(o, "maxEndorserBlockReferencesSize")(FromJson.word(32))
      ebTxs <- req(o, "maxEndorserBlockTxsSize")(FromJson.word(32))
      ebUnits <- exUnits(o, "maxEndorserBlockExecutionUnits")
      ebScripts <- req(o, "maxRefScriptSizePerEndorserBlock")(FromJson.word(32))
      // `SlotInterval` is a `Word32` (cardano-base c1e1ed8d `Cardano/Slotting/Slot.hs:56-61`)
      candidateAge <- req(o, "perasMinCandidateBlockAge")(FromJson.word(32))
      healing <- req(o, "perasHealingFactor")(BoundedRatio.Positive.fromJson)
      boost <- req(o, "perasCertBoost")(FromJson.word(16))
      perasCommittee <- req(o, "perasTargetCommitteeSize")(FromJson.word(16))
      // `StrictMaybe Word32` under `.:`: present, null being none
      bootstrap <- present(o, "perasBootstrapRound").flatMap(j =>
        Option.unless(j.isNull)(j).traverse(number("perasBootstrapRound", _)(FromJson.word(32)))
      )
      margin2 <- req(o, "perasQuorumThresholdSafetyMargin")(BoundedRatio.Unit.fromJson)
      perMultiAssetByte <- refInputsCostPerMultiAsset(o)
      // `CoinPerByte` is a compact coin, a `Word64` (`Coin.hs:147-150, 220-222`, cardano-ledger
      // 9df9f98c)
      perDatumByte <- req(o, "refInputsCostPerDatumByte")(perByte)
    yield DijkstraGenesis(
      blockScripts,
      txScripts,
      stride,
      multiplier,
      leverage,
      margin,
      v4,
      announcement,
      vote,
      diffusion,
      committee,
      quorum,
      references,
      ebTxs,
      ebUnits,
      ebScripts,
      candidateAge,
      healing,
      boost,
      perasCommittee,
      bootstrap,
      margin2,
      perMultiAssetByte,
      perDatumByte
    )

  /** The fee per byte of the multi-assets of the reference inputs, as the build reads it. The Leios
    * build reads it as a `CoinPerByte` under its name `refInputsCostPerMultiAssetByte` alone (`o .:
    * "refInputsCostPerMultiAssetByte"`, `Dijkstra/PParams.hs:467`, cardano-ledger cf400247 and
    * fa5547e6): the old name `refInputsCostPerMultiAssetPolicy`, which the compat branch's 2db03976
    * still read when the new one failed (`:468-470` there), is not read. The 11.1 and 11.2 builds
    * read the old name as a `Coin`, an `Integer` (`Coin.hs:93-103`, cardano-ledger 9df9f98c;
    * `Dijkstra/PParams.hs:466` at 29a7d656), as Scarab read it before.
    */
  private def refInputsCostPerMultiAsset(o: JsonObject)(using
      build: ReferenceBuild
  ): Either[ConfigError, BigInt] =
    build match
      case ReferenceBuild.Leios | ReferenceBuild.Release12_0 =>
        req(o, "refInputsCostPerMultiAssetByte")(perByte)
      case ReferenceBuild.Release11_1 | ReferenceBuild.Release11_2 =>
        req(o, "refInputsCostPerMultiAssetPolicy")(FromJson.integer)

  // `FromJSON CoinPerByte`, the `Word64` of its compact coin.
  private def perByte(json: Json): Either[NumberError, BigInt] =
    FromJson.word64(json).map(_.toBigInt)

  private def fieldError(path: Vector[String], cause: GenesisFieldError): ConfigError =
    ConfigError(ConfigProblem.GenesisField(GenesisFile.Dijkstra, path, cause))

  private def kind(path: Vector[String], expected: JsonKind, json: Json): ConfigError =
    fieldError(path, GenesisFieldError.Kind(expected, JsonKind.of(json)))

  /** `.:`: the key's value, an absent key refused. */
  private def present(o: JsonObject, name: String): Either[ConfigError, Json] =
    o(name).toRight(fieldError(Vector(name), GenesisFieldError.Missing))

  private def number[A](name: String, json: Json)(
      read: Json => Either[NumberError, A]
  ): Either[ConfigError, A] =
    read(json).leftMap(e => fieldError(Vector(name), GenesisFieldError.Number(e)))

  private def req[A](o: JsonObject, name: String)(
      read: Json => Either[NumberError, A]
  ): Either[ConfigError, A] =
    present(o, name).flatMap(number(name, _)(read))

  /** `parseCostModelAsArray False PlutusV4 =<< o .: name` (`CostModels.hs:188-192`, cardano-ledger
    * 9df9f98c): an array of `Int64` of exactly the build's initial number of PlutusV4 parameters
    * ([[GenesisCostModels.plutusV4InitialCount]]).
    */
  private def costModel(o: JsonObject, name: String)(using
      ReferenceBuild
  ): Either[ConfigError, Vector[Long]] =
    for
      json <- present(o, name)
      _ <- json.asArray.toRight(kind(Vector(name), JsonKind.Array, json))
      values <- GenesisCostModels
        .plutusV4(json)
        .leftMap(p => ConfigError(ConfigProblem.GenesisCostModel(p)))
    yield values

  /** `FromJSON OrdExUnits`, a newtype of `FromJSON ExUnits` (`Plutus/ExUnits.hs:120-130, 162-164`,
    * cardano-ledger 9df9f98c): an object, each unit under either of its names, within `Word64`.
    */
  private def exUnits(o: JsonObject, name: String)(using
      ReferenceBuild
  ): Either[ConfigError, ExUnits] =
    for
      json <- present(o, name)
      _ <- json.asObject.toRight(kind(Vector(name), JsonKind.Object, json))
      units = Json.fromJsonObject(o).hcursor.downField(name)
      memory <- GenesisSchema.unit(GenesisFile.Dijkstra)(
        units,
        Vector(name),
        "memory",
        "exUnitsMem"
      )
      steps <- GenesisSchema.unit(GenesisFile.Dijkstra)(
        units,
        Vector(name),
        "steps",
        "exUnitsSteps"
      )
    yield ExUnits(memory, steps)
