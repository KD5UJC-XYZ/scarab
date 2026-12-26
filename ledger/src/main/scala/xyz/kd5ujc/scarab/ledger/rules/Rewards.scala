// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.rules

import cats.syntax.all.*
import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.protocol.StateLayout

/** The reward calculation (`createRUpd`: `startStep` and `completeRupd` of `Shelley/LedgerState/
  * PulsingReward.hs:89,242,284` (cardano-ledger f649f975), `mkPoolRewardInfo` `Rewards.hs:331`,
  * `rewardOnePoolMember` `291` and the reward formulas of `Shelley/Rewards.hs:86-190`), in exact
  * rational arithmetic.
  *
  * The pure start/pulse/complete machine mirrors the reference: captured inputs are immutable, and
  * each normal pulse consumes a bounded prefix in credential order. The result is attributed: each
  * credential's rewards are a set of [[Reward]] s that name the pool they came from and whether as
  * leader or as member. The native update retains this per-pool attribution through application.
  *
  * Pool-performance likelihoods use the reference Double computation, on the reference's libm,
  * rounded to Float; completion combines their captured values with previous history, including
  * imported updates.
  */
object Rewards:

  /** `x %? y` (`BaseTypes.hs`): the ratio, zero where the denominator is. */
  private def ratio(n: BigInt, d: BigInt): Rational =
    if d.signum == 0 then Rational.zero else Rational(n, d)

  private val Eighty = Rational(4, 5)

  // The reference converts each rational directly to Double, rather than rounding its numerator
  // and denominator separately. Eighty decimal digits distinguish the Double rounding boundaries
  // for the bounded ledger stake/parameter fractions (Word64 numerator and denominator). ARI-1: the
  // reference's own floating point, the `realToFrac`s of `leaderProbability` (`PoolRank.hs:126-132`,
  // cardano-ledger f649f975).
  private val doublePrecision = new java.math.MathContext(80)
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  private[ledger] def asDouble(r: Rational): Double =
    new java.math.BigDecimal(r.numerator.bigInteger)
      .divide(new java.math.BigDecimal(r.denominator.bigInteger), doublePrecision)
      .doubleValue

  /** `leaderProbability` and `likelihood` (`PoolRank.hs:125-178`, shelley 1.19.0.1). Every snapshot
    * pool contributes, including pools that produced no blocks. Keep the reference's operation
    * order, Double logarithms and final Float rounding; this is ranking data, not monetary maths.
    * `pow` and `log` are the release node's own, musl's ([[MuslMath]]): the JVM's differ in the
    * last bit, and for a tiny stake `1 - pow(...)` magnifies that into different Float samples
    * (#1003). ARI-1: the reference's own floating point (`PoolRank.hs:126-172`, cardano-ledger
    * f649f975).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  private[ledger] def likelihood(
      made: BigInt,
      stake: Rational,
      active: Double,
      d: Double,
      slots: BigInt
  ): Likelihood =
    val t = (1.0 - MuslMath.pow(1.0 - active, asDouble(stake))) * (1.0 - d)
    val n = made.toDouble
    // `unEpochSize` subtraction is Word64 subtraction in the reference.
    val m = ((slots - made) & ((BigInt(1) << 64) - 1)).toDouble
    Likelihood(Vector.tabulate(100) { i =>
      val x = (i.toDouble + 0.5) / 100.0
      LogWeight((n * MuslMath.log(x) + m * MuslMath.log(1.0 - t * x)).toFloat)
    })

  /** `hardforkAllegraAggregatedRewards` (`HardForks.hs`): from protocol version 3 a credential gets
    * all its rewards.
    */
  private def aggregated(major: BigInt): Boolean = major >= 3

  /** `hardforkBabbageForgoRewardPrefilter`: from 7 the rewards of accounts that were not registered
    * when the calculation started are not filtered out.
    */
  private def forgoPrefilter(major: BigInt): Boolean = major >= 7

  /** `filterRewards` (`Rewards.hs:170`, cardano-ledger f649f975): the rewards that are delivered.
    * Before Allegra a credential earning from several sources got only the least
    * (`Set.deleteFindMin`; the leader reward sorts before the member rewards, then by pool).
    */
  private def delivered(major: BigInt, rewards: RewardSet): Iterable[Reward] =
    if aggregated(major) then rewards.rewards else rewards.rewards.headOption

  /** `aggregateRewards` (`Rewards.hs:186`, cardano-ledger f649f975): sum Coin amounts for each
    * credential in its order.
    */
  def aggregate(
      major: BigInt,
      rs: Iterable[(Credential[Staking], RewardSet)]
  ): Vector[(Credential[Staking], Coin)] =
    rs.iterator.map { (credential, rewards) =>
      credential -> Coin(delivered(major, rewards).foldLeft(BigInt(0))(_ + _.rewardAmount.value))
    }.toVector

  /** `aggregateCompactRewards` (`Shelley/Rewards.hs:205–210`, cardano-ledger f649f975): convert
    * each delivered reward before the compact fold. A negative or oversized individual reward still
    * fails conversion.
    */
  def aggregateCompact(
      major: BigInt,
      rs: Iterable[(Credential[Staking], RewardSet)]
  ): Either[VocabError, SortedMap[Credential[Staking], CompactCoin]] =
    rs.toList
      .traverse { (credential, rewards) =>
        delivered(major, rewards).toList
          .foldLeftM(CompactCoin.zero)((sum, reward) =>
            CompactCoin.fromCoin(reward.rewardAmount).map(sum.add(_))
          )
          .map(credential -> _)
      }
      .map(Sorted.map(_))

  /** `sumRewards` (`Rewards.hs:159`, cardano-ledger f649f975). */
  def total(major: BigInt, rs: Iterable[(Credential[Staking], RewardSet)]): BigInt =
    rs.iterator.foldLeft(BigInt(0))((sum, entry) =>
      sum + delivered(major, entry._2).foldLeft(BigInt(0))(_ + _.rewardAmount.value)
    )

  /** `maxPool'` (`State/SnapShots.hs:141-163`, cardano-ledger 9df9f98c): the most a pool of
    * relative stake `sigma` and relative pledge `pledge` can earn of the pot `r`. Its relative
    * stake is capped at the saturation point and, where the parameters set a pledge leverage
    * (Dijkstra's `ppMaxPledgeLeverage`, CIP-50; none before Dijkstra, `ppMaxPledgeLeverageG` 's
    * default, `Core/PParams.hs:511-514`), at `leverage * pledge`.
    */
  def maxPool(
      a0: Rational,
      nOpt: BigInt,
      r: BigInt,
      sigma: Rational,
      pledge: Rational,
      leverage: Option[Rational]
  ): BigInt =
    if nOpt <= 0 then BigInt(0)
    else
      val z0 = Rational(1, nOpt)
      val sigma1 = leverage.fold(sigma.min(z0))(l => sigma.min(z0).min(l * pledge))
      val p1 = pledge.min(z0)
      val factor1 = Rational(r) / (Rational.one + a0)
      val factor4 = (z0 - sigma1) / z0
      val factor3 = (sigma1 - p1 * factor4) / z0
      val factor2 = sigma1 + p1 * a0 * factor3
      (factor1 * factor2).floor

  /** `calcStakePoolOperatorReward` (`Rewards.hs:110`, cardano-ledger f649f975). */
  def operatorReward(
      pot: BigInt,
      cost: BigInt,
      margin: Rational,
      owners: Rational,
      sigma: Rational
  ): BigInt =
    if pot <= cost then pot
    else cost + (Rational(pot - cost) * (margin + (Rational.one - margin) * owners / sigma)).floor

  /** `calcStakePoolMemberReward` (`Rewards.hs:140`, cardano-ledger f649f975). */
  def memberReward(
      pot: BigInt,
      cost: BigInt,
      margin: Rational,
      share: Rational,
      sigma: Rational
  ): BigInt =
    if pot <= cost then BigInt(0)
    else (Rational(pot - cost) * (Rational.one - margin) * share / sigma).floor

  /** The decentralisation parameter of the reward calculation (`ppDG`): Babbage removed `d`. */
  private def decentralisation[E <: EraTag](p: xyz.kd5ujc.scarab.ledger.ProtocolParams)(using
      era: ShelleyBasedEra[E]
  ): Rational = era match
    case ShelleyBasedEra.SBabbage | ShelleyBasedEra.SConway | ShelleyBasedEra.SDijkstra =>
      Rational.zero
    case ShelleyBasedEra.SShelley | ShelleyBasedEra.SAllegra | ShelleyBasedEra.SMary |
        ShelleyBasedEra.SAlonzo =>
      p.d

  /** `createRUpd` (`PulsingReward.hs:284`, cardano-ledger f649f975) for the epoch state `es` and
    * the blocks of the previous epoch `blocks`: the reward update that is applied at the next
    * boundary.
    */
  def start[E <: EraTag](es: EpochState[E], blocks: BlocksMade, globals: Globals, epoch: BigInt)(
      using ShelleyBasedEra[E]
  ): Either[VocabError, PulsingRewUpdate] =
    val pr = EraLedger.prevPParams(es.ls.utxo.gov)
    val major = pr.protocolMajor
    val go = es.snapshots.go
    val reserves = es.chainAccount.reserves.value
    val fee = es.snapshots.fee.value
    val d = decentralisation[E](pr)
    val slotsPerEpoch = globals.geometry.epochSlots(epoch)
    val expectedBlocks =
      ((Rational.one - d) * globals.activeSlotCoeff * Rational(slotsPerEpoch)).floor
    val blocksMade = blocks.blocks.valuesIterator.foldLeft(BigInt(0))(_ + _.toBigInt)
    val eta =
      if d >= Eighty then Rational.one
      else ratio(blocksMade, expectedBlocks)
    val deltaR1 = (Rational.one.min(eta) * pr.rho * Rational(reserves)).floor
    val potTotal = fee + deltaR1
    val deltaT1 = (pr.tau * Rational(potTotal)).floor
    val pot = potTotal - deltaT1
    val totalStake = globals.maxLovelaceSupply - reserves
    val totalActive = go.totalActiveStake.value.value
    val registered = EraLedger.registered(es.ls)
    // `pr ^. ppMinPoolCostL` and `pr ^. ppMinPoolMarginG` (`PulsingReward.hs:204-205`,
    // cardano-ledger 2db03976), fields of the Leios layout only, which the state's snapshots name
    val minimums = es.snapshots.layout.stateLayout match
      case StateLayout.Node11_1 => RewardFreeVars.Minimums.Node11_1
      // none in the 11.2 layout either, whose rewards use no minimum (cardano-ledger 29a7d656
      // `Shelley/RewardUpdate.hs:210-215`, `Shelley/Rewards.hs`), and whose `maxPool'` reads no
      // pledge leverage before Dijkstra (`ppMaxPledgeLeverageG`, `Core/PParams.hs:511-514`)
      case StateLayout.Node11_2 => RewardFreeVars.Minimums.Node11_2
      case StateLayout.Leios =>
        RewardFreeVars.Minimums.Leios(Coin(pr.minPoolCost), pr.minPoolMargin)
      case StateLayout.Node12 =>
        RewardFreeVars.Minimums.Node12(Coin(pr.minPoolCost), pr.minPoolMargin)

    // `mkPoolRewardInfo`: only block-producing pools participate in monetary rewards.
    val infos = go.pools.iterator.toVector.flatTraverse { (id, spss) =>
      blocks.blocks.get(id).toVector.traverse { made =>
        val sigma = ratio(spss.stake.toBigInt, totalStake)
        val sigmaA = ratio(spss.stake.toBigInt, totalActive)
        val ownersStake = spss.selfDelegatedOwnersStake.value
        val maxP =
          if spss.pledge.value <= ownersStake then
            maxPool(
              pr.a0,
              pr.nOpt,
              pot,
              sigma,
              ratio(spss.pledge.value, totalStake),
              pr.maxPledgeLeverage
            )
          else BigInt(0)
        val performance =
          if sigmaA.isZero then Rational.zero
          else if d < Eighty then ratio(made.toBigInt, blocksMade.max(1)) / sigmaA
          else Rational.one
        val poolPot = (performance * Rational(maxP)).floor
        val (cost, margin) = minimums.effective(major, spss.cost.value, spss.margin)
        for
          blockCount <- RewardBlockCount.fromBigInt(made.toBigInt)
          rewardPot = Coin(poolPot)
          leader = Coin(
            operatorReward(
              poolPot,
              cost,
              margin,
              ratio(ownersStake, totalStake),
              sigma
            )
          )
        yield id -> PoolRewardInfo(sigma, rewardPot, spss, blockCount, LeaderOnlyReward(id, leader))
      }
    }
    for
      version <- ProtVer.fromBigInt(pr.protocolMajor, pr.protocolMinor)
      pools <- infos.map(Sorted.map(_))
      leaders = pools.valuesIterator.foldLeft(Sorted.empty[Credential[Staking], RewardSet]) {
        (rs, info) =>
          val account = info.snapshot.accountId
          if forgoPrefilter(major) || registered.contains(account) then
            val reward = Reward(RewardType.LeaderReward, info.leader.pool, info.leader.amount)
            rs.updated(account, RewardSet(rs.getOrElse(account, RewardSet.empty).rewards + reward))
          else rs
      }
      security <- RewardPulseSize.fromBigInt(globals.securityParameter.value.toBigInt)
      size <- RewardPulseSize.fromBigInt(
        ((BigInt(go.activeStake.entries.size) + 4 * BigInt(security.value) - 1) /
          (4 * BigInt(security.value))).max(1)
      )
      stake = Coin(totalStake)
      deltaR = Coin(deltaR1)
      r = Coin(pot)
      deltaT = Coin(deltaT1)
    yield PulsingRewUpdate.Pulsing(
      RewardSnapShot(
        es.snapshots.fee,
        version,
        es.nonMyopic,
        deltaR,
        r,
        deltaT,
        likelihoods(go.pools, blocks, globals.activeSlotCoeff, d, totalStake, slotsPerEpoch),
        leaders
      ),
      RewardPulser(
        size,
        RewardFreeVars(registered, stake, version, minimums, pools),
        go.activeStake.entries,
        RewardAns.empty
      )
    )

  private def member(
      free: RewardFreeVars,
      credential: Credential[Staking],
      swd: StakeWithDelegation
  ): Either[VocabError, Option[Reward]] =
    free.pools.get(swd.delegation) match
      case None => Right(None)
      case Some(info) =>
        val owner = credential match
          case Credential.KeyHashObj(h)    => info.snapshot.selfDelegatedOwners.contains(h)
          case Credential.ScriptHashObj(_) => false
        if free.totalStake.value == 0 || owner ||
          (!forgoPrefilter(free.protocolVersion.major.toBigInt) && !free.registered.contains(
            credential
          ))
        then Right(None)
        else
          val (cost, margin) = free.minimums.effective(
            free.protocolVersion.major.toBigInt,
            info.snapshot.cost.value,
            info.snapshot.margin
          )
          memberOf(free, swd, info, cost, margin)

  /** `rewardOnePoolMember` 's reward of a member of `info` 's pool with the effective `cost` and
    * `margin` ([[RewardFreeVars.Minimums.effective]]).
    */
  private def memberOf(
      free: RewardFreeVars,
      swd: StakeWithDelegation,
      info: PoolRewardInfo,
      cost: BigInt,
      margin: Rational
  ): Either[VocabError, Option[Reward]] =
    if info.pot.value > cost && info.relativeStake.numerator.signum <= 0
    then Left(VocabError.InvalidRewardRelativeStake(info.relativeStake))
    else
      val amount = memberReward(
        info.pot.value,
        cost,
        margin,
        ratio(swd.stake.value.toBigInt, free.totalStake.value),
        info.relativeStake
      )
      if amount == 0 then Right(None)
      else Right(Some(Reward(RewardType.MemberReward, swd.delegation, Coin(amount))))

  private def members(
      pulser: RewardPulser,
      source: Iterable[(Credential[Staking], StakeWithDelegation)]
  ): Either[VocabError, RewardAns] =
    source.iterator.toVector.foldLeftM(pulser.answer.copy(recent = Sorted.empty)) {
      case (answer, (credential, swd)) =>
        member(pulser.free, credential, swd).map {
          case None => answer
          case Some(reward) =>
            val single = SingletonReward(reward)
            RewardAns(
              answer.accumulated.updated(credential, single),
              answer.recent.updated(credential, single.asSet)
            )
        }
    }

  /** Each snapshot pool's `likelihood` of `leaderProbability asc sigma (pr ^. ppDG)`
    * (`makeLikelihoods`, `PulsingReward.hs:162-174`, cardano-ledger f649f975): every pool of the
    * snapshot, one without blocks with none. ARI-1: the coefficients are the reference's own
    * `Double` s.
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  private def likelihoods(
      pools: SortedMap[KeyHash[StakePool], StakePoolSnapShot],
      blocks: BlocksMade,
      activeSlotCoeff: Rational,
      d: Rational,
      totalStake: BigInt,
      slots: BigInt
  ): SortedMap[KeyHash[StakePool], Likelihood] =
    val activeProbability = asDouble(activeSlotCoeff)
    val decentralisationProbability = asDouble(d)
    pools.transform { (id, pool) =>
      likelihood(
        blocks.blocks.get(id).fold(BigInt(0))(_.toBigInt),
        ratio(pool.stake.toBigInt, totalStake),
        activeProbability,
        decentralisationProbability,
        slots
      )
    }

  /** `performance` of `updateNonMyopic` (`PulsingReward.hs:316-329`, cardano-ledger f649f975): the
    * pool's history decayed by `decayFactor`, 0.9 (`PulsingReward.hs:308-309`; `applyDecay`,
    * `PoolRank.hs:175-178`), or `mempty` without one, then `<>` with the new likelihood
    * (`PoolRank.hs:110-115`). ARI-1: the reference's own `Float` s.
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  private def performance(history: Option[Likelihood], current: Likelihood): Likelihood =
    val decayed = history
      .fold(Vector.fill(100)(LogWeight(0f)))(_.weights.map(w => LogWeight(0.9f * w.float)))
    Likelihood(
      LogWeight.normalise(decayed.zip(current.weights).map((a, b) => LogWeight(a.float + b.float)))
    )

  /** `pulseStep`: the call after the last member pulse completes the update. */
  def pulse(update: PulsingRewUpdate): Either[VocabError, PulsingRewUpdate] = update match
    case c: PulsingRewUpdate.Complete => Right(c)
    case p @ PulsingRewUpdate.Pulsing(_, pulser) if pulser.remaining.isEmpty =>
      complete(p).map(PulsingRewUpdate.Complete(_))
    case PulsingRewUpdate.Pulsing(snapshot, pulser) =>
      val (prefix, suffix) =
        pulser.remaining.splitAt(pulser.size.value.min(Int.MaxValue.toLong).toInt)
      members(pulser, prefix).map(answer =>
        PulsingRewUpdate.Pulsing(snapshot, pulser.copy(remaining = suffix, answer = answer))
      )

  /** `completeRupd`: finish any remaining prefix, merge leaders and balance the pots. */
  def complete(update: PulsingRewUpdate): Either[VocabError, RewardUpdate] = update match
    case PulsingRewUpdate.Complete(result) => Right(result)
    case PulsingRewUpdate.Pulsing(snapshot, pulser) =>
      members(pulser, pulser.remaining).map { answer =>
        val memberRewards = SingletonReward.asSets(answer.accumulated)
        val rs = snapshot.leaders.foldLeft(memberRewards) { case (out, (c, rewards)) =>
          out.updated(c, RewardSet(out.getOrElse(c, RewardSet.empty).rewards ++ rewards.rewards))
        }
        val deltaR2 = snapshot.r.value - total(snapshot.protocolVersion.major.toBigInt, rs)
        // `updateNonMyopic` maps the new keys only, including the empty-map case.
        val nonMyopic = NonMyopic(
          snapshot.likelihoods.transform((pool, current) =>
            performance(snapshot.nonMyopic.likelihoods.get(pool), current)
          ),
          snapshot.r
        )
        RewardUpdate(
          DeltaCoin(snapshot.deltaT1.value),
          DeltaCoin(-snapshot.deltaR1.value + deltaR2),
          rs,
          DeltaCoin(-snapshot.fees.value),
          nonMyopic
        )
      }

  /** Eager reference for tools: the same machine completed without intermediate ticks. */
  def update[E <: EraTag](es: EpochState[E], blocks: BlocksMade, globals: Globals, epoch: BigInt)(
      using ShelleyBasedEra[E]
  ): Either[VocabError, RewardUpdate] = start(es, blocks, globals, epoch).flatMap(complete)
