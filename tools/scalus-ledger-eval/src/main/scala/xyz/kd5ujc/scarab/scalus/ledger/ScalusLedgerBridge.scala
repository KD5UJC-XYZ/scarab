// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.scalus.ledger

import cats.syntax.all.*
import io.bullet.borer.Cbor as BorerCbor
import scalus.cardano.address.Network as ScalusNetwork
import scalus.cardano.ledger.{
  AddrKeyHash,
  Anchor as ScalusAnchor,
  CertState as ScalusCertState,
  Certificate as ScalusCert,
  Coin as ScalusCoin,
  Committee as ScalusCommittee,
  CommitteeAuthorization as ScalusCommitteeAuth,
  Constitution as ScalusConstitution,
  ConwayAccountState as ScalusAccountState,
  CostModels as ScalusCostModels,
  Credential as ScalusCredential,
  DRep as ScalusDRep,
  DRepState as ScalusDRepState,
  DRepVotingThresholds as ScalusDRepThresholds,
  DataHash,
  DelegationState as ScalusDelegationState,
  ExUnitPrices as ScalusExUnitPrices,
  ExUnits as ScalusExUnits,
  GovActionId as ScalusGovActionId,
  GovActionState as ScalusGovActionState,
  GovRoots as ScalusGovRoots,
  GovState as ScalusGovState,
  NonNegativeInterval as ScalusNonNegInterval,
  PoolKeyHash,
  PoolMetadata as ScalusPoolMetadata,
  PoolVotingThresholds as ScalusPoolThresholds,
  PoolsState as ScalusPoolsState,
  ProposalProcedure as ScalusProposalProcedure,
  ProtocolParams as ScalusProtocolParams,
  ProtocolVersion as ScalusProtocolVersion,
  Relay as ScalusRelay,
  RewardAccount as ScalusRewardAccount,
  ScriptHash,
  SlotConfig,
  StakeKeyHash,
  Transaction as ScalusTransaction,
  TransactionHash,
  TransactionInput as ScalusTxIn,
  TransactionOutput as ScalusTxOut,
  UnitInterval as ScalusUnitInterval,
  Vote as ScalusVote,
  VotingState as ScalusVotingState,
  VrfKeyHash
}
import scalus.cardano.ledger.rules.{
  CardanoMutator,
  Context as ScalusContext,
  State as ScalusState,
  UtxoEnv as ScalusUtxoEnv
}
import scalus.uplc.builtin.ByteString as ScalusBS
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.{
  Anchor,
  Credential,
  GovActionId,
  LedgerRulesContext,
  ProtocolParams,
  TxIn,
  TxOut
}
import xyz.kd5ujc.scarab.ledger.state.{
  CommitteeAuthorization as ScarabCommitteeAuth,
  Credential as StateCredential,
  KeyHash,
  Network,
  StakePool,
  StakePoolState
}

/** Pure conversions between Scarab's Conway ledger types and `org.scalus:scalus-cardano-ledger_3`
  * types for downstream evaluation cross-checks (`scalus-ledger-eval`).
  */
object ScalusLedgerBridge:
  /** The protocol version Scalus's decoders read at. 1.5.0's decoder of an output has it built in,
    * and later ones ask for it.
    */
  private[ledger] given decodingVersion: ScalusProtocolVersion = ScalusProtocolVersion.conwayPV

  private def toLong(what: String, value: BigInt): Either[EvalProblem, Long] =
    Either.cond(
      value.isValidLong,
      value.toLong,
      EvalProblem.BridgeUnsupported(what, s"value $value exceeds signed Int64")
    )

  private def toInt(what: String, value: BigInt): Either[EvalProblem, Int] =
    Either.cond(
      value.isValidInt,
      value.toInt,
      EvalProblem.BridgeUnsupported(what, s"value $value exceeds signed Int32")
    )

  private def toCoin(what: String, value: BigInt): Either[EvalProblem, ScalusCoin] =
    toLong(what, value).map(ScalusCoin(_))

  private def toUnitInterval(what: String, r: Rational): Either[EvalProblem, ScalusUnitInterval] =
    for
      num <- toLong(s"$what.num", r.numerator)
      den <- toLong(s"$what.den", r.denominator)
      ui <- Either
        .catchOnly[Throwable](ScalusUnitInterval(num, den))
        .leftMap(e => EvalProblem.BridgeUnsupported(what, s"UnitInterval($num/$den): $e"))
    yield ui

  private def toNonNegInterval(
      what: String,
      r: Rational
  ): Either[EvalProblem, ScalusNonNegInterval] =
    for
      num <- toLong(s"$what.num", r.numerator)
      den <- toLong(s"$what.den", r.denominator)
      ni <- Either
        .catchOnly[Throwable](ScalusNonNegInterval(num, den))
        .leftMap(e => EvalProblem.BridgeUnsupported(what, s"NonNegativeInterval($num/$den): $e"))
    yield ni

  def toScalusNetwork(network: Network): ScalusNetwork = network match
    case Network.Mainnet => ScalusNetwork.Mainnet
    case Network.Testnet => ScalusNetwork.Testnet

  def toScalusTxIn(in: TxIn): Either[EvalProblem, ScalusTxIn] =
    for
      ix <- toInt("TxIn.index", in.index)
      txIn <- Either
        .catchOnly[Throwable](
          ScalusTxIn(
            TransactionHash.fromByteString(ScalusBS.fromArray(in.id.toArray)),
            ix
          )
        )
        .leftMap(e => EvalProblem.DecodeFailure("TxIn", e.toString))
    yield txIn

  def toScalusTxOut(out: TxOut): Either[EvalProblem, ScalusTxOut] =
    val raw = out.raw
    if raw.isEmpty then
      Left(EvalProblem.BridgeUnsupported("TxOut", "TxOut has empty original CBOR bytes"))
    else
      val arr = raw.toArray
      Either
        .catchOnly[Throwable](BorerCbor.decode(arr).to[ScalusTxOut].value)
        .leftMap(e => EvalProblem.DecodeFailure("TxOut", e.toString))

  def toScalusCredential(cred: StateCredential[?]): Either[EvalProblem, ScalusCredential] =
    Either
      .catchOnly[Throwable] {
        cred match
          case StateCredential.KeyHashObj(kh) =>
            ScalusCredential.KeyHash(
              AddrKeyHash.fromByteString(ScalusBS.fromArray(kh.bytes.toArray))
            )
          case StateCredential.ScriptHashObj(sh) =>
            ScalusCredential.ScriptHash(
              ScriptHash.fromByteString(ScalusBS.fromArray(sh.bytes.toArray))
            )
      }
      .leftMap(e => EvalProblem.DecodeFailure("Credential", e.toString))

  def toScalusLedgerCredential(cred: Credential): Either[EvalProblem, ScalusCredential] =
    Either
      .catchOnly[Throwable] {
        cred match
          case Credential.Key(bytes) =>
            ScalusCredential.KeyHash(AddrKeyHash.fromByteString(ScalusBS.fromArray(bytes.toArray)))
          case Credential.Script(bytes) =>
            ScalusCredential.ScriptHash(
              ScriptHash.fromByteString(ScalusBS.fromArray(bytes.toArray))
            )
      }
      .leftMap(e => EvalProblem.DecodeFailure("Credential", e.toString))

  def toScalusDRep(drep: xyz.kd5ujc.scarab.ledger.state.DRep): Either[EvalProblem, ScalusDRep] =
    drep match
      case xyz.kd5ujc.scarab.ledger.state.DRep.DRepKeyHash(kh) =>
        Either
          .catchOnly[Throwable](
            ScalusDRep.KeyHash(AddrKeyHash.fromByteString(ScalusBS.fromArray(kh.bytes.toArray)))
          )
          .leftMap(e => EvalProblem.DecodeFailure("DRep.Key", e.toString))
      case xyz.kd5ujc.scarab.ledger.state.DRep.DRepScriptHash(sh) =>
        Either
          .catchOnly[Throwable](
            ScalusDRep.ScriptHash(ScriptHash.fromByteString(ScalusBS.fromArray(sh.bytes.toArray)))
          )
          .leftMap(e => EvalProblem.DecodeFailure("DRep.Script", e.toString))
      case xyz.kd5ujc.scarab.ledger.state.DRep.DRepAlwaysAbstain =>
        Right(ScalusDRep.AlwaysAbstain)
      case xyz.kd5ujc.scarab.ledger.state.DRep.DRepAlwaysNoConfidence =>
        Right(ScalusDRep.AlwaysNoConfidence)

  def toScalusAnchor(anchor: Anchor): Either[EvalProblem, ScalusAnchor] =
    Either
      .catchOnly[Throwable](
        ScalusAnchor(
          anchor.url,
          DataHash.fromByteString(ScalusBS.fromArray(anchor.hash.toArray))
        )
      )
      .leftMap(e => EvalProblem.DecodeFailure("Anchor", e.toString))

  def toScalusGovActionId(id: GovActionId): Either[EvalProblem, ScalusGovActionId] =
    for
      ix <- toInt("GovActionId.index", id.index)
      gid <- Either
        .catchOnly[Throwable](
          ScalusGovActionId(
            TransactionHash.fromByteString(ScalusBS.fromArray(id.txId.toArray)),
            ix
          )
        )
        .leftMap(e => EvalProblem.DecodeFailure("GovActionId", e.toString))
    yield gid

  def toScalusPoolKeyHash(kh: KeyHash[StakePool]): Either[EvalProblem, PoolKeyHash] =
    Either
      .catchOnly[Throwable](PoolKeyHash.fromByteString(ScalusBS.fromArray(kh.bytes.toArray)))
      .leftMap(e => EvalProblem.DecodeFailure("PoolKeyHash", e.toString))

  def toScalusProtocolParams(pp: ProtocolParams): Either[EvalProblem, ScalusProtocolParams] =
    for
      minFeeA <- toLong("minFeeA", pp.minFeeA)
      minFeeB <- toLong("minFeeB", pp.minFeeB)
      maxBlockBodySize <- toLong("maxBlockBodySize", pp.maxBlockBodySize)
      maxTxSize <- toLong("maxTxSize", pp.maxTxSize)
      maxBlockHeaderSize <- toLong("maxBlockHeaderSize", pp.maxBlockHeaderSize)
      keyDeposit <- toLong("keyDeposit", pp.keyDeposit)
      poolDeposit <- toLong("poolDeposit", pp.poolDeposit)
      eMax <- toLong("eMax", pp.eMax)
      nOpt <- toLong("nOpt", pp.nOpt)
      a0 <- toNonNegInterval("a0", pp.a0)
      rho <- toUnitInterval("rho", pp.rho)
      tau <- toUnitInterval("tau", pp.tau)
      minPoolCost <- toLong("minPoolCost", pp.minPoolCost)
      coinsPerUtxoByte <- toLong("coinsPerUtxoByte", pp.coinsPerUTxOByte)
      priceMem <- toNonNegInterval("priceMem", pp.priceMem)
      priceStep <- toNonNegInterval("priceStep", pp.priceSteps)
      maxTxMem <- toLong("maxTxExUnits.mem", pp.maxTxExUnits.mem)
      maxTxSteps <- toLong("maxTxExUnits.steps", pp.maxTxExUnits.steps)
      maxBlockMem <- toLong("maxBlockExUnits.mem", pp.maxBlockExUnits.mem)
      maxBlockSteps <- toLong("maxBlockExUnits.steps", pp.maxBlockExUnits.steps)
      maxValSize <- toLong("maxValueSize", pp.maxValueSize)
      collateralPct <- toLong("collateralPercentage", pp.collateralPercentage)
      maxCollateral <- toLong("maxCollateralInputs", pp.maxCollateralInputs)
      minCommittee <- toLong("committeeMinSize", pp.committeeMinSize)
      maxCommitteeTerm <- toLong("committeeMaxTermLength", pp.committeeMaxTermLength)
      govLifetime <- toLong("govActionLifetime", pp.govActionLifetime)
      govDeposit <- toLong("govActionDeposit", pp.govActionDeposit)
      drepDeposit <- toLong("drepDeposit", pp.drepDeposit)
      drepActivity <- toLong("drepActivity", pp.drepActivity)
      refScriptPrice <-
        if pp.minFeeRefScriptCostPerByte.denominator == 0 ||
          pp.minFeeRefScriptCostPerByte.numerator % pp.minFeeRefScriptCostPerByte.denominator != 0
        then
          Left(
            EvalProblem.BridgeUnsupported(
              "minFeeRefScriptCostPerByte",
              s"fractional rational ${pp.minFeeRefScriptCostPerByte} cannot be represented as Scalus Long"
            )
          )
        else
          toLong(
            "minFeeRefScriptCostPerByte",
            pp.minFeeRefScriptCostPerByte.numerator / pp.minFeeRefScriptCostPerByte.denominator
          )
      protoMajor <- toInt("protocolVersion.major", pp.protocolMajor)
      protoMinor <- toInt("protocolVersion.minor", pp.protocolMinor)
      pvt <- for
        mn <- toUnitInterval("pvt.motionNoConfidence", pp.poolVotingThresholds.motionNoConfidence)
        cn <- toUnitInterval("pvt.committeeNormal", pp.poolVotingThresholds.committeeNormal)
        cnc <- toUnitInterval(
          "pvt.committeeNoConfidence",
          pp.poolVotingThresholds.committeeNoConfidence
        )
        hf <- toUnitInterval("pvt.hardForkInitiation", pp.poolVotingThresholds.hardForkInitiation)
        sg <- toUnitInterval("pvt.securityGroup", pp.poolVotingThresholds.securityGroup)
      yield ScalusPoolThresholds(mn, cn, cnc, hf, sg)
      dvt <- for
        mn <- toUnitInterval("dvt.motionNoConfidence", pp.drepVotingThresholds.motionNoConfidence)
        cn <- toUnitInterval("dvt.committeeNormal", pp.drepVotingThresholds.committeeNormal)
        cnc <- toUnitInterval(
          "dvt.committeeNoConfidence",
          pp.drepVotingThresholds.committeeNoConfidence
        )
        uc <- toUnitInterval(
          "dvt.updateToConstitution",
          pp.drepVotingThresholds.updateToConstitution
        )
        hf <- toUnitInterval("dvt.hardForkInitiation", pp.drepVotingThresholds.hardForkInitiation)
        pn <- toUnitInterval("dvt.ppNetworkGroup", pp.drepVotingThresholds.ppNetworkGroup)
        pe <- toUnitInterval("dvt.ppEconomicGroup", pp.drepVotingThresholds.ppEconomicGroup)
        pt <- toUnitInterval("dvt.ppTechnicalGroup", pp.drepVotingThresholds.ppTechnicalGroup)
        pg <- toUnitInterval("dvt.ppGovGroup", pp.drepVotingThresholds.ppGovGroup)
        tw <- toUnitInterval("dvt.treasuryWithdrawal", pp.drepVotingThresholds.treasuryWithdrawal)
      yield ScalusDRepThresholds(mn, cn, cnc, uc, hf, pn, pe, pt, pg, tw)
      models <- pp.costModels.toVector.traverse { (lang, vals) =>
        vals.traverse(v => toLong(s"costModel($lang)", v)).map(lang -> _)
      }
    yield ScalusProtocolParams(
      collateralPercentage = collateralPct,
      committeeMaxTermLength = maxCommitteeTerm,
      committeeMinSize = minCommittee,
      costModels = ScalusCostModels(models.toMap),
      dRepActivity = drepActivity,
      dRepDeposit = drepDeposit,
      dRepVotingThresholds = dvt,
      executionUnitPrices = ScalusExUnitPrices(priceMem, priceStep),
      govActionDeposit = govDeposit,
      govActionLifetime = govLifetime,
      maxBlockBodySize = maxBlockBodySize,
      maxBlockExecutionUnits = ScalusExUnits(maxBlockMem, maxBlockSteps),
      maxBlockHeaderSize = maxBlockHeaderSize,
      maxCollateralInputs = maxCollateral,
      maxTxExecutionUnits = ScalusExUnits(maxTxMem, maxTxSteps),
      maxTxSize = maxTxSize,
      maxValueSize = maxValSize,
      minFeeRefScriptCostPerByte = refScriptPrice,
      minPoolCost = minPoolCost,
      monetaryExpansion = rho,
      poolPledgeInfluence = a0,
      poolRetireMaxEpoch = eMax,
      poolVotingThresholds = pvt,
      protocolVersion = ScalusProtocolVersion(protoMajor, protoMinor),
      stakeAddressDeposit = keyDeposit,
      stakePoolDeposit = poolDeposit,
      stakePoolTargetNum = nOpt,
      treasuryCut = tau,
      txFeeFixed = minFeeB,
      txFeePerByte = minFeeA,
      utxoCostPerByte = coinsPerUtxoByte
    )

  private[ledger] def classifyTxDecodeError(err: Throwable): EvalProblem = err match
    case e: io.bullet.borer.Borer.Error.General[?] =>
      Option(e.getCause) match
        case Some(_: IllegalArgumentException) =>
          EvalProblem.DecodeFailure("ScalusTransaction", e.toString)
        case Some(other) =>
          EvalProblem.ExecutionError("ScalusTransaction.fromCbor", other)
        case None =>
          EvalProblem.ExecutionError("ScalusTransaction.fromCbor", e)
    case e: io.bullet.borer.Borer.Error[?] =>
      EvalProblem.DecodeFailure("ScalusTransaction", e.toString)
    case e: IllegalArgumentException =>
      EvalProblem.DecodeFailure("ScalusTransaction", e.toString)
    case other =>
      EvalProblem.ExecutionError("ScalusTransaction.fromCbor", other)

  /** Decode raw transaction CBOR bytes using Scalus's own Borer decoder (independent of Scarab).
    * Borer codec errors and structural `IllegalArgumentException` checks map to
    * [[EvalProblem.DecodeFailure]]; unexpected runtime defects (including non-`IAE` defects wrapped
    * in `Borer.Error.General`) map to [[EvalProblem.ExecutionError]] so a backend bug cannot
    * satisfy an expected decode failure.
    */
  def decodeScalusTx(cbor: Bytes): Either[EvalProblem, ScalusTransaction] =
    val arr = cbor.toArray
    Either
      .catchOnly[Throwable](ScalusTransaction.fromCbor(arr))
      .leftMap(classifyTxDecodeError)

  /** Convert a Scarab [[LedgerRulesContext]] (built from an Amaru / NDC fixture) into a Scalus
    * `(Context, State)` pair for three-way comparison against `CardanoMutator.transitAll`.
    */
  def fromLedgerRulesContext(
      ctx: LedgerRulesContext
  ): Either[EvalProblem, (ScalusContext, ScalusState)] =
    val era = ctx.clock.horizon.eras.head
    for
      zeroTime <- toLong("era.start.time", ctx.clock.systemStart.posixMillis(era.start.timePs))
      zeroSlot <- toLong("era.start.slot", era.start.slot)
      zeroEpoch <- toLong("era.start.epoch", era.start.epoch)
      slotLen <- toLong("era.slotLength", era.params.slotLengthMillis)
      epochLen <- toLong("era.epochSize", era.params.epochSize)
      slotConfig = SlotConfig(
        zeroTime = zeroTime,
        zeroSlot = zeroSlot,
        slotLength = slotLen,
        epochLength = epochLen,
        zeroEpoch = zeroEpoch
      )
      pair <- fromLedgerState(
        slot = ctx.slot,
        params = ctx.ledger.utxo.gov.curPParams,
        ledger = ctx.ledger,
        treasury = ctx.account.treasury.value,
        network = ctx.judging.globals.networkId,
        slotConfig = slotConfig
      )
    yield pair

  /** Convert a Scarab Conway [[xyz.kd5ujc.scarab.ledger.state.LedgerState]] and environment into a
    * Scalus `(Context, State)` pair.
    */
  def fromLedgerState(
      slot: BigInt,
      params: ProtocolParams,
      ledger: xyz.kd5ujc.scarab.ledger.state.LedgerState[xyz.kd5ujc.scarab.ledger.state.Conway],
      treasury: BigInt,
      network: Network,
      slotConfig: SlotConfig
  ): Either[EvalProblem, (ScalusContext, ScalusState)] =
    for
      pp <- toScalusProtocolParams(params)
      utxos <- ledger.utxo.utxo.utxo.toMap.toVector.traverse { (in, out) =>
        (toScalusTxIn(in), toScalusTxOut(out)).tupled
      }
      deposited <- toCoin("deposited", ledger.utxo.deposited.value)
      fees <- toCoin("fees", ledger.utxo.fees.value)
      donation <- toCoin("donation", ledger.utxo.donation.value)
      treasuryCoin <- toCoin("treasury", treasury)
      slotLong <- toLong("slot", slot)
      accounts <- ledger.cert.dState.accounts.states.toVector.traverse { (cred, acct) =>
        for
          sc <- toScalusCredential(cred)
          bal <- toCoin("account.balance", acct.balance.toBigInt)
          dep <- toCoin("account.deposit", acct.deposit.toBigInt)
          pool <- acct.pool.traverse(toScalusPoolKeyHash)
          drep <- acct.drep.traverse(toScalusDRep)
        yield sc -> ScalusAccountState(bal, dep, pool, drep)
      }
      dreps <- ledger.cert.vState.dreps.toVector.traverse { (cred, st) =>
        for
          sc <- toScalusCredential(cred)
          dep <- toCoin("drep.deposit", st.deposit.toBigInt)
          anchor <- st.anchor.traverse(toScalusAnchor)
          delegs <- st.delegators.toVector.traverse(toScalusCredential)
          exp <- toLong("drep.expiry", st.expiry.toBigInt)
        yield sc -> ScalusDRepState(exp, anchor, dep, delegs.toSet)
      }
      committeeAuth <- ledger.cert.vState.committeeState.creds.toVector.traverse { (cold, auth) =>
        for
          sc <- toScalusCredential(cold)
          sa <- auth match
            case ScarabCommitteeAuth.CommitteeHotCredential(hot) =>
              toScalusCredential(hot).map(ScalusCommitteeAuth.HotCredential(_))
            case ScarabCommitteeAuth.CommitteeMemberResigned(anchor) =>
              anchor.traverse(toScalusAnchor).map(ScalusCommitteeAuth.Resigned(_))
        yield sc -> sa
      }
      dormant <- toLong("numDormantEpochs", ledger.cert.vState.numDormantEpochs.toBigInt)
      net = toScalusNetwork(network)
      pools <- ledger.cert.pState.stakePools.toVector.traverse { (kh, p) =>
        for
          pkh <- toScalusPoolKeyHash(kh)
          reg <- toScalusPoolRegistration(kh, p, net)
          dep <- toCoin("pool.deposit", p.deposit.toBigInt)
        yield (pkh, reg, dep)
      }
      futurePools <- ledger.cert.pState.future.toVector.traverse { (kh, p) =>
        for
          pkh <- toScalusPoolKeyHash(kh)
          reg <- toScalusFuturePoolRegistration(kh, p)
        yield pkh -> reg
      }
      retiring <- ledger.cert.pState.retiring.toVector.traverse { (kh, ep) =>
        (toScalusPoolKeyHash(kh), toLong("retiring", ep.toBigInt)).tupled
      }
      vrfKeyHashes <- ledger.cert.pState.vrfKeyHashes.toVector.traverse { (vrf, nz) =>
        for
          vrfHash <- Either
            .catchOnly[Throwable](VrfKeyHash.fromByteString(ScalusBS.fromArray(vrf.bytes.toArray)))
            .leftMap(e => EvalProblem.DecodeFailure("vrfKeyHashes.key", e.toString))
          count <- toLong("vrfKeyHashes.count", nz.value.toBigInt)
        yield vrfHash -> count
      }
      stakeDist <- ledger.utxo.instantStake.credentialStake.toVector.traverse { (cred, coin) =>
        (toScalusCredential(cred), toCoin("instantStake", coin.toBigInt)).tupled
      }
      certState = ScalusCertState(
        vstate = ScalusVotingState(dreps.toMap, dormant, committeeAuth.toMap),
        pstate = ScalusPoolsState(
          stakePools = pools.map((k, r, _) => k -> r).toMap,
          futureStakePoolParams = futurePools.toMap,
          retiring = retiring.toMap,
          deposits = pools.map((k, _, d) => k -> d).toMap,
          vrfKeyHashes = vrfKeyHashes.toMap
        ),
        dstate = ScalusDelegationState(accounts.toMap)
      )
      govState <- toScalusGovState(ledger.utxo.gov)
      state = ScalusState(
        utxos = utxos.toMap,
        certState = certState,
        deposited = deposited,
        fees = fees,
        govState = govState,
        stakeDistribution = stakeDist.toMap,
        donation = donation
      )
      env = ScalusUtxoEnv(
        slot = slotLong,
        params = pp,
        certState = certState,
        network = net,
        treasury = treasuryCoin
      )
      sCtx = ScalusContext(env = env, slotConfig = slotConfig)
    yield (sCtx, state)

  private def decodeRelays(raw: Bytes): Either[EvalProblem, IndexedSeq[ScalusRelay]] =
    if raw.isEmpty then Right(IndexedSeq.empty)
    else
      val arr = raw.toArray
      Either
        .catchOnly[Throwable](BorerCbor.decode(arr).to[IndexedSeq[ScalusRelay]].value)
        .leftMap(e => EvalProblem.BridgeUnsupported("pool.relays", e.toString))

  private def decodePoolMetadata(
      raw: Option[Bytes]
  ): Either[EvalProblem, Option[ScalusPoolMetadata]] =
    raw.traverse { b =>
      val arr = b.toArray
      Either
        .catchOnly[Throwable](BorerCbor.decode(arr).to[ScalusPoolMetadata].value)
        .leftMap(e => EvalProblem.BridgeUnsupported("pool.metadata", e.toString))
    }

  private def toScalusPoolRegistration(
      poolId: KeyHash[StakePool],
      pool: StakePoolState,
      network: ScalusNetwork
  ): Either[EvalProblem, ScalusCert.PoolRegistration] =
    for
      pkh <- Either
        .catchOnly[Throwable](AddrKeyHash.fromByteString(ScalusBS.fromArray(poolId.bytes.toArray)))
        .leftMap(e => EvalProblem.DecodeFailure("StakePoolState.operator", e.toString))
      vrf <- Either
        .catchOnly[Throwable](VrfKeyHash.fromByteString(ScalusBS.fromArray(pool.vrf.bytes.toArray)))
        .leftMap(e => EvalProblem.DecodeFailure("StakePoolState.vrf", e.toString))
      pledge <- toCoin("pool.pledge", pool.pledge.value)
      cost <- toCoin("pool.cost", pool.cost.value)
      margin <- toUnitInterval("pool.margin", pool.margin)
      rewardCred <- toScalusCredential(pool.accountId)
      owners <- pool.owners.toVector.traverse(o =>
        Either
          .catchOnly[Throwable](AddrKeyHash.fromByteString(ScalusBS.fromArray(o.bytes.toArray)))
          .leftMap(e => EvalProblem.DecodeFailure("StakePoolState.owner", e.toString))
      )
      relays <- decodeRelays(pool.relays)
      metadata <- decodePoolMetadata(pool.metadata)
    yield ScalusCert.PoolRegistration(
      operator = pkh,
      vrfKeyHash = vrf,
      pledge = pledge,
      cost = cost,
      margin = margin,
      rewardAccount = ScalusRewardAccount(
        scalus.cardano.address.StakeAddress(network, toStakePayload(rewardCred))
      ),
      poolOwners = owners.toSet,
      relays = relays,
      poolMetadata = metadata
    )

  private def toScalusFuturePoolRegistration(
      poolId: KeyHash[StakePool],
      pool: xyz.kd5ujc.scarab.ledger.state.StakePoolParams
  ): Either[EvalProblem, ScalusCert.PoolRegistration] =
    for
      pkh <- Either
        .catchOnly[Throwable](AddrKeyHash.fromByteString(ScalusBS.fromArray(poolId.bytes.toArray)))
        .leftMap(e => EvalProblem.DecodeFailure("StakePoolParams.operator", e.toString))
      vrf <- Either
        .catchOnly[Throwable](VrfKeyHash.fromByteString(ScalusBS.fromArray(pool.vrf.bytes.toArray)))
        .leftMap(e => EvalProblem.DecodeFailure("StakePoolParams.vrf", e.toString))
      pledge <- toCoin("futurePool.pledge", pool.pledge.value)
      cost <- toCoin("futurePool.cost", pool.cost.value)
      margin <- toUnitInterval("futurePool.margin", pool.margin.rational)
      rewardCred <- toScalusCredential(pool.accountAddress.id.credential)
      owners <- pool.owners.toVector.traverse(o =>
        Either
          .catchOnly[Throwable](AddrKeyHash.fromByteString(ScalusBS.fromArray(o.bytes.toArray)))
          .leftMap(e => EvalProblem.DecodeFailure("StakePoolParams.owner", e.toString))
      )
      relays <- decodeRelays(pool.relays)
      metadata <- decodePoolMetadata(pool.metadata.map(_.bytes))
    yield ScalusCert.PoolRegistration(
      operator = pkh,
      vrfKeyHash = vrf,
      pledge = pledge,
      cost = cost,
      margin = margin,
      rewardAccount = ScalusRewardAccount(
        scalus.cardano.address.StakeAddress(
          toScalusNetwork(pool.accountAddress.networkId),
          toStakePayload(rewardCred)
        )
      ),
      poolOwners = owners.toSet,
      relays = relays,
      poolMetadata = metadata
    )

  private def toStakePayload(
      cred: ScalusCredential
  ): scalus.cardano.address.StakePayload = cred match
    case ScalusCredential.KeyHash(kh) =>
      scalus.cardano.address.StakePayload.Stake(StakeKeyHash.fromByteString(kh))
    case ScalusCredential.ScriptHash(sh) =>
      scalus.cardano.address.StakePayload.Script(sh)

  private def toScalusVote(v: xyz.kd5ujc.scarab.ledger.Vote): ScalusVote = v match
    case xyz.kd5ujc.scarab.ledger.Vote.No      => ScalusVote.No
    case xyz.kd5ujc.scarab.ledger.Vote.Yes     => ScalusVote.Yes
    case xyz.kd5ujc.scarab.ledger.Vote.Abstain => ScalusVote.Abstain

  private def toScalusProposalProcedure(
      proposal: xyz.kd5ujc.scarab.ledger.Proposal
  ): Either[EvalProblem, ScalusProposalProcedure] =
    given xyz.kd5ujc.scarab.ledger.state.ProtVer =
      xyz.kd5ujc.scarab.storage.haskell.state.Versions.eraLow(
        xyz.kd5ujc.scarab.ledger.state.ShelleyBasedEra.SConway
      )
    for
      bytes <- xyz.kd5ujc.scarab.storage.haskell.state.ConwayCodecs.proposal
        .write(proposal)
        .leftMap(e => EvalProblem.DecodeFailure("ProposalProcedure.encode", e.toString))
      arr = bytes.toArray
      proc <- Either
        .catchOnly[Throwable](BorerCbor.decode(arr).to[ScalusProposalProcedure].value)
        .leftMap(e => EvalProblem.DecodeFailure("ProposalProcedure", e.toString))
    yield proc

  private def toScalusGovState(
      gov: xyz.kd5ujc.scarab.ledger.state.ConwayGovState
  ): Either[EvalProblem, ScalusGovState] =
    for
      committee <- gov.committee.traverse { c =>
        for
          members <- c.members.toVector.traverse { (cold, exp) =>
            (toScalusLedgerCredential(cold), toLong("committee.term", exp)).tupled
          }
          quorum <- toUnitInterval("committee.quorum", c.threshold)
        yield ScalusCommittee(members.toMap, quorum)
      }
      anchor <- toScalusAnchor(gov.constitution.anchor)
      script <- gov.constitution.script.traverse(sh =>
        Either
          .catchOnly[Throwable](ScriptHash.fromByteString(ScalusBS.fromArray(sh.toArray)))
          .leftMap(e => EvalProblem.DecodeFailure("constitution.script", e.toString))
      )
      storedProps = xyz.kd5ujc.scarab.ledger.era.conway.ConwayProposals.toStored(gov.proposals)
      proposals <- storedProps.actions.traverse { gas =>
        for
          id <- toScalusGovActionId(gas.id)
          ccVotes <- gas.committeeVotes.toVector.traverse { (cred, v) =>
            toScalusLedgerCredential(cred).map(_ -> toScalusVote(v))
          }
          drepVotes <- gas.drepVotes.toVector.traverse { (cred, v) =>
            toScalusLedgerCredential(cred).map(_ -> toScalusVote(v))
          }
          spoVotes <- gas.poolVotes.toVector.traverse { (pkh, v) =>
            Either
              .catchOnly[Throwable](PoolKeyHash.fromByteString(ScalusBS.fromArray(pkh.toArray)))
              .leftMap(e => EvalProblem.DecodeFailure("proposal.spoVote", e.toString))
              .map(_ -> toScalusVote(v))
          }
          proc <- toScalusProposalProcedure(gas.proposal)
          proposedIn <- toLong("proposal.proposedIn", gas.proposedIn)
          expiresAfter <- toLong("proposal.expiresAfter", gas.expiresAfter)
        yield ScalusGovActionState(
          id = id,
          committeeVotes = ccVotes.toMap,
          drepVotes = drepVotes.toMap,
          spoVotes = spoVotes.toMap,
          procedure = proc,
          proposedIn = proposedIn,
          expiresAfter = expiresAfter
        )
      }
      roots <- for
        pp <- storedProps.roots.paramUpdate.traverse(toScalusGovActionId)
        hf <- storedProps.roots.hardFork.traverse(toScalusGovActionId)
        cm <- storedProps.roots.committee.traverse(toScalusGovActionId)
        cn <- storedProps.roots.constitution.traverse(toScalusGovActionId)
      yield ScalusGovRoots(pp, hf, cm, cn)
    yield ScalusGovState(
      proposals = proposals,
      roots = roots,
      committee = committee,
      constitution = ScalusConstitution(anchor, script)
    )

  /** Run Scalus `CardanoMutator.transitAll` and extract its Haskell-style ledger predicate names.
    */
  def runScalusTransitAll(
      ctx: ScalusContext,
      state: ScalusState,
      tx: ScalusTransaction
  ): Either[EvalProblem, Either[Vector[String], ScalusState]] =
    Either
      .catchOnly[Throwable](CardanoMutator.transitAll(ctx, state, tx))
      .leftMap(EvalProblem.ExecutionError("CardanoMutator.transitAll", _))
      .map(
        _.leftMap(exs =>
          exs.toVector.flatMap(scalus.cardano.ledger.TransactionException.ledgerNames)
        )
      )
