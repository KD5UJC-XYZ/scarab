// SPDX-License-Identifier: Apache-2.0
package xyz.kd5ujc.scarab.node.ntc

import cats.syntax.all.*
import scala.collection.immutable.{SortedMap, SortedSet}
import xyz.kd5ujc.scarab.codec.{Bytes, Rational}
import xyz.kd5ujc.scarab.ledger.state.*
import xyz.kd5ujc.scarab.models.runtime.Codec
import xyz.kd5ujc.scarab.protocol.StateLayout
import xyz.kd5ujc.scarab.storage.haskell.state.{LeiosStateCodecs, Record, Versions, Wire}

/** `QueryResultStakePoolState` (cardano-ledger 9df9f98c `Api/State/Query.hs:551-566`): what
  * `GetStakePoolState` reports of one registered pool.
  */
private[ntc] final case class StakePoolStateResult(
    vrf: VRFVerKeyHash,
    blsKey: Option[BlsKeyState],
    pledge: Coin,
    cost: Coin,
    margin: Rational,
    accountId: Credential[Staking],
    owners: SortedSet[KeyHash[Staking]],
    relays: Bytes,
    metadata: Option[Bytes],
    deposit: Coin,
    numDelegators: BigInt,
    delegators: Option[SortedSet[Credential[Staking]]],
    retiring: Option[EpochNo],
    future: Option[StakePoolParams]
)

/** `QueryResultLeiosCommittee` (cardano-ledger 9df9f98c `Api/State/Query.hs:989-997`): the Leios
  * voting committees of the current epoch and of the next, as the state's build reports them.
  */
private[ntc] enum LeiosCommitteeResult:
  case Leios(current: LeiosCommittee, future: Option[LeiosCommittee])

  /** cardano-node 12.0.0 names the pool of each seat (`Api/State/Query.hs:1034-1096`,
    * cardano-ledger 48bf9494).
    */
  case Node12(current: Vector[QueriedSeat], future: Option[Vector[QueriedSeat]])

/** The answers of the two queries the Leios build adds, `GetStakePoolState` (40) and
  * `GetLeiosCommittee` (41) ([[QueryTable.Leios]]). The reference answers both in every
  * Shelley-based era (`answerPureBlockQuery`, `Shelley/Ledger/Query.hs:467-470`,
  * ouroboros-consensus 2416493b) and writes them at the era's lowest version (`LC.toEraCBOR @era`,
  * `:969-970`), with the ledger's encoders of the Leios build's state (cardano-ledger 9df9f98c), so
  * with [[LeiosStateCodecs]]. A session of the 12.0 build reads them too, of a state of its own
  * layout, whose future pool parameters are written with that layout's codec
  * ([[CertStateAnswers.votingPoolParams]]); a part of another layout is refused by the codecs'
  * checks.
  */
object LeiosQueryAnswers:
  /** `queryStakePoolState` (`Api/State/Query.hs:630-660`, cardano-ledger 9df9f98c): the registered
    * pools, or those of `pools` among them; each with its parameters, voting key and deposit from
    * its state, the number of its delegators, the delegators themselves only when asked for, its
    * retirement and its future parameters.
    */
  def evaluateStakePoolState[E <: EraTag](
      fx: EraFacts[E],
      pools: Option[Set[Bytes]],
      delegators: PoolDelegators
  ): Either[Unanswered, SortedMap[KeyHash[StakePool], StakePoolStateResult]] =
    fx.pState.leftMap(Unanswered.Refused(_)).flatMap { p =>
      val asked = pools.fold(p.stakePools)(keep => p.stakePools.filter((id, _) => keep(id.bytes)))
      asked.toVector
        .traverse((id, s) =>
          result(s, p.retiring.get(id), p.future.get(id), delegators).map(id -> _)
        )
        .map(Sorted.map)
    }

  def encodeStakePoolState[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: SortedMap[KeyHash[StakePool], StakePoolStateResult],
      layout: StateLayout
  ): Either[Unanswered, Bytes] =
    given ProtVer = Versions.eraLow(era)
    stakePoolStates(layout).write(result).leftMap(_ => Unanswered.Unwritable)

  /** `queryLeiosCommittee` (`Api/State/Query.hs:1019-1026`, cardano-ledger 9df9f98c): the committee
    * of the set snapshot, which votes this epoch, and the one the mark snapshot selects for the
    * next ([[LeiosCommitteeSelection.ofMark]]; `mkMarkSnapShot`, `State/SnapShots.hs:444-467`).
    * 12.0.0 names each seat's pool by the distribution of the committee's own snapshot
    * (`:1103-1116`, 48bf9494).
    */
  def evaluateLeiosCommittee[E <: EraTag](
      fx: EraFacts[E]
  ): Either[Unanswered, LeiosCommitteeResult] =
    fx.snapshots.leftMap(Unanswered.Refused(_)).flatMap { s =>
      s.layout match
        case leios: SnapShots.CommitteeLayout =>
          LeiosCommitteeSelection
            .ofMark(s.mark, leios)
            .leftMap(Unanswered.UnselectableCommittee(_))
            .map(next =>
              leios match
                case _: SnapShots.Layout.Leios =>
                  LeiosCommitteeResult.Leios(leios.setCommittee, Some(next))
                case _: SnapShots.Layout.Node12 =>
                  LeiosCommitteeResult.Node12(
                    QueriedSeat.of(leios.setCommittee, s.set.poolDistr),
                    Some(QueriedSeat.of(next, s.mark.poolDistr))
                  )
            )
        case SnapShots.Layout.Node11_1 | SnapShots.Layout.Node11_2(_) =>
          Left(Unanswered.Unsupported)
    }

  def encodeLeiosCommittee[E <: EraTag](
      era: ShelleyBasedEra[E],
      result: LeiosCommitteeResult
  ): Either[Unanswered, Bytes] =
    given ProtVer = Versions.eraLow(era)
    val written = result match
      case leios: LeiosCommitteeResult.Leios   => committees.write(leios)
      case node12: LeiosCommitteeResult.Node12 => Node12QueryCodecs.committees.write(node12)
    written.leftMap(_ => Unanswered.Unwritable)

  /** `toQueryResultStakePoolState` (`Api/State/Query.hs:642-660`, cardano-ledger 9df9f98c): the
    * voting key of the Leios layout's state; a pool's state of the release builds' layouts has none
    * to report, and neither release's decoder reads the query ([[QueryTable]]).
    */
  private def result(
      s: StakePoolState,
      retiring: Option[EpochNo],
      future: Option[StakePoolParams],
      delegators: PoolDelegators
  ): Either[Unanswered, StakePoolStateResult] =
    s.blsKey match
      case PoolBlsKey.Node11_1 | PoolBlsKey.Node11_2 => Left(Unanswered.Unsupported)
      case _: PoolBlsKey.Leios | _: PoolBlsKey.Node12 =>
        Right(
          StakePoolStateResult(
            s.vrf,
            s.blsKey.held,
            s.pledge,
            s.cost,
            s.margin,
            s.accountId,
            s.owners,
            s.relays,
            s.metadata,
            s.deposit.toCoin,
            BigInt(s.delegators.size),
            delegators match
              case PoolDelegators.Included => Some(s.delegators)
              case PoolDelegators.Omitted  => None
            ,
            retiring,
            future
          )
        )

  /** The map of the pools' results (`Map (KeyHash StakePool) (QueryResultStakePoolState era)`),
    * each result as its `EncCBOR` writes it (`Api/State/Query.hs:570-587`, cardano-ledger
    * 9df9f98c): fourteen items, the optional ones with `encodeNullStrictMaybe`, `null` for none.
    */
  private def stakePoolStates(layout: StateLayout)(using
      ProtVer
  ): Codec[SortedMap[KeyHash[StakePool], StakePoolStateResult]] =
    import LeiosStateCodecs.given
    import LeiosStateCodecs.{poolMetadata, relays}
    Wire.mapOf(
      summon[Codec[KeyHash[StakePool]]],
      Record.of[StakePoolStateResult](
        (
          summon[Codec[VRFVerKeyHash]],
          Wire.nullable(summon[Codec[BlsKeyState]]),
          summon[Codec[Coin]],
          summon[Codec[Coin]],
          Wire.unitIntervalAt,
          summon[Codec[Credential[Staking]]],
          Wire.setOf(summon[Codec[KeyHash[Staking]]]),
          relays,
          Wire.nullable(poolMetadata),
          summon[Codec[Coin]],
          Wire.word(63),
          Wire.nullable(Wire.setOf(summon[Codec[Credential[Staking]]])),
          Wire.nullable(summon[Codec[EpochNo]]),
          Wire.nullable(CertStateAnswers.votingPoolParams(layout))
        )
      )
    )

  /** `EncCBOR QueryResultLeiosCommittee` (`Api/State/Query.hs:1008-1012`, cardano-ledger 9df9f98c):
    * the two committees, the next one as a `StrictMaybe` with its own `encCBOR`, a list of none or
    * one.
    */
  private def committees(using ProtVer): Codec[LeiosCommitteeResult.Leios] =
    import LeiosStateCodecs.given
    Record.of[LeiosCommitteeResult.Leios](
      (summon[Codec[LeiosCommittee]], Wire.strictMaybe(summon[Codec[LeiosCommittee]]))
    )
