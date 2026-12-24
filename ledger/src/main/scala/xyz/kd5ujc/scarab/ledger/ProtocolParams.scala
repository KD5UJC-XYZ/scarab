// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger

import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.plutus.ExUnits
import cats.syntax.all.*
import xyz.kd5ujc.scarab.ledger.json.BoundedRatio
import io.circe.{ACursor, Decoder, Json}
import xyz.kd5ujc.scarab.codec.Node
import xyz.kd5ujc.scarab.crypto.pq.PqCrypto
import xyz.kd5ujc.scarab.ledger.ConfigError
import xyz.kd5ujc.scarab.ledger.Nonce
import xyz.kd5ujc.scarab.ledger.state.{EraTag, ShelleyBasedEra}
import xyz.kd5ujc.scarab.protocol.ReferenceBuild

/** Conway pool (SPO) voting thresholds, in the order of the protocol-parameter encoding. */
final case class PoolVotingThresholds(
    motionNoConfidence: Rational,
    committeeNormal: Rational,
    committeeNoConfidence: Rational,
    hardForkInitiation: Rational,
    securityGroup: Rational
):
  def toVector: Vector[Rational] =
    Vector(
      motionNoConfidence,
      committeeNormal,
      committeeNoConfidence,
      hardForkInitiation,
      securityGroup
    )

object PoolVotingThresholds:
  val zero: PoolVotingThresholds =
    PoolVotingThresholds(Rational.zero, Rational.zero, Rational.zero, Rational.zero, Rational.zero)
  def fromVector(xs: Vector[Rational]): Either[LedgerDecodeError, PoolVotingThresholds] =
    xs match
      case Vector(a, b, c, d, e) => Right(PoolVotingThresholds(a, b, c, d, e))
      case _ => Left(LedgerDecodeError.ArrayLength(DecodeField.PoolVotingThresholds, 5, xs.size))

/** Conway DRep voting thresholds, in the order of the protocol-parameter encoding. */
final case class DRepVotingThresholds(
    motionNoConfidence: Rational,
    committeeNormal: Rational,
    committeeNoConfidence: Rational,
    updateToConstitution: Rational,
    hardForkInitiation: Rational,
    ppNetworkGroup: Rational,
    ppEconomicGroup: Rational,
    ppTechnicalGroup: Rational,
    ppGovGroup: Rational,
    treasuryWithdrawal: Rational
):
  def toVector: Vector[Rational] = Vector(
    motionNoConfidence,
    committeeNormal,
    committeeNoConfidence,
    updateToConstitution,
    hardForkInitiation,
    ppNetworkGroup,
    ppEconomicGroup,
    ppTechnicalGroup,
    ppGovGroup,
    treasuryWithdrawal
  )

object DRepVotingThresholds:
  val zero: DRepVotingThresholds =
    DRepVotingThresholds(
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero,
      Rational.zero
    )
  def fromVector(xs: Vector[Rational]): Either[LedgerDecodeError, DRepVotingThresholds] =
    xs match
      case Vector(a, b, c, d, e, f, g, h, i, j) =>
        Right(DRepVotingThresholds(a, b, c, d, e, f, g, h, i, j))
      case _ => Left(LedgerDecodeError.ArrayLength(DecodeField.DRepVotingThresholds, 10, xs.size))

/** The protocol parameters the implemented ledger rules consult, for every era. Fields an era does
  * not have keep their genesis or zero value and are not consulted.
  * @param d
  *   Decentralisation parameter; removed in Babbage, where it is effectively 0.
  * @param minUTxOValue
  *   Shelley..Mary minimum lovelace per output.
  * @param coinsPerUTxOWord
  *   Alonzo minimum lovelace per 8-byte word of output.
  * @param costModels
  *   Cost model values by language tag (0 = PlutusV1), in the canonical parameter order.
  * @param maxRefScriptSizePerBlock
  *   The first of the fields Dijkstra adds (`DijkstraPParams`, cardano-ledger 9df9f98c
  *   `eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:228-299`), in the order of the
  *   record and of their update keys 34 to 56. Before Dijkstra they are zero or none.
  * @param maxPledgeLeverage
  *   `MaxPledgeLeverage`, a `NonNegativeInterval` or none (`Core/PParams.hs:369-373`).
  * @param perasBootstrapRound
  *   a `Word32` or none.
  */
final case class ProtocolParams(
    minFeeA: BigInt,
    minFeeB: BigInt,
    maxTxSize: BigInt,
    maxBlockBodySize: BigInt,
    maxValueSize: BigInt,
    coinsPerUTxOByte: BigInt,
    keyDeposit: BigInt,
    poolDeposit: BigInt,
    eMax: BigInt,
    nOpt: BigInt,
    a0: Rational,
    rho: Rational,
    tau: Rational,
    minPoolCost: BigInt,
    protocolMajor: BigInt,
    drepDeposit: BigInt,
    drepActivity: BigInt,
    govActionDeposit: BigInt,
    govActionLifetime: BigInt,
    minFeeRefScriptCostPerByte: Rational,
    protocolMinor: BigInt = 0,
    maxBlockHeaderSize: BigInt = 1100,
    d: Rational = Rational.zero,
    extraEntropy: Nonce = Nonce.Neutral,
    minUTxOValue: BigInt = 0,
    coinsPerUTxOWord: BigInt = 0,
    priceMem: Rational = Rational.zero,
    priceSteps: Rational = Rational.zero,
    maxTxExUnits: ExUnits = ExUnits.zero,
    maxBlockExUnits: ExUnits = ExUnits.zero,
    collateralPercentage: BigInt = 0,
    maxCollateralInputs: BigInt = 0,
    costModels: Map[Int, Vector[BigInt]] = Map.empty,
    poolVotingThresholds: PoolVotingThresholds = PoolVotingThresholds.zero,
    drepVotingThresholds: DRepVotingThresholds = DRepVotingThresholds.zero,
    committeeMinSize: BigInt = 0,
    committeeMaxTermLength: BigInt = 0,
    maxRefScriptSizePerBlock: BigInt = 0,
    maxRefScriptSizePerTx: BigInt = 0,
    refScriptCostStride: BigInt = 0,
    refScriptCostMultiplier: Rational = Rational.zero,
    maxPledgeLeverage: Option[Rational] = None,
    minPoolMargin: Rational = Rational.zero,
    leiosAnnouncementPeriodLength: BigInt = 0,
    leiosVotePeriodLength: BigInt = 0,
    leiosDiffusionPeriodLength: BigInt = 0,
    leiosCommitteeSize: BigInt = 0,
    leiosQuorumStakeThreshold: Rational = Rational.zero,
    maxEndorserBlockReferencesSize: BigInt = 0,
    maxEndorserBlockTxsSize: BigInt = 0,
    maxEndorserBlockExUnits: ExUnits = ExUnits.zero,
    maxRefScriptSizePerEndorserBlock: BigInt = 0,
    perasMinCandidateBlockAge: BigInt = 0,
    perasHealingFactor: Rational = Rational.zero,
    perasCertBoost: BigInt = 0,
    perasTargetCommitteeSize: BigInt = 0,
    perasBootstrapRound: Option[BigInt] = None,
    perasQuorumThresholdSafetyMargin: Rational = Rational.zero,
    refInputsCostPerMultiAssetPolicy: BigInt = 0,
    refInputsCostPerDatumByte: BigInt = 0
):
  /** `ppDG` of the era: the parameter through Alonzo (`Alonzo/PParams.hs:338`), zero from Babbage
    * (`Babbage/PParams.hs:198`, cardano-ledger f649f975), whatever the protocol version.
    */
  def effectiveD[E <: EraTag](using era: ShelleyBasedEra[E]): Rational = era match
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo =>
      d
    case ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra =>
      Rational.zero

  def version: (BigInt, BigInt) = (protocolMajor, protocolMinor)

  /** `hardforkAlonzoValidatePoolAccountAddressNetID` (`pvMajor pv > 4`, so from Alonzo): only then
    * does a pool registration need the network of its reward account to be the node's. Shelley,
    * Allegra and Mary accept any network (`Cardano.Ledger.Shelley.Era`, `Shelley/Era.hs:246-251`
    * (cardano-ledger f649f975); used in `Shelley/Rules/Pool.hs:231`). Mainnet carries such a
    * registration at slot 4,495,760.
    */
  def validatesPoolRewardAccountNetwork: Boolean = protocolMajor > 4

  /** `Shelley/SoftForks.hs:14` (f649f975): `pv > ProtVer 4 0`, including Mary 4.1. */
  def restrictsPoolMetadataHash: Boolean = protocolMajor > 4 ||
    (protocolMajor == 4 && protocolMinor > 0)

object ProtocolParams:
  /** What a field an era does not have reads as: zero, the neutral nonce, no cost models. The
    * Haskell state codec reads an era's `PParams` over it (`Params.empty`).
    */
  val empty: ProtocolParams = ProtocolParams(
    minFeeA = 0,
    minFeeB = 0,
    maxTxSize = 0,
    maxBlockBodySize = 0,
    maxValueSize = 0,
    coinsPerUTxOByte = 0,
    keyDeposit = 0,
    poolDeposit = 0,
    eMax = 0,
    nOpt = 0,
    a0 = Rational.zero,
    rho = Rational.zero,
    tau = Rational.zero,
    minPoolCost = 0,
    protocolMajor = 0,
    drepDeposit = 0,
    drepActivity = 0,
    govActionDeposit = 0,
    govActionLifetime = 0,
    minFeeRefScriptCostPerByte = Rational.zero
  )

  /** The parameters `changed` has over `base`, laid over `full`: field by field, the value of
    * `changed` where it differs from `base`, else the one of `full`. The Haskell `PParams` of an
    * era has only the fields of that era, and the parameters read from a snapshot have the others
    * at zero; `full` is the node's whole set (the later eras' fields come from their genesis
    * files), `base` the same parameters as the snapshot has them, and `changed` an update of `base`
    * (the future parameters), which is thereby an update of `full`.
    */
  def overlay(full: ProtocolParams, base: ProtocolParams, changed: ProtocolParams): ProtocolParams =
    val m = summon[scala.deriving.Mirror.ProductOf[ProtocolParams]]
    val (f, b, c) = (
      Tuple.fromProduct(full).toArray,
      Tuple.fromProduct(base).toArray,
      Tuple.fromProduct(changed).toArray
    )
    m.fromProduct(
      Tuple.fromArray(Array.tabulate[Object](f.length)(i => if c(i) != b(i) then c(i) else f(i)))
    )

  /** Initial parameters from the Shelley, Alonzo and (when the chain starts in Conway) Conway
    * genesis files, with the Alonzo genesis `extraConfig.costModels` merged in.
    */
  def fromGenesis(
      shelley: Json,
      alonzo: Json,
      conway: Option[Json]
  )(using ReferenceBuild): Either[ConfigError, ProtocolParams] =
    genesis(shelley, alonzo, conway, injected = true)

  /** [[fromGenesis]] without the Alonzo genesis `extraConfig.costModels`: the parameters the era
    * translations make, whose cost models are the Alonzo genesis `costModels` and the Conway
    * genesis PlutusV3 model only (`upgradePParams`). The others are the injection's
    * ([[injectedCostModels]]).
    */
  def translatedFromGenesis(
      shelley: Json,
      alonzo: Json,
      conway: Option[Json]
  )(using ReferenceBuild): Either[ConfigError, ProtocolParams] =
    genesis(shelley, alonzo, conway, injected = false)

  /** The cost models the Alonzo genesis injects (`aecCostModels` of its `extraConfig`, which
    * `alonzoInjectCostModels` lays over the current parameters' models, cardano-ledger f649f975
    * `Alonzo/Transition.hs:47-66`), by language index. On a network of Dingo's post-quantum
    * prototype they are laid over the top-level PlutusV2 model
    * ([[GenesisCostModels.dingoPlutusV2]], a Deviation read on this branch only), which the start
    * then injects with them; elsewhere they are the reference's alone.
    */
  def injectedCostModels(alonzo: Json, network: PqCrypto)(using
      ReferenceBuild
  ): Either[ConfigError, Map[Int, Vector[BigInt]]] =
    (for
      models <- GenesisCostModels.alonzo(alonzo)
      dingo <- GenesisCostModels.dingoPlutusV2(alonzo, network)
    yield dingo.updated(models.extra.getOrElse(GenesisCostModels.Models.empty)).flatten)
      .leftMap(genesisCostModel)

  private def genesis(
      shelley: Json,
      alonzo: Json,
      conway: Option[Json],
      injected: Boolean
  )(using ReferenceBuild): Either[ConfigError, ProtocolParams] =
    val s = shelley.hcursor.downField("protocolParams")
    val a = alonzo.hcursor
    // Each number with the `FromJSON` instance of its reference type, the instance the check reads
    // it with ([[GenesisSchema.numberAt]]), so a file the check accepts is read and a refusal is the
    // check's (#1552). The types, the same at cardano-ledger f649f975, 29a7d656 and 9df9f98c:
    // `ShelleyPParams` (`Shelley/PParams.hs:99-131`, f649f975), `minFeeA` a `CoinPerByte` and the
    // fees, deposits and minimums `CompactForm Coin`, all `Word64` (`Coin.hs:150, 220-222`), the
    // sizes `Word32` and `Word16`, `eMax` an `EpochInterval` (`Word32`) and the version a `ProtVer`
    // (`BaseTypes.hs:211, 231-236`); `AlonzoGenesis` (`Alonzo/Genesis.hs:118-128`, f649f975),
    // `lovelacePerUTxOWord` a `CoinPerWord`, a `Coin`, so an `Integer` (`Alonzo/PParams.hs:401-403`,
    // `Coin.hs:93-103`)
    def shelleyNumber[A](read: Json => Either[json.NumberError, A])(path: String*) =
      GenesisSchema.numberAt(GenesisFile.Shelley, read)(
        path.foldLeft(s)(_.downField(_)),
        "protocolParams" +: path.toVector
      )
    def alonzoNumber[A](read: Json => Either[json.NumberError, A])(name: String) =
      GenesisSchema.numberAt(GenesisFile.Alonzo, read)(a.downField(name), Vector(name))
    // `.:? "minUTxOValue" .!= mempty` and `.:? "minPoolCost" .!= mempty` (Shelley/Genesis.hs:423-424,
    // cardano-ledger f649f975)
    def optionalShelleyWord64(name: String) =
      GenesisSchema
        .optionalNumberAt(GenesisFile.Shelley, json.FromJson.word64, state.Word64.fromUnsigned(0))(
          s.downField(name),
          Vector("protocolParams", name)
        )
        .map(_.toBigInt)
    def word64(read: Either[ConfigError, state.Word64]) = read.map(_.toBigInt)
    // The ratios, units and prices with the instances the reference reads them with
    // ([[GenesisSchema]]): a bounded ratio as a decimal or as its object form, a unit and a price
    // under either name of `<|>` (cardano-ledger f649f975 Plutus/ExUnits.hs:118-128, 176-181).
    def shelleyRatio(name: String, interval: BoundedRatio) =
      GenesisSchema.ratio(GenesisFile.Shelley, interval)(
        s.downField(name),
        Vector("protocolParams", name)
      )
    def price(first: String, second: String) =
      era.alonzo.AlonzoGenesis.price(a, first, second).map(_.rational)
    def unit(units: String, first: String, second: String) =
      GenesisSchema.unit(GenesisFile.Alonzo)(a.downField(units), Vector(units), first, second)
    // The Conway fields come from the Conway genesis when the chain starts in Conway; before, the
    // parameters have none and they are zero
    // (`UpgradeConwayPParams`, `Conway/PParams.hs:749-754`, cardano-ledger f649f975: the deposits
    // `Coin` s, so `Integer` s, and the periods `EpochInterval` s, `Word32` s)
    def conwayField(read: Json => Either[json.NumberError, BigInt])(name: String) =
      conway.fold(Right(BigInt(0)))(c =>
        GenesisSchema.numberAt(GenesisFile.Conway, read)(c.hcursor.downField(name), Vector(name))
      )
    for
      minFeeA <- word64(shelleyNumber(json.FromJson.word64)("minFeeA"))
      minFeeB <- word64(shelleyNumber(json.FromJson.word64)("minFeeB"))
      maxTxSize <- shelleyNumber(json.FromJson.word(32))("maxTxSize")
      maxBlockBodySize <- shelleyNumber(json.FromJson.word(32))("maxBlockBodySize")
      maxBlockHeaderSize <- shelleyNumber(json.FromJson.word(16))("maxBlockHeaderSize")
      maxValueSize <- alonzoNumber(json.FromJson.word(32))("maxValueSize")
      perWord <- alonzoNumber(json.FromJson.integer)("lovelacePerUTxOWord")
      keyDeposit <- word64(shelleyNumber(json.FromJson.word64)("keyDeposit"))
      poolDeposit <- word64(shelleyNumber(json.FromJson.word64)("poolDeposit"))
      eMax <- shelleyNumber(json.FromJson.word(32))("eMax")
      nOpt <- shelleyNumber(json.FromJson.word(16))("nOpt")
      a0 <- shelleyRatio("a0", BoundedRatio.NonNegative)
      rho <- shelleyRatio("rho", BoundedRatio.Unit)
      tau <- shelleyRatio("tau", BoundedRatio.Unit)
      d <- shelleyRatio("decentralisationParam", BoundedRatio.Unit)
      minPoolCost <- optionalShelleyWord64("minPoolCost")
      minUTxO <- optionalShelleyWord64("minUTxOValue")
      major <- shelleyNumber(GenesisSchema.protocolMajor)("protocolVersion", "major")
      minor <- shelleyNumber(json.FromJson.word(32))("protocolVersion", "minor")
      priceMem <- price("priceMemory", "prMem")
      priceSteps <- price("priceSteps", "prSteps")
      txMem <- unit("maxTxExUnits", "memory", "exUnitsMem")
      txSteps <- unit("maxTxExUnits", "steps", "exUnitsSteps")
      blockMem <- unit("maxBlockExUnits", "memory", "exUnitsMem")
      blockSteps <- unit("maxBlockExUnits", "steps", "exUnitsSteps")
      collateralPct <- alonzoNumber(json.FromJson.word(16))("collateralPercentage")
      maxCollateral <- alonzoNumber(json.FromJson.word(16))("maxCollateralInputs")
      entropy <- extraEntropy(s)
      alonzoCostModels <- GenesisCostModels.alonzo(alonzo).leftMap(genesisCostModel)
      // The Conway genesis, when the chain starts in Conway, brings the PlutusV3 model, which the
      // ledger lays over the models of the Alonzo genesis (`Conway/PParams.hs`, `updateCostModels`).
      v3Model <- conway.traverse(GenesisCostModels.conwayPlutusV3(_).leftMap(genesisCostModel))
      alonzoModels =
        if injected then alonzoCostModels.models
        else
          GenesisCostModels.Models(
            Map(CostModelLanguage.PlutusV1 -> alonzoCostModels.plutusV1),
            Map.empty
          )
      costModels = alonzoModels
        .updated(
          GenesisCostModels.Models(
            v3Model.map(CostModelLanguage.PlutusV3 -> _).toMap,
            Map.empty
          )
        )
        .flatten
      drepDeposit <- conwayField(json.FromJson.integer)("dRepDeposit")
      drepActivity <- conwayField(json.FromJson.word(32))("dRepActivity")
      govDeposit <- conwayField(json.FromJson.integer)("govActionDeposit")
      govLifetime <- conwayField(json.FromJson.word(32))("govActionLifetime")
      refCost <- conway.fold(Right(Rational.zero))(c =>
        GenesisSchema.ratio(GenesisFile.Conway, BoundedRatio.NonNegative)(
          c.hcursor.downField("minFeeRefScriptCostPerByte"),
          Vector("minFeeRefScriptCostPerByte")
        )
      )
      voting <- conway.fold(
        Right((PoolVotingThresholds.zero, DRepVotingThresholds.zero, BigInt(0), BigInt(0)))
      )(c => ConwayGenesis.votingParams(c.hcursor))
    // Babbage translation: `coinsPerUTxOWordToCoinsPerUTxOByte` (`Babbage/PParams.hs:389-391`,
    // cardano-ledger f649f975), the coin per word `div` 8, rounded down, and made a `Word64`, so a
    // negative cost per word, which the genesis's `Integer` reads, wraps as the reference's does
    yield ProtocolParams(
      minFeeA,
      minFeeB,
      maxTxSize,
      maxBlockBodySize,
      maxValueSize,
      xyz.kd5ujc.scarab.ledger.era.babbage.BabbagePParams.perByteOfPerWord(perWord),
      keyDeposit,
      poolDeposit,
      eMax,
      nOpt,
      a0,
      rho,
      tau,
      minPoolCost,
      major,
      drepDeposit,
      drepActivity,
      govDeposit,
      govLifetime,
      refCost,
      protocolMinor = minor,
      maxBlockHeaderSize = maxBlockHeaderSize,
      d = d,
      extraEntropy = entropy,
      minUTxOValue = minUTxO,
      coinsPerUTxOWord = perWord,
      priceMem = priceMem,
      priceSteps = priceSteps,
      maxTxExUnits = ExUnits(txMem, txSteps),
      maxBlockExUnits = ExUnits(blockMem, blockSteps),
      collateralPercentage = collateralPct,
      maxCollateralInputs = maxCollateral,
      costModels = costModels,
      poolVotingThresholds = voting._1,
      drepVotingThresholds = voting._2,
      committeeMinSize = voting._3,
      committeeMaxTermLength = voting._4
    )

  /** `parseNonce` (cardano-ledger f649f975 Shelley/Genesis.hs:427-437): the tag is required, and
    * only `Nonce` (with its `contents`) and `NeutralNonce` are read.
    */
  private def extraEntropy(s: ACursor): Either[ConfigError, Nonce] =
    val entropy = s.downField("extraEntropy")
    get[String](entropy, "tag").flatMap {
      case "NeutralNonce" => Right(Nonce.Neutral)
      case "Nonce" =>
        get[String](entropy, "contents")
          .flatMap(h =>
            xyz.kd5ujc.scarab.codec.Bytes.fromHex(h).leftMap(e => ConfigError(ConfigProblem.Hex(e)))
          )
          .map(Nonce.Hash(_))
      case other =>
        Left(
          ConfigError(
            ConfigProblem.Selection("extraEntropy tag", other, Set("Nonce", "NeutralNonce"))
          )
        )
    }

  private def genesisCostModel(problem: CostModelProblem): ConfigError =
    ConfigError(ConfigProblem.GenesisCostModel(problem))

  /** Apply a protocol-parameter update in the era that proposed it (field index -> original CBOR).
    * Key 17 is per UTxO word in Alonzo (`Alonzo/PParams.hs:658-664`), per byte from Babbage
    * (`Babbage/PParams.hs:405-412`, cardano-ledger f649f975). A version update does not translate
    * parameters: [[rules.Translate.alonzoToBabbage]] converts the cost per word to the cost per
    * byte when the ledger enters Babbage, including its future parameters. Key 18 meets the cost
    * models in force by the rule of the era ([[appliedCostModels]]).
    */
  def update[E <: EraTag](p: ProtocolParams, u: ParamUpdate)(using
      era: ShelleyBasedEra[E]
  ): Either[LedgerDecodeError, ProtocolParams] =
    // The fields are the original bytes of an update that was read before, from a body or from a
    // stored state: they are applied in any form that read took.
    given ByteStrings = ByteStrings.Chunked
    def field(key: Int)(f: (ProtocolParams, Node) => Either[LedgerDecodeError, ProtocolParams])(
        p: ProtocolParams
    ): Either[LedgerDecodeError, ProtocolParams] =
      u.fields.get(key).fold(Right(p))(raw => CborRead.decode(raw).flatMap(f(p, _)))
    def uint(name: DecodeSite)(set: (ProtocolParams, BigInt) => ProtocolParams) =
      (p: ProtocolParams, n: Node) => CborRead.uint(n, name).map(set(p, _))
    def rat(name: DecodeSite, bound: CborRead.Bound)(
        set: (ProtocolParams, Rational) => ProtocolParams
    ) =
      (p: ProtocolParams, n: Node) => CborRead.rational(n, name, bound).map(set(p, _))
    def exUnits(name: DecodeSite)(set: (ProtocolParams, ExUnits) => ProtocolParams) =
      (p: ProtocolParams, n: Node) =>
        CborRead
          .arrayN(n, 2, name)
          .flatMap(xs =>
            (CborRead.uint(xs(0), name), CborRead.uint(xs(1), name)).mapN(ExUnits(_, _))
          )
          .map(set(p, _))
    val steps: Vector[ProtocolParams => Either[LedgerDecodeError, ProtocolParams]] = Vector(
      field(0)(uint(DecodeField.MinFeeA)((p, v) => p.copy(minFeeA = v))),
      field(1)(uint(DecodeField.MinFeeB)((p, v) => p.copy(minFeeB = v))),
      field(2)(uint(DecodeField.MaxBlockBodySize)((p, v) => p.copy(maxBlockBodySize = v))),
      field(3)(uint(DecodeField.MaxTxSize)((p, v) => p.copy(maxTxSize = v))),
      field(4)(uint(DecodeField.MaxBlockHeaderSize)((p, v) => p.copy(maxBlockHeaderSize = v))),
      field(5)(uint(DecodeField.KeyDeposit)((p, v) => p.copy(keyDeposit = v))),
      field(6)(uint(DecodeField.PoolDeposit)((p, v) => p.copy(poolDeposit = v))),
      field(7)(uint(DecodeField.EMax)((p, v) => p.copy(eMax = v))),
      field(8)(uint(DecodeField.NOpt)((p, v) => p.copy(nOpt = v))),
      field(9)(rat(DecodeField.A0, CborRead.Bound.NonNegative)((p, v) => p.copy(a0 = v))),
      field(10)(rat(DecodeField.Rho, CborRead.Bound.Unit)((p, v) => p.copy(rho = v))),
      field(11)(rat(DecodeField.Tau, CborRead.Bound.Unit)((p, v) => p.copy(tau = v))),
      field(12)(rat(DecodeField.D, CborRead.Bound.Unit)((p, v) => p.copy(d = v))),
      field(13)((p, n) =>
        Nonce.decode(n, Nonce.NeutralFields.Stored).map(v => p.copy(extraEntropy = v))
      ),
      field(14)((p, n) =>
        CborRead
          .arrayN(n, 2, DecodeField.ProtocolVersion)
          .flatMap(xs =>
            (CborRead.uint(xs(0), DecodeField.Major), CborRead.uint(xs(1), DecodeField.Minor))
              .mapN((a, b) => p.copy(protocolMajor = a, protocolMinor = b))
          )
      ),
      field(15)(uint(DecodeField.MinUTxOValue)((p, v) => p.copy(minUTxOValue = v))),
      field(16)(uint(DecodeField.MinPoolCost)((p, v) => p.copy(minPoolCost = v))),
      field(17)(
        uint(DecodeField.CoinsPerUTxO)((acc, v) =>
          era match
            case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
                ShelleyBasedEra.SAlonzo =>
              acc.copy(coinsPerUTxOWord = v)
            case ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra =>
              acc.copy(coinsPerUTxOByte = v)
        )
      ),
      field(18)((p, n) =>
        costModels(n).map(m => p.copy(costModels = appliedCostModels(era)(p.costModels, m)))
      ),
      field(19)((p, n) =>
        CborRead
          .arrayN(n, 2, DecodeField.Prices)
          .flatMap(xs =>
            (
              CborRead.rational(xs(0), DecodeField.PriceMem, CborRead.Bound.NonNegative),
              CborRead.rational(xs(1), DecodeField.PriceSteps, CborRead.Bound.NonNegative)
            )
              .mapN((m, s) => p.copy(priceMem = m, priceSteps = s))
          )
      ),
      field(20)(exUnits(DecodeField.MaxTxExUnits)((p, v) => p.copy(maxTxExUnits = v))),
      field(21)(exUnits(DecodeField.MaxBlockExUnits)((p, v) => p.copy(maxBlockExUnits = v))),
      field(22)(uint(DecodeField.MaxValueSize)((p, v) => p.copy(maxValueSize = v))),
      field(23)(uint(DecodeField.CollateralPercentage)((p, v) => p.copy(collateralPercentage = v))),
      field(24)(uint(DecodeField.MaxCollateralInputs)((p, v) => p.copy(maxCollateralInputs = v))),
      field(25)((p, n) =>
        rationals(n, DecodeField.PoolVotingThresholds)
          .flatMap(PoolVotingThresholds.fromVector)
          .map(v => p.copy(poolVotingThresholds = v))
      ),
      field(26)((p, n) =>
        rationals(n, DecodeField.DRepVotingThresholds)
          .flatMap(DRepVotingThresholds.fromVector)
          .map(v => p.copy(drepVotingThresholds = v))
      ),
      field(27)(uint(DecodeField.CommitteeMinSize)((p, v) => p.copy(committeeMinSize = v))),
      field(28)(
        uint(DecodeField.CommitteeMaxTermLength)((p, v) => p.copy(committeeMaxTermLength = v))
      ),
      field(29)(uint(DecodeField.GovActionLifetime)((p, v) => p.copy(govActionLifetime = v))),
      field(30)(uint(DecodeField.GovActionDeposit)((p, v) => p.copy(govActionDeposit = v))),
      field(31)(uint(DecodeField.DrepDeposit)((p, v) => p.copy(drepDeposit = v))),
      field(32)(uint(DecodeField.DrepActivity)((p, v) => p.copy(drepActivity = v))),
      field(33)(
        rat(DecodeField.MinFeeRefScriptCostPerByte, CborRead.Bound.NonNegative)((p, v) =>
          p.copy(minFeeRefScriptCostPerByte = v)
        )
      )
    )
    steps.foldLeftM(p)((acc, step) => step(acc))

  /** The cost models after an update that names `update`, by the era's `applyPPUpdates`:
    *   - up to Babbage, the class default (no override in `Shelley/PParams.hs:164`,
    *     `Allegra/PParams.hs:13`, `Mary/PParams.hs:20`, `Alonzo/PParams.hs:314`,
    *     `Babbage/PParams.hs:172`), whose generic update replaces each field the update sets
    *     (`Core/PParams.hs:320-358, 379-392`, cardano-ledger f649f975): the update's cost models
    *     replace the whole map, and the languages it does not name are gone. Shelley to Mary have
    *     no key 18 ([[ParamUpdate.Keys]]), so their case is not reached from a chain;
    *   - from Conway, `updateCostModels` (`conwayApplyPPUpdates`, `Conway/PParams.hs:830-831,
    *     1209`; `CostModels.hs:404-415`, cardano-ledger f649f975; `dijkstraApplyPPUpdates`,
    *     `Dijkstra/PParams.hs:340-343, 711-712`, cardano-ledger 9df9f98c): the languages of the
    *     update replace theirs and the others stay.
    */
  private def appliedCostModels[E <: EraTag](era: ShelleyBasedEra[E])(
      current: Map[Int, Vector[BigInt]],
      update: Map[Int, Vector[BigInt]]
  ): Map[Int, Vector[BigInt]] = era match
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo | ShelleyBasedEra.SBabbage =>
      update
    case ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra => current ++ update

  private def rationals(n: Node, what: DecodeSite): Either[LedgerDecodeError, Vector[Rational]] =
    CborRead.array(n, what).flatMap(_.traverse(CborRead.rational(_, what, CborRead.Bound.Unit)))

  private[ledger] def costModels(n: Node): Either[LedgerDecodeError, Map[Int, Vector[BigInt]]] =
    CborRead
      .map(n, DecodeField.CostModels)
      .flatMap(_.traverse { case (k, v) =>
        (
          CborRead.uint(k, DecodeField.Language).map(_.toInt),
          CborRead
            .array(v, DecodeField.CostModel)
            .flatMap(_.traverse(CborRead.int(_, DecodeField.Cost)))
        ).tupled
      }.map(_.toMap))

  private def get[A: Decoder](c: ACursor, name: String): Either[ConfigError, A] =
    c.downField(name)
      .as[A]
      .leftMap(e => ConfigError(ConfigProblem.JsonField("protocol parameters", name, e)))
