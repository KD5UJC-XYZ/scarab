// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.ledger.state

import cats.{Eq, Order, Show}
import cats.derived.*
import cats.syntax.show.*
import monocle.{Focus, Lens, Prism}
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.Rational
import xyz.kd5ujc.scarab.protocol.{LayoutPart, StateLayout}

// The reward side of the epoch state: the non-myopic pool ranking, the reward update of the epoch
// boundary and the state it is held in while it is computed. Sources: `Shelley/PoolRank.hs`,
// `Shelley/RewardUpdate.hs` (shelley impl 1.19.0.1 of the pinned ledger) and
// `cardano-ledger-core/.../Rewards.hs`.

/** `LogWeight` (`Shelley/PoolRank.hs:88` (cardano-ledger f649f975),
  * `newtype LogWeight = LogWeight Float`): the logarithm of one sample of a pool's likelihood. A
  * 32-bit float, and encoded as one (`deriving EncCBOR` of `Float`; only `PerformanceEstimate`,
  * `PoolRank.hs:222-229`, is a `Double`, and it is not part of the state). `Eq` is the IEEE one of
  * `Float`, as in Haskell: `NaN` is not equal to itself and `0.0 == -0.0`, so the generators of the
  * mirror produce finite values only. ARI-1: the reference's own floating point.
  */
@SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
opaque type LogWeight = Float

// Each member below is a kept site of ARI-1: it holds a `Float`, as `LogWeight` is one.
object LogWeight:
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  def apply(value: Float): LogWeight = value

  extension (w: LogWeight)
    @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
    def float: Float = w

  /** `normalizeLikelihood` (`PoolRank.hs:121-123`, cardano-ledger f649f975): every weight less the
    * least; empty is itself (Haskell's `minimum` is partial there).
    */
  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  def normalise(ws: Vector[LogWeight]): Vector[LogWeight] =
    ws.minOption(using Ordering.Float.IeeeOrdering).fold(ws)(least => ws.map(_ - least))

  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  given Eq[LogWeight] = Eq.instance((a, b) => a == b)

  @SuppressWarnings(Array("xyz.kd5ujc.scarab.warts.FloatingPointInLedger"))
  given Show[LogWeight] = Show.show(_.toString)

/** `Likelihood` (`Shelley/PoolRank.hs:101-103` (cardano-ledger f649f975), a `StrictSeq LogWeight`):
  * the likelihood samples of one pool, 100 of them (`samplePositions`, `PoolRank.hs:134-135`) when
  * the node computes it. `Eq` is the Haskell one (`PoolRank.hs:107-108`): the normalised sequences
  * are compared, so two likelihoods that differ by a constant are equal. (Haskell's `Ord` is the
  * derived one on the raw sequence, which that `Eq` disagrees with; the mirror has no use for it
  * and offers none.)
  */
final case class Likelihood(weights: Vector[LogWeight])

object Likelihood:
  extension (l: Likelihood) def normalised: Likelihood = Likelihood(LogWeight.normalise(l.weights))

  given Eq[Likelihood] =
    Eq.instance((a, b) => Eq[Vector[LogWeight]].eqv(a.normalised.weights, b.normalised.weights))

  given Show[Likelihood] = Show.show(l => s"Likelihood(${l.weights.show})")

/** `NonMyopic` (`Shelley/PoolRank.hs:231-236` (cardano-ledger f649f975), encoding `245-250`:
  * `array(2)[likelihoods, pot]`): the data of the pool ranking (`getNonMyopicMemberRewards`), which
  * is not part of the protocol. Reward start captures new pool likelihoods. Completion updates the
  * pot and combines them with the previous history, including imported pending updates.
  */
final case class NonMyopic(
    likelihoods: SortedMap[KeyHash[StakePool], Likelihood],
    rewardPot: Coin
) derives Eq,
      Show,
      Diff

object NonMyopic:
  /** `def` (`PoolRank.hs:238-239`, cardano-ledger f649f975). */
  val empty: NonMyopic = NonMyopic(Sorted.empty, Coin.zero)

  val likelihoods: Lens[NonMyopic, SortedMap[KeyHash[StakePool], Likelihood]] =
    Focus[NonMyopic](_.likelihoods)
  val rewardPot: Lens[NonMyopic, Coin] = Focus[NonMyopic](_.rewardPot)

/** `RewardType` (`Rewards.hs:41-42` (cardano-ledger f649f975), encoded as the word 0 or 1,
  * `50-52`).
  */
enum RewardType derives Eq, Show, Diff:
  case MemberReward, LeaderReward

/** `Reward` (`cardano-ledger-core/.../Rewards.hs:68-72` (cardano-ledger f649f975), encoding
  * `89-91`: `array(3)`): a reward of one stake pool, to a member or to the leader (the owner), in
  * lovelace.
  */
final case class Reward(rewardType: RewardType, rewardPool: KeyHash[StakePool], rewardAmount: Coin)
    derives Eq,
      Show,
      Diff

object Reward:
  /** The Haskell `Ord Reward` (`Rewards.hs:76-83`, cardano-ledger f649f975): member rewards sort
    * above leader rewards (the reverse of the constructors), then by pool, and the amount does not
    * count, so a set holds one reward per type and pool. Not an `Order` given, because it disagrees
    * with the structural `Eq`; a [[RewardSet]] is built with it and nothing else sorts by it.
    */
  val ordering: Order[Reward] = Order.from { (a, b) =>
    (a.rewardType, b.rewardType) match
      case (RewardType.MemberReward, RewardType.LeaderReward) => 1
      case (RewardType.LeaderReward, RewardType.MemberReward) => -1
      case _ => Order[KeyHash[StakePool]].compare(a.rewardPool, b.rewardPool)
  }

  val rewardType: Lens[Reward, RewardType] = Focus[Reward](_.rewardType)
  val rewardPool: Lens[Reward, KeyHash[StakePool]] = Focus[Reward](_.rewardPool)
  val rewardAmount: Lens[Reward, Coin] = Focus[Reward](_.rewardAmount)

/** `Set Reward`: the rewards one credential receives, ordered by [[Reward.ordering]] by
  * construction (so it is also the order of its encoding).
  */
opaque type RewardSet = SortedSet[Reward]

object RewardSet:
  def apply(rewards: IterableOnce[Reward]): RewardSet =
    Sorted.set(rewards)(using Reward.ordering)

  val empty: RewardSet = apply(Nil)

  extension (s: RewardSet) def rewards: SortedSet[Reward] = s

  // `Eq (Set a)` of containers 0.6.7, the version cardano-node 11.1.3 links
  // (`Data/Set/Internal.hs:1221-1222`): the sizes, then the members in ascending order, each whole
  // by the derived `Eq Reward`, which counts the amount (`Rewards.hs:73`, cardano-ledger f649f975).
  // Not the sorted set's own `equals`, which finds members by `Reward.ordering` and so does not see
  // the amount.
  given Eq[RewardSet] =
    Eq.instance((a, b) => a.sizeIs == b.size && a.iterator.corresponds(b)(Eq[Reward].eqv))
  given Show[RewardSet] = Show.show(s => s"RewardSet(${s.toList.map(_.show).mkString(", ")})")

/** `RewardUpdate` (`Shelley/RewardUpdate.hs:111-117` (cardano-ledger f649f975), encoding `125-132`:
  * `array(5)`): the change of the treasury, the reserves and the fees, and the rewards of each
  * credential, computed for the next boundary. The encoding writes `deltaR` and `deltaF` negated
  * (`invert`, `129,131`); the mirror holds them as they are in memory, and the codec is where the
  * sign is flipped.
  */
final case class RewardUpdate(
    deltaT: DeltaCoin,
    deltaR: DeltaCoin,
    rs: SortedMap[Credential[Staking], RewardSet],
    deltaF: DeltaCoin,
    nonMyopic: NonMyopic
) derives Eq,
      Show,
      Diff

object RewardUpdate:
  /** `emptyRewardUpdate` (`RewardUpdate.hs:154-156`, cardano-ledger f649f975). */
  val empty: RewardUpdate =
    RewardUpdate(DeltaCoin(0), DeltaCoin(0), Sorted.empty, DeltaCoin(0), NonMyopic.empty)

  val deltaT: Lens[RewardUpdate, DeltaCoin] = Focus[RewardUpdate](_.deltaT)
  val deltaR: Lens[RewardUpdate, DeltaCoin] = Focus[RewardUpdate](_.deltaR)
  val rs: Lens[RewardUpdate, SortedMap[Credential[Staking], RewardSet]] = Focus[RewardUpdate](_.rs)
  val deltaF: Lens[RewardUpdate, DeltaCoin] = Focus[RewardUpdate](_.deltaF)
  val nonMyopic: Lens[RewardUpdate, NonMyopic] = Focus[RewardUpdate](_.nonMyopic)

/** `ProtVer` (`BaseTypes.hs:211-212` (cardano-ledger f649f975), encoded as the two numbers in
  * sequence, `CBORGroup`): the protocol version. Haskell bounds the major version (`Version`) and
  * the minor is a `Word32`; both are widened to a word here, and the codec is where the range is
  * checked.
  */
final case class ProtVer(major: Word64, minor: Word64) derives Eq, Show, Diff

object ProtVer:
  /** The pinned ledger's Version major and Word32 minor, before storing parameters in a pulser. */
  def fromBigInt(major: BigInt, minor: BigInt): Either[VocabError, ProtVer] =
    for
      _ <- Either.cond(
        major >= 0 && major <= 13,
        (),
        VocabError.OutOfRange(VocabError.Kind.ProtocolMajor, major)
      )
      _ <- Either.cond(
        minor >= 0 && minor <= ((BigInt(1) << 32) - 1),
        (),
        VocabError.OutOfRange(VocabError.Kind.ProtocolMinor, minor)
      )
    yield ProtVer(Word64.fromUnsigned(major.toLong), Word64.fromUnsigned(minor.toLong))

  val major: Lens[ProtVer, Word64] = Focus[ProtVer](_.major)
  val minor: Lens[ProtVer, Word64] = Focus[ProtVer](_.minor)

/** `RewardSnapShot` (`RewardUpdate.hs:161-170` (cardano-ledger f649f975), encoding `177-189`:
  * `array(8)`): what the pulsing reward calculation was started from.
  */
final case class RewardSnapShot(
    fees: Coin,
    protocolVersion: ProtVer,
    nonMyopic: NonMyopic,
    deltaR1: Coin,
    r: Coin,
    deltaT1: Coin,
    likelihoods: SortedMap[KeyHash[StakePool], Likelihood],
    leaders: SortedMap[Credential[Staking], RewardSet]
) derives Eq,
      Show,
      Diff

/** A positive Haskell `Int` pulse size. Decoded zero/negative sizes cannot stall the machine. */
opaque type RewardPulseSize = Long

object RewardPulseSize:
  def fromBigInt(n: BigInt): Either[VocabError, RewardPulseSize] =
    if n <= 0 || n > Long.MaxValue then
      Left(VocabError.OutOfRange(VocabError.Kind.RewardPulseSize, n))
    else Right(n.toLong)

  extension (n: RewardPulseSize) def value: Long = n
  given Eq[RewardPulseSize] = Eq.fromUniversalEquals
  given Show[RewardPulseSize] = Show.show(_.toString)

/** The reference's unbounded `Natural` in `PoolRewardInfo`, including imported bignums. */
opaque type RewardBlockCount = BigInt

object RewardBlockCount:
  def fromBigInt(n: BigInt): Either[VocabError, RewardBlockCount] =
    Either.cond(n.signum >= 0, n, VocabError.Negative(VocabError.Kind.RewardBlockCount, n))
  extension (n: RewardBlockCount) def value: BigInt = n
  given Eq[RewardBlockCount] = Eq.fromUniversalEquals
  given Show[RewardBlockCount] = Show.show(_.toString)

/** `LeaderOnlyReward` (`Shelley/Rewards.hs:221-224`, cardano-ledger f649f975): the pool and its
  * operator's reward.
  */
final case class LeaderOnlyReward(pool: KeyHash[StakePool], amount: Coin) derives Eq, Show, Diff

/** `PoolRewardInfo` (`Shelley/Rewards.hs:242-253`, cardano-ledger f649f975), captured once at
  * reward start.
  */
final case class PoolRewardInfo(
    relativeStake: Rational,
    pot: Coin,
    snapshot: StakePoolSnapShot,
    blocks: RewardBlockCount,
    leader: LeaderOnlyReward
) derives Eq,
      Show,
      Diff

/** `FreeVars` (`Shelley/RewardUpdate.hs:210-216`, cardano-ledger f649f975): immutable inputs of the
  * member calculation. The Leios build's has the parameters' minimum pool cost and margin after the
  * protocol version ([[RewardFreeVars.Minimums]]).
  */
final case class RewardFreeVars(
    registered: SortedSet[Credential[Staking]],
    totalStake: Coin,
    protocolVersion: ProtVer,
    minimums: RewardFreeVars.Minimums,
    pools: SortedMap[KeyHash[StakePool], PoolRewardInfo]
) derives Eq,
      Show,
      Diff

object RewardFreeVars:
  /** `fvMinPoolCost` and `fvMinPoolMargin` (`Shelley/RewardUpdate.hs:215-216`, cardano-ledger
    * 2db03976), by layout: the 11.1 layout has no such fields; the Leios layout has the previous
    * parameters' `ppMinPoolCostL` and `ppMinPoolMarginG` (`PulsingReward.hs:204-205`), the margin
    * `minBound` before Dijkstra (`Core/PParams.hs:519-523`).
    */
  enum Minimums extends LayoutPart derives Eq, Show, Diff:
    case Node11_1
    case Leios(minPoolCost: Coin, minPoolMargin: Rational)

    /** The 11.2 layout has no minimums either (`FreeVars`, cardano-ledger 29a7d656
      * `Shelley/RewardUpdate.hs:210-215`), and its rewards no clamp (`Shelley/Rewards.hs`).
      */
    case Node11_2

    /** The 12.0 layout has the Leios layout's minimums (cardano-ledger 89d02d31). */
    case Node12(minPoolCost: Coin, minPoolMargin: Rational)

    def stateLayout: StateLayout = this match
      case Node11_1     => StateLayout.Node11_1
      case Leios(_, _)  => StateLayout.Leios
      case Node11_2     => StateLayout.Node11_2
      case Node12(_, _) => StateLayout.Node12

    /** The cost and margin a pool's leader and member rewards are computed with, from its own
      * `cost` and `margin` under protocol major `major`: CIP-23's effective cost and margin, the
      * larger of each and the minimum from major 12 on (`clamp = if pvMajor pv >= natVersion @12
      * then max else const`, `eras/shelley/impl/src/Cardano/Ledger/Shelley/Rewards.hs:305-308` for
      * a member, `:353-356` for the leader, cardano-ledger cf400247, from 19b96543fa); the 11.1
      * layout's ledger has no clamp.
      *
      * The one place of this choice. The build of rc-2026w48 computed both with the pool's own cost
      * and margin (`clamp = const`) only to stay compatible with the Leios prototype's treasury
      * (cardano-ledger c9c54a51e, "Compute rewards without CIP-23 effective cost and margin",
      * `Rewards.hs:304-305` at 2db03976).
      */
    def effective(major: BigInt, cost: BigInt, margin: Rational): (BigInt, Rational) = this match
      case Node11_1 | Node11_2 => (cost, margin)
      case Leios(minPoolCost, minPoolMargin) =>
        clamped(major, cost, margin)(minPoolCost, minPoolMargin)
      case Node12(minPoolCost, minPoolMargin) =>
        clamped(major, cost, margin)(minPoolCost, minPoolMargin)

    private def clamped(major: BigInt, cost: BigInt, margin: Rational)(
        minPoolCost: Coin,
        minPoolMargin: Rational
    ): (BigInt, Rational) =
      if major >= 12 then (cost.max(minPoolCost.value), margin.max(minPoolMargin))
      else (cost, margin)

/** Exactly one reward, represented by its singleton set. The private representation lets completion
  * reuse the accumulated covariant map without allocating a set and tree per account. On the wire
  * this is still one `Reward`, as the reference's `RewardAns` requires.
  */
opaque type SingletonReward = RewardSet

object SingletonReward:
  def apply(reward: Reward): SingletonReward = RewardSet(List(reward))

  extension (single: SingletonReward)
    // Only apply constructs this opaque value, so the set has exactly one element: the first is
    // always there.
    @SuppressWarnings(Array("org.wartremover.warts.IterableOps"))
    def reward: Reward = RewardSet.rewards(single).head
    def asSet: RewardSet = single

  def asSets[K](rewards: SortedMap[K, SingletonReward]): SortedMap[K, RewardSet] = rewards

  given Eq[SingletonReward] = Eq.instance((a, b) => Eq[Reward].eqv(a.reward, b.reward))
  given Show[SingletonReward] = Show.show(_.reward.show)

/** `RewardAns` (`Shelley/RewardUpdate.hs:89`, cardano-ledger f649f975): member rewards accumulated
  * and emitted by the last pulse.
  */
final case class RewardAns(
    accumulated: SortedMap[Credential[Staking], SingletonReward],
    recent: SortedMap[Credential[Staking], RewardSet]
) derives Eq,
      Show,
      Diff

object RewardAns:
  val empty: RewardAns = RewardAns(Sorted.empty, Sorted.empty)

/** `RSLP` (`Shelley/RewardUpdate.hs:285-290,332-339`, cardano-ledger f649f975), in the reference's
  * field order. Remaining stake is a persistent ordered map: a pulse removes a prefix without
  * copying the suffix.
  */
final case class RewardPulser(
    size: RewardPulseSize,
    free: RewardFreeVars,
    remaining: SortedMap[Credential[Staking], StakeWithDelegation],
    answer: RewardAns
) derives Eq,
      Show,
      Diff

/** `PulsingRewUpdate` (`RewardUpdate.hs:341-348`, cardano-ledger f649f975): `[0, snapshot, pulser]`
  * or `[1, update]`. Both locally started and imported pending updates resume through the same pure
  * machine.
  */
enum PulsingRewUpdate derives Eq, Show, Diff:
  case Pulsing(snapshot: RewardSnapShot, pulser: RewardPulser)
  case Complete(update: RewardUpdate)

object PulsingRewUpdate:
  /** The completed update, if that is the form. */
  val complete: Prism[PulsingRewUpdate, RewardUpdate] =
    Prism.partial[PulsingRewUpdate, RewardUpdate] { case Complete(u) => u }(Complete(_))
