// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.era.shelley

import monocle.{Getter, Lens}
import monocle.macros.GenLens
import xyz.kd5ujc.scarab.ledger.{DecodeField, Nonce, ProtocolParams, Unsigned}
import xyz.kd5ujc.scarab.ledger.Unsigned.Width.{W16, W32}
import xyz.kd5ujc.scarab.ledger.era.*
import xyz.kd5ujc.scarab.ledger.state.{Allegra, CompactCoin, EpochInterval, EraTag, Mary, Shelley}

/** The protocol parameters of Shelley, Allegra and Mary as higher-kinded data (`data ShelleyPParams
  * f era`, cardano-ledger f649f975
  * `eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:98-133`; the record of Allegra's and
  * Mary's parameters too, `Allegra/PParams.hs:14`, `Mary/PParams.hs:21`): with `F` the [[Identity]]
  * they are the parameters, with `F` [[StrictMaybe]] an update. The fields are the reference's, in
  * its order. The reference's record names its era as a phantom; here the era is [[PParams]] 's and
  * [[PParamsUpdate]] 's, the opaque types over the record, so the parameters of one era are not
  * another's. Equal as the reference derives `Eq` (`:144, 154`).
  */
final case class ShelleyPParams[F[_]](
    txFeePerByte: F[CoinPerByte],
    txFeeFixed: F[CompactCoin],
    maxBBSize: F[Unsigned[W32]],
    maxTxSize: F[Unsigned[W32]],
    maxBHSize: F[Unsigned[W16]],
    keyDeposit: F[CompactCoin],
    poolDeposit: F[CompactCoin],
    eMax: F[EpochInterval],
    nOpt: F[Unsigned[W16]],
    a0: F[NonNegativeInterval],
    rho: F[UnitInterval],
    tau: F[UnitInterval],
    d: F[UnitInterval],
    extraEntropy: F[Nonce],
    protocolVersion: F[ProtVer],
    minUTxOValue: F[CompactCoin],
    minPoolCost: F[CompactCoin]
)

object ShelleyPParams:
  /** `emptyShelleyPParams` (`Shelley/PParams.hs:202-222`, cardano-ledger f649f975): zero, but for a
    * 2048-byte transaction, 100 pools, the neutral nonce and the era's lowest version
    * (`eraProtVerLow`).
    */
  def empty[E <: EraTag](using era: Era[E]): ShelleyPParams[Identity] = ShelleyPParams[Identity](
    CoinPerByte(CompactCoin.zero),
    CompactCoin.zero,
    Unsigned.lit[W32](0),
    Unsigned.lit[W32](2048),
    Unsigned.lit[W16](0),
    CompactCoin.zero,
    CompactCoin.zero,
    EpochInterval.zero,
    Unsigned.lit[W16](100),
    NonNegativeInterval.zero,
    UnitInterval.zero,
    UnitInterval.zero,
    UnitInterval.zero,
    Nonce.Neutral,
    ProtVer(era.eraProtVerLow, Unsigned.lit[W32](0)),
    CompactCoin.zero,
    CompactCoin.zero
  )

  /** `emptyShelleyPParamsUpdate` (`Shelley/PParams.hs:224-244`, cardano-ledger f649f975): no field
    * set.
    */
  val emptyUpdate: ShelleyPParams[StrictMaybe] = ShelleyPParams[StrictMaybe](
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None,
    None
  )

  /** The class's default `applyPPUpdates`, `genericApplyPPUpdates` (`Core/PParams.hs:322-358`,
    * cardano-ledger f649f975), which Shelley, Allegra and Mary do not override
    * (`Shelley/PParams.hs:164-200`, `Allegra/PParams.hs:13-43`, `Mary/PParams.hs:20-50`): each
    * field the update sets replaces the parameter.
    */
  def applyUpdates(
      pp: ShelleyPParams[Identity],
      ppu: ShelleyPParams[StrictMaybe]
  ): ShelleyPParams[Identity] =
    ShelleyPParams[Identity](
      ppu.txFeePerByte.getOrElse(pp.txFeePerByte),
      ppu.txFeeFixed.getOrElse(pp.txFeeFixed),
      ppu.maxBBSize.getOrElse(pp.maxBBSize),
      ppu.maxTxSize.getOrElse(pp.maxTxSize),
      ppu.maxBHSize.getOrElse(pp.maxBHSize),
      ppu.keyDeposit.getOrElse(pp.keyDeposit),
      ppu.poolDeposit.getOrElse(pp.poolDeposit),
      ppu.eMax.getOrElse(pp.eMax),
      ppu.nOpt.getOrElse(pp.nOpt),
      ppu.a0.getOrElse(pp.a0),
      ppu.rho.getOrElse(pp.rho),
      ppu.tau.getOrElse(pp.tau),
      ppu.d.getOrElse(pp.d),
      ppu.extraEntropy.getOrElse(pp.extraEntropy),
      ppu.protocolVersion.getOrElse(pp.protocolVersion),
      ppu.minUTxOValue.getOrElse(pp.minUTxOValue),
      ppu.minPoolCost.getOrElse(pp.minPoolCost)
    )

  // ---- the upgrades of Allegra and Mary

  /** Allegra's `upgradePParamsHKD () = coerce` (`Allegra/PParams.hs:22`, cardano-ledger f649f975),
    * through `upgradePParams` (`Core/PParams.hs:749-755`): Shelley's parameters as Allegra's, the
    * same record.
    */
  def upgradeToAllegra(pp: PParams[Shelley]): PParams[Allegra] = PParams[Allegra](pp.hkd)

  /** Allegra's `upgradePParamsHKD () = coerce` through `upgradePParamsUpdate`
    * (`Core/PParams.hs:765-771`, cardano-ledger f649f975): Shelley's update as Allegra's.
    */
  def upgradeUpdateToAllegra(ppu: PParamsUpdate[Shelley]): PParamsUpdate[Allegra] =
    PParamsUpdate[Allegra](ppu.hkd)

  /** Mary's `upgradePParamsHKD () = coerce` (`Mary/PParams.hs:29`, cardano-ledger f649f975),
    * through `upgradePParams` (`Core/PParams.hs:749-755`): Allegra's parameters as Mary's, the same
    * record.
    */
  def upgradeToMary(pp: PParams[Allegra]): PParams[Mary] = PParams[Mary](pp.hkd)

  /** Mary's `upgradePParamsHKD () = coerce` through `upgradePParamsUpdate`
    * (`Core/PParams.hs:765-771`, cardano-ledger f649f975): Allegra's update as Mary's.
    */
  def upgradeUpdateToMary(ppu: PParamsUpdate[Allegra]): PParamsUpdate[Mary] =
    PParamsUpdate[Mary](ppu.hkd)

  // ---- the parameters the node keeps

  import StoredPParams.{compact, epochs, nonNegative, protVer, unit, unsigned}

  /** The fields of Shelley's record of the parameters the node keeps, each at the reference's type.
    * The node's record holds every era's fields; the others are not read. A field outside its
    * type's range is refused ([[StoredPParams]]).
    */
  def fromStored(p: ProtocolParams): Either[PParamsError, ShelleyPParams[Identity]] =
    for
      txFeePerByte <- compact(DecodeField.MinFeeA, p.minFeeA)
      txFeeFixed <- compact(DecodeField.MinFeeB, p.minFeeB)
      maxBBSize <- unsigned[W32](DecodeField.MaxBlockBodySize, p.maxBlockBodySize)
      maxTxSize <- unsigned[W32](DecodeField.MaxTxSize, p.maxTxSize)
      maxBHSize <- unsigned[W16](DecodeField.MaxBlockHeaderSize, p.maxBlockHeaderSize)
      keyDeposit <- compact(DecodeField.KeyDeposit, p.keyDeposit)
      poolDeposit <- compact(DecodeField.PoolDeposit, p.poolDeposit)
      eMax <- epochs(DecodeField.EMax, p.eMax)
      nOpt <- unsigned[W16](DecodeField.NOpt, p.nOpt)
      a0 <- nonNegative(DecodeField.A0, p.a0)
      rho <- unit(DecodeField.Rho, p.rho)
      tau <- unit(DecodeField.Tau, p.tau)
      d <- unit(DecodeField.D, p.d)
      version <- protVer(p)
      minUTxOValue <- compact(DecodeField.MinUTxOValue, p.minUTxOValue)
      minPoolCost <- compact(DecodeField.MinPoolCost, p.minPoolCost)
    yield ShelleyPParams[Identity](
      CoinPerByte(txFeePerByte),
      txFeeFixed,
      maxBBSize,
      maxTxSize,
      maxBHSize,
      keyDeposit,
      poolDeposit,
      eMax,
      nOpt,
      a0,
      rho,
      tau,
      d,
      p.extraEntropy,
      version,
      minUTxOValue,
      minPoolCost
    )

  /** The parameters `base` with the fields of Shelley's record those of `pp`: the inverse of
    * [[fromStored]] over the node's record, whose other eras' fields `base` keeps.
    */
  def toStored(pp: ShelleyPParams[Identity], base: ProtocolParams): ProtocolParams =
    base.copy(
      minFeeA = pp.txFeePerByte.unCoinPerByte.toBigInt,
      minFeeB = pp.txFeeFixed.toBigInt,
      maxBlockBodySize = pp.maxBBSize.value,
      maxTxSize = pp.maxTxSize.value,
      maxBlockHeaderSize = pp.maxBHSize.value,
      keyDeposit = pp.keyDeposit.toBigInt,
      poolDeposit = pp.poolDeposit.toBigInt,
      eMax = BigInt(pp.eMax.toLong),
      nOpt = pp.nOpt.value,
      a0 = pp.a0.rational,
      rho = pp.rho.rational,
      tau = pp.tau.rational,
      d = pp.d.rational,
      extraEntropy = pp.extraEntropy,
      protocolMajor = BigInt(pp.protocolVersion.pvMajor.value),
      protocolMinor = pp.protocolVersion.pvMinor.value,
      minUTxOValue = pp.minUTxOValue.toBigInt,
      minPoolCost = pp.minPoolCost.toBigInt
    )

/** What the instances of Shelley, Allegra and Mary share that does not read the record through the
  * era's type of it: the descriptions (`eraPParams = shelleyPParams`, `Shelley/PParams.hs:200,
  * 499-524`, `Allegra/PParams.hs:43`, `Mary/PParams.hs:50`, cardano-ledger f649f975) and the
  * class's defaults of the members the three take from it. Each era's instance gives its lenses
  * itself, as the reference's do, over the record its type of the parameters names.
  */
private[era] abstract class ShelleyEraPParamsInstance[E <: EraTag](using era: Era[E])
    extends EraPParamsToMary[E]
    with EraPParamsToAlonzo[E]
    with EraPParamsToBabbage[E]:

  /** The class's default up to Conway, `L.to (const (MaxPledgeLeverage SNothing))`
    * (`Core/PParams.hs:510-516`, cardano-ledger 9df9f98c): no limit.
    */
  final val ppMaxPledgeLeverageG: Getter[PParams[E], MaxPledgeLeverage] =
    Getter(_ => MaxPledgeLeverage.none)

  /** The class's default up to Conway, `L.to (const minBound)` (`Core/PParams.hs:518-524`,
    * cardano-ledger 9df9f98c).
    */
  final val ppMinPoolMarginG: Getter[PParams[E], UnitInterval] = Getter(_ => UnitInterval.zero)

  /** `shelleyPParams` (`Shelley/PParams.hs:499-524`, cardano-ledger f649f975). */
  final lazy val eraPParams: Vector[PParam[E]] =
    import EraPParams.*, EraPParamsToAlonzo.*, EraPParamsToBabbage.*, EraPParamsToMary.*
    given ShelleyEraPParamsInstance[E] = this
    Vector(
      ppTxFeePerByte,
      ppTxFeeFixed,
      ppMaxBBSize,
      ppMaxTxSize,
      ppMaxBHSize,
      ppKeyDeposit,
      ppPoolDeposit,
      ppEMax,
      ppNOpt,
      ppA0,
      ppRho,
      ppTau,
      ppD,
      ppExtraEntropy,
      ppProtocolVersion,
      ppMinUTxOValue,
      ppMinPoolCost
    )

/** Shelley's instance (`instance EraPParams ShelleyEra`, `Shelley/PParams.hs:164-200`,
  * cardano-ledger f649f975), with the members of the ranges Shelley is in: the minimum UTxO value
  * ([[EraPParamsToMary]]), the decentralisation and the extra entropy ([[EraPParamsToAlonzo]]) and
  * the protocol version ([[EraPParamsToBabbage]]). The class's upgrade and downgrade, which the
  * reference's Shelley cannot give (its `UpgradePParams` is `Void`, `:167-180`), are not here.
  */
private[era] object ShelleyEraPParamsShelley extends ShelleyEraPParamsInstance[Shelley]:
  private type R[F[_]] = ShelleyPParams[F]

  def applyPPUpdates(pp: PParams[Shelley], ppu: PParamsUpdate[Shelley]): PParams[Shelley] =
    PParams[Shelley](ShelleyPParams.applyUpdates(pp.hkd, ppu.hkd))

  def emptyPParamsIdentity: ShelleyPParams[Identity] = ShelleyPParams.empty[Shelley]

  def emptyPParamsStrictMaybe: ShelleyPParams[StrictMaybe] = ShelleyPParams.emptyUpdate

  def hkdTxFeePerByteL[F[_]: HKDFunctor]: Lens[R[F], F[CoinPerByte]] =
    GenLens[R[F]](_.txFeePerByte)
  def hkdTxFeeFixedCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.txFeeFixed)
  def hkdMaxBBSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W32]]] = GenLens[R[F]](_.maxBBSize)
  def hkdMaxTxSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W32]]] = GenLens[R[F]](_.maxTxSize)
  def hkdMaxBHSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W16]]] = GenLens[R[F]](_.maxBHSize)
  def hkdKeyDepositCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.keyDeposit)
  def hkdPoolDepositCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.poolDeposit)
  def hkdEMaxL[F[_]: HKDFunctor]: Lens[R[F], F[EpochInterval]] = GenLens[R[F]](_.eMax)
  def hkdNOptL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W16]]] = GenLens[R[F]](_.nOpt)
  def hkdA0L[F[_]: HKDFunctor]: Lens[R[F], F[NonNegativeInterval]] = GenLens[R[F]](_.a0)
  def hkdRhoL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.rho)
  def hkdTauL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.tau)
  def hkdDL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.d)
  def hkdExtraEntropyL[F[_]: HKDFunctor]: Lens[R[F], F[Nonce]] = GenLens[R[F]](_.extraEntropy)
  def hkdProtocolVersionL[F[_]: HKDFunctor]: Lens[R[F], F[ProtVer]] =
    GenLens[R[F]](_.protocolVersion)
  def hkdMinUTxOValueCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.minUTxOValue)
  def hkdMinPoolCostCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.minPoolCost)

/** Allegra's instance (`instance EraPParams AllegraEra`, `Allegra/PParams.hs:13-43`, cardano-ledger
  * f649f975): Shelley's record and members. Its upgrade from Shelley is
  * [[ShelleyPParams.upgradeToAllegra]].
  */
private[era] object ShelleyEraPParamsAllegra extends ShelleyEraPParamsInstance[Allegra]:
  private type R[F[_]] = ShelleyPParams[F]

  def applyPPUpdates(pp: PParams[Allegra], ppu: PParamsUpdate[Allegra]): PParams[Allegra] =
    PParams[Allegra](ShelleyPParams.applyUpdates(pp.hkd, ppu.hkd))

  def emptyPParamsIdentity: ShelleyPParams[Identity] = ShelleyPParams.empty[Allegra]

  def emptyPParamsStrictMaybe: ShelleyPParams[StrictMaybe] = ShelleyPParams.emptyUpdate

  def hkdTxFeePerByteL[F[_]: HKDFunctor]: Lens[R[F], F[CoinPerByte]] =
    GenLens[R[F]](_.txFeePerByte)
  def hkdTxFeeFixedCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.txFeeFixed)
  def hkdMaxBBSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W32]]] = GenLens[R[F]](_.maxBBSize)
  def hkdMaxTxSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W32]]] = GenLens[R[F]](_.maxTxSize)
  def hkdMaxBHSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W16]]] = GenLens[R[F]](_.maxBHSize)
  def hkdKeyDepositCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.keyDeposit)
  def hkdPoolDepositCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.poolDeposit)
  def hkdEMaxL[F[_]: HKDFunctor]: Lens[R[F], F[EpochInterval]] = GenLens[R[F]](_.eMax)
  def hkdNOptL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W16]]] = GenLens[R[F]](_.nOpt)
  def hkdA0L[F[_]: HKDFunctor]: Lens[R[F], F[NonNegativeInterval]] = GenLens[R[F]](_.a0)
  def hkdRhoL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.rho)
  def hkdTauL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.tau)
  def hkdDL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.d)
  def hkdExtraEntropyL[F[_]: HKDFunctor]: Lens[R[F], F[Nonce]] = GenLens[R[F]](_.extraEntropy)
  def hkdProtocolVersionL[F[_]: HKDFunctor]: Lens[R[F], F[ProtVer]] =
    GenLens[R[F]](_.protocolVersion)
  def hkdMinUTxOValueCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.minUTxOValue)
  def hkdMinPoolCostCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.minPoolCost)

/** Mary's instance (`instance EraPParams MaryEra`, `Mary/PParams.hs:20-50`, cardano-ledger
  * f649f975): Shelley's record and members. Its upgrade from Allegra is
  * [[ShelleyPParams.upgradeToMary]].
  */
private[era] object ShelleyEraPParamsMary extends ShelleyEraPParamsInstance[Mary]:
  private type R[F[_]] = ShelleyPParams[F]

  def applyPPUpdates(pp: PParams[Mary], ppu: PParamsUpdate[Mary]): PParams[Mary] =
    PParams[Mary](ShelleyPParams.applyUpdates(pp.hkd, ppu.hkd))

  def emptyPParamsIdentity: ShelleyPParams[Identity] = ShelleyPParams.empty[Mary]

  def emptyPParamsStrictMaybe: ShelleyPParams[StrictMaybe] = ShelleyPParams.emptyUpdate

  def hkdTxFeePerByteL[F[_]: HKDFunctor]: Lens[R[F], F[CoinPerByte]] =
    GenLens[R[F]](_.txFeePerByte)
  def hkdTxFeeFixedCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.txFeeFixed)
  def hkdMaxBBSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W32]]] = GenLens[R[F]](_.maxBBSize)
  def hkdMaxTxSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W32]]] = GenLens[R[F]](_.maxTxSize)
  def hkdMaxBHSizeL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W16]]] = GenLens[R[F]](_.maxBHSize)
  def hkdKeyDepositCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.keyDeposit)
  def hkdPoolDepositCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.poolDeposit)
  def hkdEMaxL[F[_]: HKDFunctor]: Lens[R[F], F[EpochInterval]] = GenLens[R[F]](_.eMax)
  def hkdNOptL[F[_]: HKDFunctor]: Lens[R[F], F[Unsigned[W16]]] = GenLens[R[F]](_.nOpt)
  def hkdA0L[F[_]: HKDFunctor]: Lens[R[F], F[NonNegativeInterval]] = GenLens[R[F]](_.a0)
  def hkdRhoL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.rho)
  def hkdTauL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.tau)
  def hkdDL[F[_]: HKDFunctor]: Lens[R[F], F[UnitInterval]] = GenLens[R[F]](_.d)
  def hkdExtraEntropyL[F[_]: HKDFunctor]: Lens[R[F], F[Nonce]] = GenLens[R[F]](_.extraEntropy)
  def hkdProtocolVersionL[F[_]: HKDFunctor]: Lens[R[F], F[ProtVer]] =
    GenLens[R[F]](_.protocolVersion)
  def hkdMinUTxOValueCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.minUTxOValue)
  def hkdMinPoolCostCompactL[F[_]: HKDFunctor]: Lens[R[F], F[CompactCoin]] =
    GenLens[R[F]](_.minPoolCost)
