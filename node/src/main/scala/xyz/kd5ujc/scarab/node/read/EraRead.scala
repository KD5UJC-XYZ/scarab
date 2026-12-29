// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.read

import scala.collection.immutable.SortedMap
import xyz.kd5ujc.scarab.codec.Bytes
import xyz.kd5ujc.scarab.ledger as flat
import xyz.kd5ujc.scarab.ledger.rules.{EraLedger, Globals, Rewards}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.node.read.LeaderPools.given

/** A ledger read with a typed refusal. Native fields and their total projections succeed. */
type Read[A] = Either[MirrorError, A]

/** The reward update a state holds, by credential: what the node's projection and `GetRewardInfo`
  * style readers need. The mirror's attribution per pool ([[RewardUpdate.rs]]) is summed over the
  * pools.
  */
final case class RewardsDue(
    deltaT: DeltaCoin,
    deltaR: DeltaCoin,
    deltaF: DeltaCoin,
    byCredential: SortedMap[Credential[Staking], BigInt]
)

/** What the read paths ask of the ledger state of one Shelley-based era `E`, in the vocabulary of
  * the mirror (`NewEpochState`): the local state queries, the header rules' ledger-view forecast,
  * the leader schedule, the K1 projection and the follower's epoch line. [[MirrorEraRead]]
  * implements it: its members are the fields of a `NewEpochState[E]` and it converts nothing.
  *
  * Readers ask only for the fields they need. Derived views such as reward aggregation stay behind
  * their own methods, so a header forecast does not compute an unrelated query result.
  */
trait EraRead[E <: EraTag]:
  def era: ShelleyBasedEra[E]

  /** The epoch the ledger state is in. */
  def epoch: EpochNo

  /** The epoch, the blocks made, the pots and the amounts of the UTxO state. */
  def scalars: Read[LedgerScalars]

  /** The protocol parameters in force, with every field the node holds: the mirror's parameters
    * have zero in the fields the era has no place for (`GovState.curPParams`).
    */
  def params: flat.ProtocolParams

  /** The UTxO set: the handle on the diff over the backing store, never the entries. */
  def utxo: flat.Utxo

  def accountCount: Int

  def poolCount: Int

  /** The credentials that delegate to a registered pool. */
  def delegationCount: Int

  /** The pool distribution of the leader check: the one in force this epoch (`nesPd`), or the one
    * the next boundary puts in force (the newest snapshot, `mark`).
    */
  def leaderPools(nextEpoch: Boolean): flat.PoolDistribution

  /** The protocol parameters of the ledger view forecast to `slot`: those in force, or in the next
    * epoch the ones TICKF puts in force there ([[EraLedger.nextEpochParamsAt]]).
    */
  def forecastParams(globals: Globals, slot: BigInt): flat.ProtocolParams

  /** The protocol major version of the definite parameter update the next boundary adopts: what the
    * hard-fork combinator reads of the state (`ShelleyHFC.hs:222`, ouroboros-consensus 82ecba32).
    */
  def definiteUpdateMajor: Option[BigInt]

  /** The genesis delegations in force at `slot`: the current ones with those that fall due by then
    * applied, in the order of their slot and key (`LedgerView` of TPraos).
    */
  def genDelegsAt(slot: BigInt): Map[Bytes, flat.GenDelegPair]

  def cert: Read[CertState[E]]

  def gov: Read[GovState[E]]

  def instantStake: Read[InstantStake[E]]

  def snapshots: Read[SnapShots]

  /** `nesPd`. */
  def pd: Read[PoolDistr]

  /** The reward update to apply at the next boundary, if it is complete. */
  def rewardsDue: Read[Option[RewardsDue]]

  /** The proposed protocol-parameter updates, current and future, by genesis key hash: the state's,
    * in every era (none after Conway, where the mirror has no place for them).
    */
  def ppup: Read[(Map[Bytes, flat.ParamUpdate], Map[Bytes, flat.ParamUpdate])]

  /** The completed DRep pulser the state has run, as the node's flat record: none before Conway
    * and, on a chain that entered Conway, before its first epoch boundary (the reference holds the
    * pulser of the era translation then); none in Dijkstra, whose record is the era's.
    */
  def pulsed: Read[Option[DRComplete]]

  /** The whole new-epoch state (`DebugNewEpochState`). */
  def nes: Read[NewEpochState[E]]

object EraRead:
  /** The credential as the node writes it. */
  def credential[R <: KeyRole](c: Credential[R]): flat.Credential = c match
    case Credential.KeyHashObj(h)    => flat.Credential.Key(h.bytes)
    case Credential.ScriptHashObj(h) => flat.Credential.Script(h.bytes)

  /** The pool distribution of the leader check from a snapshot's pool distribution
    * (`calculatePoolDistr`): each pool's share, stake and VRF key hash, and its total.
    */
  def leaderPools(pd: PoolDistr): flat.PoolDistribution =
    flat.PoolDistribution(
      pd.distribution.iterator
        .map((id, p) => id.bytes -> flat.PoolDistribution.Stake(p.stake, p.totalPoolStake.toBigInt))
        .toMap,
      pd.distribution.iterator.map((id, p) => id.bytes -> p.vrf.bytes).toMap,
      pd.totalActiveStake
    )

  /** The genesis delegations at `slot` of a certificate state (any era's): `FutureGenDeleg` s are
    * ordered by slot and key, which is the order they are applied in.
    */
  def genDelegsAt(
      current: SortedMap[KeyHash[Genesis], flat.GenDelegPair],
      future: SortedMap[FutureGenDeleg, flat.GenDelegPair],
      slot: BigInt
  ): Map[Bytes, flat.GenDelegPair] =
    val base = current.iterator.map((k, p) => k.bytes -> p).toMap
    future.iterator
      .takeWhile((f, _) => f.slot.toBigInt <= slot)
      .foldLeft(base)((m, entry) => m.updated(entry._1.genKeyHash.bytes, entry._2))

/** Reads native `NewEpochState` fields directly. Derived reward aggregation preserves vocabulary
  * failures in [[Read]] rather than discarding them.
  */
final class MirrorEraRead[E <: EraTag](val state: NewEpochState[E])(using
    val era: ShelleyBasedEra[E]
) extends EraRead[E]:
  private def ls: LedgerState[E] = state.es.ls

  def epoch: EpochNo = state.epoch

  lazy val scalars: Read[LedgerScalars] = Right(
    LedgerScalars(
      state.epoch,
      state.bprev,
      state.bcur,
      state.es.chainAccount,
      ls.utxo.deposited,
      ls.utxo.fees,
      ls.utxo.donation
    )
  )

  def params: flat.ProtocolParams = EraLedger.curPParams(ls.utxo.gov)

  def utxo: flat.Utxo = ls.utxo.utxo.utxo

  lazy val accountCount: Int = EraLedger.accounts(ls).size

  lazy val poolCount: Int = EraLedger.pState(ls).stakePools.size

  lazy val delegationCount: Int =
    EraLedger.pState(ls).stakePools.valuesIterator.map(_.delegators.size).sum

  def leaderPools(nextEpoch: Boolean): flat.PoolDistribution =
    (if nextEpoch then EraRead.leaderPools(PoolDistr.of(state.es.snapshots.mark))
     else state.leaderPools)

  def forecastParams(globals: Globals, slot: BigInt): flat.ProtocolParams =
    EraLedger
      .nextEpochParamsAt(globals, epoch, params, EraLedger.futurePParams(ls.utxo.gov), slot)
      .getOrElse(params)

  def definiteUpdateMajor: Option[BigInt] =
    EraLedger.futurePParams(ls.utxo.gov).definite.map(_.protocolMajor)

  def genDelegsAt(slot: BigInt): Map[Bytes, flat.GenDelegPair] =
    EraRead.genDelegsAt(EraLedger.genDelegs(ls), EraLedger.futureGenDelegs(ls), slot)

  def cert: Read[CertState[E]] = Right(ls.cert)

  def gov: Read[GovState[E]] = Right(ls.utxo.gov)

  def instantStake: Read[InstantStake[E]] = Right(ls.utxo.instantStake)

  def snapshots: Read[SnapShots] = Right(state.es.snapshots)

  def pd: Read[PoolDistr] = Right(state.pd)

  /** What each credential is paid (`aggregateRewards`, `Rewards.hs:186`, cardano-ledger f649f975):
    * before Allegra a credential that earns from several sources gets only the least of its
    * rewards, by the parameters in force during the epoch the update is for (the previous ones,
    * while the update is applied); the mirror's update holds every reward.
    */
  def rewardsDue: Read[Option[RewardsDue]] =
    Right(state.ru.collect { case PulsingRewUpdate.Complete(u) =>
      val paid = Rewards.aggregate(EraLedger.prevPParams(ls.utxo.gov).protocolMajor, u.rs)
      RewardsDue(
        u.deltaT,
        u.deltaR,
        u.deltaF,
        Sorted.map(paid.collect { case (c, n) if n.value.signum != 0 => c -> n.value })
      )
    })

  def ppup: Read[(Map[Bytes, flat.ParamUpdate], Map[Bytes, flat.ParamUpdate])] =
    import ShelleyBasedEra.*
    def shelley(g: ShelleyGovState) =
      (
        g.curProposals.iterator.map((k, u) => k.bytes -> u).toMap,
        g.futureProposals.iterator.map((k, u) => k.bytes -> u).toMap
      )
    val gov = ls.utxo.gov
    Right(era match
      case SShelley            => shelley(gov)
      case SAllegra            => shelley(gov)
      case SMary               => shelley(gov)
      case SAlonzo             => shelley(gov)
      case SBabbage            => shelley(gov)
      case SConway | SDijkstra => (Map.empty, Map.empty))

  def pulsed: Read[Option[DRComplete]] =
    import ShelleyBasedEra.*
    val gov = ls.utxo.gov
    Right(era match
      case SShelley | SAllegra | SMary | SAlonzo | SBabbage | SDijkstra => None
      case SConway                                                      => Some(gov.drepPulsing))

  def nes: Read[NewEpochState[E]] = Right(state)
